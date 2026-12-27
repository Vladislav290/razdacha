package io.github.razdacha.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket

/** Finds the relay of the owner by itself, so that nobody has to type addresses or keys. */
object Scout {
    const val PORT = 8810

    /** [server] is the address at home, [tail] the one inside Tailscale, which works everywhere. */
    data class Found(val server: String, val tail: String)

    /** Asks one address whether a relay lives there. */
    fun ask(host: String, port: Int = PORT, timeoutMs: Int = 700): Found? = runCatching {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), timeoutMs)
            s.soTimeout = 2500
            s.getOutputStream().write("GET / HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n".toByteArray())
            val buf = ByteArray(2048); var n = 0
            while (n < buf.size) { val r = s.getInputStream().read(buf, n, buf.size - n); if (r < 0) break; n += r }
            val j = JSONObject(String(buf, 0, n).substringAfter("\r\n\r\n"))
            if (j.optString("mayak") != "relay") return null
            val tail = j.optString("tail").takeIf { Server.tailnet(it) }?.let { "mqtt://$it:$port" }.orEmpty()
            Found("mqtt://$host:$port", tail)
        }
    }.getOrNull()

    /** Looks through the home network this phone is in ([ip] is its own address there). About two seconds. */
    suspend fun sweep(ip: String, port: Int = PORT): Found? {
        if (!Server.offLan(ip)) return null
        val net = ip.substringBeforeLast(".")
        val gate = Semaphore(48); val hit = CompletableDeferred<Found?>()
        return coroutineScope {
            val all = (1..254).map { i -> async(Dispatchers.IO) { gate.withPermit { if (!hit.isCompleted) ask("$net.$i", port, 450)?.let { hit.complete(it) } } } }
            all.awaitAll()
            hit.complete(null)
            hit.await()
        }
    }
}