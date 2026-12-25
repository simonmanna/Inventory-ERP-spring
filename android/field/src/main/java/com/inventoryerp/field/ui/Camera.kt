package com.inventoryerp.field.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.inventoryerp.field.R
import java.io.ByteArrayOutputStream

object Pictures {
    private const val SIDE = 1600

    /** Upright, at most 1600 pixels, and encoded anew: no place, time or phone details go along. */
    fun ready(photo: Bitmap, degrees: Int): ByteArray {
        val scale = minOf(1f, SIDE / maxOf(photo.width, photo.height).toFloat())
        val m = Matrix().apply { postScale(scale, scale); postRotate(degrees.toFloat()) }
        val out = ByteArrayOutputStream()
        Bitmap.createBitmap(photo, 0, 0, photo.width, photo.height, m, true).compress(Bitmap.CompressFormat.JPEG, 80, out)
        return out.toByteArray()
    }

    fun thumb(jpeg: ByteArray): Bitmap? = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = 4 })
}

/** Takes the photo inside the app and only in memory, so that it never reaches the gallery. */
@Composable
fun CameraScreen(back: () -> Unit, taken: (ByteArray) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var allowed by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it }
    LaunchedEffect(Unit) { if (!allowed) ask.launch(Manifest.permission.CAMERA) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(R.string.take_photo), back)
        if (!allowed) {
            Note(stringResource(R.string.camera_needed), modifier = Modifier.padding(16.dp))
            return@Column
        }
        val capture = remember { ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build() }
        val view = remember { PreviewView(context) }
        DisposableEffect(owner) {
            var provider: ProcessCameraProvider? = null
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener({
                try {
                    provider = future.get().also {
                        it.unbindAll()
                        it.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, Preview.Builder().build().apply { surfaceProvider = view.surfaceProvider }, capture)
                    }
                } catch (e: Exception) {
                    failed = true
                }
            }, ContextCompat.getMainExecutor(context))
            onDispose { provider?.unbindAll() }
        }
        AndroidView({ view }, Modifier.weight(1f).fillMaxWidth())
        if (failed) Note(stringResource(R.string.camera_failed), Tone.STOP, Modifier.padding(16.dp))
        Column(Modifier.padding(16.dp)) {
            BigButton(stringResource(if (busy) R.string.one_moment else R.string.take_photo), !busy) {
                busy = true
                capture.takePicture(ContextCompat.getMainExecutor(context), object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        val jpeg = image.use { runCatching { Pictures.ready(it.toBitmap(), it.imageInfo.rotationDegrees) }.getOrNull() }
                        busy = false
                        if (jpeg == null) failed = true else {
                            taken(jpeg)
                            back()
                        }
                    }

                    override fun onError(e: ImageCaptureException) {
                        busy = false
                        failed = true
                    }
                })
            }
        }
    }
}
