package com.mtlive.mnotify

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Eşleşme metnini kare koda çevirir. Başarısız olursa null. */
fun qrBitmap(text: String, size: Int = 640): Bitmap? = try {
    val m = QRCodeWriter().encode(
        text, BarcodeFormat.QR_CODE, size, size,
        mapOf(EncodeHintType.MARGIN to 1)
    )
    val px = IntArray(m.width * m.height)
    for (y in 0 until m.height) {
        val row = y * m.width
        for (x in 0 until m.width) px[row + x] = if (m[x, y]) Color.BLACK else Color.WHITE
    }
    // Karanlık temada da okunabilmesi için renkler sabit siyah-beyaz.
    Bitmap.createBitmap(m.width, m.height, Bitmap.Config.ARGB_8888).apply {
        setPixels(px, 0, m.width, 0, 0, m.width, m.height)
    }
} catch (e: Exception) {
    null
}

/**
 * Kamera görüntüsünde QR arar. İlk okunan metni geri verir.
 *
 * Kamera izni burada isteniyor, uygulama açılışında değil - kullanıcı QR
 * kullanmayacaksa hiç sorulmuyor.
 */
@Composable
fun QrScanner(onResult: (String) -> Unit, onCancel: () -> Unit) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val exec = remember { Executors.newSingleThreadExecutor() }
    val main = remember { Handler(Looper.getMainLooper()) }
    // Çözümleme arka planda; aynı karede iki kez tetiklenmesin.
    val fired = remember { AtomicBoolean(false) }

    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED
        )
    }
    val ask = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted = it }

    LaunchedEffect(Unit) { if (!granted) ask.launch(Manifest.permission.CAMERA) }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { ProcessCameraProvider.getInstance(ctx).get().unbindAll() }
            exec.shutdown()
        }
    }

    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Spacer(Modifier.height(32.dp))
        Text("QR okut", style = MaterialTheme.typography.headlineSmall)

        if (!granted) {
            Text("Kamera izni verilmedi. Anahtarı elle de girebilirsin.")
        } else {
            Text("Eski telefondaki kare kodu çerçeveye al.")
            AndroidView(
                modifier = Modifier.fillMaxWidth().weight(1f),
                factory = { c ->
                    val view = PreviewView(c)
                    val future = ProcessCameraProvider.getInstance(c)
                    future.addListener({
                        runCatching {
                            val provider = future.get()
                            val preview = Preview.Builder().build()
                                .also { it.setSurfaceProvider(view.surfaceProvider) }
                            // Çözümleme karesi varsayılan olarak 640x480 geliyor;
                            // ekrandaki kare kodun bir modülü iki üç piksele düşüyor
                            // ve kod çerçevede dursa da okunmuyordu.
                            val analysis = ImageAnalysis.Builder()
                                .setResolutionSelector(
                                    ResolutionSelector.Builder()
                                        .setResolutionStrategy(
                                            ResolutionStrategy(
                                                Size(1280, 720),
                                                ResolutionStrategy
                                                    .FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                                            )
                                        )
                                        .build()
                                )
                                .setBackpressureStrategy(
                                    ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST
                                )
                                .build()
                            analysis.setAnalyzer(exec, QrAnalyzer { text ->
                                if (fired.compareAndSet(false, true)) {
                                    main.post { onResult(text) }
                                }
                            })
                            provider.unbindAll()
                            provider.bindToLifecycle(
                                owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis
                            )
                        }
                    }, ContextCompat.getMainExecutor(c))
                    view
                }
            )
        }

        Button(onCancel, Modifier.fillMaxWidth()) { Text("Vazgeç") }
    }
}

private class QrAnalyzer(private val onFound: (String) -> Unit) : ImageAnalysis.Analyzer {

    private val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                // Kare başına birkaç on milisaniye daha harcıyor; eğik tutulan
                // ya da parlayan ekrandaki kodu da yakalıyor.
                DecodeHintType.TRY_HARDER to true
            )
        )
    }

    override fun analyze(image: ImageProxy) {
        try {
            val plane = image.planes[0]
            val bytes = ByteArray(plane.buffer.remaining())
            plane.buffer.get(bytes)

            // rowStride genişlikten büyük olabiliyor (dolgu); satır uzunluğu
            // olarak onu vermek gerekiyor, yoksa görüntü eğrilmiş okunur.
            val stride = plane.rowStride.coerceAtLeast(1)
            val rows = (bytes.size / stride).coerceAtMost(image.height)
            if (rows <= 0) return

            val source = PlanarYUVLuminanceSource(
                bytes, stride, rows, 0, 0,
                image.width.coerceAtMost(stride), rows, false
            )
            val text = decode(source)
            if (!text.isNullOrBlank()) onFound(text)
        } catch (ignored: Exception) {
        } finally {
            image.close()
        }
    }

    /**
     * Kare kod yönünü bulucu desenlerinden kendisi çıkarıyor; döndürüp yeniden
     * denemek yalnızca kare başına süreyi ikiye katlıyordu.
     */
    private fun decode(source: PlanarYUVLuminanceSource): String? = try {
        reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
    } catch (ignored: Exception) {
        null
    } finally {
        reader.reset()
    }
}
