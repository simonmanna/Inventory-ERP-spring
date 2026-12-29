package com.inventoryerp.itemcheck.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.inventoryerp.itemcheck.Beep
import com.inventoryerp.itemcheck.camera.CameraView
import com.inventoryerp.itemcheck.camera.Shutter
import com.inventoryerp.itemcheck.core.Gate

/** The camera as the screens use it. The tests put a stand-in here. */
interface Lens {
    /** What the camera sees. While [open], a barcode that is newly shown goes to [onBeep]. */
    @Composable
    fun View(modifier: Modifier, open: Boolean, onBeep: (Beep) -> Unit)

    /** A photo of what the camera sees now, or null when the camera gave none. */
    suspend fun take(): Bitmap?
}

/** So many pixels the longer side of a picture needs for the print on a bottle to be read. */
private const val READABLE = 1200

/** The phone's own camera, with a beep when a barcode is read. */
class PhoneLens : Lens {
    @Volatile private var shutter: Shutter? = null

    override suspend fun take(): Bitmap? = shutter?.take()

    @Composable
    override fun View(modifier: Modifier, open: Boolean, onBeep: (Beep) -> Unit) {
        val context = LocalContext.current
        var allowed by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
        var failed by remember { mutableStateOf(false) }
        var light by remember { mutableStateOf(false) }
        var hasLight by remember { mutableStateOf(false) }
        val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it }
        LaunchedEffect(Unit) { if (!allowed) ask.launch(Manifest.permission.CAMERA) }
        Box(modifier, contentAlignment = Alignment.Center) {
            when {
                !allowed -> Note(Tone.LOOK, "The camera is needed", Modifier.padding(16.dp)) { SmallButton("Allow the camera") { ask.launch(Manifest.permission.CAMERA) } }
                failed -> Note(Tone.STOP, "The camera does not start", Modifier.padding(16.dp), "Close other apps that use the camera and open this page again.")
                else -> {
                    val own = remember { Shutter() }
                    val tone = remember { runCatching { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80) }.getOrNull() }
                    val gate = remember { Gate() }
                    val isOpen by rememberUpdatedState(open)
                    val tell by rememberUpdatedState(onBeep)
                    val screen = LocalView.current
                    DisposableEffect(Unit) {
                        shutter = own
                        screen.keepScreenOn = true
                        onDispose {
                            shutter = null
                            screen.keepScreenOn = false
                            own.close()
                            tone?.release()
                        }
                    }
                    CameraView(own, light, { hasLight = it }, { failed = true }, Modifier.fillMaxSize()) { codes, width, height, photo ->
                        val at = SystemClock.elapsedRealtime()
                        gate.pass(codes, width, height, at, isOpen)?.let {
                            runCatching { tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 120) }
                            // A photo taken now would come later and might show an empty counter, so the picture itself is used if it is good enough
                            val picture = photo()?.takeIf { p -> maxOf(p.width, p.height) >= READABLE }
                            tell(Beep(it, at, codes.takeIf { picture != null }) { picture ?: take() })
                        }
                    }
                    if (hasLight) SmallButton(if (light) "Light off" else "Light on", Modifier.align(Alignment.TopEnd).padding(12.dp)) { light = !light }
                }
            }
        }
    }
}
