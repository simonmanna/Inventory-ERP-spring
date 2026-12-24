package com.poscafe.pos.ui.screens

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import com.poscafe.pos.data.local.entity.PaymentMethodEntity
import com.poscafe.pos.data.repo.PaymentDesk
import com.poscafe.pos.data.repo.SaleRepository
import com.poscafe.pos.data.repo.TillCurrencyEngine.CashRule
import com.poscafe.pos.data.repo.TillCurrencyEngine.ChangeLeg
import com.poscafe.pos.data.repo.TillCurrencyEngine.Currency
import com.poscafe.pos.data.repo.TillCurrencyEngine.Rate
import com.poscafe.pos.data.repo.TillCurrencyEngine
import com.poscafe.pos.data.repo.TillPayment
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
import java.time.Instant

/** The payment sheet with other currencies and cash in whole steps (ADR-S106): what the cashier sees, taps and sends. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = android.app.Application::class, qualifiers = "w411dp-h2000dp-xxhdpi")
class CheckoutSheetTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private data class Charged(val tenders: List<SaleRepository.Tender>, val tip: SaleRepository.Tip?, val change: List<ChangeLeg>)

    private var charged: Charged? = null
    private var desk by mutableStateOf(desk())

    private fun usd(buy: String = "3900", sell: String = "3950", id: String = "usd", since: Instant? = null) = Currency(
        "USD", 2, listOf(100, 50, 20, 10, 5, 1).map { BigDecimal(it) }, true,
        Rate("$id-buy", BigDecimal(buy), since), Rate("$id-sell", BigDecimal(sell), since),
    )

    private val ssp = Currency(
        "SSP", 2, listOf(1000, 500, 100, 50, 25, 20, 10, 5, 1).map { BigDecimal(it) }, true,
        Rate("ssp-buy", BigDecimal("0.6"), null), Rate("ssp-sell", BigDecimal("0.62"), null),
    )

    private fun desk(vararg currencies: Currency, holds: Map<String, BigDecimal>? = null) = PaymentDesk(
        terms = TillPayment.Terms("UGX", 0, CashRule(BigDecimal("100"), "nearest", false)),
        base = Currency("UGX", 0),
        cash = currencies.toList(), offered = currencies.toList(), change = currencies.toList(), holds = holds, rateOldAfterHours = 24,
    )

    private val tiles = listOf(
        PaymentMethodEntity("t-cash", "CASH", "Cash", "cash", null, null, false, false, 0),
        PaymentMethodEntity("t-mm", "MM", "Mobile money", "mobile_money", "wallet", "Wallet", false, true, 1),
        PaymentMethodEntity("t-usd", "USDB", "USD transfer", "bank", "usd-bank", "USD bank", false, true, 2, "USD"),
        PaymentMethodEntity("t-visa", "VISA", "Visa USD", "card", "usd-card", "USD card", false, true, 3, "USD"),
    )

    @Before
    fun shillings() = Money.configure("UGX", 0)

    private fun open(total: Double, desk: PaymentDesk, tips: Boolean = false) {
        this.desk = desk
        compose.setContent {
            PosTheme {
                CheckoutSheet(
                    total = total, charging = false, error = null, hasCustomer = false, methods = tiles, onDismiss = {},
                    desk = this.desk, tipsEnabled = tips, onCharge = { t, tip, c -> charged = Charged(t, tip, c) },
                )
            }
        }
        compose.waitForIdle()
    }

    private fun shown(text: String) = compose.onAllNodesWithText(text).assertCountEquals(1)
    private fun gone(text: String) = compose.onAllNodesWithText(text).assertCountEquals(0)
    private fun button(text: String) = compose.onNode(hasClickAction() and (hasText(text) or hasAnyDescendant(hasText(text))))
    private fun tap(tag: String) = compose.onNodeWithTag(tag).performScrollTo().performClick()
    private fun press(text: String) = button(text).performScrollTo().assertIsEnabled().performClick()
    private fun type(tag: String, text: String) = compose.onNodeWithTag(tag).performTextReplacement(text)
    private fun List<ChangeLeg>.text() = joinToString(" + ") { "${it.currency} ${TillCurrencyEngine.input(it.amount)} ${it.rateId}" }

    @Test
    fun `ten dollars for a bill of 35,000, one dollar back and the rest in shillings`() {
        open(35_000.0, desk(usd(), ssp))
        compose.onNodeWithTag("currency-UGX").assertIsSelected()
        tap("currency-USD")
        compose.onNodeWithTag("tendered").assertTextContains("8.98")
        press("USD 10")
        shown("= UGX 39,000")
        shown("1 USD = UGX 3,900")
        shown("Change UGX 4,000")
        compose.onNodeWithTag("change-UGX").assertIsSelected().assertTextContains("UGX 4,000")
        compose.onNodeWithTag("change-USD").assertTextContains("USD 1 + UGX 100")
        tap("change-USD")
        compose.onNodeWithTag("change-USD").assertIsSelected()
        press("Complete payment")

        val t = charged!!.tenders.single()
        assertEquals("cash 39000.0 USD 10 usd-buy", "${t.method} ${t.amount} ${t.currency} ${t.tenderAmount} ${t.rateId}")
        assertNull(charged!!.tip)
        assertEquals("USD 1 usd-sell + UGX 100 null", charged!!.change.text())
    }

    @Test
    fun `the cashier types how the change is split`() {
        open(35_000.0, desk(usd(), ssp, holds = mapOf("UGX" to BigDecimal("50000"), "USD" to BigDecimal("20"), "SSP" to BigDecimal("3000"))))
        tap("currency-USD")
        type("tendered", "10")
        tap("change-split")
        shown("Gives back")
        type("change-in-SSP", "5000")
        shown("The SSP drawer does not hold that much")
        button("Complete payment").assertIsNotEnabled()
        type("change-in-SSP", "1000")
        gone("The SSP drawer does not hold that much")
        shown("SSP 1,000 + UGX 3,400")
        press("Complete payment")
        assertEquals("SSP 1000 ssp-sell + UGX 3400 null", charged!!.change.text())
    }

    @Test
    fun `the shillings of the change have to be in the drawer`() {
        open(35_000.0, desk(usd(), holds = mapOf("UGX" to BigDecimal("3000"), "USD" to BigDecimal("20"))))
        tap("currency-USD")
        press("USD 10")
        shown("The UGX drawer does not hold that much")
        button("Complete payment").assertIsNotEnabled()
        tap("change-USD")
        gone("The UGX drawer does not hold that much")
        press("Complete payment")
        assertEquals("USD 1 usd-sell + UGX 100 null", charged!!.change.text())
    }

    @Test
    fun `half a shilling, or a card account held in dollars, is stopped before the payment`() {
        open(40_000.0, desk(usd()))
        tap("currency-USD")
        type("tendered", "10")
        press("Add payment")
        tap("currency-UGX")
        type("tendered", "1000.5")
        shown("UGX amounts have no decimals")
        button("Add payment").assertIsNotEnabled()
        type("tendered", "1000")
        gone("UGX amounts have no decimals")
        press("Visa USD")
        shown("A card payment is taken in UGX only, and the account of Visa USD is held in USD. Choose another payment.")
        button("Add payment").assertIsNotEnabled()
        press("Cash")
        tap("currency-UGX")
        press("Complete payment")
        assertEquals(listOf("USD", null), charged!!.tenders.map { it.currency })
    }

    @Test
    fun `dollars, then the rest by mobile money to the last shilling`() {
        open(120_875.0, desk(usd("3750", "3750")))
        shown("UGX 120,900")
        shown("Rounded for cash from UGX 120,875")
        tap("currency-USD")
        type("tendered", "5")
        press("Add payment")
        shown("USD 5 at 3750")
        press("Mobile money")
        gone("Rounded for cash from UGX 120,875")
        compose.onNodeWithTag("tendered").assertTextContains("102125")
        press("Complete payment")
        assertEquals("cash 18750.0, mobile_money 102125.0", charged!!.tenders.joinToString { "${it.method} ${it.amount}" })
        assertEquals("wallet", charged!!.tenders[1].accountId)
        assertEquals(emptyList<ChangeLeg>(), charged!!.change)
    }

    @Test
    fun `a new rate takes off what was counted at the old one`() {
        open(35_000.0, desk(usd()))
        tap("currency-USD")
        type("tendered", "5")
        press("Add payment")
        shown("USD 5 at 3900")
        desk = desk(usd("3800", "3850", id = "usd2"))
        compose.waitForIdle()
        gone("USD 5 at 3900")
        shown("The USD rate changed. Take that payment again at the new rate.")
        shown("1 USD = UGX 3,800")
        type("tendered", "10")
        press("Complete payment")
        assertEquals("usd2-buy", charged!!.tenders.single().rateId)
    }

    @Test
    fun `rates too old to sell at take the payment off and say why`() {
        open(35_000.0, desk(usd()))
        tap("currency-USD")
        type("tendered", "5")
        press("Add payment")
        val why = "The rates on this till are more than 24 hours old. Sync before taking other currencies."
        desk = desk().copy(blocked = why)
        compose.waitForIdle()
        gone("USD 5 at 3900")
        shown("The payment in USD was taken off.")
        shown(why)
        compose.onNodeWithTag("tendered").assertTextContains("35000")
        press("Complete payment")
        assertEquals("cash 35000.0 null", charged!!.tenders.joinToString { "${it.method} ${it.amount} ${it.currency}" })
    }

    @Test
    fun `an old rate stands out and stops nothing`() {
        open(35_000.0, desk(usd(since = Instant.now().minusSeconds(30 * 3600))))
        tap("currency-USD")
        shown("This rate is old. Ask the manager for the rate of today.")
        press("Complete payment")
        assertEquals("8.98", charged!!.tenders.single().tenderAmount!!.toPlainString())
    }

    @Test
    fun `without a recent sync only shillings, and the sheet says why`() {
        val why = "The rates on this till are more than 24 hours old. Sync before taking other currencies."
        open(39_285.0, desk().copy(blocked = why))
        shown(why)
        compose.onAllNodesWithTag("currency-USD").assertCountEquals(0)
        press("USD transfer")
        button("Complete payment").assertDoesNotExist()
        button("Add payment").assertIsNotEnabled()
        press("Cash")
        press("Complete payment")
        assertEquals("cash in whole steps", 39_300.0, charged!!.tenders.single().amount, 0.0)
        assertNull(charged!!.tenders.single().currency)
    }

    @Test
    fun `a currency kept only since this shift opened is taken from the next one on`() {
        open(35_000.0, desk().copy(nextShift = listOf("USD")))
        shown("USD can be taken from the next shift on: this one was opened without a float in it.")
    }

    @Test
    fun `an account held in dollars is paid in dollars, never more than is owed`() {
        open(78_000.0, desk(usd()))
        press("USD transfer")
        compose.onNodeWithText("Amount in USD").assertExists()
        compose.onNodeWithTag("tendered").assertTextContains("20")
        type("tendered", "21")
        shown("A bank payment cannot be more than what is owed")
        type("tendered", "20")
        press("Complete payment")
        val t = charged!!.tenders.single()
        assertEquals("bank usd-bank USD 20 78000.0", "${t.method} ${t.accountId} ${t.currency} ${t.tenderAmount} ${t.amount}")
    }

    @Test
    fun `a till in shillings only works as before, its cash in whole steps`() {
        open(39_285.0, desk())
        compose.onAllNodesWithTag("currency-UGX").assertCountEquals(0)
        shown("UGX 39,300")
        type("tendered", "50000")
        shown("Change")
        shown("UGX 10,700")
        compose.onAllNodesWithTag("change-split").assertCountEquals(0)
        press("Complete payment")
        assertEquals(50_000.0, charged!!.tenders.single().amount, 0.0)
        assertEquals("UGX 10700 null", charged!!.change.text())
    }

    @Test
    fun `a tip stays in the drawer, and dollars cannot carry it`() {
        open(35_000.0, desk(usd()), tips = true)
        type("tip", "2000")
        tap("currency-USD")
        type("tendered", "10")
        shown("Take the tip with a cash, card, mobile money or bank payment.")
        button("Complete payment").assertIsNotEnabled()
        tap("currency-UGX")
        type("tendered", "40000")
        shown("UGX 3,000")
        press("Complete payment")
        assertEquals(SaleRepository.Tip(2_000.0, "cash"), charged!!.tip)
        assertEquals("UGX 3000 null", charged!!.change.text())
    }
}
