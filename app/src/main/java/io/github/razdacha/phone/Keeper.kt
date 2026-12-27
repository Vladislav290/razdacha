package io.github.razdacha.phone

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import android.provider.Settings
import io.github.razdacha.App
import io.github.razdacha.core.Duties
import io.github.razdacha.core.Hot
import io.github.razdacha.core.Peer
import io.github.razdacha.core.Report
import io.github.razdacha.core.Scout
import io.github.razdacha.core.Server
import io.github.razdacha.core.Stage
import io.github.razdacha.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** What this phone does: its own hotspot, and joining the one of another phone. */
class Keeper(private val c: Context) : Duties {
    private val app get() = App.of(c)
    private val cm get() = c.getSystemService(ConnectivityManager::class.java)

    /** Things worth a short word on screen while the app is open. */
    val news = MutableSharedFlow<String>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** How the hotspot of this phone is, as far as known. */
    val here = MutableStateFlow(Hot())

    /** One at a time, whoever asks: an order from afar, the timer, the button on this screen. */
    private val hands = Mutex()

    private suspend fun <T> awake(ms: Long, block: suspend () -> T): T {
        val lock = c.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "razdacha:duty")
        lock.acquire(ms)
        try { return block() } finally { if (lock.isHeld) lock.release() }
    }

    // ---- the hotspot of this phone ---------------------------------------------------------------------------------

    private fun charge(): Pair<Int, Boolean> = c.getSystemService(BatteryManager::class.java).let { (it.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { p -> p in 0..100 } ?: -1) to it.isCharging }

    /** Where the internet comes from, seen past a VPN; empty when there is none. */
    @Suppress("DEPRECATION")
    private fun source(): String {
        val all = cm.allNetworks.mapNotNull { cm.getNetworkCapabilities(it) }.filter { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
        return when {
            all.any { it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) } -> "wire"
            all.any { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } -> "wifi"
            all.any { it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) } -> "cell"
            else -> ""
        }
    }

    private fun build(j: JSONObject?): Hot {
        val (level, plug) = charge()
        val on = j?.optBoolean("on") ?: false
        val was = here.value
        return Hot(on, j?.optString("ssid")?.ifEmpty { null } ?: was.ssid, if (j?.has("pass") == true) j.optString("pass") else if (j?.has("ssid") == true) "" else was.pass, if (j?.has("sec") == true) Hot.security(j.optInt("sec", 1)) else was.sec,
            j?.optInt("clients", -1) ?: -1, level, plug, source(), Shell.state() == Shell.State.READY, if (on) app.book.now.prefs.until else 0, System.currentTimeMillis()).also { here.value = it }
    }

    override suspend fun hot(): Hot = hands.withLock { awake(30_000) { build(Shell.hand(c, "state", seconds = 15)) } }

    override suspend fun tether(peer: Peer, on: Boolean, minutes: Int): Report {
        val r = switch(on, minutes)
        if (r.stage == Stage.OK) Notes.asked(c, peer.id, if (on) tr("«${peer.name}» включил раздачу на этом телефоне", "“${peer.name}” turned this phone's hotspot on") else tr("«${peer.name}» выключил раздачу на этом телефоне", "“${peer.name}” turned this phone's hotspot off"))
        else if (r.error == "no_shizuku") Notes.asked(c, peer.id, tr("«${peer.name}» просит раздачу, но Shizuku не запущен", "“${peer.name}” asks for the hotspot, but Shizuku is not running"))
        return r
    }

    /** Switches the hotspot of this phone. [minutes] 0 means until somebody switches it off. */
    suspend fun switch(on: Boolean, minutes: Int = 0): Report = hands.withLock {
        awake(100_000) {
            when (Shell.state()) {
                Shell.State.MISSING -> return@awake Report(Stage.FAIL, build(null), "no_shizuku")
                Shell.State.NOT_ALLOWED -> return@awake Report(Stage.FAIL, build(null), "no_grant")
                else -> Unit
            }
            val floor = app.book.now.prefs.floor
            val (level, plug) = charge()
            if (on && floor > 0 && !plug && level in 0..floor) return@awake Report(Stage.FAIL, build(null), "battery")
            if (on) wake()
            val j = Shell.hand(c, if (on) "on" else "off") ?: Shell.hand(c, if (on) "on" else "off")
            val ok = j?.optBoolean("ok") == true
            if (ok) {
                app.book.prefs { it.copy(until = if (on && minutes > 0) System.currentTimeMillis() + minutes * 60_000L else 0) }
                alarm()
                if (!on) calm()
            }
            Report(if (ok) Stage.OK else Stage.FAIL, build(j), if (ok) "" else j?.optString("err")?.ifEmpty { null } ?: "refused")
        }
    }

    /** A hotspot without internet helps nobody: mobile data is switched on when nothing else is there. */
    private suspend fun wake() {
        if (source().isNotEmpty() || Settings.Global.getInt(c.contentResolver, "mobile_data", 1) != 0) return
        if (Shell.hand(c, "data", "1", seconds = 10)?.optBoolean("ok") != true) return
        app.book.prefs { it.copy(madeData = true) }
        for (i in 0 until 16) { if (source().isNotEmpty()) break; delay(500) }
    }

    /** Mobile data goes back to how it was found. */
    private suspend fun calm() {
        if (!app.book.now.prefs.madeData) return
        app.book.prefs { it.copy(madeData = false) }
        Shell.hand(c, "data", "0", seconds = 10)
    }

    private fun alarm() {
        val m = c.getSystemService(AlarmManager::class.java)
        val go = PendingIntent.getBroadcast(c, 5, Intent(c, OffReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        m.cancel(go)
        val at = app.book.now.prefs.until
        if (at == 0L) return
        val exact = m.canScheduleExactAlarms() && runCatching { m.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, go) }.isSuccess
        if (!exact) m.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, go)
    }

    /** The time is over, or the battery is nearly empty. Called by the alarm and with every heartbeat, so a lost alarm does no harm. */
    suspend fun rounds() {
        val p = app.book.now.prefs
        val (level, plug) = charge()
        val low = p.floor > 0 && !plug && level in 0..p.floor && here.value.on
        val late = p.until != 0L && System.currentTimeMillis() >= p.until - 1500
        if (!low && !late) return
        val r = switch(false)
        if (r.stage != Stage.OK) return
        Notes.asked(c, "self", if (late) tr("Время вышло, раздача выключена", "Time is up, the hotspot is off") else tr("Мало заряда, раздача выключена", "Low battery, the hotspot is off"))
        r.hot?.let { app.node.announce(it) }
    }

    private var looking: Job? = null

    /** The system says the hotspot changed: by hand, by the system itself, or by us. Told on only when it is really different. */
    fun changed() {
        looking?.cancel()
        looking = app.scope.launch {
            delay(2500)
            val was = here.value
            val h = hot()
            if (!h.ready || h.on == was.on) return@launch
            if (!h.on) { if (app.book.now.prefs.until != 0L) { app.book.prefs { it.copy(until = 0) }; alarm() }; hands.withLock { calm() } }
            app.node.announce(h)
        }
    }

    // ---- joining the hotspot of the other phone ---------------------------------------------------------------------

    override fun up(peer: Peer, hot: Hot) { if (app.book.now.prefs.join && Shell.state() == Shell.State.READY) app.scope.launch { join(hot) } }

    val joining = MutableStateFlow(false)

    /** True when this phone is in that network afterwards. Needs Shizuku here; without it the screen offers the system's own dialog. */
    suspend fun join(h: Hot): Boolean {
        if (h.ssid.isEmpty() || !joining.compareAndSet(false, true)) return false
        try {
            var ok = false
            for (i in 0 until 2) { ok = Shell.hand(c, "join", h.ssid, h.pass, if (h.pass.isEmpty()) "open" else h.sec, seconds = 35)?.optBoolean("ok") == true; if (ok) break }
            news.tryEmit(if (ok) tr("Подключено к «${h.ssid}»", "Connected to “${h.ssid}”") else tr("Раздача включена, но подключиться к «${h.ssid}» не вышло", "The hotspot is on, but joining “${h.ssid}” failed"))
            return ok
        } finally { joining.value = false }
    }

    override fun paired(peer: Peer) { news.tryEmit(tr("«${peer.name}» подключён", "“${peer.name}” is connected")) }
    override fun gone(peer: Peer) { news.tryEmit(tr("«${peer.name}» отключился от этого телефона", "“${peer.name}” disconnected")) }

    // ---- the own network --------------------------------------------------------------------------------------------

    /** Tells the node what kind of network this is. True when that changed: a line opened before is then worthless. */
    fun markNet(caps: NetworkCapabilities? = cm.getNetworkCapabilities(cm.activeNetwork)): Boolean {
        val wifi = caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        val vpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        val changed = app.node.onWifi != wifi || app.node.onVpn != vpn
        app.node.onWifi = wifi; app.node.onVpn = vpn
        return changed
    }

    /** This phone's own address in the home network, seen past the VPN. */
    @Suppress("DEPRECATION")
    private fun homeIp(): String? = cm.allNetworks.firstNotNullOfOrNull { n ->
        val caps = cm.getNetworkCapabilities(n)
        if (caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) || !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) null
        else cm.getLinkProperties(n)?.linkAddresses?.firstNotNullOfOrNull { (it.address as? java.net.Inet4Address)?.hostAddress }
    }

    private val scouting = Mutex()
    private var scoutedAt = 0L

    /** Finds the own relay without typing. By itself only while Tailscale is on and something is unknown: strange Wi-Fi networks are not to be searched. */
    suspend fun discover(asked: Boolean = false): Boolean = scouting.withLock {
        val p = app.book.now.prefs
        val now = System.currentTimeMillis()
        if (!asked && (now - scoutedAt < 600_000 || (p.server.isNotBlank() && p.tail.isNotBlank()))) return@withLock false
        val known = Server.parse(p.server)?.takeIf { Server.offLan(it.host) && !it.web }
        val found = withContext(Dispatchers.IO) { known?.let { Scout.ask(it.host, it.port) } } ?: homeIp()?.takeIf { asked || (app.node.onVpn && p.server.isBlank()) }?.let { Scout.sweep(it) }
        scoutedAt = now
        if (found == null || !app.node.probe(Server.parse(found.server)!!)) return@withLock false
        if (app.node.settle(found)) news.tryEmit(tr("Нашёл твой сервер", "Found your server"))
        true
    }
}

class OffReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val p = goAsync(); val app = App.of(c)
        // The receiver may live for ten seconds only; the wake lock taken inside carries the rest
        val work = app.scope.launch { runCatching { app.keeper.rounds() } }
        app.scope.launch { kotlinx.coroutines.withTimeoutOrNull(8500) { work.join() }; runCatching { p.finish() } }
    }
}
