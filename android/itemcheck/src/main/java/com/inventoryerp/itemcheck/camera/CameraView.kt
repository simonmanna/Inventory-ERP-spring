package com.inventoryerp.itemcheck.camera

import android.graphics.Bitmap
import android.util.Size
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.inventoryerp.itemcheck.core.Code
import com.inventoryerp.itemcheck.eyes.Eyes
import com.inventoryerp.itemcheck.eyes.Photos
import com.inventoryerp.itemcheck.eyes.box
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/** Takes a photo of what the camera shows now, upright and only in memory: it never reaches the phone's gallery. */
class Shutter {
    private val worker = Executors.newSingleThreadExecutor()
    internal val capture: ImageCapture = ImageCapture.Builder()
        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
        .setResolutionSelector(upright(Size(2048, 1536)))
        .setJpegQuality(92)
        .build()

    /** Null when the camera gave no photo. */
    suspend fun take(): Bitmap? = suspendCancellableCoroutine { c ->
        capture.takePicture(worker, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) = c.resume(
                image.use {
                    runCatching {
                        val buffer = it.planes[0].buffer
                        val jpeg = ByteArray(buffer.remaining()).also(buffer::get)
                        Photos.upright(jpeg, it.imageInfo.rotationDegrees)
                    }.getOrNull()
                },
            )

            override fun onError(e: ImageCaptureException) = c.resume(null)
        })
    }

    fun close() = worker.shutdown()
}

/** The nearest size the camera has, all three uses of it in the same 4:3 shape so that they show the same part of the world. */
private fun upright(size: Size) = ResolutionSelector.Builder()
    .setAspectRatioStrategy(AspectRatioStrategy(AspectRatio.RATIO_4_3, AspectRatioStrategy.FALLBACK_RULE_AUTO))
    .setResolutionStrategy(ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
    .build()

/** The running pictures, in which barcodes are searched for. Large enough to read the label in them too; many phones give no larger ones. */
internal fun frames(): ImageAnalysis =
    ImageAnalysis.Builder().setResolutionSelector(upright(Size(1600, 1200))).setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()

/** One of the running pictures as a photo, upright. */
internal fun ImageProxy.photo(): Bitmap? = runCatching { Photos.upright(toBitmap(), imageInfo.rotationDegrees) }.getOrNull()

/**
 * The camera's picture. [onCodes] gets every picture that has barcodes in it, with the size of the upright picture their boxes are measured in.
 * The picture itself can be had only while [onCodes] runs. [onFailed] is called when the phone gives no camera.
 */
@Composable
fun CameraView(
    shutter: Shutter, light: Boolean, onLight: (Boolean) -> Unit, onFailed: () -> Unit, modifier: Modifier = Modifier,
    onCodes: (codes: List<Code>, width: Int, height: Int, photo: () -> Bitmap?) -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val codes by rememberUpdatedState(onCodes)
    val view = remember { PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
    var camera by remember { mutableStateOf<Camera?>(null) }
    DisposableEffect(owner) {
        val worker = Executors.newSingleThreadExecutor()
        val scanner = BarcodeScanning.getClient(Eyes.SHOP_CODES)
        var provider: ProcessCameraProvider? = null
        var gone = false
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (gone) return@addListener
            val analysis = frames()
            analysis.setAnalyzer(worker) { frame ->
                val image = frame.image
                if (image == null) { frame.close(); return@setAnalyzer }
                val turn = frame.imageInfo.rotationDegrees
                val sideways = turn % 180 != 0
                val width = if (sideways) frame.height else frame.width
                val height = if (sideways) frame.width else frame.height
                scanner.process(InputImage.fromMediaImage(image, turn))
                    .addOnSuccessListener { found ->
                        val seen = found.mapNotNull { c -> c.rawValue?.let { Code(it, c.boundingBox.box()) } }
                        if (seen.isNotEmpty() && !gone) codes(seen, width, height, frame::photo)
                    }
                    .addOnCompleteListener { frame.close() }
            }
            try {
                val p = future.get()
                provider = p
                p.unbindAll()
                val preview = Preview.Builder().build().apply { surfaceProvider = view.surfaceProvider }
                camera = p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis, shutter.capture).also { onLight(it.cameraInfo.hasFlashUnit()) }
            } catch (_: Exception) {
                onFailed()
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose {
            gone = true
            provider?.unbindAll()
            scanner.close()
            worker.shutdown()
            camera = null
        }
    }
    LaunchedEffect(light, camera) { camera?.cameraControl?.enableTorch(light) }
    AndroidView({ view }, modifier)
}
