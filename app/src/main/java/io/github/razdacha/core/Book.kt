package io.github.razdacha.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Where the app keeps its one file; on the phone it is encrypted with a key that never leaves the chip. */
interface Disk {
    fun read(): String?
    fun write(text: String)
}

data class Me(val id: String, val name: String, val inbox: String)

data class State(val me: Me, val peers: List<Peer> = emptyList(), val prefs: Prefs = Prefs(), val seen: List<String> = emptyList()) {
    fun peer(id: String?) = peers.firstOrNull { it.id == id }
}

/** All that the app remembers. Every change goes through [change] and is on disk before it returns. */
class Book(private val disk: Disk, defaultName: String) {
    private val flow: MutableStateFlow<State>
    val state: StateFlow<State> get() = flow
    val now get() = flow.value

    init {
        val saved = runCatching { disk.read()?.let(::JSONObject)?.let(::parse) }.getOrNull()
        flow = MutableStateFlow(saved ?: State(Me(Seal.newId(), defaultName, Seal.newInbox())))
        if (saved == null) save(flow.value)
    }

    @Synchronized
    fun change(f: (State) -> State): State {
        val next = f(flow.value)
        if (next != flow.value) {
            save(next)
            flow.value = next
        }
        return next
    }

    fun peer(id: String, f: (Peer) -> Peer) = change { s -> s.copy(peers = s.peers.map { if (it.id == id) f(it) else it }) }
    fun prefs(f: (Prefs) -> Prefs) = change { it.copy(prefs = f(it.prefs)) }

    /** True the first time a message id shows up: the same message can come from three servers. */
    @Synchronized
    fun firstTime(id: String): Boolean {
        if (id.isEmpty() || id in flow.value.seen) return false
        change { it.copy(seen = (it.seen + id).takeLast(300)) }
        return true
    }

    private fun save(s: State) = disk.write(
        JSONObject().put("id", s.me.id).put("nm", s.me.name).put("ib", s.me.inbox).put("pr", s.prefs.toJson())
            .put("ps", JSONArray(s.peers.map { it.toJson() })).put("sn", JSONArray(s.seen)).toString(),
    )

    private fun parse(j: JSONObject) = State(
        Me(j.getString("id"), j.getString("nm"), j.getString("ib")),
        j.optJSONArray("ps")?.let { a -> (0 until a.length()).map { Peer.of(a.getJSONObject(it)) } } ?: emptyList(),
        Prefs.of(j.optJSONObject("pr")),
        j.optJSONArray("sn")?.let { a -> (0 until a.length()).map(a::getString) } ?: emptyList(),
    )
}