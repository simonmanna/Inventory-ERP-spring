package com.poscafe.pos

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.local.entity.OpQueueEntity
import com.poscafe.pos.data.local.entity.SyncStateEntity
import com.poscafe.pos.data.remote.RelayView
import com.poscafe.pos.data.repo.AuthRepository
import com.poscafe.pos.data.repo.PriceChanges
import com.poscafe.pos.data.repo.PriceChanges.Target
import com.poscafe.pos.data.repo.SyncRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
import org.robolectric.annotation.Config

/** What the phone pulls for its prices, price changes to and through a shop server, and changing between two addresses. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PhonePricesSyncTest {

    private lateinit var db: PosDatabase
    private lateinit var config: DeviceConfig
    private lateinit var auth: AuthRepository
    private val api = SyncRepositoryTest.FakeApi()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, PosDatabase::class.java).allowMainThreadQueries().build()
        config = DeviceConfig(context, context.getSharedPreferences("phone-prices", Context.MODE_PRIVATE))
        config.serverUrl = SHOP
        config.deviceId = "dev-1"
        config.deviceToken = "token"
        config.legacyMenuQueueRescaled = true
        config.catalogUnitsVersion = SyncRepository.CATALOG_UNITS_VERSION
        auth = AuthRepository(db.staffDao(), db.opQueueDao(), config)
        signIn("product:update", "sales:pricing:manage")
        api.pullData = mapOf(
            "products" to listOf(row("""{"id":"tea","name":"Tea","salesPrice":"8.10","uomId":"pc","isActive":true,"askUnitAtTill":true}""")),
            "productVariants" to listOf(row("""{"id":"big","productId":"tea","name":"Big","price":"9.1","ownPrice":null,"isActive":true}""")),
            "uomConversions" to listOf(
                row(
                    """{"id":"u1","productId":"tea","uomId":"box","uomName":"Box","factor":"12","isSales":true,"isPurchase":false,"pack":true,
                    "salePrice":"90","variantPrices":{"big":"99"},"storedSalePrice":"90.000000","storedVariantPrices":{"big":"99"}}""",
                ),
            ),
            "priceLists" to listOf(
                row(
                    """{"id":"trade","name":"Trade","isDefault":false,"tillSelectable":true,"items":[
                    {"id":"r1","scope":"product","productId":"tea","compute":"fixed","value":"7.5","minQuantity":"0","priority":0},
                    {"id":"r2","scope":"product","productId":"tea","compute":"fixed","value":"6","minQuantity":"12","priority":0}]}""",
                ),
            ),
            "customerCredit" to listOf(
                row("""{"id":"shop","pricelistId":"trade","categoryPricelistId":null,"creditHold":false,"limit":"1000","exposure":"200","headroom":"800"}"""),
            ),
        )
    }

    @After
    fun tearDown() = db.close()

    private fun row(json: String) = Json.parseToJsonElement(json).jsonObject
    private fun repo() = SyncRepository(api, db, config)
    private val prices get() = PriceChanges(db, auth, config)
    private fun signIn(vararg rights: String) = auth.signInApp(AuthRepository.LoggedIn("u1", "Ann", rights.toSet()))
    private suspend fun rows() = prices.rows("tea").first().associateBy { it.target }
    private suspend fun queued() = db.opQueueDao().queuedInOrder()
    private fun payload(op: OpQueueEntity): JsonObject = row(op.payloadJson)
    private suspend fun queue(id: String, seq: Long, type: String = "sale.checkout") =
        db.opQueueDao().enqueue(OpQueueEntity(id, seq, type, "u1", 5_000L, "{}", "queued", 0, null))

    @Test
    fun `a sync brings price lists, pack prices and credit, and each full set replaces the last`() = runBlocking {
        repo().pull()
        assertTrue(db.productDao().byId("tea")!!.askUnitAtTill)
        assertEquals("8.10", db.productDao().byId("tea")!!.storedPrice)
        assertEquals("90", db.productUomDao().forUnit("tea", "box")!!.salePrice)
        assertEquals(listOf("r1", "r2"), db.priceListDao().rulesOf("tea").map { it.id })
        assertEquals("800", db.customerCreditDao().byId("shop")!!.headroom)

        api.pullData = api.pullData + mapOf("priceLists" to emptyList(), "customerCredit" to emptyList())
        repo().pull()
        assertTrue(db.priceListDao().lists().isEmpty())
        assertTrue(db.priceListDao().rules().isEmpty())
        assertNull(db.customerCreditDao().byId("shop"))
    }

    @Test
    fun `a server that does not know the price lists is asked without them`() = runBlocking {
        api.unknownScopes = setOf("priceLists")
        repo().pull()
        assertEquals(2, api.pullScopes.size)
        assertTrue("uomConversions" in api.pullScopes.last()!!)
        assertFalse("priceLists" in api.pullScopes.last()!!)
        assertEquals("Tea", db.productDao().byId("tea")!!.name)
    }

    @Test
    fun `every price is checked against the one the server wrote`() = runBlocking {
        repo().pull()
        val r = rows()
        assertEquals("8.10", r[Target("tea")]!!.price)
        assertEquals("90.000000", r[Target("tea", uomId = "box")]!!.price)
        assertNull("a size without a price of its own", r[Target("tea", variantId = "big")]!!.price)
        assertEquals("99", r[Target("tea", variantId = "big", uomId = "box")]!!.price)
        assertEquals("the plain rule, not the one from 12", "7.5", r[Target("tea", "trade")]!!.price)
        assertNull(r[Target("tea", "trade", uomId = "box")]!!.price)
    }

    @Test
    fun `two changes of a price follow on each other, and the tills keep the old one`() = runBlocking {
        repo().pull()
        prices.change(Target("tea"), "8.4")
        prices.change(Target("tea"), "8.40") // the same again
        prices.change(Target("tea"), "9")
        prices.change(Target("tea", "trade", uomId = "box"), "80")
        prices.change(Target("tea", "trade"), null)
        assertEquals(
            listOf(
                row("""{"productId":"tea","price":"8.4","was":"8.10"}"""),
                row("""{"productId":"tea","price":"9","was":"8.4"}"""),
                row("""{"productId":"tea","price":"80","was":null,"pricelistId":"trade","uomId":"box"}"""),
                row("""{"productId":"tea","price":null,"was":"7.5","pricelistId":"trade"}"""),
            ),
            queued().map(::payload),
        )
        assertEquals(8.10, db.productDao().byId("tea")!!.salesPrice, 0.0)
        assertEquals("9", rows()[Target("tea")]!!.next)
        assertTrue(prices.onItsWay("tea"))
    }

    @Test
    fun `a price change needs the right for it and an amount`() = runBlocking {
        repo().pull()
        signIn("product:update")
        assertTrue(runCatching { prices.change(Target("tea", "trade"), "7") }.exceptionOrNull()!!.message!!.contains("permission"))
        assertNotNull(runCatching { prices.change(Target("tea"), null) }.exceptionOrNull())
        assertNotNull(runCatching { prices.change(Target("tea"), "1.1234567") }.exceptionOrNull())
        assertEquals(0, queued().size)
    }

    @Test
    fun `a refused price change is closed by the next one`() = runBlocking {
        repo().pull()
        prices.change(Target("tea"), "8.4")
        val first = queued().single().opId
        api.reject[first] = Rejection(409, "The price of Tea was changed to 8.25 meanwhile", "PRICE_CONFLICT", false)
        repo().pushAll()
        assertEquals("The price of Tea was changed to 8.25 meanwhile", rows()[Target("tea")]!!.refused)
        assertFalse(rows()[Target("tea")]!!.waiting)

        api.pullData = mapOf("products" to listOf(row("""{"id":"tea","name":"Tea","salesPrice":"8.25","uomId":"pc","isActive":true}""")))
        repo().pull()
        prices.change(Target("tea"), "8.4")
        val second = queued().single()
        assertEquals(first, second.supersedesOpId)
        assertEquals(row("""{"productId":"tea","price":"8.4","was":"8.25"}"""), payload(second))
        assertEquals(0, db.opQueueDao().failedNow())
    }

    @Test
    fun `a price change held on the way stays waiting and is asked for again under its own id`() = runBlocking {
        repo().pull()
        prices.change(Target("tea"), "8.4")
        val id = queued().single().opId
        api.relayStates[id] = "pending_hq"
        repo().pushAll()
        assertTrue(rows()[Target("tea")]!!.waiting)
        assertEquals(0, db.opQueueDao().queuedNow())

        val sent = api.pushed.size
        api.relayStates[id] = "hq_posted"
        repo().pushAll()
        assertEquals(id, api.pushed[sent].ops.single().opId)
        assertFalse(rows()[Target("tea")]!!.waiting)
        repo().pushAll()
        assertEquals("nothing left to ask", sent + 1, api.pushed.size)
    }

    @Test
    fun `a held price change the main server refuses ends as refused`() = runBlocking {
        repo().pull()
        prices.change(Target("tea"), "8.4")
        val id = queued().single().opId
        api.relayStates[id] = "accepted_local"
        repo().pushAll()
        api.reject[id] = Rejection(409, "changed meanwhile", "PRICE_CONFLICT", false)
        repo().pushAll()
        val r = rows()[Target("tea")]!!
        assertFalse(r.waiting)
        assertEquals("changed meanwhile", r.refused)
    }

    // ------------------------------------------------------------------ two addresses

    @Test
    fun `the address changes only when nothing of this phone is on its way`() = runBlocking {
        db.syncStateDao().put(SyncStateEntity(cursor = "c1", lastPullAt = 1L, lastPushAt = null))
        assertNull(repo().saveOtherServer("https://erp.example.com/api/v1"))
        queue("sale-1", 1)
        assertTrue(repo().switchAddress()!!.startsWith("1 change on this phone"))
        assertEquals(SHOP, config.serverUrl)

        api.relayStates["sale-1"] = "accepted_local"
        repo().pushAll()
        assertTrue("the shop's server still holds it", repo().switchAddress()!!.contains("has not passed on"))

        api.pullExtra = { it.copy(relay = RelayView("connected", 0)) }
        repo().pull()
        api.pullExtra = { it.copy(deviceToken = "token-2") }
        assertNull(repo().switchAddress())
        assertEquals(OUTSIDE, config.serverUrl)
        assertEquals(SHOP, config.otherServerUrl)
        assertEquals("dev-1", config.deviceId)
        assertEquals("the token the new server gave", "token-2", config.deviceToken)
        assertNull("the other server's place in the changes means nothing here", db.syncStateDao().get()!!.cursor)
    }

    @Test
    fun `a server that does not know the phone is not switched to`() = runBlocking {
        repo().saveOtherServer(OUTSIDE)
        api.status = 401
        assertNotNull(repo().switchAddress())
        assertEquals(SHOP, config.serverUrl)
        assertEquals(OUTSIDE, config.otherServerUrl)
        assertEquals("token", config.deviceToken)
    }

    @Test
    fun `the other address typed into the first field is the same change over`() = runBlocking {
        repo().saveOtherServer(OUTSIDE)
        queue("sale-1", 1)
        assertNotNull(repo().changeServer(OUTSIDE))
        assertEquals(SHOP, config.serverUrl)
    }

    private companion object {
        const val SHOP = "http://192.168.1.10:8080/api/v1/"
        const val OUTSIDE = "https://erp.example.com/api/v1/"
    }
}
