package io.github.razdacha.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.razdacha.core.Ask
import io.github.razdacha.core.Book
import io.github.razdacha.core.Hot
import io.github.razdacha.core.Node
import io.github.razdacha.core.Peer
import io.github.razdacha.core.Server
import io.github.razdacha.core.Stage
import io.github.razdacha.core.ThemeMode
import io.github.razdacha.phone.Feel
import io.github.razdacha.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

enum class Page { HOME, PAIR, SETTINGS }

/** What the screens need from the phone. Tests give their own answers. */
interface Hands {
    fun checks(): List<Check>
    fun listen(on: Boolean)
    suspend fun findServer(): Boolean
    fun switchHere(on: Boolean)
    fun join(h: Hot)
    fun copy(text: String)
    fun paste(): String
}

/** One thing that has to be right. Null means the system does not tell. */
class Check(val title: String, val note: String, val ok: Boolean?, val fix: () -> Unit)

class Deck(val book: Book, val node: Node, val feel: Feel, val hands: Hands, val scope: CoroutineScope, val here: StateFlow<Hot>, val joining: StateFlow<Boolean>) {
    var page by mutableStateOf(Page.HOME)
    var tick by mutableIntStateOf(0)
    fun refresh() { tick++ }
}

object Say {
    fun error(e: String) = when (e) {
        "offline" -> tr("Нет связи. Подойди ближе к тому телефону и проверь, что Bluetooth включён на обоих", "No connection. Go closer to that phone and check that Bluetooth is on for both")
        "silent" -> tr("Телефон не отвечает: выключен, без сети или приложение там усыпили", "The phone does not answer: it is off, has no network, or the app was put to sleep there")
        "cut" -> tr("Телефон принял команду, но связь пропала до ответа", "The phone took the order, but the line broke before it answered")
        "no_shizuku" -> tr("Там не запущен Shizuku. После перезагрузки его надо запустить снова", "Shizuku is not running there. After a restart it has to be started again")
        "no_grant" -> tr("Shizuku там запущен, но доступ не разрешён. Открой «Раздачу» на том телефоне", "Shizuku runs there but access is not granted. Open Razdacha on that phone")
        "battery" -> tr("На том телефоне почти нет заряда", "The battery there is nearly empty")
        "carrier" -> tr("Оператор не разрешает раздачу на этом тарифе", "The mobile operator does not allow a hotspot on this plan")
        "denied" -> tr("На том телефоне это запрещено", "The other phone does not allow this")
        "newer" -> tr("Команду сменила более новая", "A newer order replaced this one")
        else -> tr("Система телефона отказалась включить раздачу", "The phone's system refused to switch the hotspot")
    }

    fun left(until: Long, now: Long): String { val m = ((until - now) / 60_000 + 1).coerceAtLeast(1); return if (m < 60) tr("$m мин", "$m min") else tr("${m / 60} ч ${m % 60} мин", "${m / 60} h ${m % 60} min") }

    fun ago(at: Long, now: Long): String { val m = (now - at).coerceAtLeast(0) / 60_000; return when { m < 1 -> tr("только что", "just now"); m < 60 -> tr("$m мин назад", "$m min ago"); m < 1440 -> tr("${m / 60} ч назад", "${m / 60} h ago"); else -> tr("${m / 1440} дн назад", "${m / 1440} d ago") } }

    fun net(n: String) = when (n) { "wifi" -> "Wi‑Fi"; "cell" -> tr("мобильный интернет", "mobile data"); "wire" -> tr("кабель", "cable"); else -> tr("без интернета", "no internet") }
    fun span(m: Int) = when { m == 0 -> tr("Без срока", "No limit"); m < 60 -> tr("$m мин", "$m min"); else -> tr("${m / 60} ч", "${m / 60} h") }
}

/** A tap that gives way under the finger. */
fun Modifier.press(label: String? = null, enabled: Boolean = true, sink: Float = 0.96f, onClick: () -> Unit): Modifier = composed {
    val touch = remember { MutableInteractionSource() }
    val down by touch.collectIsPressedAsState()
    val k by animateFloatAsState(if (down && enabled) sink else 1f, spring(0.55f, 900f), label = "press")
    graphicsLayer { scaleX = k; scaleY = k }.then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier).clickable(touch, null, enabled, role = Role.Button, onClick = onClick)
}

@Composable
fun Wide(icon: ImageVector, text: String, modifier: Modifier = Modifier, main: Boolean = false, click: () -> Unit) {
    val s = MaterialTheme.colorScheme; val c = if (main) s.onPrimary else s.onSecondaryContainer
    Row(modifier.press(text, sink = 0.97f, onClick = click).height(54.dp).clip(RoundedCornerShape(27.dp)).background(if (main) s.primary else s.secondaryContainer).padding(horizontal = 14.dp), Arrangement.Center, Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(21.dp), c); Spacer(Modifier.width(9.dp))
        Text(text, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = c, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Group(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 18.dp, top = 22.dp, bottom = 8.dp))
        Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large), verticalArrangement = Arrangement.spacedBy(3.dp), content = content)
    }
}

@Composable
private fun Item(title: String, note: String? = null, start: @Composable (() -> Unit)? = null, onClick: (() -> Unit)? = null, end: @Composable (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceContainer).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
        if (start != null) { start(); Spacer(Modifier.width(14.dp)) }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (note != null) Text(note, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (end != null) { Spacer(Modifier.width(12.dp)); end() }
    }
}

@Composable
private fun Flip(title: String, note: String? = null, on: Boolean, change: (Boolean) -> Unit) {
    val feel = LocalFeel.current
    Item(title, note, onClick = { feel.tap(); change(!on) }) { Switch(on, { feel.tap(); change(it) }, Modifier.semantics { contentDescription = title }) }
}

@Composable
private fun Chips(all: List<Pair<String, Boolean>>, pick: (Int) -> Unit) {
    val s = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp)) {
        all.forEachIndexed { i, (text, on) ->
            Box(Modifier.weight(if (text.length > 7) 1.6f else 1f).press(text) { pick(i) }.height(42.dp).clip(RoundedCornerShape(if (on) 21.dp else 12.dp)).background(if (on) s.primary else s.surfaceContainerHighest).padding(horizontal = 6.dp), Alignment.Center) {
                Text(text, style = MaterialTheme.typography.labelLarge, color = if (on) s.onPrimary else s.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
fun Screens(d: Deck) {
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        AnimatedContent(d.page, label = "page") { when (it) { Page.HOME -> Home(d); Page.PAIR -> PairScreen(d); Page.SETTINGS -> SettingsScreen(d) } }
    }
}

@Composable
fun Sub(title: String, back: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Round(Icons.AutoMirrored.Rounded.ArrowBack, tr("Назад", "Back"), back); Spacer(Modifier.width(12.dp))
            Text(title, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold))
        }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).navigationBarsPadding().padding(bottom = 28.dp), content = content)
    }
}

@Composable
private fun Round(icon: ImageVector, label: String, click: () -> Unit) {
    Box(Modifier.press(label, sink = 0.88f, onClick = click).size(48.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh), Alignment.Center) { Icon(icon, null, Modifier.size(23.dp), MaterialTheme.colorScheme.onSurface) }
}

@Composable
private fun Home(d: Deck) {
    val s by d.book.state.collectAsState(); val asks by d.node.asks.collectAsState(); val here by d.here.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(15_000); now = System.currentTimeMillis() } }
    val checks = remember(d.tick, here) { d.hands.checks() }
    Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).navigationBarsPadding().padding(bottom = 28.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Раздача", "Razdacha"), style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold), modifier = Modifier.weight(1f).padding(start = 6.dp))
            Round(Icons.Rounded.Add, tr("Добавить телефон", "Add a phone")) { d.feel.tap(); d.page = Page.PAIR }
            Spacer(Modifier.width(8.dp))
            Round(Icons.Rounded.Settings, tr("Настройки", "Settings")) { d.feel.tap(); d.page = Page.SETTINGS }
        }
        if (s.peers.isEmpty()) Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.extraLarge).background(MaterialTheme.colorScheme.primaryContainer).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Signs.Tether, null, Modifier.size(64.dp), MaterialTheme.colorScheme.onPrimaryContainer)
            Text(tr("Подключи второй телефон", "Connect your other phone"), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.padding(top = 12.dp))
            Text(tr("Поставь «Раздачу» на оба, покажи код на одном и отсканируй другим.", "Install Razdacha on both, show the code on one and scan it with the other."), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.padding(vertical = 10.dp))
            Wide(Icons.Rounded.Add, tr("Подключить", "Connect"), Modifier.fillMaxWidth(), main = true) { d.feel.press(); d.page = Page.PAIR }
        }
        s.peers.forEach { p -> PhoneCard(d, p, asks[p.id], s.prefs.minutes, now); Spacer(Modifier.height(12.dp)) }

        val bad = checks.filter { it.ok == false }
        Group(tr("Этот телефон", "This phone")) {
            Item(if (here.on) tr("Раздача включена", "The hotspot is on") else tr("Раздача выключена", "The hotspot is off"), if (here.on) listOfNotNull("«${here.ssid}»", if (here.until > 0) tr("ещё ", "") + Say.left(here.until, now) + tr("", " left") else null).joinToString(" · ") else null,
                start = { Icon(Signs.Tether, null, Modifier.size(24.dp), MaterialTheme.colorScheme.primary) }) {
                Switch(here.on, { d.feel.press(); d.hands.switchHere(it) }, Modifier.semantics { contentDescription = tr("Раздача здесь", "Hotspot here") }, enabled = here.ready)
            }
            checks.filter { it.ok != true }.forEach { c ->
                Item(c.title, c.note, start = { Icon(if (c.ok == null) Icons.Rounded.Info else Signs.Trouble, null, Modifier.size(24.dp), if (c.ok == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error) }, onClick = { d.feel.tap(); c.fix() })
            }
            if (bad.isEmpty()) Item(tr("Готов: раздачу можно включить с другого телефона", "Ready: the hotspot can be switched from the other phone"), start = { Icon(Icons.Rounded.CheckCircle, null, Modifier.size(24.dp), MaterialTheme.colorScheme.primary) })
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PhoneCard(d: Deck, p: Peer, a: Ask?, minutes: Int, now: Long) {
    val c = MaterialTheme.colorScheme
    val h = p.hot; val on = h?.on == true
    val busy = a?.active == true && a.kind == "tet"
    val joining by d.joining.collectAsState()
    val back by animateColorAsState(if (on) c.primaryContainer else c.surfaceContainer, label = "card")
    val ink = if (on) c.onPrimaryContainer else c.onSurface
    LaunchedEffect(a?.id, a?.active) { if (a != null && !a.active && a.kind == "tet" && System.currentTimeMillis() - a.began < 70_000) if (a.stage == Stage.OK) d.feel.done() else d.feel.fail() }
    Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.extraLarge).background(back).padding(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(p.name, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold), color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val line = when {
                    busy && a?.waiting == true -> tr("Ищу телефон: сеть и Bluetooth", "Looking for the phone: network and Bluetooth")
                    busy && a?.stage == Stage.SEEN -> if (a.on) tr("Телефон принял команду, включает", "The phone is switching it on") else tr("Телефон принял команду, выключает", "The phone is switching it off")
                    busy -> tr("Отправляю команду", "Sending")
                    on -> tr("Раздаёт", "Sharing") + " · " + Say.net(h!!.net)
                    h != null -> tr("Раздача выключена", "The hotspot is off")
                    !p.linked -> tr("Ждёт ответа того телефона", "Waiting for that phone")
                    else -> tr("Состояние пока неизвестно", "State not known yet")
                }
                Text(line, style = MaterialTheme.typography.bodyMedium, color = ink.copy(alpha = 0.8f))
                if (h != null && !busy) Text(listOfNotNull(if (h.battery >= 0) "${h.battery}%" + (if (h.charging) tr(", заряжается", ", charging") else "") else null, if (on && h.clients >= 0) tr("подключено: ${h.clients}", "connected: ${h.clients}") else null, if (on && h.until > now) tr("ещё ", "") + Say.left(h.until, now) + tr("", " left") else null, Say.ago(h.at, now)).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = ink.copy(alpha = 0.65f))
            }
            Spacer(Modifier.width(14.dp))
            Box(Modifier.press(if (on) tr("Выключить раздачу", "Switch the hotspot off") else tr("Включить раздачу", "Switch the hotspot on"), !busy, 0.9f) { d.feel.press(); d.node.tether(p.id, !on, minutes) }
                .size(84.dp).clip(RoundedCornerShape(if (on) 28.dp else 42.dp)).background(if (on) c.primary else c.surfaceContainerHighest), Alignment.Center) {
                if (busy) LoadingIndicator(Modifier.size(56.dp), if (on) c.onPrimary else c.primary) else Icon(Signs.Power, null, Modifier.size(38.dp), if (on) c.onPrimary else c.onSurface)
            }
        }
        val bad = when { a?.active == false && a.stage == Stage.FAIL && a.kind == "tet" -> Say.error(a.error); h != null && !h.ready && !busy -> Say.error("no_shizuku"); on && h!!.net.isEmpty() -> tr("Раздача включена, но на том телефоне сейчас нет интернета", "The hotspot is on, but that phone has no internet now"); else -> null }
        AnimatedVisibility(bad != null && !busy) { Text(bad.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = if (on) ink else c.error, modifier = Modifier.padding(top = 12.dp)) }
        AnimatedVisibility(on && !busy) {
            Column {
                Row(Modifier.fillMaxWidth().padding(top = 14.dp).clip(RoundedCornerShape(18.dp)).background(c.surface.copy(alpha = 0.55f)).clickable { d.feel.tap(); d.hands.copy(h?.pass.orEmpty()) }.padding(horizontal = 16.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text(h?.ssid.orEmpty(), style = MaterialTheme.typography.titleMedium, color = c.onSurface); Text(h?.pass?.ifEmpty { tr("без пароля", "no password") }.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant) }
                    Icon(Signs.Copy, tr("Скопировать пароль", "Copy the password"), Modifier.size(20.dp), c.onSurfaceVariant)
                }
                Spacer(Modifier.height(10.dp))
                Wide(Signs.Wifi, if (joining) tr("Подключаюсь", "Connecting") else tr("Подключиться к этой сети", "Join this network"), Modifier.fillMaxWidth(), main = true) { if (!joining) { d.feel.press(); h?.let(d.hands::join) } }
            }
        }
        AnimatedVisibility(!on && !busy) {
            Column(Modifier.padding(top = 16.dp)) {
                Text(tr("Включить на", "Keep it on for"), style = MaterialTheme.typography.labelMedium, color = ink.copy(alpha = 0.7f), modifier = Modifier.padding(start = 4.dp, bottom = 6.dp))
                Chips(SPANS.map { Say.span(it) to (it == minutes) }) { i -> d.feel.tap(); d.book.prefs { it.copy(minutes = SPANS[i]) } }
            }
        }
    }
}

private val SPANS = listOf(0, 30, 60, 180)

@Composable
private fun SettingsScreen(d: Deck) {
    val s by d.book.state.collectAsState(); val p = s.prefs
    val line by d.node.line.collectAsState()
    var edit by remember { mutableStateOf(false) }
    var gone by remember { mutableStateOf<Peer?>(null) }
    var seeking by remember { mutableStateOf(false) }
    Sub(tr("Настройки", "Settings"), { d.feel.tap(); d.page = Page.HOME }) {
        Group(tr("Связь", "Connection")) {
            Flip(tr("Принимать команды", "Take orders"), tr("Этот телефон ждёт команду в фоне", "This phone waits in the background"), p.listen) { v -> d.book.prefs { it.copy(listen = v) }; d.hands.listen(v) }
            Flip(tr("Напрямую по Bluetooth", "Directly over Bluetooth"), tr("Работает рядом, когда у второго телефона нет интернета", "Works nearby when the other phone has no internet"), p.near) { v -> d.book.prefs { it.copy(near = v) } }
            Flip(tr("Подключаться самому", "Join by itself"), tr("Как только раздача включится. Нужен Shizuku на этом телефоне", "As soon as the hotspot is up. Needs Shizuku on this phone"), p.join) { v -> d.book.prefs { it.copy(join = v) } }
            Item(tr("Сейчас на линии", "On the line now"), line.joinToString(", ") { if (Server.tailnet(it.host)) tr("свой сервер через Tailscale", "own server over Tailscale") else if (Server.private(it.host)) tr("свой сервер", "own server") else it.host }.ifEmpty { tr("нет сети", "no network") })
        }
        Group(tr("Свой сервер", "Own server")) {
            Item(if (seeking) tr("Ищу в домашней сети", "Searching the home network") else tr("Найти сервер", "Find the server"), Server.parse(p.server)?.label?.let { it + (if (p.tail.isNotBlank()) tr(" и через Tailscale", " and over Tailscale") else "") } ?: tr("Тот же, что у Маяка. Искать дома, в своём Wi‑Fi", "The same one Mayak uses. Search at home on your Wi‑Fi"), onClick = {
                if (!seeking) { d.feel.tap(); seeking = true; d.scope.launch(Dispatchers.Main) { if (d.hands.findServer()) d.feel.done() else d.feel.fail(); seeking = false } }
            })
            Item(tr("Вписать адрес", "Type an address"), tr("Если сервер не дома", "If the server is not at home"), onClick = { d.feel.tap(); edit = true })
            Flip(tr("Только свой сервер", "Own server only"), tr("Публичные не используются. Если свой недоступен, останется Bluetooth", "No public ones. If yours is down, only Bluetooth is left"), p.onlyMine) { v -> d.book.prefs { it.copy(onlyMine = v) } }
        }
        Group(tr("Батарея этого телефона", "Battery of this phone")) {
            Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).padding(16.dp)) {
                Text(tr("Выключать раздачу, когда заряд ниже", "Switch the hotspot off below"), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(bottom = 10.dp))
                val all = listOf(0, 10, 20, 30)
                Chips(all.map { (if (it == 0) tr("Никогда", "Never") else "$it%") to (it == p.floor) }) { i -> d.feel.tap(); d.book.prefs { it.copy(floor = all[i]) } }
            }
        }
        if (s.peers.isNotEmpty()) Group(tr("Телефоны", "Phones")) {
            s.peers.forEach { q ->
                Flip(q.name, tr("Может включать раздачу здесь", "May switch the hotspot here"), q.allowed) { v -> d.book.peer(q.id) { it.copy(allowed = v) } }
                Item(tr("Отключить «${q.name}»", "Disconnect “${q.name}”"), onClick = { d.feel.tap(); gone = q })
            }
        }
        Group(tr("Вид", "Look")) {
            Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).padding(16.dp)) {
                Chips(ThemeMode.entries.map { when (it) { ThemeMode.SYSTEM -> tr("Авто", "Auto"); ThemeMode.LIGHT -> tr("Светлая", "Light"); ThemeMode.DARK -> tr("Тёмная", "Dark"); ThemeMode.AMOLED -> "AMOLED" } to (it == p.theme) }) { i -> d.feel.tap(); d.book.prefs { it.copy(theme = ThemeMode.entries[i]) } }
            }
            Flip(tr("Отдача при нажатии", "Touch feedback"), null, p.haptics) { v -> d.book.prefs { it.copy(haptics = v) } }
        }
    }
    if (edit) AddressDialog(d, p.server) { edit = false }
    gone?.let { q ->
        AlertDialog({ gone = null }, { TextButton({ d.node.remove(q.id); gone = null }) { Text(tr("Отключить", "Disconnect")) } }, dismissButton = { TextButton({ gone = null }) { Text(tr("Отмена", "Cancel")) } }, title = { Text(tr("Отключить «${q.name}»?", "Disconnect “${q.name}”?")) }, text = { Text(tr("Чтобы вернуть его, понадобится новый код.", "To bring it back you need a new code.")) })
    }
}

@Composable
private fun AddressDialog(d: Deck, was: String, close: () -> Unit) {
    var text by remember { mutableStateOf(was) }
    var say by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun save() {
        if (busy) return
        if (text.isBlank()) { d.book.prefs { it.copy(server = "", tail = "") }; close(); return }
        val s = Server.parse(text) ?: run { say = tr("Такой адрес не подходит", "This address does not fit"); return }
        busy = true; say = null
        d.scope.launch(Dispatchers.Main) { if (d.node.probe(s)) { d.book.prefs { it.copy(server = text.trim(), tail = "") }; d.node.shareServer(); d.feel.done(); close() } else { say = tr("Сервер не ответил или не пустил", "The server did not answer or did not let us in"); d.feel.fail() }; busy = false }
    }
    AlertDialog(close, { TextButton(::save) { Text(if (busy) tr("Проверяю", "Checking") else tr("Сохранить", "Save")) } }, dismissButton = { TextButton(close) { Text(tr("Отмена", "Cancel")) } }, title = { Text(tr("Адрес сервера", "Server address")) },
        text = { Column { OutlinedTextField(text, { text = it }, singleLine = true, placeholder = { Text("mqtt://100.x.y.z:8810") }); say?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) } } })
}
