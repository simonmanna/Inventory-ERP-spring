package com.poscafe.pos

import android.content.Context
import android.os.Looper
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.local.entity.CustomerCreditEntity
import com.poscafe.pos.data.local.entity.CustomerEntity
import com.poscafe.pos.data.local.entity.LocalCashSessionEntity
import com.poscafe.pos.data.local.entity.PriceListEntity
import com.poscafe.pos.data.local.entity.PriceRuleEntity
import com.poscafe.pos.data.local.entity.ProductEntity
import com.poscafe.pos.data.local.entity.ProductUomEntity
import com.poscafe.pos.data.local.entity.SettingEntity
import com.poscafe.pos.data.repo.AuthRepository
import com.poscafe.pos.data.repo.PosReport
import com.poscafe.pos.printing.ReceiptPrinter
import com.poscafe.pos.ui.screens.TerminalViewModel
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A cart of the retail till without a connection: price lists, full packs, and a sale on the customer's account. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class TillPriceCartTest {

    private lateinit var db: PosDatabase
    private lateinit var auth: AuthRepository
    private lateinit var till: TerminalViewModel

    private val tea = ProductEntity(
        id = "tea", code = null, sku = null, barcode = null, name = "Tea", description = null, image = null, salesPrice = 10.0,
        costPrice = 5.0, categoryId = null, categoryName = null, uomName = "Piece", taxId = null, taxRate = 0.0, taxInclusive = false,
        isActive = true, isService = false, updatedAt = 0, uomId = "pc", askUnitAtTill = true,
    )
    private val shop = CustomerEntity("shop", "Shop", null, null, null, 0, 0)
    private val guest = CustomerEntity("guest", "Guest", null, null, null, 0, 0)

    private fun list(id: String, position: Int, default: Boolean = false) =
        PriceListEntity(id, position, id, default, null, null, null, null, null, null, true)
    private fun rule(id: String, list: String, value: String, uom: String? = null) = PriceRuleEntity(
        id, list, 0, "product", "tea", null, null, null, null, uom, 0.0, null, null, null, "fixed", value, 0.0,
    )

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, PosDatabase::class.java).allowMainThreadQueries().build()
        val config = DeviceConfig(context, context.getSharedPreferences("till-price-cart", Context.MODE_PRIVATE))
        config.deviceId = "dev-1"
        config.deviceToken = "token"
        auth = AuthRepository(db.staffDao(), db.opQueueDao(), config)
        signIn("pos:sell", "pos:credit")
        runBlocking {
            db.settingsDao().upsert(SettingEntity("pos.mode", "\"retail\""))
            db.settingsDao().upsert(SettingEntity("pos.capabilities", """{"pricelists":true}"""))
            db.productDao().upsertAll(listOf(tea))
            db.productUomDao().replaceAll(listOf(ProductUomEntity("u1", "tea", "box", null, "Box", "12", true, false, pack = true, salePrice = "96")))
            db.priceListDao().replaceAll(
                listOf(list("Retail", 0, default = true), list("Trade", 1), list("Vip", 2)),
                listOf(rule("r1", "Trade", "9"), rule("r2", "Trade", "84", "box"), rule("r3", "Vip", "7")),
            )
            listOf(shop, guest).forEach { db.customerDao().upsert(it) }
            db.customerCreditDao().replaceAll(listOf(CustomerCreditEntity("shop", "Trade", null, false, "200", "50", "150")))
            db.cashSessionDao().insert(
                LocalCashSessionEntity("s1", "till-1", "u1", 1_000L, null, 0.0, null, null, "open", "pushed", "s1"),
            )
        }
        till = tillViewModel(db, config, auth, ReceiptPrinter { _, _ -> })
        reach("the lists are there") { till.listChoices.size == 3 }
    }

    @After
    fun tearDown() {
        till.viewModelScope.cancel()
        db.close()
    }

    private fun signIn(vararg rights: String) = auth.signInApp(AuthRepository.LoggedIn("u1", "Ann", rights.toSet()))

    private fun reach(what: String, done: () -> Boolean) {
        repeat(250) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(20)
        }
        throw AssertionError("not reached: $what (${till.error})")
    }

    private fun add(quantity: Double) {
        till.onProductTap(tea)
        reach("the till asks for the unit") { till.unitPick != null }
        till.onUnitPicked(tea, till.unitPick!!.choices.first { it.quantity == quantity })
    }

    private fun price() = till.cart.single().baseUnitPrice
    private fun sale(): JsonObject = runBlocking {
        Json.parseToJsonElement(db.opQueueDao().queuedOfType("sale.checkout").single().payloadJson).jsonObject
    }
    private fun JsonObject.text(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull

    @Test
    fun `a full box has the box price and the rest the single one`() {
        add(1.0)
        assertEquals(10.0, price(), 0.0)
        add(12.0)
        assertEquals(13.0, till.cart.single().quantity, 0.0)
        assertEquals("a box of 96 and one of 10", 106.0, price() * 13, 1e-4)
    }

    @Test
    fun `the cart follows the customer's list, and a chosen one`() {
        add(1.0)
        till.selectCustomer(shop)
        reach("the customer's own list") { price() == 9.0 }
        assertEquals("Trade", till.listChoices.single { it.current }.id)
        assertEquals(9.0, till.tilePrice(tea), 0.0)
        add(12.0)
        assertEquals("a box of 84 and one of 9", 93.0, price() * 13, 1e-4)

        till.chooseList("Vip")
        assertEquals(7.0, price(), 0.0)
        assertTrue(till.listNeedsManager)
        till.chooseList("Retail")
        assertFalse("everybody has the default one", till.listNeedsManager)
        till.chooseList("Trade")
        assertNull("the one they have anyway is no choice", till.chosenListId)

        till.selectCustomer(null)
        reach("a walk-in pays the normal price") { Math.abs(price() * 13 - 106.0) < 1e-4 }
    }

    @Test
    fun `a list that needs a manager stops before the payment`() {
        add(1.0)
        till.chooseList("Vip")
        var paying = false
        till.toPayment { paying = true }
        assertTrue(till.approvalAsked)
        assertFalse(paying)
        till.cancelApproval()

        signIn("pos:sell", "pos:price_override")
        till.toPayment { paying = true }
        assertTrue("who may change prices may choose any list", paying)
    }

    @Test
    fun `a sale on account is kept as owed and sent without a payment`() {
        add(1.0)
        till.selectCustomer(shop)
        reach("the customer's own list") { price() == 9.0 }
        till.chooseList("Retail")
        till.refreshCredit()
        reach("the credit is read") { till.credit != null }
        assertNull(till.creditProblem(150.0))
        assertNotNull(till.creditProblem(151.0))

        till.settleLines(till.cart.map { it.lineId }.toSet(), emptyList(), onDone = {}, onAccount = true)
        reach("the sale is made") { till.successSale != null }
        val p = sale()
        assertEquals("credit", p.text("settleMode"))
        assertEquals("shop", p.text("partnerId"))
        assertEquals("Retail", p.text("pricelistId"))
        assertEquals("[]", p["tenders"].toString())
        assertEquals(10.0, p.text("expectedTotal")!!.toDouble(), 0.0)
        assertNull("nothing was approved", p["tillApproval"])
        assertNull("the next sale has the usual prices", till.chosenListId)
        val kept = runBlocking { db.saleDao().byId(db.opQueueDao().queuedOfType("sale.checkout").single().opId)!! }
        assertTrue(kept.tendersJson.contains("credit"))
        assertEquals("On account", PosReport.methodLabel("credit"))

        // what this till sold on account since the sync is taken off
        till.selectCustomer(shop)
        till.refreshCredit()
        reach("less credit is left") { till.credit?.available?.toInt() == 140 }
    }

    @Test
    fun `no sale on account over the limit, or to nobody`() {
        add(1.0)
        assertEquals("Select a customer to charge on account", till.creditProblem(10.0))
        till.selectCustomer(guest)
        till.settleLines(till.cart.map { it.lineId }.toSet(), emptyList(), onDone = {}, onAccount = true)
        reach("the till says why") { till.error?.contains("no credit limit") == true }
        assertEquals(1, till.cart.size)
        runBlocking { assertEquals(0, db.opQueueDao().queuedNow()) }
    }

    @Test
    fun `a held sale keeps its list`() {
        add(1.0)
        till.selectCustomer(shop)
        reach("the customer's own list") { price() == 9.0 }
        till.chooseList("Vip")
        till.saveHold("Later")
        reach("held") { till.cart.isEmpty() }
        assertNull(till.chosenListId)
        reach("the hold is listed") { till.holds.value.isNotEmpty() }
        till.retrieveHold(till.holds.value.single())
        reach("recalled") { till.cart.size == 1 && price() == 7.0 }
        assertEquals("Vip", till.chosenListId)
    }
}
