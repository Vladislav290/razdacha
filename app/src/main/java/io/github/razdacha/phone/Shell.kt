package io.github.razdacha.phone

import android.content.Context
import android.content.pm.PackageManager
import io.github.razdacha.shell.Hand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.InputStream
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Shizuku (or a compatible fork) lends the rights of the shell; with them [Hand] is run for a moment. */
object Shell {
    enum class State { MISSING, NOT_ALLOWED, READY }

    fun state(): State = runCatching {
        when {
            !Shizuku.pingBinder() || Shizuku.isPreV11() -> State.MISSING
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> State.READY
            else -> State.NOT_ALLOWED
        }
    }.getOrDefault(State.MISSING)

    /** Known apps that provide the service, to open the one that is installed. */
    val APPS = listOf("moe.shizuku.privileged.api", "com.hamondev.shevery", "frb.axeron.manager")
    fun app(c: Context) = APPS.firstNotNullOfOrNull { c.packageManager.getLaunchIntentForPackage(it) }

    fun ask() { runCatching { Shizuku.requestPermission(7) } }

    /** Runs [Hand] and gives its answer; null when Shizuku is not there or it took too long. */
    suspend fun hand(c: Context, vararg args: String, seconds: Long = 40): JSONObject? = withContext(Dispatchers.IO) {
        if (state() != State.READY) return@withContext null
        val cmd = arrayOf("app_process", "-Djava.class.path=" + c.applicationInfo.sourceDir, "/", Hand::class.java.name, *args)
        val p = runCatching {
            Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java).apply { isAccessible = true }.invoke(null, cmd, null, null) as Process
        }.getOrNull() ?: return@withContext null
        try {
            // Both outputs are emptied at once: a full pipe would stop the process for good
            read(p.errorStream)
            val text = runCatching { read(p.inputStream).get(seconds, TimeUnit.SECONDS) }.getOrNull() ?: return@withContext null
            text.lineSequence().lastOrNull { it.startsWith(Hand.MARK) }?.let { runCatching { JSONObject(it.removePrefix(Hand.MARK)) }.getOrNull() }
        } finally { runCatching { p.destroy() } }
    }

    private fun read(s: InputStream) = FutureTask { runCatching { s.bufferedReader().readText() }.getOrDefault("") }.also { Thread(it, "hand").apply { isDaemon = true }.start() }
}
