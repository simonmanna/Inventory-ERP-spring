package com.poscafe.pos

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.remote.CurrencyView
import com.poscafe.pos.data.remote.PushRequest
import com.poscafe.pos.data.repo.CartEngine
import com.poscafe.pos.data.repo.CashSessionRepository
import com.poscafe.pos.data.repo.PaymentDesk
import com.poscafe.pos.data.repo.PaymentSums
import com.poscafe.pos.data.repo.RefundRepository
import com.poscafe.pos.data.repo.SaleRepository
import com.poscafe.pos.data.repo.SyncRepository
import com.poscafe.pos.data.repo.TillCurrencyEngine
import com.poscafe.pos.data.repo.TillPayment
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.math.BigDecimal
import java.time.Instant

/**
 * ADR-S106 — a whole day on the phone in the company's money and two others (a strong one worth thousands of it, as the dollar in
 * shillings, and a weak one worth less than one, as the South Sudanese pound), from what the server sends to what goes back to
 * it. `pull.json` is the server's own answer (backend `PosTillCurrencyPhoneIT` keeps it current); the real repositories
 * then open a shift, sell, move cash, refund and close, paying as the payment sheet does. The batch that would go on the
 * wire is compared with `android.json` (written when missing or with `UPDATE_GOLDEN=1`), and the backend test replays it:
 * the books must come to the phone's totals and to the phone's count of every drawer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class TillCurrencyGoldenTest {

    private lateinit var db: PosDatabase
    private lateinit var config: DeviceConfig
    private lateinit var sessions: CashSessionRepository
    private lateinit var sales: SaleRepository
    private lateinit var refunds: RefundRepository
    private val api = SyncRepositoryTest.FakeApi()
    private val dir = File("../../contract-tests/sync-protocol/till-currency")
    private val pretty = Json { prettyPrint = true; prettyPrintIndent = "  " }

    private val cashier = "{{cashier}}"
    private val strong = "{{strong}}"
    private val weak = "{{weak}}"
    private val approval = CashSessionRepository.Approval("{{manager}}", "{{managerPin}}")

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, PosDatabase::class.java).allowMainThreadQueries().build()
        config = DeviceConfig(context, context.getSharedPreferences("till-currency-golden", Context.MODE_PRIVATE))
        config.serverUrl = "http://192.168.1.10:8080/api/v1/"
        config.deviceId = "{{deviceId}}"
        config.prefix = "D1"
        config.deviceToken = "token"
        config.legacyMenuQueueRescaled = true
        config.catalogUnitsVersion = SyncRepository.CATALOG_UNITS_VERSION
        sessions = CashSessionRepository(
            db.cashSessionDao(), db.saleDao(), db.refundDao(), db.opQueueDao(), db.registerDao(),
            db.cashInventoryDao(), db.tabDao(), config, db.settingsDao(),
        )
        sales = SaleRepository(db.saleDao(), db.opQueueDao(), db.inventoryDao(), config, db, db.settingsDao(), db.menuDao(), db.cashSessionDao())
        refunds = RefundRepository(db.refundDao(), db.saleDao(), db.cashSessionDao(), db.opQueueDao(), db.inventoryDao(), db.settingsDao(), config)
    }

    @After
    fun tearDown() = db.close()

    /** The server's rows go through the real pull into the phone's own tables. */
    private suspend fun sync() {
        val sent = Json.parseToJsonElement(
            File(dir, "pull.json").readText().replace("{{since}}", Instant.now().minusSeconds(7200).toString()),
        ).jsonObject
        val currency = sent["currency"]!!.jsonObject
        api.pullData = sent["data"]!!.jsonObject.mapValues { (_, rows) -> rows.jsonArray.map { it.jsonObject } }
        api.pullExtra = {
            it.copy(currency = CurrencyView(currency["code"]!!.jsonPrimitive.content, currency["decimalPlaces"]!!.jsonPrimitive.content.toInt()))
        }
        SyncRepository(api, db, config).pull()
    }

    private suspend fun desk(): PaymentDesk {
        val open = db.cashSessionDao().open()
        val x = sessions.xReport()!!
        return PaymentDesk.of(
            sessions.till(), sales.terms(), TillPayment.Terms(config.currencyCode, config.currencyDecimals, null), open?.cashRegisterId,
            open?.let { CashSessionRepository.amountsOf(it.openingCurrenciesJson).keys },
            x.others.associate { it.currency to it.expected } + (config.currencyCode to BigDecimal.valueOf(x.expectedCash)),
            config.lastPullAt, System.currentTimeMillis(),
        )
    }

    private fun product(price: Int) = CartEngine.CartLine(
        lineId = "p$price", productId = "{{p$price}}", name = "Bottle $price", quantity = 1.0, baseUnitPrice = price.toDouble(),
    )

    /** A payment as the sheet makes it: [code] null is the company's currency; a wallet or bank payment names its tile. */
    private suspend fun pay(desk: PaymentDesk, amount: String, code: String? = null, tile: String? = null): SaleRepository.Tender {
        val t = tile?.let { label -> db.cashInventoryDao().paymentMethods().single { it.label == label } }
        assertEquals("the account decides the currency", code, if (t == null) code else t.accountCurrency)
        val rate = code?.let { desk.currency(it)!!.buy!! }
        val n = BigDecimal(amount)
        return SaleRepository.Tender(
            method = t?.kind ?: "cash",
            amount = (rate?.let { TillCurrencyEngine.valueAt(n, it.rate, desk.terms.decimals) } ?: n).toDouble(),
            reference = t?.let { "REF-$amount" },
            accountId = t?.accountId,
            currency = code, tenderAmount = n.takeIf { code != null }, rateId = rate?.rateId, rate = rate?.rate,
        )
    }

    /** Rings [lines] up as the sheet does: paid with [taken], the change given the way [way] names (else the first). */
    private suspend fun sell(
        lines: List<CartEngine.CartLine>,
        taken: List<SaleRepository.Tender>,
        way: String? = null,
        tip: Double = 0.0,
    ): SaleRepository.CompletedSale {
        val desk = desk()
        val sums = PaymentSums(CartEngine.totals(lines).total, tip, desk)
        val r = sums.result(taken)
        assertNull(r.problem)
        assertTrue("the bill is covered", r.complete)
        val ways = sums.changeWays(r)
        val change = (if (way == null) ways.firstOrNull() else ways.single { it.key == way })?.legs.orEmpty()
        assertNull(sums.result(taken, change).problem)
        return sales.checkout(
            cashier, lines, r.tenders, db.cashSessionDao().open()!!.id, tip = r.tip, change = change, orderType = "takeaway",
        )
    }

    private fun text(v: BigDecimal) = TillCurrencyEngine.input(v)

    @Test
    fun `a day in three currencies, from the server's rows to the batch it gets back`() = runBlocking {
        sync()
        assertEquals("both currencies are offered", setOf(strong, weak), sessions.till()!!.currencies.map { it.code }.toSet())

        // ---- the shift: 50 dollars from the safe, shillings and pounds brought in
        val options = sessions.openingOptions()
        assertEquals("only a safe or bank held in dollars", listOf("{{strongBank}}", "{{strongSafe}}"), options.otherSources[strong]!!.map { it.id }.sorted())
        assertEquals(setOf(strong, weak), options.otherDrawers["{{registerId}}"]!!.map { it.currency }.toSet())
        val shift = sessions.open(
            cashier, "{{registerId}}", 0.0, notes = "Dollar float from the safe",
            others = listOf(CashSessionRepository.OpeningCount(strong, BigDecimal("50"), "{{strongSafe}}")),
        )
        sessions.recordMovement(cashier, "pay_in", 200_000.0, "Change money", "{{equity}}")
        sessions.recordMovement(cashier, "pay_in", 10_000.0, "Small notes", "{{equity}}", currency = weak)
        val desk = desk()
        assertEquals(setOf(strong, weak), desk.cash.map { it.code }.toSet())
        assertEquals("100", text(desk.terms.rule!!.increment))

        // ---- sales
        val a = sell(listOf(product(35_000)), listOf(pay(desk, "10", strong)), way = strong)
        assertEquals("a dollar back, the rest in shillings", "1 / 100", a.changeLegs.joinToString(" / ") { text(it.amount) })
        val b = sell(listOf(product(120_875)), listOf(pay(desk, "5", strong), pay(desk, "101375", tile = "Mobile money")))
        assertEquals("nothing is rounded without shillings in cash", 120_875.0, b.totals.total, 0.0)
        val c = sell(listOf(product(35_000), product(39_285)), listOf(pay(desk, "20000", weak), pay(desk, "70000")))
        assertEquals("the shillings are rounded, so is the bill", 74_300.0, c.totals.total, 0.0)
        assertEquals("7700", c.changeLegs.joinToString { text(it.amount) })
        val d = sell(listOf(product(39_285)), listOf(pay(desk, "50000")))
        assertEquals(39_300.0, d.totals.total, 0.0)
        assertEquals(10_700.0, d.change, 0.0)
        sell(listOf(product(78_000)), listOf(pay(desk, "20", strong, tile = "Strong transfer")))
        val f = sell(listOf(product(35_000)), listOf(pay(desk, "40000")), tip = 2_000.0)
        assertEquals("the tip stays in the drawer", 3_000.0, f.change, 0.0)

        // ---- cash out, and goods back: the money goes back in shillings
        sessions.recordMovement(cashier, "pay_out", 20.0, "To the safe", "{{strongSafe}}", approval, currency = strong)
        val whole = refunds.refund(cashier, a.localId, "Wrong bottle", approval.managerId, approval.pin, stockDisposition = "no_return")
        assertEquals(35_000.0 to 35_000.0, whole.amount to whole.cashAmount)
        val part = refunds.refund(cashier, c.localId, "Broken", approval.managerId, approval.pin, listOf(RefundRepository.RefundLine(1, 1.0)), "no_return")
        assertEquals("cash goes back in steps too", 39_300.0 to 39_300.0, part.amount to part.cashAmount)

        // ---- the count: exactly what each drawer should hold
        val x = sessions.xReport()!!
        assertEquals("USD 50 + 10 − 1 + 5 − 20", "44", text(x.drawer(strong)!!.expected))
        assertEquals("30000", text(x.drawer(weak)!!.expected))
        // 200,000 − 100 + 62,300 + 39,300 + 35,000 + 2,000 tip − 35,000 − 39,300
        assertEquals(264_200.0, x.expectedCash, 0.0)
        assertEquals("the dollar account is not counted in shillings", mapOf("{{wallet}}" to 101_375.0), x.expectedByAccount.filterValues { it != 0.0 })
        sessions.close(
            cashier, x.expectedCash, null, x.expectedByAccount.filterKeys { it == "{{wallet}}" }, emptyMap(), null,
            x.others.associate { it.currency to it.expected },
        )
        val z = sessions.zReport(shift.id)!!
        assertEquals(0.0, z.variance!!, 0.0)
        assertTrue(z.others.all { it.difference!!.signum() == 0 })

        // ---- the wire
        SyncRepository(api, db, config).pushAll()
        val pushed = api.pushed.single()
        assertEquals("one batch, in the order it happened", (1L..pushed.ops.size).toList(), pushed.ops.map { it.deviceSeq })
        val ids = linkedMapOf<String, String>()
        var time = 0
        val wire = pretty.encodeToString(PushRequest.serializer(), pushed)
            .replace(UUID) { m -> ids.getOrPut(m.value) { "\$id${ids.size + 1}" } }
            .replace(OCCURRED) { m -> "${m.groupValues[1]}\"{{t${++time}}}\"" } + "\n"
        val golden = File(dir, "android.json")
        if (!golden.exists() || System.getenv("UPDATE_GOLDEN") == "1") golden.writeText(wire)
        assertEquals(Json.parseToJsonElement(golden.readText()), Json.parseToJsonElement(wire))
    }

    private companion object {
        val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        val OCCURRED = Regex("(\"occurredAt\"\\s*:\\s*)\"[^\"]+\"")
    }
}
