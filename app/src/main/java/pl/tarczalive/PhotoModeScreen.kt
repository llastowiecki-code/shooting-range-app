package pl.tarczalive

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.tarczalive.core.DetectParams
import pl.tarczalive.core.PairAnalyzer
import pl.tarczalive.core.PreparedFrame
import pl.tarczalive.core.ShotSession
import pl.tarczalive.core.toGray
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Kolory serii: czerwony, niebieski, zielony, pomarańczowy, fioletowy, turkusowy. */
val SERIES_COLORS = listOf(
    Color(0xFFE53935), Color(0xFF1E88E5), Color(0xFF43A047),
    Color(0xFFFB8C00), Color(0xFF8E24AA), Color(0xFF00ACC1),
)

private const val MAX_SIDE = 3200
private const val BLACK_FROM = 7

private class Loaded(val bitmap: Bitmap, val frame: PreparedFrame)

/** Wczytuje zdjęcie z poprawnym obrotem, pomniejsza do 3200 px i przygotowuje do analizy. */
private fun loadAndPrepare(context: Context, uri: Uri, size: IntSize?): Loaded {
    val src = ImageDecoder.createSource(context.contentResolver, uri)
    val bmp = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val w = info.size.width
        val h = info.size.height
        val target = if (size != null) {
            size
        } else {
            val k = min(1.0, MAX_SIDE.toDouble() / max(w, h))
            IntSize((w * k).roundToInt(), (h * k).roundToInt())
        }
        decoder.setTargetSize(target.width, target.height)
    }.copy(Bitmap.Config.ARGB_8888, false)
    val w = bmp.width
    val h = bmp.height
    val px = IntArray(w * h)
    bmp.getPixels(px, 0, w, 0, 0, w, h)
    val frame = PairAnalyzer.prepare(toGray(px), w, h)
    return Loaded(bmp, frame)
}

@Composable
fun PhotoModeScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    var base by remember { mutableStateOf<PreparedFrame?>(null) }
    var session by remember { mutableStateOf(ShotSession()) }
    var message by remember { mutableStateOf("Krok 1: zdjęcie czystej tarczy.") }
    var busy by remember { mutableStateOf(false) }
    var handheld by remember { mutableStateOf(true) }

    fun process(uri: Uri) {
        if (busy) return
        busy = true
        message = "Analizuję zdjęcie…"
        val prev = base
        scope.launch {
            try {
                val size = prev?.let { IntSize(it.w, it.h) }
                val loaded = withContext(Dispatchers.Default) {
                    // Najpierw sprawdzamy proporcje: inne proporcje = inne kadrowanie.
                    loadAndPrepare(context, uri, null).let { l ->
                        if (size != null && (l.frame.w != size.width || l.frame.h != size.height)) {
                            val ratioNew = l.frame.w.toDouble() / l.frame.h
                            val ratioOld = size.width.toDouble() / size.height
                            if (abs(ratioNew - ratioOld) > 0.03) null else loadAndPrepare(context, uri, size)
                        } else l
                    }
                }
                if (loaded == null) {
                    message = "To zdjęcie ma inne proporcje niż poprzednie. Rób wszystkie w tej samej orientacji i z tym samym zoomem."
                    return@launch
                }
                if (prev == null) {
                    base = loaded.frame
                    image = loaded.bitmap.asImageBitmap()
                    message = if (loaded.frame.target != null) {
                        "Tarcza zapisana. Krok 2: po strzałach dodaj kolejne zdjęcie."
                    } else {
                        "Tarcza zapisana, ale nie znalazłem jej w kadrze: analizuję całe zdjęcie. Krok 2: dodaj zdjęcie po strzałach."
                    }
                } else {
                    val params = DetectParams(tol = if (handheld) 3 else 1)
                    val res = withContext(Dispatchers.Default) { PairAnalyzer.compare(prev, loaded.frame, params) }
                    session = session.remapToNew(res).addHits(res.hits)
                    base = loaded.frame
                    image = loaded.bitmap.asImageBitmap()
                    message = when {
                        res.totalBlobs > 40 && res.weakAlign ->
                            "Bardzo dużo różnic. Nie udało się dopasować zdjęć: zrób oba z tego samego miejsca."
                        res.totalBlobs > 40 ->
                            "Bardzo dużo różnic (${res.totalBlobs}). Sprawdź kółka i usuń fałszywe."
                        res.hits.isEmpty() -> "Nie widzę nowych dziur. Możesz dodać znacznik, dotykając zdjęcia."
                        else -> "Nowe trafienia: ${res.hits.size} (seria ${session.series + 1})."
                    }
                }
            } catch (e: Throwable) {
                message = "Nie udało się przeanalizować zdjęcia: ${e.message}"
            } finally {
                busy = false
            }
        }
    }

    val pickLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) process(uri)
    }
    var pendingPhoto by remember { mutableStateOf<Uri?>(null) }
    val takeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val u = pendingPhoto
        if (ok && u != null) process(u)
    }

    fun takePhoto() {
        val dir = File(context.cacheDir, "zdjecia").apply { mkdirs() }
        val file = File(dir, "tarcza_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        pendingPhoto = uri
        takeLauncher.launch(uri)
    }

    val disc = base?.target?.disc

    Column(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val img = image
            if (img == null) {
                Text(
                    "Zrób zdjęcie czystej tarczy albo wybierz je z galerii.\n\n" +
                        "Rób wszystkie zdjęcia z tego samego miejsca, z tym samym zoomem.",
                    color = Color.White, modifier = Modifier.align(Alignment.Center).padding(24.dp),
                )
            } else {
                TargetImage(
                    img = img,
                    session = session,
                    disc = disc,
                    onTapImage = { x, y, scale ->
                        val hit = session.markerAt(x, y, 24.0 / scale)
                        session = if (hit != null) session.remove(hit) else {
                            val r = session.markers.filter { it.auto }.map { it.r }.sorted()
                                .let { if (it.isEmpty()) img.width / 300.0 else it[it.size / 2] }
                            session.addManual(x, y, r)
                        }
                    },
                )
            }
        }
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(message, color = Color.White, fontSize = 14.sp)
            if (image != null) SeriesSummary(session, disc)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Zdjęcia z ręki (większa tolerancja ruchu)", color = Color.White, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Switch(checked = handheld, onCheckedChange = { handheld = it })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { takePhoto() }, enabled = !busy, modifier = Modifier.weight(1f)) {
                    Text(if (base == null) "Zdjęcie tarczy" else "Zdjęcie po strzałach")
                }
                OutlinedButton(
                    onClick = { pickLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    enabled = !busy,
                ) { Text("Z galerii") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { session = session.undo() }, enabled = session.markers.isNotEmpty()) { Text("Cofnij") }
                OutlinedButton(onClick = {
                    image = null; base = null; session = ShotSession()
                    message = "Krok 1: zdjęcie czystej tarczy."
                }) { Text("Od nowa") }
            }
            Button(
                onClick = { session = session.nextSeries(); message = "Seria ${session.series + 1}." },
                enabled = image != null,
                modifier = Modifier.fillMaxWidth().height(56.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = SERIES_COLORS[(session.series + 1) % SERIES_COLORS.size],
                    contentColor = Color.White,
                ),
            ) { Text("KOLEJNA SERIA", fontSize = 18.sp) }
        }
    }
}

@Composable
fun SeriesSummary(session: ShotSession, disc: pl.tarczalive.core.Disc?) {
    val totals = session.totals(disc, BLACK_FROM)
    for (t in totals.takeLast(4)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(12.dp).background(SERIES_COLORS[t.series % SERIES_COLORS.size], CircleShape))
            Spacer(Modifier.width(6.dp))
            Text(
                "Seria ${t.series + 1}: ${t.shots} strz." + if (disc != null) ", ${t.points} pkt" else "",
                color = Color.White, fontSize = 14.sp,
            )
        }
    }
    if (disc != null) Text("Razem: ${totals.sumOf { it.points }} pkt", color = Color.White, fontSize = 16.sp)
    else Text("Punkty: nie znalazłem środka tarczy", color = Color.White, fontSize = 13.sp)
}

/** Zdjęcie dopasowane do ekranu z kółkami trafień. Dotknięcie kółka usuwa je, dotknięcie pustego miejsca dodaje. */
@Composable
fun TargetImage(
    img: ImageBitmap,
    session: ShotSession,
    disc: pl.tarczalive.core.Disc?,
    onTapImage: (x: Double, y: Double, scale: Double) -> Unit,
) {
    val layout = remember { DoubleArray(3) } // skala, przesunięcie x, y (ustawiane przy rysowaniu)
    Canvas(
        modifier = Modifier.fillMaxSize().pointerInput(img, session) {
            detectTapGestures { pos ->
                val s = layout[0]; val ox = layout[1]; val oy = layout[2]
                if (s <= 0) return@detectTapGestures
                val x = (pos.x - ox) / s
                val y = (pos.y - oy) / s
                if (x >= 0 && y >= 0 && x < img.width && y < img.height) onTapImage(x, y, s)
            }
        },
    ) {
        val s = min(size.width.toDouble() / img.width, size.height.toDouble() / img.height)
        val dw = img.width * s
        val dh = img.height * s
        val ox = (size.width - dw) / 2
        val oy = (size.height - dh) / 2
        layout[0] = s; layout[1] = ox.toDouble(); layout[2] = oy.toDouble()
        drawImage(
            img,
            dstOffset = IntOffset(ox.roundToInt(), oy.roundToInt()),
            dstSize = IntSize(dw.roundToInt(), dh.roundToInt()),
        )
        val paint = android.graphics.Paint().apply {
            isAntiAlias = true
            textSize = 15.dp.toPx()
            isFakeBoldText = true
            textAlign = android.graphics.Paint.Align.CENTER
        }
        for (m in session.markers) {
            val c = Offset((ox + m.x * s).toFloat(), (oy + m.y * s).toFloat())
            val rad = max(9.dp.toPx().toDouble(), m.r * s * 1.6).toFloat()
            val color = SERIES_COLORS[m.series % SERIES_COLORS.size]
            drawCircle(Color.White, radius = rad, center = c, style = Stroke(width = 6.dp.toPx()))
            drawCircle(color, radius = rad, center = c, style = Stroke(width = 3.dp.toPx()))
            val sc = session.scoreOf(m, disc, BLACK_FROM)
            if (sc != null) {
                val tx = c.x + rad + 9.dp.toPx()
                val ty = c.y - rad
                paint.style = android.graphics.Paint.Style.STROKE
                paint.strokeWidth = 4.dp.toPx()
                paint.color = android.graphics.Color.WHITE
                drawContext.canvas.nativeCanvas.drawText(sc.toString(), tx, ty, paint)
                paint.style = android.graphics.Paint.Style.FILL
                paint.color = android.graphics.Color.argb(255, (color.red * 255).toInt(), (color.green * 255).toInt(), (color.blue * 255).toInt())
                drawContext.canvas.nativeCanvas.drawText(sc.toString(), tx, ty, paint)
            }
        }
    }
}
