package pl.tarczalive

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.provider.MediaStore
import android.view.ScaleGestureDetector
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Krok 2: podgląd z tylnej kamery, zoom (suwak + szczypanie), informacje pomiarowe
 * i dwa przyciski do zapisania zdjęć testowych:
 *  - "Zdjęcie" — pełna rozdzielczość z ImageCapture,
 *  - "Klatka analizy" — to, co dostaje przyszły algorytm (jasność Y z ImageAnalysis).
 * Na tych plikach zmierzymy, ile pikseli ma przestrzelina na danym dystansie.
 */
@OptIn(ExperimentalCamera2Interop::class)
@SuppressLint("ClickableViewAccessibility")
@Composable
fun CameraScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val mainExecutor = remember { ContextCompat.getMainExecutor(context) }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    val grabFrame = remember { AtomicBoolean(false) }

    var camera by remember { mutableStateOf<Camera?>(null) }
    var imageCapture by remember { mutableStateOf<ImageCapture?>(null) }
    var physicalCam by remember { mutableStateOf("?") }
    var analysisSize by remember { mutableStateOf("?") }
    var captureSize by remember { mutableStateOf("?") }
    var lensInfo by remember { mutableStateOf("") }
    // true = bez ImageCapture, żeby analiza mogła dostać wyższą rozdzielczość.
    var analysisOnly by remember { mutableStateOf(false) }

    val previewView = remember {
        PreviewView(context).apply {
            // Cały kadr widoczny, bez przycinania: to, co widać, to to, co analizujemy.
            scaleType = PreviewView.ScaleType.FIT_CENTER
        }
    }

    DisposableEffect(lifecycleOwner, analysisOnly) {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        var lastPhysical: String? = null

        providerFuture.addListener({
            val provider = providerFuture.get()
            val highest = ResolutionSelector.Builder()
                .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                .build()

            val previewBuilder = Preview.Builder()
            // Odczyt, która fizyczna kamera (szeroki / tele) jest teraz używana.
            Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            val id = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                            if (id != lastPhysical) {
                                lastPhysical = id
                                val label = if (id == null) "brak danych" else {
                                    val f = runCatching {
                                        cameraManager.getCameraCharacteristics(id)
                                            .get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                                            ?.firstOrNull()
                                    }.getOrNull()
                                    if (f != null) "$id (f=%.1f mm)".format(f) else id
                                }
                                mainExecutor.execute { physicalCam = label }
                            }
                        }
                    }
                }
            )
            val preview = previewBuilder.build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(highest)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(analysisExecutor) { image ->
                val size = "${image.width}×${image.height}"
                if (size != analysisSize) mainExecutor.execute { analysisSize = size }
                if (grabFrame.getAndSet(false)) {
                    val ok = runCatching { saveLuma(context, image) }.isSuccess
                    mainExecutor.execute {
                        Toast.makeText(
                            context,
                            if (ok) "Zapisano klatkę analizy $size" else "Błąd zapisu klatki",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
                image.close()
            }

            val capture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setResolutionSelector(highest)
                .build()

            try {
                provider.unbindAll()
                val cam = if (analysisOnly) {
                    provider.bindToLifecycle(
                        lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis,
                    )
                } else {
                    provider.bindToLifecycle(
                        lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis, capture,
                    )
                }
                camera = cam
                if (analysisOnly) {
                    imageCapture = null
                    captureSize = "wyłączone"
                } else {
                    imageCapture = capture
                    capture.resolutionInfo?.resolution?.let { captureSize = "${it.width}×${it.height}" }
                }
                analysis.resolutionInfo?.resolution?.let { analysisSize = "${it.width}×${it.height}" }

                val c2 = Camera2CameraInfo.from(cam.cameraInfo)
                val logicalId = c2.cameraId
                val physIds = runCatching {
                    cameraManager.getCameraCharacteristics(logicalId).physicalCameraIds
                }.getOrDefault(emptySet())
                lensInfo = "kamera log. $logicalId, fizyczne: " +
                    (if (physIds.isEmpty()) "niewidoczne" else physIds.joinToString(","))
            } catch (e: Exception) {
                Toast.makeText(context, "Nie udało się uruchomić kamery: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }, mainExecutor)

        onDispose {
            runCatching { providerFuture.get().unbindAll() }
        }
    }

    // Szczypanie = zoom.
    val scaleDetector = remember(camera) {
        ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val cam = camera ?: return false
                val zs = cam.cameraInfo.zoomState.value ?: return false
                val target = (zs.zoomRatio * detector.scaleFactor)
                    .coerceIn(zs.minZoomRatio, zs.maxZoomRatio)
                cam.cameraControl.setZoomRatio(target)
                return true
            }
        })
    }

    val zoomState = camera?.cameraInfo?.zoomState?.observeAsState()?.value

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { previewView },
            modifier = Modifier.fillMaxSize(),
            update = { view ->
                view.setOnTouchListener { _, event ->
                    scaleDetector.onTouchEvent(event)
                    true
                }
            },
        )

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color(0xAA000000))
                .safeDrawingPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val ratio = zoomState?.zoomRatio ?: 1f
            Text(
                "Zoom %.1f×  (max %.0f×)".format(ratio, zoomState?.maxZoomRatio ?: 1f),
                color = Color.White, fontSize = 16.sp,
            )
            Text(
                "Kamera fizyczna: $physicalCam\n$lensInfo\n" +
                    "Analiza: $analysisSize   Zdjęcie: $captureSize",
                color = Color.White, fontSize = 12.sp,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("zoom", color = Color.White, modifier = Modifier.width(48.dp))
                Slider(
                    value = zoomState?.linearZoom ?: 0f,
                    onValueChange = { camera?.cameraControl?.setLinearZoom(it) },
                    modifier = Modifier.weight(1f),
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Analiza w max. rozdzielczości (bez zdjęć)",
                    color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f),
                )
                Switch(checked = analysisOnly, onCheckedChange = { analysisOnly = it })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = { takePhoto(context, imageCapture) },
                    enabled = imageCapture != null,
                    modifier = Modifier.weight(1f),
                ) { Text("Zdjęcie") }
                Button(
                    onClick = { grabFrame.set(true) },
                    modifier = Modifier.weight(1f),
                ) { Text("Klatka analizy") }
            }
        }
    }
}

private fun timestamp(): String =
    SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

private fun takePhoto(context: Context, capture: ImageCapture?) {
    capture ?: return
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "tarcza_foto_${timestamp()}.jpg")
        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
        put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/TarczaLive")
    }
    val options = ImageCapture.OutputFileOptions.Builder(
        context.contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
    ).build()
    capture.takePicture(options, ContextCompat.getMainExecutor(context),
        object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                val res = capture.resolutionInfo?.resolution
                Toast.makeText(
                    context,
                    "Zapisano zdjęcie ${res?.width}×${res?.height} w Pictures/TarczaLive",
                    Toast.LENGTH_SHORT,
                ).show()
            }

            override fun onError(exception: ImageCaptureException) {
                Toast.makeText(context, "Błąd zdjęcia: ${exception.message}", Toast.LENGTH_LONG).show()
            }
        })
}

/** Zapisuje płaszczyznę jasności (Y) klatki jako PNG w skali szarości. */
private fun saveLuma(context: Context, image: ImageProxy) {
    val plane = image.planes[0]
    val buf = plane.buffer
    val rowStride = plane.rowStride
    val pixStride = plane.pixelStride
    val w = image.width
    val h = image.height
    val pixels = IntArray(w * h)
    for (y in 0 until h) {
        val row = y * rowStride
        for (x in 0 until w) {
            val v = buf.get(row + x * pixStride).toInt() and 0xFF
            pixels[y * w + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
    }
    var bmp = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    val rot = image.imageInfo.rotationDegrees
    if (rot != 0) {
        bmp = Bitmap.createBitmap(bmp, 0, 0, w, h, Matrix().apply { postRotate(rot.toFloat()) }, true)
    }
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "tarcza_klatka_${timestamp()}.png")
        put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
        put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/TarczaLive")
    }
    val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        ?: error("Brak URI")
    context.contentResolver.openOutputStream(uri)?.use { out ->
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
    } ?: error("Brak strumienia")
}
