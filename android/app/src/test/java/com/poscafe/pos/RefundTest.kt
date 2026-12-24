package com.poscafe.pos

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.local.entity.CashRegisterEntity
import com.poscafe.pos.data.local.entity.LedgerAccountEntity
import com.poscafe.pos.data.local.entity.PaymentMethodEntity
import com.poscafe.pos.data.local.entity.SettingEntity
import com.poscafe.pos.data.repo.CartEngine
import com.poscafe.pos.data.repo.CartEngine.CartLine
import com.poscafe.pos.data.repo.CashSessionRepository
import com.poscafe.pos.data.repo.CashSessionRepository.Approval
import com.poscafe.pos.data.repo.RefundRepository
import com.poscafe.pos.data.repo.RefundRepository.RefundLine
import com.poscafe.pos.data.repo.SaleRepository
import com.poscafe.pos.data.repo.SyncRepository
import com.poscafe.pos.data.repo.TillCurrencyEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigDecimal

/**
 * Money back at the phone: refused here when the server would refuse it later, the tip with the last of the goods, and a
 * drawer and a wallet that hold what the server expects them to at the close. What goes over the wire and into the books
 * is [TillCurrencyGoldenTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class RefundTest {

    private lateinit var db: PosDatabase
    private lateinit var config: DeviceConfig
    private lateinit var shifts: CashSessionRepository
    private lateinit var sales: SaleRepository
    private lateinit var refunds: RefundRepository
    private val manager = Approval("manager", "4321")

    @Before
    fun setUp(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, PosDatabase::class.java).allowMainThreadQueries().build()
        config = DeviceConfig(context, context.getSharedPreferences("refund-test", Context.MODE_PRIVATE))
        config.lastPullAt = System.currentTimeMillis()
        config.currencyCode = "UGX"
        config.currencyDecimals = 0
        shifts = CashSessionRepository(
            db.cashSessionDao(), db.saleDao(), db.refundDao(), db.opQueueDao(), db.registerDao(),
            db.cashInventoryDao(), db.tabDao(), config, db.settingsDao(), db,
        )
        sales = SaleRepository(db.saleDao(), db.opQueueDao(), db.inventoryDao(), config, db, db.settingsDao(), db.menuDao(), db.cashSessionDao())
        refunds = RefundRepository(
            db.refundDao(), db.saleDao(), db.cashSessionDao(), db.opQueueDao(), db.inventoryDao(), db.settingsDao(), config, shifts, db,
        )
        db.registerDao().upsertAll(listOf(CashRegisterEntity("reg", "T1", "Till 1", defaultAccountId = "drawer")))
        fun account(id: String, category: String?, classification: String, balance: Double?, roles: String) =
            LedgerAccountEntity(id, id, id, category, classification, category != null, balance, roles)
        db.cashInventoryDao().replaceAccounts(
            listOf(
                account("drawer", "cash", "asset", 50_000.0, "drawer"),
                account("wallet", "mobile_money", "asset", 0.0, "pay_in,pay_out"),
                account("owner", null, "equity", null, "pay_in,pay_out"),
            ),
        )
        db.cashInventoryDao().upsertPaymentMethods(
            listOf(PaymentMethodEntity("t-mm", "MM", "Mobile money", "mobile_money", "wallet", "Wallet", false, true, 1)),
        )
        rounding("""{"increment":100,"mode":"nearest","appliesTo":"cash"}""")
        open()
    }

    @After
    fun tearDown() = db.close()

    private suspend fun open(float: Double = 50_000.0) { shifts.open("cashier", "reg", float) }
    private fun cash(amount: Double) = SaleRepository.Tender("cash", amount)
    private fun mobile(amount: Double, account: String = "wallet") = SaleRepository.Tender("mobile_money", amount, "REF", account)
    private fun bottle(price: Int) = CartLine("p$price", productId = "p$price", name = "Bottle $price", quantity = 1.0, baseUnitPrice = price.toDouble())

    /** Sells one bottle per price, paid with [tenders]; returns the sale's id on this till. */
    private suspend fun sell(vararg prices: Int, tenders: List<SaleRepository.Tender>, tip: SaleRepository.Tip? = null): String =
        ring(prices.map(::bottle), tenders, tip)

    private suspend fun ring(lines: List<CartLine>, tenders: List<SaleRepository.Tender>, tip: SaleRepository.Tip? = null): String =
        sales.checkout("cashier", lines, tenders, db.cashSessionDao().open()?.id, tip = tip).localId

    private suspend fun back(sale: String, vararg lines: Int): RefundRepository.Recorded = refunds.refund(
        "cashier", sale, "Wrong bottle", manager.managerId, manager.pin, lines.map { RefundLine(it, 1.0) }.ifEmpty { null }, "no_return")

    private suspend fun drawer(): Double = shifts.xReport()!!.expectedCash
    private suspend fun wallet(account: String = "wallet"): Double = shifts.xReport()!!.expectedByAccount[account] ?: 0.0
    private suspend fun payloads(vararg types: String): List<JsonObject> =
        db.opQueueDao().queuedInOrder().filter { it.type in types }.map { Json.parseToJsonElement(it.payloadJson).jsonObject }
    private suspend fun refundOps(): List<JsonObject> = payloads("sale.refund", "sale.void")
    private suspend fun rounding(rule: String) = db.settingsDao().upsertAll(listOf(SettingEntity(TillCurrencyEngine.ROUNDING_KEY, rule)))

    private suspend fun refused(text: String, block: suspend () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull() ?: return fail("not refused: $text")
        assertTrue("${error.message}", error.message.orEmpty().contains(text))
        assertFalse("a cashier who closes blind reads this too: ${error.message}", error.message.orEmpty().contains(Regex("\\d")))
    }

    @Test
    fun `cash goes back out of an open shift only, and not more than the drawer holds`() = runBlocking {
        val a = sell(35_000, tenders = listOf(cash(35_000.0)))
        val b = sell(20_000, tenders = listOf(mobile(20_000.0)))
        shifts.recordMovement("cashier", "pay_out", 60_000.0, "Banked", "owner", manager)
        refused("The drawer does not hold that much cash") { back(a) }
        assertEquals("nothing is recorded or sent", 0 to 0, db.refundDao().forSale(a).size to refundOps().size)
        shifts.recordMovement("cashier", "pay_in", 10_000.0, "Change", "owner")
        assertEquals("Hand back UGX 35,000", RefundRepository.handBack(back(a), "UGX"))
        assertEquals("50,000 + 35,000 − 60,000 + 10,000 − 35,000", 0.0, drawer(), 0.0)

        val c = sell(15_000, tenders = listOf(cash(15_000.0)))
        shifts.close("cashier", 15_000.0, null, closingAccounts = mapOf("wallet" to 20_000.0))
        refused("Open a cash session before handing back cash") { back(c) }
        assertEquals("mobile money needs no drawer", "Return UGX 20,000 by Mobile money", RefundRepository.handBack(back(b), "UGX"))
    }

    @Test
    fun `the tip goes back with the last of the goods, out of the drawer or on its account`() = runBlocking {
        val a = sell(35_000, 5_000, tenders = listOf(cash(50_000.0)), tip = SaleRepository.Tip(2_000.0, "cash"))
        assertEquals("50,000 + 40,000 + 2,000", 92_000.0, drawer(), 0.0)
        val first = back(a, 1)
        assertEquals("some goods are still out", "0 Hand back UGX 5,000", "${first.cashTip} ${RefundRepository.handBack(first, "UGX")}")
        val last = back(a, 0)
        assertEquals("Hand back UGX 35,000 and the tip of UGX 2,000", RefundRepository.handBack(last, "UGX"))
        assertTrue(last.paysCash)
        assertEquals(50_000.0, drawer(), 0.0)
        assertEquals("the server books the tip with the refund: it is not sent on its own", 0, db.opQueueDao().queuedOfType("cash_session.movement").size)

        val b = sell(35_000, tenders = listOf(mobile(38_000.0)), tip = SaleRepository.Tip(3_000.0, "mobile_money"))
        assertEquals(38_000.0, wallet(), 0.0)
        val mobile = back(b)
        assertEquals("Return UGX 38,000 by Mobile money", RefundRepository.handBack(mobile, "UGX"))
        assertFalse("the drawer stays closed", mobile.paysCash)
        assertEquals(35_000.0, mobile.refund.amount, 0.0)
        assertEquals(0.0, wallet(), 0.0)
    }

    @Test
    fun `a tip the drawer cannot give, or of a closed shift, stays`() = runBlocking {
        val tip = SaleRepository.Tip(2_000.0, "cash")
        val a = sell(35_000, tenders = listOf(cash(37_000.0)), tip = tip)
        shifts.recordMovement("cashier", "pay_out", 51_000.0, "Banked", "owner", manager)
        assertEquals("36,000 are there: the bottle, not the tip", "Hand back UGX 35,000", RefundRepository.handBack(back(a), "UGX"))
        assertEquals(1_000.0, drawer(), 0.0)
        val b = sell(35_000, tenders = listOf(cash(37_000.0)), tip = tip)
        val c = sell(35_000, tenders = listOf(mobile(37_000.0)), tip = SaleRepository.Tip(2_000.0, "mobile_money"))
        shifts.close("cashier", 38_000.0, null, closingAccounts = mapOf("wallet" to 37_000.0))
        open(38_000.0)
        assertEquals("Hand back UGX 35,000", RefundRepository.handBack(back(b), "UGX"))
        assertEquals("Return UGX 35,000 by Mobile money", RefundRepository.handBack(back(c), "UGX"))
        assertEquals(3_000.0 to -35_000.0, drawer() to wallet())
    }

    @Test
    fun `a wallet is expected to hold what came in less what went back on it`() = runBlocking {
        val a = sell(40_000, 60_000, tenders = listOf(mobile(50_000.0), cash(50_000.0)))
        val part = back(a, 0)
        assertEquals("half of it each way", "Hand back UGX 20,000. Return UGX 20,000 by Mobile money", RefundRepository.handBack(part, "UGX"))
        assertEquals(80_000.0 to 30_000.0, drawer() to wallet())
        // cash taken to the agent, and fetched from there
        shifts.recordMovement("cashier", "pay_out", 10_000.0, "Deposited", "wallet", manager)
        shifts.recordMovement("cashier", "pay_in", 4_000.0, "Withdrawn", "wallet")
        assertEquals(74_000.0 to 36_000.0, drawer() to wallet())
        back(a)
        assertEquals("all of the sale is back", 44_000.0 to 6_000.0, drawer() to wallet())
        shifts.close("cashier", 43_500.0, "Small change", closingAccounts = mapOf("wallet" to 6_000.0))
        assertEquals("what the reason is about: 500 less than this", """{"cash":44000,"accounts":{"wallet":6000}}""",
            payloads("cash_session.close").single()["tillExpected"].toString())
    }

    @Test
    fun `goods go back at what they were sold for, with their add-ons and the tax on top`() = runBlocking {
        val burger = CartLine("a", menuItemId = "burger", name = "Burger", quantity = 1.0, baseUnitPrice = 20_000.0,
            accompaniments = listOf(CartEngine.AccompanimentSel("chips", "Chips", 5_000.0)))
        val beer = CartLine("b", productId = "beer", name = "Beer", quantity = 2.0, baseUnitPrice = 5_000.0, taxRatePercent = 18.0)
        val a = ring(listOf(burger, beer, bottle(3_000)), listOf(cash(39_800.0)))
        assertEquals("the soda is 3,000, not its part of the prices", "Hand back UGX 3,000", RefundRepository.handBack(back(a, 2), "UGX"))
        assertEquals("one beer with its tax", "Hand back UGX 5,900", RefundRepository.handBack(back(a, 1), "UGX"))
        assertEquals("the burger with its chips, and the other beer", "Hand back UGX 30,900", RefundRepository.handBack(back(a), "UGX"))
        assertEquals(50_000.0, drawer(), 0.0)
    }

    @Test
    fun `a tip goes back on the account it came in on, called as on its button`() = runBlocking {
        db.cashInventoryDao().upsertPaymentMethods(
            listOf(PaymentMethodEntity("t-am", "AM", "Airtel", "mobile_money", "airtel", "Airtel wallet", false, true, 2)),
        )
        val tip = SaleRepository.Tip(2_000.0, "mobile_money")
        val a = ring(listOf(bottle(35_000)), listOf(mobile(35_000.0), mobile(2_000.0, "airtel")), tip)
        assertEquals(35_000.0 to 2_000.0, wallet() to wallet("airtel"))
        assertEquals("Return UGX 35,000 by Mobile money. Return UGX 2,000 by Airtel", RefundRepository.handBack(back(a), "UGX"))
        assertEquals(0.0 to 0.0, wallet() to wallet("airtel"))
    }

    @Test
    fun `what was free gives no money back, and keeps none of it`() = runBlocking {
        val glass = CartLine("g", productId = "glass", name = "Glass", quantity = 1.0, baseUnitPrice = 0.0)
        val a = ring(listOf(bottle(35_000), glass), listOf(mobile(36_000.0)), SaleRepository.Tip(1_000.0, "mobile_money"))
        refused("Nothing was paid for this") { back(a, 1) }
        assertEquals("nothing is recorded or sent", 0 to 0, db.refundDao().forSale(a).size to refundOps().size)
        assertEquals("all that was paid for is back, so the tip is too", "Return UGX 36,000 by Mobile money", RefundRepository.handBack(back(a, 0), "UGX"))
        assertEquals("the glass can stay", listOf(0.0, 0.0), refunds.refundable(a).map { it.remaining })
        refused("Sale already refunded") { back(a, 1) }
        assertEquals(0.0, wallet(), 0.0)
    }

    @Test
    fun `the refund names the rule the cash was rounded by`() = runBlocking {
        val a = sell(39_285, 12_340, tenders = listOf(cash(51_600.0)))
        assertEquals("39,285, in steps", "Hand back UGX 39,300", RefundRepository.handBack(back(a, 0), "UGX"))
        assertEquals("""{"increment":100,"mode":"nearest","appliesTo":"cash"}""", refundOps().single()["cashRounding"].toString())
        rounding("""{"increment":0}""")
        back(a)
        assertEquals("""{"increment":0}""", refundOps().last()["cashRounding"].toString())
        assertEquals("all of the bill went back", 51_600.0, db.refundDao().forSale(a).sumOf { it.amount }, 0.0)
        assertEquals(50_000.0, drawer(), 0.0)
    }

    @Test
    fun `what a manager gave up on does not count in the drawer`() = runBlocking {
        val sync = SyncRepository(SyncRepositoryTest.FakeApi(), db, config)
        suspend fun discard(row: String) {
            db.opQueueDao().mark(row, "failed", "refused")
            assertTrue(sync.discardRejected(row, "Manager"))
        }
        val a = sell(35_000, tenders = listOf(cash(37_000.0)), tip = SaleRepository.Tip(2_000.0, "cash"))
        val whole = back(a)
        assertEquals(50_000.0, drawer(), 0.0)
        discard(whole.refund.id)
        assertEquals("the refund and the tip that went back with it", 87_000.0, drawer(), 0.0)
        shifts.recordMovement("cashier", "pay_in", 5_000.0, "Change", "owner", opId = "in-1")
        discard("in-1")
        assertEquals("the money brought in", 87_000.0, drawer(), 0.0)
        discard(a)
        assertEquals("the sale and its tip", 50_000.0, drawer(), 0.0)
        val error = runCatching { back(a) }.exceptionOrNull()
        assertTrue("$error", error?.message.orEmpty().contains("discarded"))
    }

    @Test
    fun `a refund the server did not take is settled before the next one, and a tip goes back once`() = runBlocking {
        val sync = SyncRepository(SyncRepositoryTest.FakeApi(), db, config)
        for ((paid, words) in listOf(cash(42_000.0) to "Hand back UGX 5,000", mobile(42_000.0) to "Return UGX 5,000 by Mobile money")) {
            val a = sell(35_000, 5_000, tenders = listOf(paid), tip = SaleRepository.Tip(2_000.0, paid.method))
            val soda = back(a, 1).refund.id
            back(a, 0) // the rest of the goods, and the tip with it
            db.opQueueDao().mark(soda, "failed", "refused")
            db.refundDao().markSync(soda, "failed", null, "refused")
            refused("Resubmit or discard that one on the Sync screen first") { back(a) }
            assertTrue(sync.discardRejected(soda, "Manager"))
            assertEquals("the soda again, without the tip", words, RefundRepository.handBack(back(a), "UGX"))
            assertEquals(50_000.0 to 0.0, drawer() to wallet())
            refused("Sale already refunded") { back(a) }
        }
    }

    @Test
    fun `a sale from before the phone kept what a line was sold for goes back whole, in parts only by its prices`() = runBlocking {
        suspend fun old(sale: String): String {
            val lines = Json.parseToJsonElement(db.saleDao().byId(sale)!!.linesJson).jsonArray.map { JsonObject(it.jsonObject - "subtotal" - "taxAmount") }
            db.openHelper.writableDatabase.execSQL("UPDATE local_sales SET linesJson = ? WHERE id = ?", arrayOf(JsonArray(lines).toString(), sale))
            return sale
        }
        fun dish(price: Double) = CartLine("d$price", menuItemId = "dish", name = "Dish", quantity = 1.0, baseUnitPrice = price,
            accompaniments = listOf(CartEngine.AccompanimentSel("chips", "Chips", 5_000.0)))
        val prices = old(sell(30_000, 10_000, tenders = listOf(cash(40_000.0))))
        assertEquals("Hand back UGX 10,000", RefundRepository.handBack(back(prices, 1), "UGX"))
        assertEquals("Hand back UGX 30,000", RefundRepository.handBack(back(prices), "UGX"))
        val withChips = old(ring(listOf(dish(20_000.0), bottle(3_000)), listOf(cash(28_000.0))))
        refused("A part of it can only be refunded in the back office") { back(withChips, 1) }
        assertEquals("Hand back UGX 28,000", RefundRepository.handBack(back(withChips), "UGX"))
        val beer = bottle(10_000).copy(taxRatePercent = 18.0)
        val taxed = old(ring(listOf(beer, bottle(3_000)), listOf(cash(14_800.0))))
        refused("A part of it can only be refunded in the back office") { back(taxed, 1) }
        assertEquals("Hand back UGX 14,800", RefundRepository.handBack(back(taxed), "UGX"))
        val byItsChips = old(ring(listOf(dish(0.0)), listOf(cash(5_000.0))))
        assertEquals("no price of its own", "Hand back UGX 5,000", RefundRepository.handBack(back(byItsChips), "UGX"))
        assertEquals(50_000.0, drawer(), 0.0)
    }

    @Test
    fun `what is left of goods sold by weight can be given back`() = runBlocking {
        val a = ring(listOf(bottle(10_000).copy(quantity = 1.3)), listOf(cash(13_000.0)))
        back(a, 0)
        val left = refunds.refundable(a).single().remaining
        assertEquals("1.3 less 1", 0.3, left, 0.0)
        refunds.refund("cashier", a, "Sour", manager.managerId, manager.pin, listOf(RefundLine(0, left)))
        assertEquals("""[{"lineNumber":1,"quantity":0.3}]""", refundOps().last()["lines"].toString())
        assertEquals(50_000.0, drawer(), 0.0)
    }

    @Test
    fun `goods taken back one at a time give no more cash than the bill was paid with, rounded once`() = runBlocking {
        rounding("""{"increment":100,"mode":"up","appliesTo":"cash"}""")
        db.settingsDao().upsertAll(
            listOf(
                SettingEntity(
                    TillCurrencyEngine.CURRENCIES_KEY,
                    """{"enabled":true,"baseCurrency":{"currencyCode":"UGX","decimals":0},"rateOldAfterHours":24,"currencies":[
                        {"currencyCode":"USD","decimals":2,"allowChange":true,"buy":{"rateId":"usd-buy","rate":"3750"},"sell":{"rateId":"usd-sell","rate":"3800"}}],
                        "drawers":[{"cashRegisterId":"reg","currencyCode":"USD","decimals":2,"accountId":"usd-drawer","balance":"0"}]}""",
                ),
            ),
        )
        shifts.close("cashier", 50_000.0, null, closingAccounts = mapOf("wallet" to 0.0))
        open() // a drawer for dollars comes with the next shift
        val dollar = SaleRepository.Tender("cash", 3_750.0, currency = "USD", tenderAmount = BigDecimal.ONE, rateId = "usd-buy", rate = BigDecimal("3750"))
        val a = ring(listOf(bottle(3_600), bottle(10).copy(quantity = 15.0)), listOf(dollar))
        val told = listOf(0, 1, 1, 1).map { back(a, it) }
        assertEquals(
            listOf("Hand back UGX 3,600", "Hand back UGX 100", "Hand back UGX 100", "Nothing to hand back: the customer has the money for it already"),
            told.map { RefundRepository.handBack(it, "UGX") },
        )
        assertFalse("the drawer stays closed", told.last().paysCash)
        assertEquals("3,800 for 3,750", 46_200.0, drawer(), 0.0)
        shifts.close("cashier", 46_200.0, null, closingAccounts = mapOf("wallet" to 0.0), others = mapOf("USD" to BigDecimal.ONE))
        refused("Open a cash session before handing back cash") { back(a, 1) }
    }

    @Test
    fun `a second tap records nothing a second time`() = runBlocking {
        val a = sell(35_000, tenders = listOf(cash(35_000.0)))
        val refundsDone = List(4) { async(Dispatchers.IO) { runCatching { back(a) } } }.awaitAll()
        assertEquals(1, refundsDone.count { it.isSuccess })
        assertEquals("Sale already refunded", refundsDone.first { it.isFailure }.exceptionOrNull()!!.message)
        assertEquals(1 to 1, db.refundDao().forSale(a).size to refundOps().size)
        val closes = List(4) { async(Dispatchers.IO) { runCatching { shifts.close("cashier", 50_000.0, null, closingAccounts = mapOf("wallet" to 0.0)) } } }.awaitAll()
        assertEquals(1, closes.count { it.isSuccess })
        val opens = List(4) { async(Dispatchers.IO) { runCatching { open() } } }.awaitAll()
        assertEquals(1, opens.count { it.isSuccess })
        assertEquals("A session is already open on this device", opens.first { it.isFailure }.exceptionOrNull()!!.message)
        assertEquals("one close and, with the first shift, two openings", 1 to 2,
            db.opQueueDao().queuedOfType("cash_session.close").size to db.opQueueDao().queuedOfType("cash_session.open").size)
        assertNull(db.cashSessionDao().open()!!.closingCounted)
    }
}
