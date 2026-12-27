package io.github.razdacha.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.BitMatrix
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import io.github.razdacha.core.Node
import io.github.razdacha.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PairScreen(d: Deck) {
    val s = MaterialTheme.colorScheme
    var show by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var say by remember { mutableStateOf<String?>(null) }
    val state by d.book.state.collectAsState()
    val code = remember(state.prefs.server, state.prefs.tail) { d.node.invite() }
    LaunchedEffect(Unit) { if (state.prefs.server.isBlank()) d.hands.findServer() }
    DisposableEffect(Unit) { onDispose { d.node.cancelInvite() } }
    LaunchedEffect(code) { if (d.node.awaitGuest()) { d.feel.done(); d.page = Page.HOME } }
    fun join(text: String) {
        if (busy) return
        busy = true; say = null
        d.scope.launch(Dispatchers.Main) {
            val r = d.node.join(text)
            busy = false
            when (r) {
                Node.Pairing.OK, Node.Pairing.WAITING -> { d.feel.done(); d.page = Page.HOME }
                else -> {
                    d.feel.fail()
                    say = when (r) {
                        Node.Pairing.SELF -> tr("Это код этого же телефона", "This is this phone's own code")
                        Node.Pairing.OFFLINE -> tr("Второй телефон не найден. Проверь интернет или Bluetooth на обоих", "The other phone was not found. Check internet or Bluetooth on both")
                        else -> tr("Это не код «Раздачи»", "This is not a Razdacha code")
                    }
                }
            }
        }
    }
    Sub(tr("Подключить телефон", "Connect a phone"), { d.feel.tap(); d.page = Page.HOME }) {
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), Arrangement.spacedBy(8.dp)) {
            Wide(Signs.Code, tr("Показать", "Show"), Modifier.weight(1f), show) { d.feel.tap(); show = true }
            Wide(Signs.Camera, tr("Сканировать", "Scan"), Modifier.weight(1f), !show) { d.feel.tap(); show = false; say = null }
        }
        if (show) {
            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(36.dp)).background(Color.White).padding(28.dp)) { Code(code, Modifier.fillMaxWidth().aspectRatio(1f)) }
            Text(tr("Открой «Раздачу» на другом телефоне, нажми «+» → «Сканировать» и наведи камеру сюда.", "Open Razdacha on the other phone, tap “+” → “Scan” and point the camera here."), style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp))
            Wide(Signs.Copy, tr("Скопировать код текстом", "Copy the code as text"), Modifier.fillMaxWidth()) { d.feel.tap(); d.hands.copy(code) }
        } else {
            Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(36.dp)).background(s.surfaceContainerHigh), Alignment.Center) {
                if (busy) LoadingIndicator(Modifier.size(96.dp)) else Eye(Modifier.fillMaxSize()) { join(it) }
            }
            Text(if (busy) tr("Соединяю телефоны", "Connecting the phones") else tr("Наведи камеру на код другого телефона", "Point the camera at the other phone's code"), style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp))
            Wide(Signs.Paste, tr("Вставить код из буфера", "Paste a code"), Modifier.fillMaxWidth()) { d.feel.tap(); join(d.hands.paste()) }
        }
        say?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = s.error, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 16.dp)) }
        Spacer(Modifier.height(14.dp))
        Text(tr("Код даёт право включать раздачу и видеть её пароль. Показывай его только своим телефонам.", "The code lets a phone switch the hotspot and see its password. Show it only to your own phones."), style = MaterialTheme.typography.bodySmall, color = s.onSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
    }
}

/** The camera with our own reader: no Google services and nothing to download first. */
@Composable
private fun Eye(modifier: Modifier, got: (String) -> Unit) {
    val c = LocalContext.current; val owner = LocalLifecycleOwner.current
    var may by remember { mutableStateOf(ContextCompat.checkSelfPermission(c, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { may = it }
    LaunchedEffect(Unit) { if (!may) ask.launch(Manifest.permission.CAMERA) }
    if (!may) { Box(modifier, Alignment.Center) { Text(tr("Нужен доступ к камере", "The camera permission is needed")) }; return }
    val tell by rememberUpdatedState(got)
    val view = remember { PreviewView(c).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE } }
    DisposableEffect(owner) {
        val worker = Executors.newSingleThreadExecutor(); val main = ContextCompat.getMainExecutor(c)
        val coming = ProcessCameraProvider.getInstance(c)
        var all: ProcessCameraProvider? = null; var over = false
        coming.addListener({
            if (over) return@addListener
            runCatching {
                val p = coming.get(); all = p
                val look = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                look.setAnalyzer(worker) { img -> val text = img.use(::read); if (text != null) main.execute { if (!over) { over = true; tell(text) } } }
                p.unbindAll()
                p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, Preview.Builder().build().also { it.surfaceProvider = view.surfaceProvider }, look)
            }
        }, main)
        onDispose { over = true; runCatching { all?.unbindAll() }; worker.shutdown() }
    }
    AndroidView({ view }, modifier)
}

private fun read(img: ImageProxy): String? {
    val y = img.planes[0]; val buf = y.buffer
    val data = ByteArray(buf.remaining()).also(buf::get)
    val rows = minOf(img.height, (data.size + y.rowStride - img.width) / y.rowStride)
    return decode(PlanarYUVLuminanceSource(data, y.rowStride, rows, 0, 0, img.width, rows, false))
}

fun decode(src: com.google.zxing.LuminanceSource): String? = runCatching { QRCodeReader().decode(BinaryBitmap(HybridBinarizer(src)), mapOf(DecodeHintType.TRY_HARDER to true, DecodeHintType.CHARACTER_SET to "UTF-8")).text }.getOrNull()

fun qr(text: String): BitMatrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 0))

@Composable
private fun Code(text: String, modifier: Modifier) {
    val m = remember(text) { qr(text) }
    Canvas(modifier.semantics { contentDescription = tr("Код для подключения", "Pairing code") }) {
        val u = size.width / m.width
        // A hair of overlap, or thin white lines appear between the squares
        for (y in 0 until m.height) for (x in 0 until m.width) if (m[x, y]) drawRect(Color.Black, Offset(x * u, y * u), Size(u + 0.6f, u + 0.6f))
    }
}
