package com.inventoryerp.itemcheck

import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.inventoryerp.itemcheck.core.Item
import com.inventoryerp.itemcheck.core.Kind
import com.inventoryerp.itemcheck.core.Model
import com.inventoryerp.itemcheck.core.Verdict
import com.inventoryerp.itemcheck.data.Shop
import com.inventoryerp.itemcheck.data.Side
import com.inventoryerp.itemcheck.eyes.Eyes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** The real label reader, barcode reader and models on an emulated phone, with drawn bottles in front of them. */
@RunWith(AndroidJUnit4::class)
class WholeCheckTest {
    private class Bottle(val item: Item, val glass: Int, val label: Int, val ink: Int, val name: List<String>, val small: List<String>)

    private val bottles = listOf(
        Bottle(Item("WH", "Glen Sample Whisky 750 ml", "40", listOf(ean("200000000101"))), 0xFF7A3E12.toInt(), 0xFF1B1B1B.toInt(), 0xFFE8C66A.toInt(), listOf("GLEN", "SAMPLE"), listOf("Blended Scotch Whisky", "Aged 12 years in oak casks", "Distilled and bottled in Scotland")),
        Bottle(Item("WA", "Clearbrook Water 500 ml", "0.5", listOf(ean("200000000202"))), 0xFFCFE8F7.toInt(), 0xFFFFFFFF.toInt(), 0xFF1D5FA8.toInt(), listOf("CLEAR", "BROOK"), listOf("Natural mineral water", "Bottled at the spring", "Keep cool and dry")),
        Bottle(Item("GI", "Juniper Lane Gin 750 ml", "12", listOf(ean("200000000303"))), 0xFF2E6B4F.toInt(), 0xFFF3EBD3.toInt(), 0xFF5B1A2E.toInt(), listOf("JUNIPER", "LANE"), listOf("London dry gin", "Eleven botanicals", "Small batch copper still")),
        Bottle(Item("BE", "Harbour Lager 330 ml", "1.2", listOf(ean("200000000404"))), 0xFF4B2A0B.toInt(), 0xFFC62828.toInt(), 0xFFFFFFFF.toInt(), listOf("HARBOUR", "LAGER"), listOf("Premium beer", "Barley malt, hops, yeast", "Please recycle")),
    )

    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(app.cacheDir, "whole-check").apply { deleteRecursively(); mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val eyes = Eyes(app)
    private lateinit var bench: Bench

    @Before
    fun teach() = runBlocking {
        bench = Bench(Shop(dir), eyes, scope)
        bench.open()
        bench.shop.open(bottles.map { it.item })
        for (b in bottles) for (s in Side.entries) bench.teach(b.item.id, s, draw(b, s.ordinal, front = s in setOf(Side.FRONT, Side.NAME, Side.HELD)))
        bench.ready()
        Unit
    }

    @After
    fun close() { scope.cancel(); eyes.close(); dir.deleteRecursively() }

    private fun scan(kind: Kind, code: String, photo: Bitmap): Step = runBlocking {
        bench.begin().join()
        val codes = eyes.read(photo).codes
        assertEquals(listOf(code), codes.map { it.value })
        bench.scanned(kind, Beep(code, SystemClock.elapsedRealtime(), codes) { photo })!!.join()
        if (bench.step.value is Step.ShowFront) bench.front { photo }.join()
        bench.step.value
    }

    @Test
    fun aBarcodeIsHeldAgainstTheItem() {
        // What the readers make of one photo
        val seen = runBlocking { eyes.read(draw(bottles[0], 11, front = false)) }
        assertEquals(bottles[0].item.codes, seen.codes.map { it.value })
        assertTrue(seen.prints.joinToString { it.text }, seen.prints.any { "Scotland" in it.text })

        for ((n, b) in bottles.withIndex()) {
            // Its own barcode, in a light and at a distance the app has not seen
            val own = scan(Kind.NORMAL, b.item.codes[0], draw(b, 20 + n, front = false)) as Step.Done
            for (m in Model.entries) assertEquals("${b.item.name}, ${m.label}: ${own.check.answer(m)}", Verdict.FITS, own.check.answer(m)?.verdict)
        }
        // The water's barcode, with the water's name printed on the sticker, on each of the dearer ones
        val water = bottles[1]
        for ((n, b) in bottles.withIndex()) if (b !== water) {
            val swap = scan(Kind.SWAP, water.item.codes[0], draw(b, 30 + n, front = false, sticker = water)) as Step.Done
            for (m in Model.entries) {
                val a = swap.check.answer(m)
                assertEquals("${b.item.name}, ${m.label}: $a", Verdict.DIFFERENT, a?.verdict)
                assertEquals(b.item.id, a?.best?.first()?.item)
            }
        }
        val waits = bench.shop.checks.value.map { c -> Model.entries.associateWith { c.glances.first().waited(it) } }
        Log.i("ItemCheck", "From beep to answer, in milliseconds: $waits")
        assertEquals(emptyList<Any>(), runBlocking { bench.doubts() })
    }

    @Test
    fun theAppCannotUseTheInternet() {
        val rights = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty().toList()
        assertFalse(rights.toString(), "android.permission.INTERNET" in rights || "android.permission.ACCESS_NETWORK_STATE" in rights)
    }

    // ---- drawn bottles: each [take] has another distance, tilt, light and counter

    private fun draw(b: Bottle, take: Int, front: Boolean, sticker: Bottle? = null): Bitmap {
        val r = java.util.Random(take * 31L + b.item.id.hashCode())
        val photo = Bitmap.createBitmap(1500, 2000, Bitmap.Config.ARGB_8888)
        val c = Canvas(photo)
        val bright = 0.75f + r.nextFloat() * 0.25f
        fun lit(color: Int) = Color.rgb((Color.red(color) * bright).toInt(), (Color.green(color) * bright).toInt(), (Color.blue(color) * bright).toInt())
        c.drawColor(lit(Color.rgb(150 + r.nextInt(60), 140 + r.nextInt(60), 130 + r.nextInt(60))))
        val near = 0.95f + r.nextFloat() * 0.25f
        c.translate(750f + r.nextInt(60) - 30, 1000f + r.nextInt(60) - 30)
        c.rotate(r.nextFloat() * 8 - 4)
        c.scale(near, near)
        val glass = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = LinearGradient(-430f, 0f, 430f, 0f, intArrayOf(lit(b.glass), Color.WHITE, lit(b.glass), Color.BLACK), floatArrayOf(0f, 0.12f, 0.3f, 1.3f), Shader.TileMode.CLAMP) }
        c.drawRoundRect(RectF(-430f, -900f, 430f, 1100f), 60f, 60f, glass)
        c.drawRect(-380f, -560f, 380f, 620f, Paint().apply { color = lit(b.label) })
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = lit(b.ink); textAlign = Paint.Align.CENTER; typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD) }
        if (front) {
            ink.textSize = 150f
            b.name.forEachIndexed { i, w -> c.drawText(w, 0f, -230f + i * 190, ink) }
            ink.textSize = 52f
            c.drawText(b.small[0], 0f, 260f, ink)
            c.drawText(b.item.name.takeLast(6), 0f, 480f, ink)
        } else {
            ink.textSize = 70f
            c.drawText(b.name.joinToString(" "), 0f, -440f, ink)
            ink.textSize = 46f
            b.small.forEachIndexed { i, w -> c.drawText(w, 0f, -340f + i * 66, ink) }
            bars(c, b.item.codes[0], -190f, 200f)
        }
        if (sticker != null) {
            c.drawRect(-270f, 60f, 270f, 520f, Paint().apply { color = Color.WHITE })
            val black = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 40f; textAlign = Paint.Align.CENTER }
            c.drawText(sticker.item.name, 0f, 130f, black)
            c.drawText("${sticker.item.price} USD", 0f, 490f, black)
            bars(c, sticker.item.codes[0], -190f, 170f)
        }
        return photo
    }

    /** An EAN-13 barcode, 380 wide and 230 high with its quiet edge. */
    private fun bars(c: Canvas, code: String, x: Float, y: Float) {
        val left = listOf("0001101", "0011001", "0010011", "0111101", "0100011", "0110001", "0101111", "0111011", "0110111", "0001011")
        val sets = listOf("LLLLLL", "LLGLGG", "LLGGLG", "LLGGGL", "LGLLGG", "LGGLLG", "LGGGLL", "LGLGLG", "LGLGGL", "LGGLGL")[code[0] - '0']
        fun right(d: Char) = left[d - '0'].map { if (it == '0') '1' else '0' }.joinToString("")
        val row = "101" + (1..6).joinToString("") { i -> if (sets[i - 1] == 'L') left[code[i] - '0'] else right(code[i]).reversed() } + "01010" + (7..12).joinToString("") { right(code[it]) } + "101"
        c.drawRect(x, y, x + 380, y + 230, Paint().apply { color = Color.WHITE })
        val black = Paint().apply { color = Color.BLACK }
        row.forEachIndexed { i, bit -> if (bit == '1') c.drawRect(x + 47 + i * 3f, y + 20, x + 50 + i * 3f, y + 210, black) }
    }

    /** Twelve digits and the check digit. */
    private fun ean(twelve: String): String = twelve + (10 - twelve.mapIndexed { i, d -> (d - '0') * if (i % 2 == 0) 1 else 3 }.sum() % 10) % 10
}
