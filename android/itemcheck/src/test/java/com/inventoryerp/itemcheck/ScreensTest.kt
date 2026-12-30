package com.inventoryerp.itemcheck

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.inventoryerp.itemcheck.core.Box
import com.inventoryerp.itemcheck.core.Check
import com.inventoryerp.itemcheck.core.Code
import com.inventoryerp.itemcheck.core.Item
import com.inventoryerp.itemcheck.core.Kind
import com.inventoryerp.itemcheck.core.Model
import com.inventoryerp.itemcheck.core.Picture
import com.inventoryerp.itemcheck.core.Print
import com.inventoryerp.itemcheck.core.Square
import com.inventoryerp.itemcheck.core.Verdict
import com.inventoryerp.itemcheck.data.Shop
import com.inventoryerp.itemcheck.data.Side
import com.inventoryerp.itemcheck.eyes.Look
import com.inventoryerp.itemcheck.eyes.Reading
import com.inventoryerp.itemcheck.eyes.Sight
import com.inventoryerp.itemcheck.ui.ItemCheckTheme
import com.inventoryerp.itemcheck.ui.Lens
import com.inventoryerp.itemcheck.ui.Screens
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The camera of the tests: shows nothing, gives the photo it was told to and reads the barcode it is told to. */
private class TestLens : Lens {
    var photo: Bitmap? = null
    var open = false
    /** A camera that takes its time, or never answers. */
    var slow: CompletableDeferred<Unit>? = null
    private var tell: (Beep) -> Unit = {}
    fun scan(code: String) = photo.let { seen -> tell(Beep(code, 0, emptyList()) { seen }) }
    override suspend fun take(): Bitmap? { slow?.await(); return photo }

    @Composable
    override fun View(modifier: Modifier, open: Boolean, onBeep: (Beep) -> Unit) {
        SideEffect { this.open = open; tell = onBeep }
        Text("camera", modifier)
    }
}

/** Between the red item and the blue one: clearly nearer to the red one, or hardly. */
private val RATHER_RED = floatArrayOf(0.78f, 0f, 0.626f)
private val HARDLY_RED = floatArrayOf(0.72f, 0f, 0.694f)

/** Eyes that know an item by its colour: the look is the average colour, and red things have words on them. */
private class TestSight : Sight {
    /** What it sees through a haze instead of the photo; words cannot be read then. */
    var haze: FloatArray? = null
    var slow: CompletableDeferred<Unit>? = null
    override suspend fun read(photo: Bitmap, codes: List<Code>?): Reading {
        slow?.await()
        val c = photo.getPixel(photo.width / 2, photo.height / 2)
        return Reading(if (Color.red(c) > 200 && haze == null) listOf(Print("Glen Example 750 ml", Box(0, 0, 9, 9))) else emptyList(), emptyList())
    }

    override fun looks(model: Model, picture: Picture, teaching: Boolean): List<FloatArray> =
        listOf(Look.unit(haze ?: picture.input(Square(0, 0, picture.width), 1, FloatArray(3), FloatArray(3) { 1f })))

    override fun wake(model: Model) = Unit
}

/** The owner's way through the trial: list, photos, scans, result. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreensTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val folder = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lens = TestLens()
    private val sight = TestSight()
    private lateinit var bench: Bench

    private fun photo(color: Int) = Bitmap.createBitmap(60, 80, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    private val red = photo(Color.rgb(230, 20, 20))
    private val blue = photo(Color.rgb(20, 20, 230))

    @Before
    fun open() {
        bench = Bench(Shop(folder.root), sight, scope, patience = 1_500)
        runBlocking { bench.open() }
    }

    @After
    fun close() = scope.cancel()

    private fun show() = compose.setContent { ItemCheckTheme { Screens(bench, lens) } }
    /** Between two looks the screen gets the chance to change. */
    private fun until(what: () -> Boolean) = compose.waitUntil(10_000) { compose.waitForIdle(); what() }
    private fun wait(text: String) = until { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    private fun tap(text: String) { wait(text); compose.onNodeWithText(text).performScrollTo().performClick() }
    private fun press(text: String) { wait(text); compose.onNodeWithText(text).performClick() }
    private fun scan(code: String, photo: Bitmap?) {
        until { lens.open }
        lens.photo = photo
        compose.runOnUiThread { lens.scan(code) }
    }
    private fun checks(): List<Check> = bench.shop.checks.value.filter { !it.removed }

    @Test
    fun theWholeTrial() {
        runBlocking { bench.shop.open(listOf(Item("W", "Glen Example 750 ml", "40"), Item("D", "Clear Water 500 ml", "0.5", listOf("601")))) }
        show()
        wait("2 items")
        compose.onNodeWithText("3. Test").assertIsNotEnabled()

        // The whisky has no barcode in the list: scanned, chosen, linked, then eight photos
        tap("2. Take photos")
        scan("600", red)
        wait("Barcode 600 is new.")
        press("Glen Example 750 ml")
        for (side in Side.entries.drop(1)) { wait(side.ask); press("Take photo") }
        wait("All 8 photos are taken")
        assertEquals("W", bench.shop.byCode("600")?.id)
        // The water's barcode is known: no question
        press("Next item")
        // Its label is still in view: that must not open it again
        scan("600", red)
        wait("Scan the item's own barcode")
        scan("601", blue)
        for (side in Side.entries.drop(1)) { wait(side.ask); press("Take photo") }
        wait("All 8 photos are taken")
        assertEquals(16, bench.shop.shots.value.size)
        press("Back")
        press("Back")

        // A normal scan
        wait("2 of 2 items have their photos")
        compose.onNodeWithText("3. Test").assertIsEnabled()
        tap("3. Test")
        press("Normal scans: 0 of 200")
        scan("600", red)
        wait("Fits: Glen Example 750 ml")
        wait("Scan the next item.")
        wait("Normal scans: 1 of 200")
        assertEquals(Verdict.FITS, checks().single().answer(Model.MOBILE)?.verdict)
        // The same with the other item
        scan("601", blue)
        wait("Fits: Clear Water 500 ml")
        wait("Normal scans: 2 of 200")
        press("Back")

        // The water's barcode on the whisky
        press("Swapped labels: 0 of 60")
        scan("601", red)
        wait("Does not fit")
        wait("Barcode: Clear Water 500 ml. This looks like Glen Example 750 ml.")
        wait("What is it really?")
        assertTrue(!lens.open)
        press("Glen Example 750 ml")
        wait("Scan the next item.")
        until { checks().last().truth == "W" }
        press("Back")
        press("Back")

        tap("4. Result")
        wait("Not enough scans yet")
        wait("1 of 1")
        tap("Check my photos")
        wait("Every photo looks like its own item")
    }

    @Test
    fun whatDoesNotCount() {
        taught()
        show()
        tap("3. Test")
        press("Normal scans: 0 of 200")
        scan("999", red)
        wait("Barcode 999 belongs to no item yet")
        scan("600", null)
        wait("The camera gave no photo")
        // Scanned by mistake: taken back, but still in the file
        scan("601", red)
        wait("This counts as a false alarm.")
        tap("Take this scan back")
        wait("Scan items as they are")
        wait("Normal scans: 0 of 200")
        assertEquals(listOf(true), bench.shop.checks.value.map { it.removed })
    }

    @Test
    fun anUnclearScanAsksForTheFrontOnce() {
        taught()
        show()
        tap("3. Test")
        press("Swapped labels: 0 of 60")
        sight.haze = RATHER_RED
        scan("601", red)
        wait("Show the front of the item")
        sight.haze = null
        press("Take photo")
        wait("Does not fit")
        wait("What is it really?")
        val check = checks().single()
        assertEquals(listOf(Verdict.UNCLEAR, Verdict.DIFFERENT), check.glances.map { it.answers.getValue(Model.DINO).verdict })
        assertEquals(Kind.SWAP, check.kind)
        // What was read stays with the scan, so that another rule can judge it later
        assertEquals(listOf(emptyList<String>(), listOf("Glen Example 750 ml")), check.glances.map { g -> g.prints.map { it.text } })
        tap("Skip")
        // The front does not help either: there is no third question
        sight.haze = RATHER_RED
        scan("601", red)
        wait("Show the front of the item")
        press("Take photo")
        wait("Unclear: Clear Water 500 ml")
    }

    @Test
    fun aClearLookIsAnsweredBeforeTheWordsAreRead() {
        taught()
        show()
        tap("3. Test")
        press("Normal scans: 0 of 200")
        sight.slow = CompletableDeferred()
        scan("600", red)
        wait("Fits: Glen Example 750 ml")
        // It counts, and the next one may come, only when everything is written down
        assertTrue(!lens.open && checks().isEmpty())
        sight.slow!!.complete(Unit)
        wait("Scan the next item.")
        assertTrue(checks().single().let { c -> c.answer(Model.MOBILE)!!.atOnce && c.glances.single().prints.isNotEmpty() })
    }

    @Test
    fun leavingThePageInTheMiddleOfAScanLosesNothing() {
        taught()
        show()
        tap("3. Test")
        press("Normal scans: 0 of 200")
        sight.slow = CompletableDeferred()
        // Not clear enough to be answered before the words are read
        sight.haze = HARDLY_RED
        scan("600", red)
        wait("Looking")
        press("Back")
        press("Swapped labels: 0 of 60")
        // The new page waits until the scan before is done, and then starts empty
        wait("One moment")
        sight.slow!!.complete(Unit)
        wait("Tape the barcode of a cheap item")
        assertEquals(Kind.NORMAL to Verdict.FITS, checks().single().let { it.kind to it.answer(Model.DINO)?.verdict })
        press("Back")
        wait("Normal scans: 1 of 200")
    }

    @Test
    fun aCameraThatNeverAnswersDoesNotStopTheApp() {
        taught()
        show()
        tap("3. Test")
        press("Normal scans: 0 of 200")
        sight.haze = RATHER_RED
        scan("601", blue)
        wait("Show the front of the item")
        lens.slow = CompletableDeferred()
        press("Take photo")
        wait("Looking")
        // It gives up and asks again
        wait("Show the front of the item")
        assertEquals(1, checks().single().glances.size)
        lens.slow = null
        sight.haze = null
        press("Take photo")
        wait("Fits: Clear Water 500 ml")
    }

    @Test
    fun anItemByHand() {
        show()
        tap("1. Item list")
        press("Add an item")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNode(hasSetTextAction() and hasText("Name with size", substring = true)).performTextInput("Rum 1 L")
        press("Save")
        // The list again: the name alone also stands in the field
        wait("no barcode yet")
        assertEquals("Rum 1 L", bench.shop.items.value.single().name)
    }

    /** Both items with their photos, without going through the screens. */
    private fun taught() = runBlocking {
        bench.shop.open(listOf(Item("W", "Glen Example 750 ml", "40", listOf("600")), Item("D", "Clear Water 500 ml", "0.5", listOf("601"))))
        for (s in Side.entries) { bench.teach("W", s, red); bench.teach("D", s, blue) }
        bench.ready()
        Unit
    }
}
