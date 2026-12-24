package com.poscafe.pos

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.local.entity.CashRegisterEntity
import com.poscafe.pos.data.local.entity.LedgerAccountEntity
import com.poscafe.pos.data.local.entity.SettingEntity
import com.poscafe.pos.data.repo.CashSessionRepository
import com.poscafe.pos.data.repo.CashSessionRepository.Approval
import com.poscafe.pos.data.repo.CashSessionRepository.OpeningCount
import com.poscafe.pos.data.repo.TillCurrencyEngine
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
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
 * A shift with drawers of other currencies (ADR-S106): the float, cash in and out and the count of each, under the rules
 * of the till's own drawer. The happy day, over the wire and into the books, is [TillCurrencyGoldenTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ShiftCurrencyTest {

    private lateinit var db: PosDatabase
    private lateinit var config: DeviceConfig
    private lateinit var shifts: CashSessionRepository
    private val manager = Approval("manager", "4321")

    @Before
    fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, PosDatabase::class.java).allowMainThreadQueries().build()
        config = DeviceConfig(context, context.getSharedPreferences("shift-currency-test", Context.MODE_PRIVATE))
        config.lastPullAt = System.currentTimeMillis()
        shifts = CashSessionRepository(
            db.cashSessionDao(), db.saleDao(), db.refundDao(), db.opQueueDao(), db.registerDao(),
            db.cashInventoryDao(), db.tabDao(), config, db.settingsDao(), db,
        )
        db.registerDao().upsertAll(listOf(CashRegisterEntity("reg", "T1", "Till 1", defaultAccountId = "drawer")))
        books(drawer = 50_000.0, usd = "20")
    }

    @After
    fun tearDown() = db.close()

    /** What a sync brings: the balances the ledger holds. */
    private suspend fun books(drawer: Double, usd: String, ssp: String = "0") {
        fun account(id: String, category: String?, classification: String, balance: Double?, roles: String) =
            LedgerAccountEntity(id, id, id, category, classification, category != null, balance, roles)
        db.cashInventoryDao().replaceAccounts(
            listOf(
                account("drawer", "cash", "asset", drawer, "drawer"),
                account("safe", "cash", "asset", 300_000.0, "float_source,pay_in,pay_out,expense_payment"),
                account("usd-drawer", "cash", "asset", usd.toDouble(), "drawer:USD"),
                account("usd-safe", "cash", "asset", 100.0, "float_source:USD,pay_in:USD,pay_out:USD"),
                account("owner", null, "equity", null, "pay_in,pay_out"),
                account("short", null, "expense", null, "cash_short_over,pay_out"),
            ),
        )
        fun currency(code: String, buy: String, sell: String) =
            """{"currencyCode":"$code","decimals":2,"allowChange":true,"buy":{"rateId":"$code-b","rate":"$buy"},"sell":{"rateId":"$code-s","rate":"$sell"}}"""
        fun drawer(code: String, balance: String) =
            """{"cashRegisterId":"reg","currencyCode":"$code","decimals":2,"accountId":"${code.lowercase()}-drawer","balance":"$balance"}"""
        db.settingsDao().upsertAll(
            listOf(
                SettingEntity(
                    TillCurrencyEngine.CURRENCIES_KEY,
                    """{"enabled":true,"baseCurrency":{"currencyCode":"UGX","decimals":0},"rateOldAfterHours":24,
                        "currencies":[${currency("USD", "3900", "3950")},${currency("SSP", "0.6", "0.62")}],
                        "drawers":[${drawer("USD", usd)},${drawer("SSP", ssp)}]}""",
                ),
            ),
        )
    }

    private suspend fun open(others: List<OpeningCount>, notes: String? = null, float: Double = 50_000.0) =
        shifts.open("cashier", "reg", float, notes = notes, others = others)

    private fun usd(amount: String, source: String? = null) = OpeningCount("USD", BigDecimal(amount), source)

    private suspend fun lastPayload(type: String): JsonObject =
        Json.parseToJsonElement(db.opQueueDao().queuedOfType(type).last().payloadJson).jsonObject

    private suspend fun refused(text: String, block: suspend () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull() ?: return fail("not refused: $text")
        assertTrue("${error.message}", error.message.orEmpty().contains(text))
    }

    @Test
    fun `a drawer nobody counted opens with what the books hold, and is not named`() = runBlocking {
        open(emptyList())
        assertNull(lastPayload("cash_session.open")["openingCurrencies"])
        assertEquals(listOf("USD 20", "SSP 0"), shifts.xReport()!!.others.map { TillCurrencyEngine.text(it.expected, it.currency) })
    }

    @Test
    fun `more dollars than the books hold need a safe held in dollars and a reason`() = runBlocking {
        refused("below the drawer's recorded USD 20") { open(listOf(usd("19"))) }
        refused("Choose where the extra USD 30 came from") { open(listOf(usd("50", "usd-safe"))) }
        refused("Choose where the extra USD 30 came from") { open(listOf(usd("50", "safe")), "Float") }
        refused("usd-safe only has USD 100 recorded") { open(listOf(usd("120.5", "usd-safe")), "Float") }
        refused("at most 2 decimals") { open(listOf(usd("20.555", "usd-safe")), "Float") }
        open(listOf(usd("50", "usd-safe"), OpeningCount("SSP", BigDecimal("0"))), "Float")
        assertEquals(
            """[{"currency":"USD","amount":50,"sourceAccountId":"usd-safe"}]""", lastPayload("cash_session.open")["openingCurrencies"].toString(),
        )
        assertEquals("50", TillCurrencyEngine.input(shifts.xReport()!!.drawer("USD")!!.expected))
    }

    @Test
    fun `dollars move to and from dollars only, and not more than the drawer holds`() = runBlocking {
        open(emptyList())
        val ctx = shifts.context(null)
        assertEquals("a safe in dollars, or an account that holds no cash", setOf("usd-safe", "owner"), ctx.counterparts("pay_in", "USD").map { it.id }.toSet())
        assertEquals(setOf("safe", "owner"), ctx.counterparts("pay_in", null).map { it.id }.toSet())
        refused("This register has no EUR drawer") { shifts.recordMovement("cashier", "pay_in", 5.0, "Float", "owner", currency = "EUR") }
        refused("at most 2 decimals") { shifts.recordMovement("cashier", "pay_in", 5.555, "Float", "usd-safe", currency = "USD") }
        refused("A manager must approve") { shifts.recordMovement("cashier", "pay_out", 5.0, "To the safe", "usd-safe", currency = "USD") }
        refused("does not hold that much") { shifts.recordMovement("cashier", "pay_out", 21.0, "To the safe", "usd-safe", manager, currency = "USD") }
        shifts.recordMovement("cashier", "pay_in", 10.0, "Change", "usd-safe", currency = "USD")
        shifts.recordMovement("cashier", "pay_out", 25.0, "To the safe", "usd-safe", manager, currency = "USD")
        val payload = lastPayload("cash_session.movement")
        assertEquals("\"USD\" 25.0", "${payload["currency"]} ${payload["amount"]}")
        val x = shifts.xReport()!!
        assertEquals("5", TillCurrencyEngine.input(x.drawer("USD")!!.expected))
        assertEquals("the shillings did not move", 50_000.0, x.expectedCash, 0.0)
    }

    @Test
    fun `every drawer that holds money is counted, and a difference in any of them is explained`() = runBlocking {
        open(emptyList())
        refused("Count the USD drawer before closing") { shifts.close("cashier", 50_000.0, null) }
        refused("Explain the difference") { shifts.close("cashier", 50_000.0, null, others = mapOf("USD" to BigDecimal("18"))) }
        // two dollars are worth less than the limit, six are not
        refused("A manager must approve") { shifts.close("cashier", 50_000.0, "Lost", others = mapOf("USD" to BigDecimal("14"))) }
        shifts.close("cashier", 50_000.0, "Lost", others = mapOf("USD" to BigDecimal("18"), "SSP" to BigDecimal("0")))
        assertEquals("an empty drawer that stayed empty is not named", """[{"currency":"USD","counted":18}]""",
            lastPayload("cash_session.close")["closingCurrencies"].toString())
        val z = shifts.zReport(db.cashSessionDao().lastClosed("reg")!!.id)!!
        assertEquals("-2", TillCurrencyEngine.input(z.others.single { it.currency == "USD" }.difference!!))
    }

    @Test
    fun `differences in several drawers count together, and an unknown rate asks for the manager`() {
        val till = runBlocking { shifts.till() }
        fun needs(own: Double, vararg others: Pair<String, String>) =
            CashSessionRepository.needsManager(own, others.map { (c, a) -> c to BigDecimal(a) }, till)
        assertEquals(listOf(false, true, false, true, true),
            listOf(needs(19_999.0), needs(-20_000.0), needs(0.0, "USD" to "4"), needs(1_000.0, "USD" to "-4"), needs(0.0, "EUR" to "0.01")))
    }

    @Test
    fun `without a connection the next shift starts from what the last one counted`() = runBlocking {
        open(emptyList())
        shifts.recordMovement("cashier", "pay_in", 30.0, "Change", "usd-safe", currency = "USD")
        shifts.recordMovement("cashier", "pay_in", 100_000.0, "Change", "safe")
        shifts.close("cashier", 150_000.0, null, others = mapOf("USD" to BigDecimal("50"), "SSP" to BigDecimal("0")))
        // the balances on this device are still those of the last sync, 50,000 and USD 20
        val options = shifts.openingOptions()
        assertEquals(150_000.0, options.drawerBalance["reg"]!!, 0.0)
        assertEquals(listOf("USD 50", "SSP 0"), options.otherDrawers["reg"]!!.map { TillCurrencyEngine.text(it.balance, it.currency) })
        refused("below the drawer's recorded 150,000") { open(listOf(usd("50"))) }
        open(listOf(usd("50")), float = 150_000.0)
        val payload = lastPayload("cash_session.open")
        assertNull("nothing was added", payload["openingSourceAccountId"])
        assertNull(payload["openingCurrencies"])
    }

    @Test
    fun `once the close is on the server the books of the last sync count again`() = runBlocking {
        open(emptyList())
        shifts.close("cashier", 50_000.0, null, others = mapOf("USD" to BigDecimal("20")))
        db.opQueueDao().queuedInOrder().forEach { db.opQueueDao().mark(it.opId, "pushed", null) }
        assertEquals("not synced since the close", 50_000.0, shifts.openingOptions().drawerBalance["reg"]!!, 0.0)
        // the office banked 15 dollars of the closed shift; the next sync brings what is left
        config.lastPullAt = System.currentTimeMillis() + 1
        books(drawer = 50_000.0, usd = "5")
        assertEquals("5", TillCurrencyEngine.input(shifts.openingOptions().otherDrawers["reg"]!!.first().balance))
        open(listOf(usd("5")))
        assertNull(lastPayload("cash_session.open")["openingCurrencies"])
    }
}
