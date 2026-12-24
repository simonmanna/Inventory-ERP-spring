package com.poscafe.pos.ui.screens

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.window.DialogProperties
import com.poscafe.pos.data.local.entity.CashRegisterEntity
import com.poscafe.pos.data.local.entity.LedgerAccountEntity
import com.poscafe.pos.data.repo.CashSessionRepository.CashContext
import com.poscafe.pos.data.repo.CashSessionRepository.CurrencyDrawer
import com.poscafe.pos.data.repo.CashSessionRepository.LocalXReport
import com.poscafe.pos.data.repo.CashSessionRepository.OpeningCount
import com.poscafe.pos.data.repo.CashSessionRepository.OpeningOptions
import com.poscafe.pos.data.repo.TillCurrencyEngine
import com.poscafe.pos.data.repo.TillCurrencyEngine.Currency
import com.poscafe.pos.data.repo.TillCurrencyEngine.Drawer
import com.poscafe.pos.data.repo.TillCurrencyEngine.Rate
import com.poscafe.pos.data.repo.TillCurrencyEngine.Till
import com.poscafe.pos.ui.components.Money
import com.poscafe.pos.ui.theme.PosTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.math.BigDecimal

/** Opening, cash in and out, and closing with drawers of other currencies (ADR-S106): what the cashier sees and what is sent on. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = android.app.Application::class, qualifiers = "w411dp-h2000dp-xxhdpi")
class CashDialogsTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun account(id: String, category: String?, balance: Double?, roles: String) =
        LedgerAccountEntity(id, id, id, category, if (category == null) "equity" else "asset", category != null, balance, roles)

    private val safe = account("Shop safe", "cash", 300_000.0, "float_source,pay_in,pay_out")
    private val usdSafe = account("USD safe", "cash", 100.0, "float_source:USD,pay_in:USD,pay_out:USD")
    private val owner = account("Owner", null, null, "pay_in,pay_out")

    private fun drawer(code: String, balance: String) = Drawer("reg", code, 2, "$code-drawer", BigDecimal(balance))
    private fun currency(code: String, buy: String, sell: String) =
        Currency(code, 2, emptyList(), true, Rate("$code-b", BigDecimal(buy), null), Rate("$code-s", BigDecimal(sell), null))

    private val till = Till(
        Currency("UGX", 0), listOf(currency("USD", "3900", "3950"), currency("SSP", "0.6", "0.62")),
        listOf(drawer("USD", "20"), drawer("SSP", "0")), 24,
    )

    @Before
    fun shillings() = Money.configure("UGX", 0)

    /** A dialog of the platform's own width with a text field never comes to rest in Robolectric; one of its own width does. */
    private val wide = DialogProperties(usePlatformDefaultWidth = false)

    private fun show(content: @Composable () -> Unit) {
        compose.setContent { PosTheme { content() } }
        compose.waitForIdle()
    }

    private fun shown(text: String) = compose.onAllNodesWithText(text).assertCountEquals(1)
    private fun gone(text: String) = compose.onAllNodesWithText(text).assertCountEquals(0)
    private fun button(text: String) = compose.onNode(hasClickAction() and !hasSetTextAction() and (hasText(text) or hasAnyDescendant(hasText(text))))
    private fun tap(text: String) = button(text).performScrollTo().performClick()
    private fun type(label: String, text: String) =
        compose.onNode(hasSetTextAction() and (hasText(label) or hasAnyDescendant(hasText(label)))).performScrollTo().performTextReplacement(text)
    private fun count(tag: String, text: String) = compose.onNodeWithTag(tag).performScrollTo().performTextReplacement(text)

    // ------------------------------------------------------------------ opening

    private data class Opened(val float: Double, val source: String?, val notes: String?, val others: List<OpeningCount>)

    private fun opening(): () -> Opened? {
        var opened: Opened? = null
        show {
            OpenSessionDialog(
                options = OpeningOptions(
                    registers = listOf(CashRegisterEntity("reg", "T1", "Till 1", defaultAccountId = "d")),
                    drawerBalance = mapOf("reg" to 50_000.0),
                    floatSources = listOf(safe),
                    otherDrawers = mapOf("reg" to till.drawers),
                    otherSources = mapOf("USD" to listOf(usdSafe), "SSP" to emptyList()),
                ),
                error = null,
                onOpen = { _, float, source, notes, others -> opened = Opened(float, source, notes, others) },
                onDismiss = {}, properties = wide,
            )
        }
        return { opened }
    }

    @Test
    fun `a shift opens with what every drawer holds, one tap`() {
        val opened = opening()
        shown("USD drawer holds (recorded)")
        shown("USD 20")
        shown("SSP drawer holds (recorded)")
        gone("Funding account in USD")
        button("Open session").assertIsEnabled().performClick()
        assertEquals(
            Opened(50_000.0, null, null, listOf(OpeningCount("USD", BigDecimal("20")), OpeningCount("SSP", BigDecimal("0")))),
            opened()!!.let { o -> o.copy(others = o.others.map { it.copy(amount = it.amount.stripTrailingZeros().let { a -> if (a.scale() < 0) a.setScale(0) else a }) }) },
        )
    }

    @Test
    fun `more dollars ask for the safe they came from and a reason, fewer are refused`() {
        val opened = opening()
        count("float-USD", "15")
        shown("The USD count is below what the drawer should hold. Record the removal in the back office before opening.")
        button("Open session").assertIsNotEnabled()
        count("float-USD", "50")
        shown("USD 30 is being added to the drawer — where did it come from?")
        gone("Funding account")
        button("Open session").assertIsNotEnabled()
        tap("USD safe")
        button("Open session").assertIsNotEnabled()
        type("Reason", "Float")
        button("Open session").assertIsEnabled().performClick()
        val o = opened()!!
        assertEquals("50 USD safe, Float", "${TillCurrencyEngine.input(o.others[0].amount)} ${o.others[0].sourceAccountId}, ${o.notes}")
        assertNull("the shillings were not added to", o.source)
        assertNull(o.others[1].sourceAccountId)
    }

    // ------------------------------------------------------------------ cash in and out

    @Test
    fun `cash in and out names the currency first, then only accounts that belong to it`() {
        var saved: String? = null
        show {
            MovementDialog(
                type = "pay_in",
                context = CashContext(
                    drawer = account("d", "cash", 50_000.0, "drawer"), floatSources = listOf(safe), payInAccounts = listOf(safe, owner),
                    payOutAccounts = listOf(safe, owner), shortOver = null, trackedTenders = emptyList(),
                    otherDrawers = till.drawers, accounts = listOf(safe, usdSafe, owner),
                ),
                error = null,
                onSave = { amount, reason, counterpart, pin, currency -> saved = "$amount $currency from $counterpart: $reason, $pin" },
                onDismiss = {}, properties = wide,
            )
        }
        shown("Shop safe")
        gone("USD safe")
        tap("Shop safe")
        tap("USD")
        gone("Shop safe")
        shown("USD safe")
        shown("Owner")
        type("Amount in USD", "10.555")
        type("Reason", "Change")
        button("Record").assertIsNotEnabled() // three decimals, and the account of the other currency is not kept
        type("Amount in USD", "10.5")
        button("Record").assertIsNotEnabled()
        tap("USD safe")
        button("Record").assertIsEnabled().performClick()
        assertEquals("10.5 USD from USD safe: Change, null", saved)
    }

    @Test
    fun `what is being recorded is not confirmed a second time`() {
        var busy by mutableStateOf(false)
        var saved = 0
        val context = CashContext(
            drawer = account("d", "cash", 50_000.0, "drawer"), floatSources = listOf(safe), payInAccounts = listOf(safe, owner),
            payOutAccounts = listOf(safe, owner), shortOver = null, trackedTenders = emptyList(),
            otherDrawers = emptyList(), accounts = listOf(safe, owner),
        )
        show {
            MovementDialog(
                "pay_in", context, null, onSave = { _, _, _, _, _ -> saved++; busy = true }, onDismiss = {}, properties = wide, busy = busy,
            )
        }
        type("Amount", "5000")
        type("Reason", "Change")
        tap("Shop safe")
        button("Record").assertIsEnabled().performClick()
        button("Record").assertIsNotEnabled().performClick()
        assertEquals(1, saved)
        busy = false // refused: the cashier corrects it and tries again
        button("Record").assertIsEnabled()
    }

    // ------------------------------------------------------------------ closing

    private val x = LocalXReport(
        salesCount = 3, salesTotal = 120_000.0, openingFloat = 50_000.0, expectedCash = 150_000.0,
        others = listOf(CurrencyDrawer("USD", BigDecimal("20"), sales = BigDecimal("30"), change = BigDecimal("4")), CurrencyDrawer("SSP", BigDecimal.ZERO)),
    )

    private fun closing(blind: Boolean): () -> CloseRequest? {
        var request: CloseRequest? = null
        show {
            CloseSessionDialog(
                x = x, trackedTenders = emptyList(), blocker = null, error = null, blind = blind, till = till,
                onClose = { request = it }, onDismiss = {}, properties = wide,
            )
        }
        return { request }
    }

    @Test
    fun `every drawer that moved is counted, and a small difference in dollars needs a reason only`() {
        val request = closing(blind = false)
        shown("Expected USD")
        shown("USD 46")
        type("Counted cash", "150000")
        button("Close session").assertIsNotEnabled() // the dollars are not counted yet; the empty drawer may stay out
        count("count-USD", "44")
        shown("USD variance")
        shown("USD -2")
        button("Close session").assertIsNotEnabled()
        gone("Manager PIN")
        type("Reason for the difference", "Lost")
        button("Close session").assertIsEnabled().performClick()
        val r = request()!!
        assertEquals("150000.0 Lost {USD=44} null", "${r.counted} ${r.varianceReason} ${r.others.mapValues { TillCurrencyEngine.input(it.value) }} ${r.managerPin}")
    }

    @Test
    fun `ten dollars short need the manager`() {
        val request = closing(blind = false)
        type("Counted cash", "150000")
        count("count-USD", "36")
        type("Reason for the difference", "Lost")
        shown("A manager (not you) must approve this close.")
        button("Close session").assertIsNotEnabled()
        type("Manager PIN", "4321")
        button("Close session").assertIsEnabled().performClick()
        assertEquals("4321", request()!!.managerPin)
    }

    @Test
    fun `a cashier who counts blind sees no figure and counts the empty drawer too`() {
        val request = closing(blind = true)
        listOf("Expected cash", "Expected USD", "USD 46", "USD variance").forEach { gone(it) }
        type("Counted cash", "150000")
        count("count-USD", "36")
        button("Close session").assertIsNotEnabled() // leaving the pounds out would tell that the drawer is empty
        count("count-SSP", "0")
        gone("Reason for the difference")
        button("Close session").assertIsEnabled().performClick()
        assertNull("asked first", request())
        shown("The count differs from what the system expects. Count again, or give the reason and close.")
        listOf("Expected USD", "USD variance", "USD 46", "USD -10").forEach { gone(it) }
        type("Reason for the difference", "Lost")
        type("Manager PIN", "4321")
        button("Close session").performClick()
        assertEquals(mapOf("USD" to "36", "SSP" to "0"), request()!!.others.mapValues { TillCurrencyEngine.input(it.value) })
    }

    @Test
    fun `a till without other currencies looks as before`() {
        show {
            CloseSessionDialog(
                x = x.copy(others = emptyList()), trackedTenders = emptyList(), blocker = null, error = null, blind = false,
                onClose = {}, onDismiss = {}, properties = wide,
            )
        }
        compose.onAllNodesWithTag("count-USD").assertCountEquals(0)
        type("Counted cash", "150000")
        button("Close session").assertIsEnabled()
    }
}
