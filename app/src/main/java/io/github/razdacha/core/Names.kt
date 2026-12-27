package io.github.razdacha.core

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Finds the address behind a name. The system is asked first. When it is slow, silent, or a filter answers with an empty
 * address, Quad9 in Switzerland is asked over TLS, which nobody on the way can change. The last good answer is kept.
 */
object Names {
    private val known = ConcurrentHashMap<String, List<InetAddress>>()
    /** Quad9 has two entrances. */
    private val QUAD9 = listOf(byteArrayOf(9, 9, 9, 9), byteArrayOf(149.toByte(), 112, 112, 112))
    const val PATIENCE = 3500L

    fun find(host: String, system: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }, other: (String) -> List<InetAddress> = ::quad9): List<InetAddress> {
        if (Server.private(host) || host.all { it.isDigit() || it == '.' }) return system(host)
        val own = soon { system(host) }.filter(::real)
        val all = own.ifEmpty { runCatching { other(host).filter(::real) }.getOrDefault(emptyList()) }
        if (all.isNotEmpty()) known[host] = all
        // On many mobile networks one of the two kinds of address is broken: an old-style one comes first, a new one second
        val (four, six) = (all.ifEmpty { known[host] ?: throw UnknownHostException(host) }).partition { it is Inet4Address }
        return (four.take(1) + six.take(1) + four.drop(1)).take(3)
    }

    /** A filter says 0.0.0.0 or this phone itself; a public server never lives in a home network either. */
    private fun real(a: InetAddress) = !a.isAnyLocalAddress && !a.isLoopbackAddress && !a.isSiteLocalAddress && !a.isLinkLocalAddress

    /** The lookup of the system cannot be interrupted, so it is left behind when it takes too long. */
    private fun soon(ask: () -> List<InetAddress>): List<InetAddress> {
        val f = FutureTask { ask() }
        Thread(f, "name").apply { isDaemon = true }.start()
        return runCatching { f.get(PATIENCE, TimeUnit.MILLISECONDS) }.getOrDefault(emptyList())
    }

    fun quad9(host: String): List<InetAddress> {
        var last: Exception = UnknownHostException(host)
        for (ip in QUAD9) try { return overTls(InetAddress.getByAddress(ip), host) } catch (e: Exception) { last = e }
        throw last
    }

    private fun overTls(at: InetAddress, host: String): List<InetAddress> = Socket().use { plain ->
        plain.connect(InetSocketAddress(at, 853), 4000); plain.soTimeout = 4000
        val s = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, "dns.quad9.net", 853, true) as SSLSocket
        s.sslParameters = s.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        s.soTimeout = 4000; s.startHandshake()
        val q = question(host); s.outputStream.write(byteArrayOf((q.size shr 8).toByte(), q.size.toByte()) + q); s.outputStream.flush()
        val inp = DataInputStream(s.inputStream); answers(ByteArray(inp.readUnsignedShort()).also(inp::readFully))
    }

    /** One question for the old-style addresses of [host], in the format of RFC 1035. */
    internal fun question(host: String): ByteArray = ByteArrayOutputStream().apply {
        write(Seal.bytes(2)); write(byteArrayOf(1, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        for (p in host.split('.')) { write(p.length); write(p.toByteArray()) }
        write(byteArrayOf(0, 0, 1, 0, 1))
    }.toByteArray()

    internal fun answers(r: ByteArray): List<InetAddress> {
        fun u(i: Int) = r[i].toInt() and 255
        fun w(i: Int) = (u(i) shl 8) or u(i + 1)
        if (r.size < 12 || (u(3) and 15) != 0) throw IOException("no such name")
        var at = 12
        fun skipName() { while (true) { val n = u(at); if (n >= 192) { at += 2; return }; at += n + 1; if (n == 0) return } }
        repeat(w(4)) { skipName(); at += 4 }
        val out = ArrayList<InetAddress>()
        repeat(w(6)) { skipName(); val type = w(at); val n = w(at + 8); at += 10; if (type == 1 && n == 4) out += InetAddress.getByAddress(r.copyOfRange(at, at + 4)); at += n }
        return out
    }
}
