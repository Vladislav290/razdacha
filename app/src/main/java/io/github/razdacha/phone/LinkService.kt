package io.github.razdacha.phone

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import io.github.razdacha.App
import io.github.razdacha.core.Server
import io.github.razdacha.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

/** Keeps a sleeping line open, and Bluetooth calling, so that an order reaches this phone at any time. Nothing is polled. */
class LinkService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val app get() = App.of(this)
    private val kicks = List(2) { Channel<Unit>(Channel.CONFLATED) }
    private fun kick() = kicks.forEach { it.trySend(Unit) }
    private var network: Network? = null
    /** Minutes between heartbeats. Mobile operators drop a silent line within minutes; Tailscale and Wi-Fi keep it longer. */
    private var calm = 9
    private var brisk = 4
    private var good = 0
    private val short get() = !app.node.onWifi && app.node.line.value.none { Server.private(it.host) }
    private val pause get() = if (short) brisk else calm
    private val host by lazy { NearHost(this) { way, topic, raw -> lock(20_000); app.node.arrived(way, topic, raw) } }

    private val net = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) {
            if (network != null && network != n) app.node.hangUp() // the old line is tied to the old network
            network = n
            app.keeper.markNet()
            kick()
        }
        override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) {
            if (app.keeper.markNet(caps)) { app.node.hangUp(); kick(); alarm() }
            scope.launch { app.keeper.discover() }
        }
        override fun onLost(n: Network) { if (network == n) { network = null; app.node.hangUp() } }
    }

    private val events = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_BATTERY_LOW -> app.scope.launch { app.keeper.rounds() }
                BluetoothAdapter.ACTION_STATE_CHANGED -> when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, 0)) { BluetoothAdapter.STATE_ON -> near(); BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> host.stop() }
                HOTSPOT -> if (!isInitialStickyBroadcast) app.keeper.changed()
            }
        }
    }
    private val born = Shizuku.OnBinderReceivedListener { front(); app.scope.launch { app.keeper.hot() } }
    private val dead = Shizuku.OnBinderDeadListener { front() }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        here = this
        if (!front()) { stopSelf(); return }
        app.keeper.markNet()
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(net)
        registerReceiver(events, IntentFilter(Intent.ACTION_BATTERY_LOW).apply { addAction(BluetoothAdapter.ACTION_STATE_CHANGED); addAction(HOTSPOT) }, RECEIVER_EXPORTED)
        runCatching { Shizuku.addBinderReceivedListenerSticky(born); Shizuku.addBinderDeadListener(dead) }
        alarm()
        near()
        // The second post stays empty unless there is an own server and public ones are allowed next to it
        kicks.indices.forEach { post -> scope.launch { stay(post) } }
        scope.launch { app.book.state.map { Triple(it.prefs.server, it.prefs.tail, it.prefs.onlyMine) }.distinctUntilChanged().drop(1).collect { app.node.hangUp(); kick() } }
        scope.launch { app.book.state.map { it.prefs.near }.distinctUntilChanged().drop(1).collect { near() } }
    }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int { front(); near(); kick(); return START_STICKY }

    private fun near() { if (app.book.now.prefs.near) host.start(app.book.now.me.inbox) else host.stop() }

    override fun onDestroy() {
        here = null
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(net) }
        runCatching { unregisterReceiver(events) }
        runCatching { Shizuku.removeBinderReceivedListener(born); Shizuku.removeBinderDeadListener(dead) }
        getSystemService(AlarmManager::class.java).cancel(beat(this))
        host.stop()
        app.node.hangUp()
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun stay(post: Int) {
        val kick = kicks[post]
        var wait = 5
        while (scope.isActive) {
            if (network == null) { kick.receive(); continue }
            val since = SystemClock.elapsedRealtime()
            val lock = lock(30_000)
            // The lock only covers connecting; the open line sleeps with the phone
            val held = scope.launch { delay(29_000); if (lock.isHeld) lock.release() }
            app.node.listen(pause * 60 * 2, post)
            held.cancel(); if (lock.isHeld) lock.release()
            wait = if (SystemClock.elapsedRealtime() - since > 60_000) 2 else (wait * 2).coerceIn(5, 240)
            withTimeoutOrNull(wait * 1000L) { kick.receive() }
        }
    }

    private fun lock(ms: Long) = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "razdacha:line").apply { setReferenceCounted(false); acquire(ms) }

    private fun alarm() {
        val m = getSystemService(AlarmManager::class.java); val at = SystemClock.elapsedRealtime() + pause * 60_000L
        val exact = short && m.canScheduleExactAlarms() && runCatching { m.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, beat(this)) }.isSuccess
        if (!exact) m.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, beat(this))
    }

    /** One heartbeat. A dead line is noticed here and the pause gets shorter; a steady one earns longer pauses. */
    fun beatNow(done: () -> Unit) {
        alarm()
        val lock = lock(60_000)
        scope.launch {
            val rounds = app.scope.launch { app.keeper.rounds() }
            near()
            when (app.node.beat()) {
                true -> if (++good >= 6) { good = 0; if (short) brisk = (brisk + 1).coerceAtMost(6) else calm = (calm + 2).coerceAtMost(15) }
                false -> { good = 0; if (short) brisk = (brisk - 1).coerceAtLeast(3) else calm = (calm - 3).coerceAtLeast(5); kick(); delay(6000) }
                null -> { kick(); delay(8000) }
            }
            rounds.join()
        }.invokeOnCompletion { if (lock.isHeld) lock.release(); done() }
    }

    private fun front(): Boolean = runCatching {
        val text = if (Shell.state() == Shell.State.READY) tr("Раздачу здесь можно включить с твоего телефона", "The hotspot can be switched on from your other phone") else tr("Shizuku не запущен: раздачу отсюда не включить", "Shizuku is not running: the hotspot cannot be switched")
        startForeground(Notes.SERVICE, Notes.service(this, text), if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
    }.isSuccess

    companion object {
        private const val HOTSPOT = "android.net.wifi.WIFI_AP_STATE_CHANGED"
        @Volatile private var here: LinkService? = null

        fun start(c: Context) = runCatching { c.startForegroundService(Intent(c, LinkService::class.java)) }.isSuccess
        fun stop(c: Context) { c.stopService(Intent(c, LinkService::class.java)) }
        private fun beat(c: Context) = PendingIntent.getBroadcast(c, 0, Intent(c, BeatReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        internal fun beatOrStart(c: Context, done: () -> Unit) { val s = here; if (s != null) s.beatNow(done) else { start(c); done() } }
    }
}

class BeatReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) { val p = goAsync(); val once = java.util.concurrent.atomic.AtomicBoolean(); val end = { if (once.compareAndSet(false, true)) runCatching { p.finish() } }
        LinkService.beatOrStart(c.applicationContext) { end() }
        App.of(c).scope.launch { delay(8500); end() }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Intent.ACTION_BOOT_COMPLETED && i.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val book = App.of(c).book
        // A restart ends every hotspot
        if (i.action == Intent.ACTION_BOOT_COMPLETED) book.prefs { it.copy(until = 0) }
        if (book.now.prefs.listen) LinkService.start(c)
    }
}
