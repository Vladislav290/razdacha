package io.github.razdacha

import android.app.Application
import android.content.Context
import android.os.Build
import android.provider.Settings
import io.github.razdacha.core.Book
import io.github.razdacha.core.Node
import io.github.razdacha.phone.Keeper
import io.github.razdacha.phone.LinkService
import io.github.razdacha.phone.NearCaller
import io.github.razdacha.phone.Notes
import io.github.razdacha.phone.SafeDisk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.util.Locale

class App : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val book by lazy { Book(SafeDisk(this), deviceName(this)) }
    val keeper by lazy { Keeper(this) }
    val node by lazy { Node(book, scope, keeper, NearCaller(this)) }

    override fun onCreate() {
        super.onCreate()
        Notes.channels(this)
        if (book.now.prefs.listen) LinkService.start(this)
    }

    companion object {
        fun of(c: Context) = c.applicationContext as App
        fun deviceName(c: Context): String =
            runCatching { Settings.Global.getString(c.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()?.takeIf { it.isNotBlank() } ?: Build.MODEL
    }
}

/** Russian for those who read it, English for everyone else. */
fun tr(ru: String, en: String): String = if (Locale.getDefault().language in setOf("ru", "uk", "be", "kk")) ru else en
