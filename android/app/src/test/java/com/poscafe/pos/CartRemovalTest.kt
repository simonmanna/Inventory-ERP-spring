package com.poscafe.pos

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.local.entity.LocalCashSessionEntity
import com.poscafe.pos.data.repo.CashSessionRepository
import com.poscafe.pos.data.repo.RemovedLine
import com.poscafe.pos.data.repo.SaleRepository
import com.poscafe.pos.printing.ReceiptPrinter
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * AI-0 (ADR-S102): unfired cart lines taken off or reduced are queued as `sale.line_removed` ops on the open shift,
 * offline like every op; a cleared cart is one op carrying every line; repeated changes are one op each, in order.
 * A cash sale opens the drawer with its receipt.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class CartRemovalTest {

    private lateinit var db: PosDatabase
    private lateinit var config: DeviceConfig

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, PosDatabase::class.java).allowMainThreadQueries().build()
        config = DeviceConfig(context, context.getSharedPreferences("cart-removal-test", Context.MODE_PRIVATE))
    }

    @After
    fun tearDown() = db.close()

    private fun repo() = CashSessionRepository(
        db.cashSessionDao(), db.saleDao(), db.refundDao(), db.opQueueDao(), db.registerDao(),
        db.cashInventoryDao(), db.tabDao(), config, db.settingsDao(), db,
    )

    private suspend fun openShift() = db.cashSessionDao().insert(
        LocalCashSessionEntity(
            id = "local-shift", cashRegisterId = "reg", actorUserId = "u1", openedAt = 0L, closedAt = null,
            openingFloat = 0.0, closingCounted = null, varianceReason = null, status = "open",
            syncStatus = "queued", serverId = null,
        ),
    )

    private fun line(name: String, action: String, prev: Double, next: Double, price: Double? = 1000.0) =
        RemovedLine(name, action, prev, next, price, menuItemId = "mi-$name")

    @Test
    fun payloadCarriesTheShiftCartAndEachLine() {
        val p = CashSessionRepository.cartRemovalPayload(
            "local-shift", "cart-1",
            listOf(line("Latte", "reduced", 3.0, 1.0), line("Bad", "reduced", 1.0, 2.0), line("Tea", "removed", 1.0, 0.0, null)),
        )
        assertEquals("local-shift", p["sessionId"]!!.jsonPrimitive.content)
        assertEquals("cart-1", p["cartRef"]!!.jsonPrimitive.content)
        assertFalse(p["billPrinted"]!!.jsonPrimitive.boolean)
        val lines = p["lines"]!!.jsonArray
        assertEquals("a line whose quantity went up is dropped", 2, lines.size)
        val latte = lines[0].jsonObject
        assertEquals("reduced", latte["action"]!!.jsonPrimitive.content)
        assertEquals(3.0, latte["previousQuantity"]!!.jsonPrimitive.double, 0.0)
        assertEquals(1.0, latte["newQuantity"]!!.jsonPrimitive.double, 0.0)
        assertEquals("mi-Latte", latte["menuItemId"]!!.jsonPrimitive.content)
        assertFalse("no price, no unitPrice", lines[1].jsonObject.containsKey("unitPrice"))
    }

    @Test
    fun clearedCartIsOneOpWithEveryLine() = runBlocking {
        openShift()
        val queued = repo().recordCartRemoval(
            "u1", "cart-2",
            listOf(line("A", "cleared", 2.0, 0.0), line("B", "cleared", 1.0, 0.0), line("C", "cleared", 4.0, 0.0)),
            opId = "op-clear",
        )
        assertTrue(queued)
        val op = db.opQueueDao().queuedOfType("sale.line_removed").single()
        assertEquals("op-clear", op.opId)
        assertEquals("u1", op.actorUserId)
        val payload = Json.parseToJsonElement(op.payloadJson).jsonObject
        assertEquals(3, payload["lines"]!!.jsonArray.size)
    }

    @Test
    fun repeatedChangesAreOneOpEachInOrder() = runBlocking {
        openShift()
        val r = repo()
        r.recordCartRemoval("u1", "cart-3", listOf(line("Beer", "reduced", 5.0, 3.0)), opId = "op-1")
        r.recordCartRemoval("u1", "cart-3", listOf(line("Beer", "reduced", 3.0, 1.0)), opId = "op-2")
        r.recordCartRemoval("u1", "cart-3", listOf(line("Beer", "removed", 1.0, 0.0)), opId = "op-3")
        val ops = db.opQueueDao().queuedOfType("sale.line_removed").sortedBy { it.deviceSeq }
        assertEquals(listOf("op-1", "op-2", "op-3"), ops.map { it.opId })
        val removed = ops.sumOf { op ->
            val l = Json.parseToJsonElement(op.payloadJson).jsonObject["lines"]!!.jsonArray.single().jsonObject
            l["previousQuantity"]!!.jsonPrimitive.double - l["newQuantity"]!!.jsonPrimitive.double
        }
        assertEquals("the steps add up to the five beers, never more", 5.0, removed, 0.0)
    }

    @Test
    fun withoutAnOpenShiftNothingIsQueued() = runBlocking {
        assertFalse(repo().recordCartRemoval("u1", "cart-4", listOf(line("A", "removed", 1.0, 0.0))))
        assertFalse(repo().recordCartRemoval("u1", "cart-4", emptyList()))
        assertTrue(db.opQueueDao().queuedOfType("sale.line_removed").isEmpty())
    }

    @Test
    fun onlyACashLegOpensTheDrawer() {
        assertTrue(ReceiptPrinter.paysCash(listOf(SaleRepository.Tender("card", 500.0), SaleRepository.Tender("cash", 100.0))))
        assertFalse(ReceiptPrinter.paysCash(listOf(SaleRepository.Tender("card", 600.0))))
        assertFalse(ReceiptPrinter.paysCash(listOf(SaleRepository.Tender("cash", 0.0))))
    }
}
