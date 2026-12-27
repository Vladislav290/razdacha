package io.github.razdacha.core

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** [tls] is off only inside private networks; [web] wraps everything into a WebSocket, which passes through HTTPS tunnels. */
data class Server(val host: String, val port: Int = 8883, val user: String? = null, val pass: String? = null, val tls: Boolean = true, val web: Boolean = false, val path: String = "/") {
    /** For the screen: without the key. */
    val label get() = host + if (port == 443) "" else ":$port"

    companion object {
        /**
         * Free public servers. They only pass sealed blocks along and cover for each other. The first two names lead to the same
         * server, one of them often slips through where the other is filtered; the web one looks like a page visit from outside.
         */
        val PUBLIC = listOf(Server("broker.hivemq.com"), Server("mqtt-dashboard.com"), Server("test.mosquitto.org", 8886), Server("broker.hivemq.com", 8884, web = true, path = "/mqtt"), Server("broker.emqx.io"))

        /** Addresses that never leave the house or the private tailnet. Only there the line itself may be open; the messages are sealed anyway. */
        fun private(host: String): Boolean {
            val p = host.split('.').map { it.toIntOrNull() ?: -1 }
            if (p.size == 4 && p.all { it in 0..255 }) return p[0] == 10 || p[0] == 127 || (p[0] == 172 && p[1] in 16..31) || (p[0] == 192 && p[1] == 168) || (p[0] == 100 && p[1] in 64..127)
            return host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home.arpa") || host.endsWith(".ts.net")
        }

        /** An address handed out by Tailscale. */
        fun tailnet(host: String): Boolean {
            val p = host.split(".").map { it.toIntOrNull() ?: -1 }
            return host.endsWith(".ts.net") || (p.size == 4 && p.all { it in 0..255 } && p[0] == 100 && p[1] in 64..127)
        }

        /**
         * A home-LAN address that is unreachable once off that Wi-Fi. A Tailscale address (100.64/10 or *.ts.net) is NOT one
         * of these: the tailnet follows the phone onto mobile data, so a relay there is reachable everywhere.
         */
        fun offLan(host: String): Boolean {
            val p = host.split(".").map { it.toIntOrNull() ?: -1 }
            if (p.size == 4 && p.all { it in 0..255 }) {
                if (p[0] == 100 && p[1] in 64..127) return false
                return p[0] == 10 || p[0] == 127 || (p[0] == 172 && p[1] in 16..31) || (p[0] == 192 && p[1] == 168)
            }
            return host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home.arpa")
        }

        /** Reads host:port with an optional login and one of mqtts:// (default), wss://, mqtt:// and ws://; null when it is no address or not a safe one. */
        fun parse(text: String): Server? {
            val scheme = text.trim().substringBefore("://", "mqtts").lowercase()
            if (scheme !in setOf("mqtts", "wss", "mqtt", "ws")) return null
            val web = scheme.startsWith("ws"); val tls = scheme.endsWith("s") && scheme != "ws"
            val rest = text.trim().substringAfter("://")
            val slash = rest.indexOf('/', rest.lastIndexOf('@').coerceAtLeast(0))
            val path = if (web && slash >= 0) rest.substring(slash) else "/"
            if (!path.matches(Regex("/[A-Za-z0-9._~/-]{0,100}"))) return null
            val t = if (slash >= 0) rest.take(slash) else rest
            val at = t.lastIndexOf('@')
            val login = if (at > 0) t.take(at) else null
            val place = t.substring(at + 1)
            val host = place.substringBefore(':')
            val port = if (':' in place) place.substringAfter(':').toIntOrNull() ?: return null else if (web) (if (tls) 443 else 80) else if (tls) 8883 else 1883
            if (!host.matches(Regex("[A-Za-z0-9.-]{3,253}")) || '.' !in host || port !in 1..65535) return null
            if (!tls && !private(host)) return null
            return Server(host, port, login?.substringBefore(':'), login?.substringAfter(':', ""), tls, web, path)
        }
    }
}

/**
 * MQTT 3.1.1 over TLS, only the parts this app needs. One open connection with a rare heartbeat is the cheapest way
 * to stay reachable: nothing is polled, the radio sleeps until a message comes. The heartbeat has no timer of its own;
 * the owner calls [ping] from an alarm, because a sleeping phone does not run timers.
 */
class Mqtt(
    val server: Server,
    private val clientId: String,
    private val keepAliveSec: Int,
    private val onMessage: (Mqtt, String, ByteArray) -> Unit,
    private val onClosed: (Mqtt, Throwable?) -> Unit = { _, _ -> },
) : Closeable, Way {
    private lateinit var socket: Socket
    private lateinit var input: DataInputStream
    private lateinit var output: OutputStream
    private val ids = AtomicInteger(1)
    private val waits = ConcurrentHashMap<Int, CountDownLatch>()
    @Volatile private var pong: CountDownLatch? = null
    private val closed = AtomicBoolean(false)
    @Volatile private var open = false
    override val alive get() = open && !closed.get()

    /** Blocks until the server accepts us; throws otherwise. */
    fun connect(timeoutMs: Int = 9000) {
        try {
            val plain = reach(timeoutMs)
            socket = plain
            plain.soTimeout = timeoutMs
            if (server.tls) {
                val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, server.host, server.port, true) as SSLSocket
                socket = tls
                tls.soTimeout = timeoutMs
                tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                tls.startHandshake()
            }
            socket.tcpNoDelay = true
            val web = if (server.web) WebPipe(socket, server) else null
            input = DataInputStream((web?.input ?: socket.getInputStream()).buffered())
            output = web?.output ?: socket.getOutputStream()
            var flags = 2 // a clean session: anything that must survive is retained by the server
            val body = Packet().str("MQTT").byte(4)
            if (server.user != null) flags = flags or 0x80 or 0x40
            body.byte(flags).short(keepAliveSec).str(clientId)
            if (server.user != null) body.str(server.user).str(server.pass.orEmpty())
            send(0x10, body.bytes())
            val (head, reply) = read()
            if (head shr 4 != 2 || reply.size < 2 || reply[1].toInt() != 0) throw IOException("refused by ${server.host}: ${reply.getOrNull(1)}")
            socket.soTimeout = 0
            open = true
        } catch (e: Throwable) {
            closed.set(true)
            runCatching { socket.close() }
            throw e
        }
        Thread({ loop() }, "mqtt-${server.host}").apply { isDaemon = true }.start()
    }

    /** Tries the addresses of the server one after the other. */
    private fun reach(timeoutMs: Int): Socket {
        // Something at home answers at once or not at all; Tailscale first has to find its way and may need some seconds
        val limit = if (Server.offLan(server.host)) minOf(timeoutMs, 3000) else if (Server.private(server.host)) minOf(timeoutMs, 7000) else timeoutMs
        val all = Names.find(server.host); var last: IOException = IOException("no address for ${server.host}")
        for (a in all) { val s = Socket(); try { s.connect(InetSocketAddress(a, server.port), maxOf(limit / all.size, 3000)); return s } catch (e: IOException) { last = e; runCatching { s.close() } } }
        throw last
    }

    fun subscribe(filter: String, waitMs: Long = 8000): Boolean = acked(waitMs) { id -> send(0x82, Packet().short(id).str(filter).byte(1).bytes()) }

    /** True once the server has confirmed it holds the message. An empty retained payload clears the slot. */
    override fun publish(topic: String, payload: ByteArray, retain: Boolean, waitMs: Long): Boolean = acked(waitMs) { id ->
        send(0x32 or (if (retain) 1 else 0), Packet().str(topic).short(id).raw(payload).bytes())
    }

    /** Checks that the line is still alive in both directions; a dead one is closed at once. */
    fun ping(waitMs: Long = 12_000): Boolean {
        val latch = CountDownLatch(1)
        pong = latch
        val ok = runCatching { send(0xC0, ByteArray(0)); latch.await(waitMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!ok) finish(IOException("no answer to ping"))
        return ok
    }

    override fun close() {
        if (alive) runCatching { send(0xE0, ByteArray(0)) }
        finish(null)
        // Closed while still connecting: the socket has to go as well
        if (::socket.isInitialized) runCatching { socket.close() }
    }

    private fun acked(waitMs: Long, block: (Int) -> Unit): Boolean {
        if (!alive) return false
        val id = ids.updateAndGet { it % 65000 + 1 }
        val latch = CountDownLatch(1)
        waits[id] = latch
        return try {
            block(id)
            latch.await(waitMs, TimeUnit.MILLISECONDS) && !closed.get()
        } catch (e: IOException) {
            finish(e)
            false
        } finally {
            waits.remove(id)
        }
    }

    private fun loop() {
        var why: Throwable? = null
        try {
            while (true) {
                val (head, body) = read()
                when (head shr 4) {
                    3 -> {
                        val n = ((body[0].toInt() and 255) shl 8) or (body[1].toInt() and 255)
                        val topic = String(body, 2, n)
                        var at = 2 + n
                        if ((head shr 1) and 3 > 0) {
                            send(0x40, byteArrayOf(body[at], body[at + 1]))
                            at += 2
                        }
                        onMessage(this, topic, body.copyOfRange(at, body.size))
                    }
                    4, 9 -> waits[((body[0].toInt() and 255) shl 8) or (body[1].toInt() and 255)]?.countDown()
                    13 -> pong?.countDown()
                }
            }
        } catch (e: Throwable) {
            why = e
        }
        finish(why)
    }

    private fun finish(why: Throwable?) {
        if (!closed.compareAndSet(false, true)) return
        open = false
        runCatching { socket.close() }
        waits.values.forEach { it.countDown() }
        onClosed(this, why)
    }

    private fun read(): Pair<Int, ByteArray> {
        val head = input.read()
        if (head < 0) throw EOFException()
        var size = 0
        var shift = 0
        while (true) {
            val b = input.readUnsignedByte()
            size = size or ((b and 127) shl shift)
            if (b and 128 == 0) break
            shift += 7
            if (shift > 21) throw IOException("bad length")
        }
        if (size > 256 * 1024) throw IOException("message too large")
        return head to ByteArray(size).also(input::readFully)
    }

    private fun send(head: Int, body: ByteArray) {
        val out = ByteArrayOutputStream(body.size + 5)
        out.write(head)
        var n = body.size
        do {
            val b = n and 127
            n = n shr 7
            out.write(if (n > 0) b or 128 else b)
        } while (n > 0)
        out.write(body)
        synchronized(waits) { output.run { write(out.toByteArray()); flush() } }
    }

    private class Packet {
        private val out = ByteArrayOutputStream()
        fun byte(v: Int) = apply { out.write(v) }
        fun short(v: Int) = apply { out.write(v shr 8); out.write(v) }
        fun raw(b: ByteArray) = apply { out.write(b) }
        fun str(s: String) = s.toByteArray().let { short(it.size).raw(it) }
        fun bytes(): ByteArray = out.toByteArray()
    }
}
/** The few parts of WebSocket (RFC 6455) that MQTT needs: one handshake, binary frames, ping and close. */
private class WebPipe(socket: Socket, server: Server) {
    private val from = DataInputStream(socket.getInputStream().buffered())
    private val to = socket.getOutputStream()

    init {
        val key = Base64.getEncoder().encodeToString(Seal.bytes(16))
        val host = server.host + if (server.port == (if (server.tls) 443 else 80)) "" else ":${server.port}"
        to.write("GET ${server.path} HTTP/1.1\r\nHost: $host\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Protocol: mqtt\r\n\r\n".toByteArray())
        to.flush()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) { head.append(from.readUnsignedByte().toChar()); if (head.length > 8192) throw IOException("bad handshake") }
        val want = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
        if (!head.startsWith("HTTP/1.1 101") || !head.contains(want)) throw IOException("no WebSocket at ${server.host}: ${head.lineSequence().first()}")
    }

    @Synchronized
    private fun frame(op: Int, data: ByteArray) {
        val out = ByteArrayOutputStream(data.size + 14)
        out.write(0x80 or op)
        if (data.size < 126) out.write(0x80 or data.size) else { out.write(0x80 or 126); out.write(data.size shr 8); out.write(data.size) }
        val mask = Seal.bytes(4)
        out.write(mask)
        for (i in data.indices) out.write(data[i].toInt() xor mask[i and 3].toInt())
        to.write(out.toByteArray()); to.flush()
    }

    val output = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()))
        override fun write(b: ByteArray) = b.toList().chunked(60_000).forEach { frame(2, it.toByteArray()) }
        override fun write(b: ByteArray, off: Int, len: Int) = write(b.copyOfRange(off, off + len))
    }

    val input = object : InputStream() {
        private var left = 0L
        private fun next(): Boolean {
            while (left == 0L) {
                val op = from.read().also { if (it < 0) return false } and 15
                var size = (from.readUnsignedByte() and 127).toLong()
                if (size == 126L) size = from.readUnsignedShort().toLong() else if (size == 127L) size = from.readLong()
                if (size !in 0..1_000_000) throw IOException("frame too large")
                if (op < 8) left = size else {
                    val data = ByteArray(size.toInt()).also(from::readFully)
                    if (op == 8) return false
                    if (op == 9) frame(10, data)
                }
            }
            return true
        }
        override fun read(): Int { if (!next()) return -1; left--; return from.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!next()) return -1
            return from.read(b, off, minOf(len.toLong(), left).toInt()).also { if (it > 0) left -= it }
        }
    }
}