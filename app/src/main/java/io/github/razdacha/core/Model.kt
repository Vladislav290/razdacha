package io.github.razdacha.core

import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

/** Something a sealed message can travel through: a line to a server, or Bluetooth straight to the other phone. */
interface Way {
    val alive: Boolean
    fun publish(topic: String, payload: ByteArray, retain: Boolean, waitMs: Long = 8000): Boolean
}

/** How a phone with a hotspot is doing. [until] is when it switches itself off, 0 for never. */
data class Hot(
    val on: Boolean = false, val ssid: String = "", val pass: String = "", val sec: String = "wpa2", val clients: Int = -1,
    val battery: Int = -1, val charging: Boolean = false, val net: String = "", val ready: Boolean = false, val until: Long = 0, val at: Long = 0,
) {
    fun toJson(): JSONObject = JSONObject().put("on", on).put("ss", ssid).put("pw", pass).put("se", sec).put("cl", clients).put("bt", battery)
        .put("ch", charging).put("nt", net).put("rd", ready).put("un", until).put("at", at)

    companion object {
        fun of(j: JSONObject?): Hot? = j?.let {
            Hot(it.optBoolean("on"), it.optString("ss").take(64), it.optString("pw").take(64), it.optString("se", "wpa2").takeIf { s -> s in SECURITY } ?: "wpa2", it.optInt("cl", -1),
                it.optInt("bt", -1), it.optBoolean("ch"), it.optString("nt").take(8), it.optBoolean("rd"), it.optLong("un"), it.optLong("at"))
        }
        val SECURITY = setOf("open", "wpa2", "wpa3")
        /** The numbers of SoftApConfiguration. A mixed WPA2/WPA3 network is joined as WPA2, which every phone can. */
        fun security(n: Int) = when (n) { 0 -> "open"; 3 -> "wpa3"; else -> "wpa2" }
    }
}

enum class Stage { SEEN, OK, FAIL }

/** An answer. [re] names the question it belongs to; news that nobody asked for has none. */
data class Report(val stage: Stage, val hot: Hot? = null, val error: String = "", val re: String = "") {
    fun toJson(): JSONObject = JSONObject().put("st", stage.name).put("er", error).put("re", re).also { j -> hot?.let { j.put("ho", it.toJson()) } }

    companion object {
        fun of(j: JSONObject) = Report(Stage.entries.firstOrNull { it.name == j.optString("st") } ?: Stage.FAIL, Hot.of(j.optJSONObject("ho")), j.optString("er").take(24), j.optString("re"))
    }
}

data class Peer(
    val id: String, val name: String, val inbox: String, val key: ByteArray, val color: Int, val server: String = "", val linked: Boolean = false,
    /** That phone may switch the hotspot of this one. */
    val allowed: Boolean = true,
    val hot: Hot? = null,
    /** When the newest order of that phone was given, by its clock: an older one that arrives late is not carried out. */
    val ordered: Long = 0,
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("nm", name).put("ib", inbox).put("ky", Seal.b64(key)).put("cl", color).put("sv", server)
        .put("ln", linked).put("al", allowed).put("or", ordered).also { j -> hot?.let { j.put("ho", it.toJson()) } }

    override fun equals(other: Any?) = other is Peer && id == other.id && name == other.name && inbox == other.inbox && key.contentEquals(other.key) && color == other.color &&
        server == other.server && linked == other.linked && allowed == other.allowed && hot == other.hot && ordered == other.ordered
    override fun hashCode() = id.hashCode()

    companion object {
        fun of(j: JSONObject) = Peer(j.getString("id"), j.getString("nm"), j.getString("ib"), Seal.unb64(j.getString("ky")), j.optInt("cl"), j.optString("sv"),
            j.optBoolean("ln"), j.optBoolean("al", true), Hot.of(j.optJSONObject("ho")), j.optLong("or"))
    }
}

enum class ThemeMode { SYSTEM, LIGHT, DARK, AMOLED }

data class Prefs(
    val theme: ThemeMode = ThemeMode.SYSTEM, val hue: Int = -1, val haptics: Boolean = true,
    /** This phone waits for orders. */
    val listen: Boolean = true,
    /** Bluetooth next to the servers. */
    val near: Boolean = true,
    /** Join the network by itself once it is up. */
    val join: Boolean = true,
    /** How long a hotspot switched on from here lasts, in minutes; 0 until it is switched off. */
    val minutes: Int = 0,
    /** Below this charge the hotspot goes off, 0 for never. */
    val floor: Int = 10,
    val server: String = "", val tail: String = "", val onlyMine: Boolean = false,
    /** When the hotspot of this phone goes off, and whether mobile data was switched on for it. */
    val until: Long = 0, val madeData: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().put("th", theme.name).put("hu", hue).put("hp", haptics).put("li", listen).put("ne", near).put("jo", join).put("mi", minutes)
        .put("fl", floor).put("sv", server).put("tl", tail).put("om", onlyMine).put("un", until).put("md", madeData)

    companion object {
        fun of(j: JSONObject?) = Prefs().let { d ->
            if (j == null) d else Prefs(ThemeMode.entries.firstOrNull { it.name == j.optString("th") } ?: d.theme, j.optInt("hu", -1), j.optBoolean("hp", true), j.optBoolean("li", true),
                j.optBoolean("ne", true), j.optBoolean("jo", true), j.optInt("mi"), j.optInt("fl", d.floor), j.optString("sv"), j.optString("tl"), j.optBoolean("om"), j.optLong("un"), j.optBoolean("md"))
        }
    }
}

/** A code that is on screen right now and still waits for the other phone. */
data class Invite(val key: ByteArray, val until: Long)

/** Bluetooth carries little pieces; a message is cut into them and put together again. The first byte marks begin and end. */
object Pieces {
    private const val FIRST = 1
    private const val LAST = 2
    const val MAX = 16 * 1024

    fun cut(topic: String, raw: ByteArray, size: Int): List<ByteArray> {
        val t = topic.toByteArray()
        val all = byteArrayOf((t.size shr 8).toByte(), t.size.toByte()) + t + raw
        val room = (size - 1).coerceAtLeast(16)
        val n = (all.size + room - 1) / room
        return (0 until n).map { i -> byteArrayOf(((if (i == 0) FIRST else 0) or (if (i == n - 1) LAST else 0)).toByte()) + all.copyOfRange(i * room, minOf(all.size, (i + 1) * room)) }
    }

    class Table {
        private var got = ByteArray(0)
        private var begun = false

        /** The whole message once its last piece is there. Anything out of order is thrown away. */
        fun add(p: ByteArray): Pair<String, ByteArray>? {
            if (p.isEmpty()) return null
            val mark = p[0].toInt()
            if (mark and FIRST != 0) { got = ByteArray(0); begun = true }
            if (!begun || got.size + p.size > MAX) { begun = false; got = ByteArray(0); return null }
            got += p.copyOfRange(1, p.size)
            if (mark and LAST == 0) return null
            begun = false
            val n = if (got.size < 2) return null else ((got[0].toInt() and 255) shl 8) or (got[1].toInt() and 255)
            return if (got.size < 2 + n) null else String(got, 2, n) to got.copyOfRange(2 + n, got.size)
        }
    }

    /** The name a phone calls out over Bluetooth. Only paired phones know the inbox it is made from. */
    fun call(inbox: String): UUID {
        val h = MessageDigest.getInstance("SHA-256").digest("near/$inbox".toByteArray())
        fun l(at: Int) = (0..7).fold(0L) { a, i -> (a shl 8) or (h[at + i].toLong() and 255) }
        return UUID((l(0) and 0xf000L.inv()) or 0x4000, (l(8) and 0x3fffffffffffffffL) or Long.MIN_VALUE)
    }
}
