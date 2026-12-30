package com.inventoryerp.itemcheck.eyes

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Rect
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.inventoryerp.itemcheck.core.Box
import com.inventoryerp.itemcheck.core.Code
import com.inventoryerp.itemcheck.core.Model
import com.inventoryerp.itemcheck.core.Picture
import com.inventoryerp.itemcheck.core.Print
import com.inventoryerp.itemcheck.core.Square
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import java.io.Closeable
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The words and the barcodes on a photo. */
class Reading(val prints: List<Print>, val codes: List<Code>)

/** What the app needs from its eyes. */
interface Sight {
    /** The words and barcodes on a photo. [codes] when they are known already: looking for them again would only cost time. */
    suspend fun read(photo: Bitmap, codes: List<Code>? = null): Reading

    /** The rows of numbers for a photo the app is taught with, or for one it has to judge. */
    fun looks(model: Model, picture: Picture, teaching: Boolean): List<FloatArray>

    /** Loads a model before it is needed: the first use would otherwise wait for it. */
    fun wake(model: Model)
}

/** Everything that looks at a photo. It all runs on the phone; the app has no right to use the internet. */
class Eyes(context: Context) : Sight, Closeable {
    private val assets = context.applicationContext.assets
    private val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
    private val reader = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val scanner = BarcodeScanning.getClient(SHOP_CODES)
    private val looks = Model.entries.associateWith { m -> lazy { Look(assets.open(m.file).use { it.readBytes() }, m, threads) } }

    override fun wake(model: Model) { looks.getValue(model).value }

    override suspend fun read(photo: Bitmap, codes: List<Code>?): Reading = coroutineScope {
        val image = InputImage.fromBitmap(photo, 0)
        val found = async { codes ?: scanner.process(image).await().mapNotNull { c -> c.rawValue?.let { Code(it, c.boundingBox.box()) } } }
        val prints = reader.process(image).await().textBlocks.flatMap { b -> b.lines.map { Print(it.text, it.boundingBox.box()) } }
        Reading(prints, found.await())
    }

    override fun looks(model: Model, picture: Picture, teaching: Boolean): List<FloatArray> =
        (listOf(picture.whole()) + (if (teaching) TAUGHT else JUDGED).map(picture::middle)).map { look(model, picture, it) }

    fun look(model: Model, picture: Picture, cut: Square): FloatArray = looks.getValue(model).value.of(picture, cut)

    override fun close() {
        reader.close()
        scanner.close()
        looks.values.forEach { if (it.isInitialized()) it.value.close() }
    }

    companion object {
        /**
         * The squares that are looked at besides the whole photo, as shares of its shorter side. A photo the app is taught with is looked at
         * once more from nearer, so that it does not matter how far away the phone is held at the scan.
         */
        private val TAUGHT = listOf(1f, 0.7f)
        private val JUDGED = listOf(1f)

        /** The kinds of code a shop's labels carry, as in the POS app. */
        val SHOP_CODES: BarcodeScannerOptions = BarcodeScannerOptions.Builder().setBarcodeFormats(
            Barcode.FORMAT_EAN_13, Barcode.FORMAT_EAN_8, Barcode.FORMAT_UPC_A, Barcode.FORMAT_UPC_E, Barcode.FORMAT_CODE_128,
            Barcode.FORMAT_CODE_39, Barcode.FORMAT_CODE_93, Barcode.FORMAT_ITF, Barcode.FORMAT_CODABAR, Barcode.FORMAT_QR_CODE,
        ).build()
    }
}

internal fun Rect?.box() = if (this == null) Box(0, 0, 0, 0) else Box(left, top, right, bottom)

private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { c ->
    addOnCompleteListener(Runnable::run) {
        if (it.isSuccessful) c.resume(it.result) else c.resumeWithException(it.exception ?: CancellationException("cancelled"))
    }
}

object Photos {
    /** Long enough that print of 3 mm on a bottle can be read, short enough to be quick. */
    const val LONGEST = 2000
    private const val KEPT = 1600

    /** A photo from its file, upright and at most [longest] pixels long. */
    fun upright(jpeg: ByteArray, degrees: Int, longest: Int = LONGEST): Bitmap? {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, size)
        var skip = 1
        while (maxOf(size.outWidth, size.outHeight) / (skip * 2) >= longest) skip *= 2
        return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = skip })?.let { upright(it, degrees, longest) }
    }

    /** A picture of the camera, the same way. */
    fun upright(raw: Bitmap, degrees: Int, longest: Int = LONGEST): Bitmap {
        val scale = minOf(1f, longest / maxOf(raw.width, raw.height).toFloat())
        if (scale == 1f && degrees % 360 == 0) return raw
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postScale(scale, scale); postRotate(degrees.toFloat()) }, true)
    }

    /** As it is kept: small enough for hundreds of them, still good enough to read. */
    fun jpeg(photo: Bitmap): ByteArray {
        val scale = minOf(1f, KEPT / maxOf(photo.width, photo.height).toFloat())
        val small = if (scale == 1f) photo else Bitmap.createScaledBitmap(photo, (photo.width * scale).toInt(), (photo.height * scale).toInt(), true)
        return ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 82, it) }.toByteArray()
    }

    fun picture(photo: Bitmap): Picture {
        val pixels = IntArray(photo.width * photo.height)
        photo.getPixels(pixels, 0, photo.width, 0, 0, photo.width, photo.height)
        return Picture(photo.width, photo.height, pixels)
    }
}
