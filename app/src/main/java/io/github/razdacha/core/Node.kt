package io.github.razdacha.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** What this phone does when a paired phone asks. */
interface Duties {
    /** Switches the hotspot and tells how it went. */
    suspend fun tether(peer: Peer, on: Boolean, minutes: Int): Report
    suspend fun hot(): Hot
    fun paired(peer: Peer) {}
    fun gone(peer: Peer) {}
    /** The hotspot asked for from here is up. */
    fun up(peer: Peer, hot: Hot) {}
}

/** Straight to the other phone without any network. */
interface Near {
    /** Looks for the phone with [inbox] for [seekMs], then hands [act] an open way and keeps it until [done] or until it breaks. True when it was reached. */
    suspend fun call(inbox: String, seekMs: Long, heard: (Way, String, ByteArray) -> Unit, act: suspend (Way) -> Boolean, done: suspend () -> Unit): Boolean
}

/** The course of one order, for the screen. */
data class Ask(
    val kind: String, val on: Boolean, val began: Long, val id: String, val stage: Stage? = null, val error: String = "", val active: Boolean = true,
    /** Sent, but nothing heard for a while. */
    val waiting: Boolean = false,
    /** Answered over Bluetooth. */
    val near: Boolean = false,
)

class Node(
    val book: Book, private val scope: CoroutineScope, private val duties: Duties, private val near: Near? = null,
    private val public: List<Server> = Server.PUBLIC, private val clock: () -> Long = System::currentTimeMillis,
) {
    private val askFlow = MutableStateFlow<Map<String, Ask>>(emptyMap())
    val asks: StateFlow<Map<String, Ask>> get() = askFlow
    private val lineFlow = MutableStateFlow<List<Server>>(emptyList())

    /** The servers this phone is reachable through right now; empty while offline. */
    val line: StateFlow<List<Server>> get() = lineFlow
    private val inviteFlow = MutableStateFlow<Invite?>(null)
    private val ears = ConcurrentHashMap<Int, Mqtt>()
    private val jobs = ConcurrentHashMap<String, Job>()

    private val me get() = book.now.me
    private fun mine() = "$ROOT/${me.inbox}/#"
    private fun own() = Server.parse(book.now.prefs.server)

    /** True while this phone is on Wi-Fi or a cable; false on mobile data. The app keeps it current. */
    @Volatile var onWifi = true

    /** True while Tailscale (or another VPN) is up on this phone. */
    @Volatile var onVpn = false

    /** A relay worth trying right now: the home address only on Wi-Fi, the Tailscale address only while Tailscale is on. */
    private fun reachable(s: Server?): Server? = s?.takeUnless { (Server.offLan(it.host) && !onWifi) || (Server.tailnet(it.host) && !onVpn) }
    private fun owns(): List<Server> = listOfNotNull(reachable(own()), reachable(Server.parse(book.now.prefs.tail)))
    private fun everywhere() = book.now.prefs.tail.isNotBlank() || own()?.let { !Server.offLan(it.host) } == true
    private fun backup() = if (book.now.prefs.onlyMine) emptyList() else public
    private fun servers(peer: Peer? = null): List<Server> = (owns() + listOfNotNull(reachable(peer?.let { Server.parse(it.server) })) + backup()).distinctBy { it.host to it.port }

    /**
     * Where this phone waits. An order must arrive at once, so with an own relay there is always a public line next to it:
     * the other phone may be somewhere the own relay cannot be reached from.
     */
    private fun posts(): List<List<Server>> { val o = owns(); return if (o.isEmpty()) listOf(backup()) else listOf(o, backup()) }

    /** Keeps a relay that was found without help and tells the paired phones, which then need no search of their own. */
    fun settle(f: Scout.Found): Boolean {
        val was = book.now.prefs
        val server = if (own() == null) f.server else was.server // an address typed by hand stays
        val tail = f.tail.ifBlank { was.tail }
        if (server == was.server && tail == was.tail) return false
        book.prefs { it.copy(server = server, tail = tail) }
        shareServer()
        return true
    }

    // ---- being reachable -------------------------------------------------------------------------------------------

    /** Connects to the first server that answers and stays there until the line drops. False when none answered. */
    suspend fun listen(keepAliveSec: Int = 1200, post: Int = 0): Boolean {
        val at = posts().getOrNull(post)?.ifEmpty { null } ?: return false
        val dropped = CompletableDeferred<Mqtt>()
        val m = race(at, keepAliveSec, dropped) ?: return false
        ears[post] = m
        lineFlow.update { it + m.server }
        try {
            dropped.await()
        } finally {
            ears.remove(post, m)
            lineFlow.update { it - m.server }
            withContext(NonCancellable + Dispatchers.IO) { m.close() }
        }
        return true
    }

    /** Servers get a short head start one after the other, the own relay a longer one, and the first that lets us in is kept. */
    private suspend fun race(at: List<Server>, keepAliveSec: Int, dropped: CompletableDeferred<Mqtt>): Mqtt? {
        val own = owns(); val won = CompletableDeferred<Mqtt?>()
        val runs = at.mapIndexed { i, s ->
            scope.launch(Dispatchers.IO) {
                delay(headStart(i, at.count { it in own }))
                if (won.isCompleted) return@launch
                runCatching {
                    val line = Mqtt(s, "rz" + Seal.newId(), keepAliveSec, ::arrived) { x, _ -> if (won.isCompleted && runCatching { won.getCompleted() }.getOrNull() === x) dropped.complete(x) }
                    line.connect()
                    if (!line.subscribe(mine()) || !won.complete(line)) line.close()
                }
            }
        }
        val end = scope.launch { runs.forEach { it.join() }; won.complete(null) }
        return try { won.await()?.also { if (!it.alive) dropped.complete(it) } } catch (e: CancellationException) { if (!won.complete(null)) runCatching { won.getCompleted()?.close() }; throw e } finally { end.cancel(); runs.forEach { it.cancel() } }
    }

    /** The heartbeat, called from an alarm. False means a line was dead and has been closed. */
    fun beat(): Boolean? = ears.values.toList().map { it.ping() }.takeIf { it.isNotEmpty() }?.all { it }
    fun hangUp() = ears.values.toList().forEach { it.close() }

    /** Whether a server lets us in, before it is saved. */
    suspend fun probe(s: Server): Boolean = withContext(Dispatchers.IO) { runCatching { Mqtt(s, "rz" + Seal.newId(), 60, ::arrived).run { connect(7000); subscribe(mine()).also { close() } } }.getOrDefault(false) }

    /** Tells the paired phones about a new own server; those without one take it over. */
    fun shareServer() = book.now.peers.forEach { p -> send(p, "hi", pack("hi")) }

    private fun send(p: Peer, slot: String, body: JSONObject) {
        val to = topic(p.inbox, p.key, me.id, slot)
        val raw = Seal.seal(p.key, me.id, to, body)
        scope.launch { gather(servers(p), 0, { it.publish(to, raw, retain = true) }) {} }
    }

    private fun adopt(server: String, tail: String = "") {
        val t = tail.takeIf { Server.parse(it)?.let { s -> Server.tailnet(s.host) } == true }.orEmpty()
        val s = server.takeIf { own() == null && Server.parse(it) != null }
        if (s != null || (t.isNotBlank() && book.now.prefs.tail.isBlank())) book.prefs { it.copy(server = s ?: it.server, tail = it.tail.ifBlank { t }) }
    }

    /** Opens lines to every server at once for a short while: that reaches the other phone wherever it listens. */
    private suspend fun gather(servers: List<Server>, windowMs: Long, act: suspend (Mqtt) -> Boolean, patient: Boolean = false, done: suspend () -> Unit): Int {
        val lines = CopyOnWriteArrayList<Mqtt>()
        suspend fun open(s: Server): Boolean = runCatching {
            val m = Mqtt(s, "rz" + Seal.newId(), 60, ::arrived)
            lines += m
            m.connect()
            m.subscribe(mine())
            act(m)
        }.getOrElse { if (it is CancellationException) throw it; false }
        try {
            return coroutineScope {
                val first = CompletableDeferred<Unit>()
                val opened = servers.map { s -> async(Dispatchers.IO) { open(s).also { if (it) first.complete(Unit) } } }
                // Whoever asks may be walking too: a line that broke, or never came up, is opened again while the order lasts
                val late = CompletableDeferred<Unit>()
                val guard = if (!patient) null else launch(Dispatchers.IO) {
                    opened.forEachIndexed { i, d ->
                        launch {
                            var ok = d.await(); var rest = 2000L
                            while (true) {
                                delay(rest)
                                if (ok && lines.lastOrNull { it.server == servers[i] }?.alive == true) continue
                                ok = open(servers[i])
                                if (ok) late.complete(Unit)
                                rest = if (ok) 3000 else (rest * 2).coerceAtMost(12_000)
                            }
                        }
                    }
                }
                val all = async { opened.awaitAll().count { it }.also { first.complete(Unit) } }
                first.await()
                val alive = opened.any { it.isCompleted && it.await() } || all.await() > 0 || (patient && servers.isNotEmpty() && withTimeoutOrNull(windowMs) { late.await() } != null)
                if (alive) withTimeoutOrNull(windowMs) { done() }
                maxOf(opened.count { it.isCompleted && it.await() }, if (late.isCompleted) 1 else 0).also { guard?.cancel(); opened.forEach { d -> d.cancel() }; all.cancel() }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { lines.forEach { runCatching { it.close() } } }
        }
    }

    // ---- messages --------------------------------------------------------------------------------------------------

    private fun topic(inbox: String, key: ByteArray, from: String, slot: String) = "$ROOT/$inbox/${Seal.tag(key, from)}/${Seal.tag(key, "slot/$slot")}"

    private fun pack(kind: String, extra: JSONObject = JSONObject()): JSONObject =
        extra.put("k", kind).put("i", extra.optString("i").ifEmpty { Seal.newId() }).put("t", clock()).put("nm", me.name).put("sv", book.now.prefs.server).put("tl", book.now.prefs.tail)

    /** Whatever comes in, from a server or over Bluetooth. */
    fun arrived(via: Way, topic: String, raw: ByteArray) {
        if (raw.isEmpty()) return
        scope.launch(Dispatchers.IO) { runCatching { take(via, topic, raw) }.onFailure { if (it is CancellationException) throw it } }
    }

    private suspend fun take(via: Way, topic: String, raw: ByteArray) {
        val sender = topic.split('/').getOrNull(2) ?: return
        val inv = inviteFlow.value
        if (inv != null && Seal.same(sender, Seal.tag(inv.key, HELLO))) {
            val j = Seal.open(inv.key, HELLO, topic, raw) ?: return
            if (clock() < inv.until && fresh(j, 15 * MIN) && book.firstTime(j.optString("i"))) welcome(via, topic, inv, j)
            return
        }
        val peer = book.now.peers.firstOrNull { Seal.same(sender, Seal.tag(it.key, it.id)) } ?: return
        val j = Seal.open(peer.key, peer.id, topic, raw) ?: return
        val id = j.optString("i"); val kind = j.optString("k")
        if (kind == "tet" || kind == "get") {
            // The same order comes in on several ways. Each of them gets the answer, the work is done once
            val talk = talks.computeIfAbsent(id) { Talk() }
            talk.ways += via
            talk.last?.let { (to, answer) -> via.publish(to, answer, retain = true, waitMs = 4000) }
            if (talks.size > 60) talks.entries.sortedBy { it.value.born }.take(30).forEach { talks.remove(it.key) }
        }
        if (!book.firstTime(id)) return
        val name = j.optString("nm").take(40).ifBlank { peer.name }
        book.peer(peer.id) { it.copy(name = name, server = j.optString("sv"), linked = true) }
        when (kind) {
            "rep" -> report(peer.id, Report.of(j), via)
            "hi" -> { adopt(j.optString("sv"), j.optString("tl")); if (!peer.linked) duties.paired(peer.copy(name = name)) }
            "bye" -> { forget(peer.id); duties.gone(peer) }
            "tet", "get" -> work(via, topic, peer.id, kind, id, j)
        }
    }

    private fun fresh(j: JSONObject, maxAge: Long) = clock() - j.optLong("t") < maxAge

    // ---- doing what is asked ---------------------------------------------------------------------------------------

    private class Talk { val born = System.nanoTime(); val ways = CopyOnWriteArrayList<Way>(); @Volatile var last: Pair<String, ByteArray>? = null }
    private val talks = ConcurrentHashMap<String, Talk>()

    /** One order after the other: switching on and off at the same time confuses the system. */
    private val turn = Mutex()

    private suspend fun work(via: Way, topic: String, peerId: String, kind: String, id: String, j: JSONObject) {
        via.publish(topic, ByteArray(0), retain = true) // taken: the server need not keep it
        val given = j.optLong("t")
        if (!fresh(j, 5 * MIN)) return
        val peer = book.now.peer(peerId) ?: return
        if (!peer.allowed) { answer(peer, id, Report(Stage.FAIL, error = "denied")); return }
        if (kind == "get") { answer(peer, id, Report(Stage.OK, duties.hot())); return }
        if (given < peer.ordered) { answer(peer, id, Report(Stage.FAIL, error = "newer")); return }
        book.peer(peerId) { it.copy(ordered = given) }
        answer(peer, id, Report(Stage.SEEN))
        turn.withLock {
            // While this one waited its turn the finger may have changed its mind
            if ((book.now.peer(peerId)?.ordered ?: return) > given) { answer(peer, id, Report(Stage.FAIL, error = "newer")); return }
            answer(peer, id, runCatching { duties.tether(peer, j.optBoolean("on"), j.optInt("mi").coerceIn(0, 24 * 60)) }.getOrElse { if (it is CancellationException) throw it; Report(Stage.FAIL, error = "crash") })
        }
    }

    /** Sends an answer back every way the question came, and through all servers when none of those is left. */
    private suspend fun answer(peer: Peer, id: String, r: Report) = withContext(Dispatchers.IO) {
        val to = topic(peer.inbox, peer.key, me.id, "rep")
        val raw = Seal.seal(peer.key, me.id, to, pack("rep", r.copy(re = id).toJson()))
        val talk = talks.computeIfAbsent(id) { Talk() }
        talk.last = to to raw
        val told = talk.ways.toList().map { w -> async { w.alive && w.publish(to, raw, retain = true, waitMs = 4000) } }.awaitAll()
        if (told.none { it }) gather(servers(peer), 0, { it.publish(to, raw, retain = true) }) {}
    }

    /** Tells the phones that may switch this one how the hotspot is now, without being asked. */
    suspend fun announce(h: Hot) = withContext(Dispatchers.IO) {
        book.now.peers.filter { it.allowed && it.linked }.forEach { p ->
            val to = topic(p.inbox, p.key, me.id, "news")
            val raw = Seal.seal(p.key, me.id, to, pack("rep", Report(Stage.OK, h).toJson()))
            val told = ears.values.toList().map { it.publish(to, raw, retain = true, waitMs = 4000) }
            if (told.none { it }) gather(servers(p), 0, { it.publish(to, raw, retain = true) }) {}
        }
    }

    private fun report(id: String, r: Report, via: Way) {
        r.hot?.let { h -> book.peer(id) { p -> if (h.at < (p.hot?.at ?: 0)) p else p.copy(hot = h) } }
        var up: Hot? = null
        askFlow.update { all ->
            up = null
            val s = all[id] ?: return@update all
            if (r.re != s.id || !s.active) return@update all
            val over = r.stage != Stage.SEEN
            if (over && r.stage == Stage.OK && s.kind == "tet" && s.on) up = r.hot
            all + (id to s.copy(stage = r.stage, error = r.error, waiting = false, active = !over, near = via !is Mqtt))
        }
        val h = up; val p = book.now.peer(id)
        if (h != null && h.on && p != null) duties.up(p, h)
    }

    // ---- asking ----------------------------------------------------------------------------------------------------

    fun tether(id: String, on: Boolean, minutes: Int = 0) = ask(id, "tet", JSONObject().put("on", on).put("mi", minutes), 60_000, on)
    fun look(id: String) = ask(id, "get", JSONObject(), 15_000, false)

    fun drop(id: String) { jobs.remove(id)?.cancel(); askFlow.update { it - id } }

    private fun ask(id: String, kind: String, extra: JSONObject, windowMs: Long, on: Boolean): Job {
        jobs.remove(id)?.cancel()
        val peer = book.now.peer(id) ?: return Job().also { it.complete() }
        val name = Seal.newId()
        askFlow.update { it + (id to Ask(kind, on, clock(), name)) }
        return scope.launch {
            val to = topic(peer.inbox, peer.key, me.id, kind)
            val raw = Seal.seal(peer.key, me.id, to, pack(kind, extra.put("i", name)))
            val back = topic(me.inbox, peer.key, peer.id, "rep")
            val used = CopyOnWriteArrayList<Mqtt>()
            fun open() = askFlow.value[id]?.let { it.id == name && it.active } == true
            fun quiet() = askFlow.value[id]?.let { it.id == name && it.active && it.stage == null } == true
            suspend fun over() { asks.first { all -> all[id]?.let { it.id == name && it.active } != true } }
            val patience = launch { delay(12_000); askFlow.update { all -> all[id]?.takeIf { it.id == name && it.stage == null }?.let { all + (id to it.copy(waiting = true)) } ?: all } }
            var close = false
            withTimeoutOrNull(windowMs) {
                coroutineScope {
                    // The line that is open anyway carries the question at once
                    launch(Dispatchers.IO) { ears.values.toList().forEach { m -> if (m.publish(to, raw, retain = true)) used += m } }
                    val air = if (near == null || !book.now.prefs.near) null else launch {
                        while (open()) {
                            // Sent again on every new way: the other phone does the work once and repeats its answer
                            if (near.call(peer.inbox, 20_000, ::arrived, { it.publish(to, raw, retain = false) }, ::over)) close = true
                            delay(1000)
                        }
                    }
                    val wire = launch {
                        val say: suspend (Mqtt) -> Boolean = { m -> m.publish(to, raw, retain = true).also { if (it) used += m } }
                        val finish: suspend () -> Unit = {
                            over()
                            // Answered: nothing of this talk has to stay on the servers
                            withContext(Dispatchers.IO) { used.filter { it.alive }.forEach { m -> m.publish(to, ByteArray(0), true, 2000); m.publish(back, ByteArray(0), true, 2000) } }
                        }
                        // The own relay first and alone; public servers hear of it only when no answer came that way
                        if (owns().isNotEmpty() && everywhere()) gather(owns(), windowMs, say) {
                            val heard = withTimeoutOrNull(4000) { asks.first { all -> all[id]?.let { it.id != name || !it.active || it.stage != null } != false }; true }
                            if (heard == true) finish()
                        }
                        // With no network at all the lines are tried again until the order is over
                        while (open()) { gather(servers(peer), windowMs, say, patient = true, done = finish); if (open()) delay(1500) }
                    }
                    over()
                    air?.cancel()
                    withTimeoutOrNull(4500) { wire.join() }
                    wire.cancel()
                }
            }
            patience.cancel()
            val error = if (used.isEmpty() && !close) "offline" else "silent"
            val mute = quiet()
            askFlow.update { all -> all[id]?.takeIf { it.id == name && it.active }?.let { all + (id to it.copy(active = false, waiting = false, stage = Stage.FAIL, error = if (mute) error else "cut")) } ?: all }
        }.also { jobs[id] = it }
    }

    /** Looks once whether news came while this phone was not listening. */
    suspend fun catchUp() { gather(servers(), 3500, { true }) { delay(3500) } }

    // ---- pairing ---------------------------------------------------------------------------------------------------

    /** Makes the text of a new code and waits for the phone that reads it. */
    fun invite(): String {
        val key = Seal.bytes(32)
        inviteFlow.value = Invite(key, clock() + 10 * MIN)
        return PREFIX + Seal.b64(JSONObject().put("n", me.name).put("i", me.id).put("b", me.inbox).put("k", Seal.b64(key)).put("s", book.now.prefs.server).put("t", book.now.prefs.tail).toString().toByteArray())
    }

    /** Keeps lines to all servers open while the code is on screen, so pairing also works with background listening off. */
    suspend fun awaitGuest(): Boolean {
        val key = inviteFlow.value?.key ?: return false
        withTimeoutOrNull(10 * MIN) {
            while (inviteFlow.value?.key === key) { gather(servers(), 10 * MIN, { true }, patient = true) { inviteFlow.first { it?.key !== key } }; if (inviteFlow.value?.key === key) delay(1500) }
        }
        return book.now.peers.any { it.key.contentEquals(key) }
    }

    fun cancelInvite() { inviteFlow.value = null }

    private suspend fun welcome(via: Way, topic: String, inv: Invite, j: JSONObject) {
        val id = j.optString("id"); val inbox = j.optString("ib")
        if (!id.matches(HEX16) || !inbox.matches(HEX32) || id == me.id) return
        val peer = (book.now.peer(id) ?: Peer(id, "", inbox, inv.key, nextColor())).copy(name = j.optString("nm").take(40).ifBlank { "Phone" }, inbox = inbox, key = inv.key, server = j.optString("sv"), linked = true, ordered = 0)
        book.change { s -> s.copy(peers = s.peers.filter { it.id != id } + peer) }
        adopt(j.optString("sv"), j.optString("tl"))
        via.publish(topic, ByteArray(0), retain = true)
        val to = topic(peer.inbox, peer.key, me.id, "hi")
        val raw = Seal.seal(peer.key, me.id, to, pack("hi"))
        if (!via.publish(to, raw, retain = true)) gather(servers(peer), 0, { it.publish(to, raw, retain = true) }) {}
        inviteFlow.value = null
        duties.paired(peer)
    }

    enum class Pairing { OK, WAITING, BAD_CODE, SELF, OFFLINE }

    /** Joins the phone whose code was read. WAITING means it is saved and the other side has not answered yet. */
    suspend fun join(code: String): Pairing {
        val j = runCatching { JSONObject(String(Seal.unb64(code.trim().removePrefix(PREFIX)))) }.getOrNull() ?: return Pairing.BAD_CODE
        val id = j.optString("i"); val inbox = j.optString("b")
        val key = runCatching { Seal.unb64(j.optString("k")) }.getOrNull()
        if (key?.size != 32 || !id.matches(HEX16) || !inbox.matches(HEX32)) return Pairing.BAD_CODE
        if (id == me.id) return Pairing.SELF
        val old = book.now.peer(id)
        val peer = (old ?: Peer(id, "", inbox, key, nextColor())).copy(name = j.optString("n").take(40).ifBlank { "Phone" }, inbox = inbox, key = key, server = j.optString("s"), linked = false, ordered = 0)
        book.change { s -> s.copy(peers = s.peers.filter { it.id != id } + peer) }
        adopt(peer.server, j.optString("t"))
        val to = topic(inbox, key, HELLO, HELLO)
        val raw = Seal.seal(key, HELLO, to, pack("hello", JSONObject().put("id", me.id).put("ib", me.inbox)))
        val linked: suspend () -> Unit = { book.state.first { it.peer(id)?.linked != false } }
        var reached = false
        withTimeoutOrNull(25_000) {
            coroutineScope {
                val air = if (near == null || !book.now.prefs.near) null else launch { while (true) { if (near.call(inbox, 20_000, ::arrived, { it.publish(to, raw, retain = false) }, linked)) reached = true; delay(1000) } }
                val wire = launch { while (true) { if (gather(servers(peer), 25_000, { it.publish(to, raw, retain = true) }, patient = true, done = linked) > 0) reached = true; delay(1500) } }
                linked()
                air?.cancel(); wire.cancel()
            }
        }
        if (book.now.peer(id)?.linked == true) return Pairing.OK
        if (reached) return Pairing.WAITING
        // Nobody heard anything: a phone that cannot be used must not stay in the list
        book.change { s -> s.copy(peers = s.peers.filter { it.id != id } + listOfNotNull(old)) }
        return Pairing.OFFLINE
    }

    fun remove(id: String) {
        val peer = book.now.peer(id) ?: return
        drop(id)
        forget(id)
        send(peer, "bye", pack("bye"))
    }

    private fun forget(id: String) { book.change { s -> s.copy(peers = s.peers.filter { it.id != id }) } }
    private fun nextColor(): Int = (0..7).firstOrNull { c -> book.now.peers.none { it.color == c } } ?: (book.now.peers.size % 8)

    companion object {
        /** How long server number [i] waits for those before it, when the first [own] belong to the owner. */
        fun headStart(i: Int, own: Int): Long = if (i < own) i * 1000L else (if (own > 0) 4000L else 0L) + (i - own) * 1500L

        /** The own relay only lets topics of this form through, so both apps share it. */
        const val ROOT = "mk1"
        const val PREFIX = "razdacha1:"
        private const val HELLO = "hello"
        private const val MIN = 60_000L
        private val HEX16 = Regex("[0-9a-f]{16}")
        private val HEX32 = Regex("[0-9a-f]{32}")
    }
}
