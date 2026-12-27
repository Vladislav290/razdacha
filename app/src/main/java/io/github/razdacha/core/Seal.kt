package io.github.razdacha.core

import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Everything that leaves the phone is sealed here with AES-256-GCM. The servers in between see random
 * topic names and blocks of noise. The key is made on one phone and reaches the other only through the QR code.
 */
object Seal {
    private val random = SecureRandom()
    private const val VERSION: Byte = 1

    fun bytes(n: Int) = ByteArray(n).also(random::nextBytes)
    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun newId() = hex(bytes(8))
    fun newInbox() = hex(bytes(16))
    fun b64(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    fun unb64(s: String): ByteArray = Base64.getUrlDecoder().decode(s)

    private fun hmac(key: ByteArray, text: String): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(text.toByteArray()) }

    /** Names a sender (or a kind of message) on the wire so that only the two paired phones can recognise it. */
    fun tag(key: ByteArray, what: String): String = hex(hmac(key, "tag/$what")).take(16)

    /** Each direction has its own key, so a message cannot be played back to the phone that sent it. */
    private fun cipherKey(key: ByteArray, from: String) = SecretKeySpec(hmac(key, "seal/$from"), "AES")

    fun seal(key: ByteArray, from: String, topic: String, body: JSONObject): ByteArray {
        val text = body.toString().toByteArray()
        // Padding hides how long the message is, and with it what kind it might be.
        val plain = text.copyOf((text.size / 128 + 1) * 128).also { it.fill(' '.code.toByte(), text.size, it.size) }
        val nonce = bytes(12)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, cipherKey(key, from), GCMParameterSpec(128, nonce))
        c.updateAAD(topic.toByteArray())
        return byteArrayOf(VERSION) + nonce + c.doFinal(plain)
    }

    /** The message, or null when it was not made by the holder of [key] for exactly this [topic]. */
    fun open(key: ByteArray, from: String, topic: String, raw: ByteArray): JSONObject? = runCatching {
        require(raw.size > 29 && raw[0] == VERSION)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, cipherKey(key, from), GCMParameterSpec(128, raw, 1, 12))
        c.updateAAD(topic.toByteArray())
        JSONObject(String(c.doFinal(raw, 13, raw.size - 13)).trimEnd())
    }.getOrNull()

    fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    /** A passcode kept only as a verifier salt:hash, so the passcode itself is never stored or sent. */
    fun makeLock(code: String): String = bytes(12).let { salt -> b64(salt) + ":" + b64(stretch(code, salt)) }

    fun checkLock(verifier: String, code: String): Boolean {
        val salt = runCatching { unb64(verifier.substringBefore(":")) }.getOrNull() ?: return false
        return MessageDigest.isEqual(unb64(verifier.substringAfter(":")), stretch(code, salt))
    }

    private fun stretch(code: String, salt: ByteArray): ByteArray =
        javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(javax.crypto.spec.PBEKeySpec(code.toCharArray(), salt, 120_000, 256)).encoded

    /** Six figures, easy to read out over the phone. */
    fun newCode(): String = (0 until 6).joinToString("") { random.nextInt(10).toString() }
}