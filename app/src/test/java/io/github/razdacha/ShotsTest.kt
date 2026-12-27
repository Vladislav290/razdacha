package io.github.razdacha

import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import com.google.zxing.RGBLuminanceSource
import io.github.razdacha.core.*
import io.github.razdacha.phone.Feel
import io.github.razdacha.ui.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "ru-w400dp-h880dp-420dpi", application = android.app.Application::class)
class ShotsTest {
    @get:Rule val rule = createComposeRule()

    private class Still(private val good: Boolean) : Hands {
        var copied = ""
        override fun checks() = if (good) listOf(Check("Shizuku", "", true) {}) else listOf(Check("Shizuku", "Не запущен. Без него этот телефон не включит раздачу", false) {}, Check("Автозапуск HyperOS", "Включи «Раздачу» в списке", null) {})
        override fun listen(on: Boolean) = Unit
        override suspend fun findServer() = false
        override fun switchHere(on: Boolean) = Unit
        override fun join(h: Hot) = Unit
        override fun copy(text: String) { copied = text }
        override fun paste() = ""
    }

    private fun shot(name: String, page: Page, peers: List<Hot?>, theme: ThemeMode, good: Boolean = true): Pair<Bitmap, Deck> {
        val scope = CoroutineScope(Dispatchers.Default)
        val book = Book(Memory(), "Redmi 13"); val names = listOf("POCO F7", "Redmi 13")
        book.change { s -> s.copy(peers = peers.mapIndexed { i, h -> Peer("%016x".format(i + 1), names[i], "ab", Seal.bytes(32), i, linked = true, hot = h) }, prefs = Prefs(theme, 270)) }
        val d = Deck(book, Node(book, scope, Actor(), null, emptyList()), Feel(null) { Prefs(haptics = false) }, Still(good), scope, MutableStateFlow(Hot(ready = good)), MutableStateFlow(false)); d.page = page
        rule.mainClock.autoAdvance = false
        rule.setContent { val s by book.state.collectAsState(); RazdachaTheme(s.prefs) { CompositionLocalProvider { Screens(d) } } }
        rule.mainClock.advanceTimeBy(1500)
        val b = rule.onRoot().captureToImage().asAndroidBitmap()
        File(System.getProperty("shots")!!).mkdirs()
        File(System.getProperty("shots")!!, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return b to d
    }

    private val now = System.currentTimeMillis()
    @Test fun home() { shot("1-home", Page.HOME, listOf(Hot(true, "POCO F7", "kvartira77", "wpa2", 1, 78, false, "cell", true, now + 3_000_000, now), Hot(false, battery = 41, ready = true, at = now - 600_000)), ThemeMode.DARK) }
    @Test fun empty() { shot("2-empty", Page.HOME, emptyList(), ThemeMode.LIGHT, false) }
    @Test fun trouble() { shot("3-trouble", Page.HOME, listOf(Hot(false, battery = 41, ready = false, at = now)), ThemeMode.AMOLED, false) }
    @Test fun settings() { shot("4-settings", Page.SETTINGS, listOf(null), ThemeMode.LIGHT) }

    /** What the screen shows can be read back by the reader the camera uses. */
    @Test fun codeCanBeRead() {
        val (b, d) = shot("5-pair", Page.PAIR, emptyList(), ThemeMode.DARK)
        val px = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
        val text = decode(RGBLuminanceSource(b.width, b.height, px))
        assertEquals(Node.PREFIX, text?.take(Node.PREFIX.length)); assertEquals(Page.PAIR, d.page)
    }
}
