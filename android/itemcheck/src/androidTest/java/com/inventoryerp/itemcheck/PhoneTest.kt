package com.inventoryerp.itemcheck

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.inventoryerp.itemcheck.camera.Shutter
import com.inventoryerp.itemcheck.camera.frames
import com.inventoryerp.itemcheck.camera.photo
import com.inventoryerp.itemcheck.eyes.Photos
import com.inventoryerp.itemcheck.ui.ItemCheckTheme
import com.inventoryerp.itemcheck.ui.PhoneLens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** The parts that only a phone has: the app as it starts, and the camera. */
@RunWith(AndroidJUnit4::class)
class PhoneTest {
    private val run = InstrumentationRegistry.getInstrumentation()
    private val app = run.targetContext

    @Test
    fun theAppOpens() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val end = SystemClock.elapsedRealtime() + 30_000
            fun shown(n: AccessibilityNodeInfo?): List<String> = if (n == null) emptyList() else listOfNotNull(n.text?.toString()) + (0 until n.childCount).flatMap { shown(n.getChild(it)) }
            while (shown(run.uiAutomation.rootInActiveWindow).none { "Item list" in it }) {
                assertTrue("Shown: ${shown(run.uiAutomation.rootInActiveWindow)}", SystemClock.elapsedRealtime() < end)
                Thread.sleep(200)
            }
        }
    }

    private fun camera() {
        assumeTrue("no camera", app.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY))
        run.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.CAMERA)
    }

    /** What is seen, in a few coloured squares. */
    private fun coarse(photo: Bitmap): IntArray = Bitmap.createScaledBitmap(photo, 12, 16, true).let { b -> IntArray(12 * 16).also { b.getPixels(it, 0, 12, 0, 0, 12, 16) } }
    private fun apart(a: IntArray, b: IntArray) = a.indices.sumOf { i -> listOf(16, 8, 0).sumOf { abs((a[i] shr it and 255) - (b[i] shr it and 255)) } } / (a.size * 3.0)

    @Test
    fun thePictureABarcodeIsReadInIsAsGoodAsAPhoto() {
        camera()
        val worker = Executors.newSingleThreadExecutor()
        val shutter = Shutter()
        val seen = AtomicReference<Bitmap>()
        ActivityScenario.launch(ComponentActivity::class.java).use { screen ->
            val provider = ProcessCameraProvider.getInstance(app).get()
            val frames = frames().apply { setAnalyzer(worker) { f -> f.photo()?.let(seen::set); f.close() } }
            screen.onActivity { provider.unbindAll(); provider.bindToLifecycle(it, CameraSelector.DEFAULT_BACK_CAMERA, frames, shutter.capture) }
            val photo = runBlocking<Bitmap?> { repeat(20) { withTimeoutOrNull(5_000) { shutter.take() }?.let { return@runBlocking it }; delay(500) }; null }
            assertNotNull("The camera gives no photo", photo)
            val frame = seen.get()
            assertNotNull("No running picture", frame)
            assertTrue("${frame.width} × ${frame.height}", frame.height > frame.width && frame.height <= 2000)
            // The same way up and in the same colours: turned round or with red and blue mixed up it would be further away
            val whole = coarse(photo!!)
            val right = apart(whole, coarse(frame))
            val turned = apart(whole, coarse(Photos.upright(frame, 180)))
            val mixed = apart(whole, coarse(frame).map { p -> p and 0xFF00 or (p shr 16 and 255) or (p and 255 shl 16) }.toIntArray())
            Log.i("ItemCheck", "Running picture ${frame.width} × ${frame.height}, photo ${photo.width} × ${photo.height}, apart $right, turned round $turned, red for blue $mixed")
            assertTrue("$right, turned round $turned, red for blue $mixed", right < turned / 2 && right < mixed / 2)
            screen.onActivity { provider.unbindAll() }
        }
        shutter.close()
        worker.shutdown()
    }

    @Test
    fun theCameraGivesUprightPhotosAndCanBeLeftAtAnyMoment() {
        camera()
        val lens = PhoneLens()
        var on by mutableStateOf(true)
        ActivityScenario.launch(ComponentActivity::class.java).use { screen ->
            screen.onActivity { it.setContent { ItemCheckTheme { if (on) lens.View(Modifier.fillMaxSize(), open = true) {} } } }
            suspend fun photo(): Bitmap? {
                repeat(20) { withTimeoutOrNull(5_000) { lens.take() }?.let { return it }; delay(500) }
                return null
            }
            runBlocking {
                repeat(3) {
                    val p = photo()
                    assertNotNull("The camera gives no photo", p)
                    assertTrue("${p!!.width} × ${p.height}", p.height > p.width && p.height in 1000..2000)
                }
                // The page is left while a photo is being taken: the answer comes, or nothing does, but the app goes on
                repeat(5) { n ->
                    val taking = CoroutineScope(Dispatchers.Default).async { withTimeoutOrNull(5_000) { lens.take() } }
                    delay(40L * n)
                    screen.onActivity { on = false }
                    taking.await()
                    assertEquals(null, lens.take())
                    screen.onActivity { on = true }
                    assertNotNull("The camera does not come back", photo())
                }
            }
        }
    }
}
