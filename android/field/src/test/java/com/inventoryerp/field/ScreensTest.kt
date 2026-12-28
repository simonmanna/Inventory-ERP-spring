package com.inventoryerp.field

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.inventoryerp.field.data.Api
import com.inventoryerp.field.data.FieldDatabase
import com.inventoryerp.field.data.Row
import com.inventoryerp.field.data.Vault
import com.inventoryerp.field.data.text
import com.inventoryerp.field.ui.Actions
import com.inventoryerp.field.ui.FieldTheme
import com.inventoryerp.field.ui.Screens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** An operator's day on the screens: sign in, measure a staircase, add skirting, answer the questions, send. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h891dp")
class ScreensTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val folder = TemporaryFolder()
    private val erp = FakeErp()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var db: FieldDatabase
    private lateinit var shop: Workshop

    @Before
    fun open() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), FieldDatabase::class.java).build()
        val vault = Vault(File(folder.root, "key"), File(folder.root, "photos"), TestWrap()).also { it.open(false) }
        shop = Workshop(db, vault, Api(), TestClocks(), "Test")
        shop.phone.load()
    }

    @After
    fun close() {
        runBlocking { shop.sync.close() }
        db.close()
        erp.web.shutdown()
    }

    private fun wait(text: String) = compose.waitUntil(10_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    private fun tap(text: String) { wait(text); compose.onNodeWithText(text).performClick() }
    private fun type(label: String, text: String) = compose.onNode(hasSetTextAction() and hasText(label)).performTextInput(text)
    private fun keys(s: String) = s.forEach { compose.onNodeWithTag("key$it").performClick() }
    private fun next() = compose.onNodeWithTag("next").performClick()
    private fun jobs() = runBlocking { shop.dao.allJobs() }

    @Test
    fun day() {
        erp.lists = """{"stones":[{"id":"p1","name":"Royal Red"}],"customers":[{"id":"c1","name":"Known Customer","phone":"0772 123 456"}]}"""
        compose.setContent {
            FieldTheme { Screens(Actions(shop, scope, {}, {}, { scope.launch { shop.sync.run() } }, {}), false) {} }
        }
        type("Address of the ERP", erp.url)
        type("Company code", "DEMO")
        type("Email", "a@demo.test")
        type("Password", "x")
        tap("Sign in")
        wait("Test Operator")
        compose.waitUntil(10_000) { shop.phone.mayMeasure() && shop.phone.state.value.customers.isNotEmpty() }
        tap("New job")
        wait("Customer name")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        // A known customer is found while typing, chosen, and given up again
        type("Customer name", "known")
        tap("Known Customer · 0772 123 456")
        wait("Change")
        compose.onNode(hasSetTextAction() and hasText("0772 123 456")).assertExists()
        tap("Change")
        type("Customer name", "Mrs Example")
        compose.onNodeWithText("Stone wanted: Not chosen").performScrollTo().performClick()
        tap("Royal Red")
        wait("Stone wanted: Royal Red")
        tap("Save")
        tap("Steps")
        wait("Length (m)")
        keys("1.87"); next(); keys("0.44"); next(); keys("5"); tap("Step"); next()
        wait("1.87 × 0.44 · 5")
        wait("1 size · 5 pcs")
        compose.waitUntil(10_000) { jobs()[0].job.groups[0].rows.size == 1 }
        assertEquals("Step", jobs()[0].job.groups[0].rows[0].label)
        compose.onNodeWithText("Riser").assertExists()
        compose.onNodeWithText("Semi circle").assertDoesNotExist()
        // The width stays; a row without a count is marked, not taken as counted
        keys("2.2"); next(); next(); next()
        wait("2.2 × 0.44 · 1?")
        // The longer side second: kept as measured, and asked about
        keys("1"); next(); keys("1.93"); next(); keys("1"); next()
        wait("Which side is the length?")
        compose.onAllNodesWithText("1.93")[0].performClick() // [1] is the width carried over, below
        compose.waitUntil(10_000) { jobs()[0].job.groups[0].rows.last().runSide == "b" }
        assertEquals("1" to "1.93", jobs()[0].job.groups[0].rows.last().let { it.sideA to it.sideB })

        // From the job, on the card of the steps
        tap("Back")
        tap("+ Add skirting")
        wait("Skirting: 3 sizes · 7 pcs")
        tap("Add skirting")
        compose.waitUntil(10_000) { jobs()[0].job.groups.size == 2 }
        assertEquals(listOf("1.87", "2.2", "1.93"), jobs()[0].job.groups[1].rows.map { it.sideA })
        tap("Back")
        wait("Confirm the pieces nobody counted")
        compose.onNodeWithText("Send to the office").assertIsNotEnabled()
        compose.onNodeWithText("+ Add skirting").assertDoesNotExist()
        // The details are one line until they are tapped
        compose.onNodeWithText("Stone wanted: Royal Red").assertDoesNotExist()
        compose.onNodeWithText("0772 123 456 · Royal Red").performClick()
        wait("Stone wanted: Royal Red")
        compose.onNodeWithText("Site", substring = true).assertDoesNotExist()
        // Each thing that is missing leads to where it is put right
        tap("Choose the thickness, or Not sure")
        tap("20 mm")
        tap("Save")
        compose.waitUntil(10_000) { jobs()[0].job.thickness == "20" }
        wait("Confirm the pieces nobody counted")
        compose.onNodeWithText("Choose the thickness, or Not sure").assertDoesNotExist()
        compose.onNodeWithText("All counts are right").assertIsNotDisplayed()
        tap("Confirm the pieces nobody counted")
        compose.onNodeWithText("All counts are right").assertIsDisplayed()
        compose.onNodeWithText("All counts are right").performClick()
        compose.waitUntil(10_000) { jobs()[0].job.groups.all { g -> g.rows.none { it.guessed } } }
        assertEquals(Row.CONFIRMED, jobs()[0].job.groups[0].rows[1].source)
        // The step 1 × 1.93 is far wider than the others
        wait("The width is unlike the others.")
        compose.onNodeWithText("It is right").performScrollTo().performClick()
        compose.waitUntil(10_000) { jobs()[0].job.missing().isEmpty() }
        // The list reaches the screen a moment after it is saved
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Send to the office") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Send to the office").performClick()
        wait("Sent")
        assertEquals("submitted", erp.sheets.values.single().status)
        assertEquals("p1", erp.sheets.values.single().created.text("stoneProductId"))
        assertNull(erp.sheets.values.single().created["partnerId"])
        assertNull(jobs().single().problem)
        wait("Mrs Example")
        compose.onNodeWithText("Mrs Example").assertIsDisplayed()
        assertTrue(runBlocking { shop.dao.unsent() }.isEmpty())

        // Sales asks; the operator answers in words
        val id = erp.sheets.keys.single()
        erp.officeAsks(id, "Row 1 looks short")
        tap("Refresh")
        tap("Question")
        wait("Question from Seller")
        wait("Row 1 looks short")
        wait("write an answer")
        compose.onNode(hasSetTextAction() and hasText("Answer")).performScrollTo().performTextInput("Measured twice")
        compose.waitUntil(10_000) { jobs()[0].job.answer == "Measured twice" }
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Send to the office") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Send to the office").performClick()
        compose.waitUntil(10_000) { erp.sheets[id]!!.answer == "Measured twice" }

        // The operator finds a mistake of their own in the job already sent
        tap("Sent")
        tap("Correct the measurements")
        type("What was wrong?", "Forgot the riser")
        tap("Correct the measurements")
        compose.waitUntil(10_000) { erp.sheets[id]!!.reason == "Forgot the riser" }
        wait("Add a group")
        assertTrue(jobs().single().open)
    }
}
