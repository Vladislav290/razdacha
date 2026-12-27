package io.github.razdacha

import io.github.razdacha.core.*
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

class Memory : Disk { @Volatile var text: String? = null; override fun read() = text; override fun write(text: String) { this.text = text } }

/** A phone whose hotspot is only a variable. */
class Actor(private val slowMs: Long = 0, private val fail: String = "") : Duties {
    @Volatile var on = false
    val log = CopyOnWriteArrayList<Boolean>(); val ups = CopyOnWriteArrayList<Hot>()
    override suspend fun tether(peer: Peer, on: Boolean, minutes: Int): Report {
        delay(slowMs); log += on
        if (fail.isNotEmpty()) return Report(Stage.FAIL, hot(), fail)
        this.on = on
        return Report(Stage.OK, hot())
    }
    override suspend fun hot() = Hot(on, "Дом 5G \"x\"", "p@ss word", "wpa2", 1, 80, false, "cell", true, 0, System.currentTimeMillis())
    override fun up(peer: Peer, hot: Hot) { ups += hot }
}

/** Bluetooth between two nodes in this process: the same pieces, no radio. */
class Air : Near {
    lateinit var other: Node
    @Volatile var inReach = true
    /** The link breaks this long after the order went through, as when the radio is needed for the hotspot. */
    @Volatile var breakAfter = 0L
    @Volatile var calls = 0

    private class End(val size: Int, val to: (String, ByteArray) -> Unit) : Way {
        @Volatile override var alive = true
        override fun publish(topic: String, payload: ByteArray, retain: Boolean, waitMs: Long): Boolean {
            if (payload.isEmpty()) return true
            val t = Pieces.Table()
            for (p in Pieces.cut(topic, payload, size)) { if (!alive) return false; t.add(p)?.let { (a, b) -> to(a, b) } }
            return true
        }
    }

    override suspend fun call(inbox: String, seekMs: Long, heard: (Way, String, ByteArray) -> Unit, act: suspend (Way) -> Boolean, done: suspend () -> Unit): Boolean {
        if (!inReach || inbox != other.book.now.me.inbox) { delay(300); return false }
        calls++
        lateinit var mine: End
        val far = End(20) { t, r -> heard(mine, t, r) }
        mine = End(180) { t, r -> other.arrived(far, t, r) }
        try {
            if (!act(mine)) return false
            if (breakAfter > 0) withTimeoutOrNull(breakAfter) { done() } else done()
            return true
        } finally { far.alive = false; mine.alive = false }
    }
}

class WireTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val data = Files.createTempDirectory("relay").toFile()
    private val port = ServerSocket(0).use { it.localPort }
    private var relay: Process? = null

    /** The very relay that runs on the old phone. */
    private fun relay() {
        val p = runCatching { ProcessBuilder("py", "-I", File("../../mayak/server/main.py").canonicalPath).redirectErrorStream(true).apply { environment().putAll(mapOf("PORT" to "$port", "MAYAK_DATA" to data.path)) }.start() }.getOrNull()
        assumeTrue("Python is here", p != null)
        val out = p!!.inputStream.bufferedReader(); assertTrue(out.readLine().contains("port $port")); out.readLine(); out.readLine()
        relay = p
    }
    private val at get() = "mqtt://mayak:${File(data, "key").readText().trim()}@127.0.0.1:$port"
    @After fun end() { scope.cancel(); relay?.destroy() }

    private fun wait(what: String, ms: Long = 15_000, test: () -> Boolean) = runBlocking { val end = System.currentTimeMillis() + ms; while (!test()) { if (System.currentTimeMillis() > end) fail(what); delay(25) } }
    private fun node(d: Duties, near: Near? = null, server: String = "", clock: () -> Long = System::currentTimeMillis, disk: Disk = Memory()) =
        Node(Book(disk, "phone"), scope, d, near, emptyList(), clock).also { n -> n.book.prefs { it.copy(server = server) } }
    private fun Node.ask() = asks.value.values.single()
    private fun Node.only() = book.now.peers.single()

    @Test fun switchesOverTheRelay() = runBlocking {
        relay()
        val act = Actor(); val a = Actor(); val host = node(act, server = at); val boss = node(a, server = at)
        val ear = scope.launch { host.listen() }; wait("listening") { host.line.value.isNotEmpty() }
        assertEquals(Node.Pairing.OK, boss.join(host.invite()))
        val id = boss.only().id
        for (on in listOf(true, false, true)) {
            val t = System.currentTimeMillis()
            boss.tether(id, on, 30); wait("answered") { !boss.ask().active }
            assertEquals(Stage.OK, boss.ask().stage); assertEquals(on, act.on); assertEquals(on, boss.only().hot?.on)
            println("switched ${if (on) "on" else "off"} in ${System.currentTimeMillis() - t} ms")
        }
        assertEquals("p@ss word", boss.only().hot?.pass); assertEquals("Дом 5G \"x\"", boss.only().hot?.ssid)
        assertEquals("each order is carried out once", listOf(true, false, true), act.log.toList())
        // The call comes right after the screen is told, on another thread.
        wait("told to join") { a.ups.size >= 2 }
        assertEquals("told to join after each switching on", 2, a.ups.size)
        // News nobody asked for: switched off by hand there
        val back = scope.launch { boss.listen() }; wait("boss listens") { boss.line.value.isNotEmpty() }
        act.on = false; host.announce(act.hot()); wait("heard of it") { boss.only().hot?.on == false }
        back.cancel(); ear.cancel()
    }

    @Test fun switchesWithoutAnyNetwork() = runBlocking {
        val act = Actor(); val host = node(act); val air = Air().also { it.other = host }; val boss = node(Actor(), air)
        assertEquals("paired over Bluetooth alone", Node.Pairing.OK, boss.join(host.invite()))
        val id = boss.only().id
        boss.tether(id, true); wait("answered") { !boss.ask().active }
        assertEquals(Stage.OK, boss.ask().stage); assertTrue(boss.ask().near); assertTrue(act.on)
    }

    /** The radio drops the link while the hotspot starts; the order goes out again and the answer is repeated, not the work. */
    @Test fun survivesABreakInTheMiddle() = runBlocking {
        val act = Actor(slowMs = 2500); val host = node(act); val air = Air().also { it.other = host }; val boss = node(Actor(), air)
        assertEquals(Node.Pairing.OK, boss.join(host.invite()))
        air.breakAfter = 400; air.calls = 0
        boss.tether(boss.only().id, true); wait("answered", 25_000) { !boss.ask().active }
        assertEquals(Stage.OK, boss.ask().stage); assertTrue("connected again", air.calls > 1)
        assertEquals("the work was done once", listOf(true), act.log.toList())
    }

    @Test fun relayDiesAndComesBack() = runBlocking {
        relay()
        val act = Actor(); val host = node(act, server = at); val boss = node(Actor(), server = at)
        val ear = scope.launch { while (isActive) { host.listen(); delay(300) } }; wait("listening") { host.line.value.isNotEmpty() }
        assertEquals(Node.Pairing.OK, boss.join(host.invite()))
        relay!!.destroy(); relay!!.waitFor(); wait("line is gone") { host.line.value.isEmpty() }
        boss.tether(boss.only().id, true); delay(2500); assertTrue("still trying", boss.ask().active)
        relay(); wait("answered", 40_000) { !boss.ask().active }
        assertEquals(Stage.OK, boss.ask().stage); assertEquals(listOf(true), act.log.toList()); ear.cancel()
    }

    @Test fun saysWhatIsWrong() = runBlocking {
        val act = Actor(fail = "no_shizuku"); val host = node(act); val air = Air().also { it.other = host }; val boss = node(Actor(), air)
        assertEquals(Node.Pairing.OK, boss.join(host.invite())); val id = boss.only().id
        boss.tether(id, true); wait("answered") { !boss.ask().active }
        assertEquals("no_shizuku", boss.ask().error)
        host.book.peer(host.only().id) { it.copy(allowed = false) }; val n = act.log.size
        boss.tether(id, true); wait("answered") { !boss.ask().active }
        assertEquals("denied", boss.ask().error); assertEquals("nothing was done", n, act.log.size)
    }

    /** Old orders: too old ones and ones overtaken by a newer one are not carried out; neither is a recorded one played again. */
    @Test fun oldOrdersAreLeftAlone() = runBlocking {
        var shift = 0L
        val act = Actor(); val host = node(act); val boss = node(Actor(), clock = { System.currentTimeMillis() + shift }); val sent = CopyOnWriteArrayList<Pair<String, ByteArray>>()
        val tap = object : Near {
            override suspend fun call(inbox: String, seekMs: Long, heard: (Way, String, ByteArray) -> Unit, act: suspend (Way) -> Boolean, done: suspend () -> Unit): Boolean {
                val far = object : Way { override val alive = true; override fun publish(topic: String, payload: ByteArray, retain: Boolean, waitMs: Long): Boolean { if (payload.isNotEmpty()) heard(this, topic, payload); return true } }
                act(object : Way { override val alive = true; override fun publish(topic: String, payload: ByteArray, retain: Boolean, waitMs: Long): Boolean { if (payload.isNotEmpty()) { sent += topic to payload; host.arrived(far, topic, payload) }; return true } })
                done(); return true
            }
        }
        val b = Node(boss.book, scope, Actor(), tap, emptyList()) { System.currentTimeMillis() + shift }
        assertEquals(Node.Pairing.OK, b.join(host.invite())); val id = b.only().id
        b.tether(id, true); wait("on") { !b.ask().active }; assertEquals(1, act.log.size); val old = sent.last()
        shift = -60_000; b.tether(id, false); wait("older") { !b.ask().active }; assertEquals("newer", b.ask().error); assertTrue(act.on)
        shift = 1000; b.tether(id, false); wait("off") { !b.ask().active }; assertFalse(act.on)
        val mute = object : Way { override val alive = false; override fun publish(topic: String, payload: ByteArray, retain: Boolean, waitMs: Long) = false }
        host.arrived(mute, old.first, old.second); delay(400); assertFalse("a recording does nothing", act.on)
        val bent = old.second.copyOf().also { it[40] = (it[40] + 1).toByte() }; host.arrived(mute, old.first, bent); delay(200); assertEquals(2, act.log.size)
        // Restarted app: it still knows what it has done
        assertTrue(host.book.now.seen.isNotEmpty())
    }

    @Test fun nobodyThere() = runBlocking {
        val host = node(Actor()); val air = Air().also { it.other = host }; val boss = node(Actor(), air)
        val code = host.invite(); air.inReach = false
        assertEquals(Node.Pairing.BAD_CODE, boss.join("hello")); assertEquals(Node.Pairing.SELF, boss.join(boss.invite()))
        assertEquals(Node.Pairing.OFFLINE, boss.join(code)); assertTrue("not left in the list", boss.book.now.peers.isEmpty())
        air.inReach = true; assertEquals(Node.Pairing.OK, boss.join(code)); air.inReach = false
        boss.look(boss.only().id); wait("gave up", 20_000) { !boss.ask().active }; assertEquals("offline", boss.ask().error)
    }

    @Test fun piecesFitTogether() {
        val raw = Seal.bytes(1500); val t = Pieces.Table()
        for (size in listOf(20, 182, 509)) {
            val all = Pieces.cut("mk1/a/b/c", raw, size); assertTrue(all.all { it.size <= size })
            val got = all.mapNotNull(t::add).single(); assertEquals("mk1/a/b/c", got.first); assertArrayEquals(raw, got.second)
            all.drop(1).forEach { assertNull("without its beginning it is nothing", t.add(it)) }
        }
        repeat(100) { t.add(byteArrayOf(0) + ByteArray(500)) }
        assertEquals(4, Pieces.call("aa").version()); assertEquals(2, Pieces.call("aa").variant()); assertNotEquals(Pieces.call("aa"), Pieces.call("ab"))
    }

    @Test fun theBookKeepsEverything() {
        val disk = Memory(); val b = Book(disk, "me"); val hot = Hot(true, "n", "p", "wpa3", 2, 55, true, "cell", true, 7, 9)
        b.change { it.copy(peers = listOf(Peer("0123456789abcdef", "Second", "ff", Seal.bytes(32), 3, "s", true, false, hot, 42)), prefs = Prefs(ThemeMode.AMOLED, 5, false, false, false, false, 60, 20, "a", "b", true, 11, true)) }
        val again = Book(disk, "x"); assertEquals(b.now, again.now)
    }
}
