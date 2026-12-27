package io.github.razdacha.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.VibrationEffect
import android.os.VibratorManager
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.razdacha.App
import io.github.razdacha.MainActivity
import io.github.razdacha.R
import io.github.razdacha.core.Prefs
import io.github.razdacha.tr
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

object Notes {
    const val SERVICE = 1
    private const val QUIET = "service"
    private const val ASKED = "asked"

    fun channels(c: Context) {
        val m = c.getSystemService(NotificationManager::class.java)
        m.createNotificationChannel(NotificationChannel(QUIET, tr("Телефон на связи", "Phone is reachable"), NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) })
        m.createNotificationChannel(NotificationChannel(ASKED, tr("Кто переключил раздачу", "Who switched the hotspot"), NotificationManager.IMPORTANCE_LOW))
    }

    private fun home(c: Context): PendingIntent = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    fun service(c: Context, text: String): Notification = Notification.Builder(c, QUIET).setSmallIcon(R.drawable.ic_stat)
        .setContentTitle(tr("Раздача на связи", "Razdacha is reachable")).setContentText(text).setContentIntent(home(c)).setOngoing(true).setShowWhen(false).build()

    /** Whoever carries this phone sees that its hotspot was switched from afar. */
    fun asked(c: Context, tag: String, text: String) {
        val note = Notification.Builder(c, ASKED).setSmallIcon(R.drawable.ic_stat).setContentTitle(tr("Раздача", "Razdacha")).setContentText(text).setStyle(Notification.BigTextStyle().bigText(text)).setContentIntent(home(c)).setAutoCancel(true).build()
        runCatching { c.getSystemService(NotificationManager::class.java).notify(tag, 10, note) }
    }
}

/** Short touches. Null context means a silent copy for tests. */
class Feel(c: Context?, private val prefs: () -> Prefs) {
    private val vib = c?.getSystemService(VibratorManager::class.java)?.defaultVibrator?.takeIf { it.hasVibrator() }
    private fun go(e: Int) { if (prefs().haptics) runCatching { vib?.vibrate(VibrationEffect.createPredefined(e)) } }
    fun tap() = go(VibrationEffect.EFFECT_TICK)
    fun press() = go(VibrationEffect.EFFECT_CLICK)
    fun done() = go(VibrationEffect.EFFECT_HEAVY_CLICK)
    fun fail() = go(VibrationEffect.EFFECT_DOUBLE_CLICK)
}

/** The first paired phone in the quick settings: one tap switches its hotspot. */
class HotTile : TileService() {
    private val app get() = App.of(this)
    private var watch: Job? = null

    override fun onStartListening() {
        watch?.cancel()
        watch = app.scope.launch { combine(app.book.state, app.node.asks) { _, _ -> }.collect { show() } }
    }
    override fun onStopListening() { watch?.cancel() }

    private fun show() {
        val t = qsTile ?: return
        val p = app.book.now.peers.firstOrNull(); val a = p?.let { app.node.asks.value[it.id] }
        t.label = tr("Раздача", "Hotspot")
        t.subtitle = when { p == null -> tr("нет телефона", "no phone"); a?.active == true -> tr("жду…", "waiting…"); a?.stage == io.github.razdacha.core.Stage.FAIL -> tr("не вышло", "failed"); else -> p.name }
        t.state = when { p == null -> Tile.STATE_UNAVAILABLE; a?.active == true && a.kind == "tet" -> if (a.on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE; p.hot?.on == true -> Tile.STATE_ACTIVE; else -> Tile.STATE_INACTIVE }
        runCatching { t.updateTile() }
    }

    override fun onClick() {
        val p = app.book.now.peers.firstOrNull() ?: return
        if (app.node.asks.value[p.id]?.let { it.active && it.kind == "tet" } == true) return
        app.node.tether(p.id, p.hot?.on != true, app.book.now.prefs.minutes)
    }

    companion object { fun refresh(c: Context) = runCatching { requestListeningState(c, ComponentName(c, HotTile::class.java)) } }
}
