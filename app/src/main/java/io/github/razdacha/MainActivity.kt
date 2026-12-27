package io.github.razdacha

import android.Manifest
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.razdacha.core.Hot
import io.github.razdacha.core.Stage
import io.github.razdacha.phone.Feel
import io.github.razdacha.phone.LinkService
import io.github.razdacha.phone.Shell
import io.github.razdacha.phone.bluetooth
import io.github.razdacha.phone.mayNear
import io.github.razdacha.ui.Check
import io.github.razdacha.ui.Deck
import io.github.razdacha.ui.Hands
import io.github.razdacha.ui.LocalFeel
import io.github.razdacha.ui.Page
import io.github.razdacha.ui.RazdachaTheme
import io.github.razdacha.ui.Screens
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

class MainActivity : ComponentActivity(), Hands {
    private val app get() = App.of(this)
    private lateinit var deck: Deck

    private val ask = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { got ->
        // Android asks only once or twice; after that the switch is in the settings of the app
        if (got.values.none { it } && got.keys.none(::shouldShowRequestPermissionRationale)) settings()
        if (app.book.now.prefs.listen) LinkService.start(this)
        deck.refresh()
    }
    private val granted = Shizuku.OnRequestPermissionResultListener { _, _ -> runOnUiThread { deck.refresh() }; if (app.book.now.prefs.listen) LinkService.start(this); app.scope.launch { app.keeper.hot() } }
    private val born = Shizuku.OnBinderReceivedListener { runOnUiThread { deck.refresh() } }
    private val dead = Shizuku.OnBinderDeadListener { runOnUiThread { deck.refresh() } }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        Updates.start(this, intent)
    }

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        if (saved == null) Updates.start(this)
        enableEdgeToEdge()
        val feel = Feel(applicationContext) { app.book.now.prefs }
        deck = Deck(app.book, app.node, feel, this, app.scope, app.keeper.here, app.keeper.joining)
        runCatching { Shizuku.addRequestPermissionResultListener(granted); Shizuku.addBinderReceivedListenerSticky(born); Shizuku.addBinderDeadListener(dead) }
        setContent {
            val s by app.book.state.collectAsState()
            RazdachaTheme(s.prefs) {
                CompositionLocalProvider(LocalFeel provides feel) {
                    val bar = remember { SnackbarHostState() }
                    LaunchedEffect(Unit) { app.keeper.news.collect { bar.showSnackbar(it) } }
                    BackHandler(deck.page != Page.HOME) { deck.page = Page.HOME }
                    Box(Modifier.fillMaxSize()) {
                        Screens(deck)
                        SnackbarHost(bar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(12.dp)) { Snackbar(it) }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        runCatching { Shizuku.removeRequestPermissionResultListener(granted); Shizuku.removeBinderReceivedListener(born); Shizuku.removeBinderDeadListener(dead) }
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        app.keeper.markNet()
        if (app.book.now.prefs.listen) LinkService.start(this)
        app.scope.launch { app.keeper.discover() }
        app.scope.launch { app.keeper.hot() }
        app.book.now.peers.filter { app.node.asks.value[it.id]?.active != true }.forEach { app.node.look(it.id) }
    }

    override fun onResume() { super.onResume(); deck.refresh() }

    private fun settings() { runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) } }
    private fun has(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    override fun checks(): List<Check> {
        val shell = Shell.state()
        val hyper = Build.MANUFACTURER.lowercase() in setOf("xiaomi", "redmi", "poco")
        return listOfNotNull(
            Check("Shizuku", when (shell) {
                Shell.State.READY -> tr("Запущен, доступ есть", "Running, access granted")
                Shell.State.NOT_ALLOWED -> tr("Запущен. Нажми и разреши доступ", "Running. Tap and allow access")
                Shell.State.MISSING -> tr("Не запущен. Без него этот телефон не включит раздачу", "Not running. Without it this phone cannot switch its hotspot")
            }, shell == Shell.State.READY) {
                if (shell == Shell.State.NOT_ALLOWED) Shell.ask()
                else runCatching { startActivity(Shell.app(this) ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/RikkaApps/Shizuku/releases"))) }
            },
            Check(tr("Работа без ограничений батареи", "No battery restrictions"), tr("Чтобы система не усыпила приложение", "So the system does not put the app to sleep"), getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)) {
                @Suppress("BatteryLife") runCatching { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", packageName, null))) }
            },
            Check("Bluetooth", tr("Нужен, когда у второго телефона нет интернета", "Needed when the other phone has no internet"), mayNear(this) && bluetooth(this)?.isEnabled == true) {
                if (!mayNear(this)) ask.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE))
                else runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
            },
            if (Build.VERSION.SDK_INT >= 33) Check(tr("Уведомления", "Notifications"), tr("Видно, кто включил раздачу", "Shows who switched the hotspot"), has(Manifest.permission.POST_NOTIFICATIONS)) { ask.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) } else null,
            if (hyper) Check(tr("Автозапуск HyperOS", "HyperOS autostart"), tr("Включи «Раздачу» в списке. Система не говорит, включён ли он", "Turn Razdacha on in the list. The system does not tell whether it is on"), null) {
                runCatching { startActivity(Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"))) }.onFailure { settings() }
            } else null,
        )
    }

    override fun listen(on: Boolean) { if (on) LinkService.start(this) else LinkService.stop(this) }
    override suspend fun findServer() = app.keeper.discover(asked = true)

    override fun switchHere(on: Boolean) {
        app.scope.launch {
            val r = app.keeper.switch(on)
            if (r.stage != Stage.OK) app.keeper.news.tryEmit(io.github.razdacha.ui.Say.error(r.error))
        }
    }

    override fun join(h: Hot) {
        if (Shell.state() == Shell.State.READY) { app.scope.launch { app.keeper.join(h) }; return }
        // Without Shizuku the system shows its own question and remembers the network
        val net = WifiNetworkSuggestion.Builder().setSsid(h.ssid).apply { if (h.pass.isNotEmpty()) { if (h.sec == "wpa3") setWpa3Passphrase(h.pass) else setWpa2Passphrase(h.pass) } }
        runCatching { startActivity(Intent(Settings.ACTION_WIFI_ADD_NETWORKS).putParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST, arrayListOf(net.build()))) }
            .onFailure { copy(h.pass); runCatching { startActivity(Intent(Settings.Panel.ACTION_WIFI)) }; app.keeper.news.tryEmit(tr("Пароль скопирован, выбери сеть «${h.ssid}»", "Password copied, choose “${h.ssid}”")) }
    }

    override fun copy(text: String) {
        val clip = ClipData.newPlainText("Razdacha", text)
        // Keeps the secret out of the clipboard preview
        clip.description.extras = PersistableBundle().apply { putBoolean(if (Build.VERSION.SDK_INT >= 33) ClipDescription.EXTRA_IS_SENSITIVE else "android.content.extra.IS_SENSITIVE", true) }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    }

    override fun paste() = getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
}
