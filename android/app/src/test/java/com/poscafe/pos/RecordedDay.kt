package com.poscafe.pos

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.remote.CurrencyView
import com.poscafe.pos.data.repo.CashSessionRepository
import com.poscafe.pos.data.repo.PaymentDesk
import com.poscafe.pos.data.repo.RefundRepository
import com.poscafe.pos.data.repo.SaleRepository
import com.poscafe.pos.data.repo.SyncRepository
import com.poscafe.pos.data.repo.TillCurrencyEngine
import com.poscafe.pos.data.repo.TillPayment
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import java.io.File
import java.math.BigDecimal
import java.time.Instant

/**
 * A phone that is recorded for the server (`contract-tests/sync-protocol/till-currency`): its real repositories on what
 * the server itself sent it ([sent], kept current by the backend's `PosTillCurrencyPhoneIT`), which then replays the
 * recording. Ids and times stand in it as `$id1` and `{{t1}}`, and what belongs to the company as `{{wallet}}`.
 */
abstract class RecordedDay(private val sent: String) {

    protected lateinit var db: PosDatabase
    protected lateinit var config: DeviceConfig
    protected lateinit var sessions: CashSessionRepository
    protected lateinit var sales: SaleRepository
    protected lateinit var refunds: RefundRepository
    protected val api = SyncRepositoryTest.FakeApi()
    protected val dir = File("../../contract-tests/sync-protocol/till-currency")

    protected val cashier = "{{cashier}}"
    protected val strong = "{{strong}}"
    protected val weak = "{{weak}}"
    protected val approval = CashSessionRepository.Approval("{{manager}}", "{{managerPin}}")

    @Before
    fun setUpPhone() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, PosDatabase::class.java).allowMainThreadQueries().build()
        config = DeviceConfig(context, context.getSharedPreferences(javaClass.simpleName, Context.MODE_PRIVATE))
        config.serverUrl = "http://192.168.1.10:8080/api/v1/"
        config.deviceId = "{{deviceId}}"
        config.prefix = "D1"
        config.deviceToken = "token"
        config.legacyMenuQueueRescaled = true
        config.catalogUnitsVersion = SyncRepository.CATALOG_UNITS_VERSION
        sessions = CashSessionRepository(
            db.cashSessionDao(), db.saleDao(), db.refundDao(), db.opQueueDao(), db.registerDao(),
            db.cashInventoryDao(), db.tabDao(), config, db.settingsDao(), db,
        )
        sales = SaleRepository(db.saleDao(), db.opQueueDao(), db.inventoryDao(), config, db, db.settingsDao(), db.menuDao(), db.cashSessionDao())
        refunds = RefundRepository(
            db.refundDao(), db.saleDao(), db.cashSessionDao(), db.opQueueDao(), db.inventoryDao(), db.settingsDao(), config, sessions, db,
        )
    }

    @After
    fun closeDb() = db.close()

    /** The server's rows go through the real pull into the phone's own tables. */
    protected suspend fun sync() {
        val pull = Json.parseToJsonElement(
            File(dir, sent).readText().replace("{{since}}", Instant.now().minusSeconds(7200).toString()),
        ).jsonObject
        val currency = pull["currency"]!!.jsonObject
        api.pullData = pull["data"]!!.jsonObject.mapValues { (_, rows) -> rows.jsonArray.map { it.jsonObject } }
        api.pullExtra = {
            it.copy(currency = CurrencyView(currency["code"]!!.jsonPrimitive.content, currency["decimalPlaces"]!!.jsonPrimitive.content.toInt()))
        }
        SyncRepository(api, db, config).pull()
    }

    /** What the payment sheet offers right now. */
    protected suspend fun desk(): PaymentDesk {
        val open = db.cashSessionDao().open()
        val x = sessions.xReport()!!
        return PaymentDesk.of(
            sessions.till(), sales.terms(), TillPayment.Terms(config.currencyCode, config.currencyDecimals, null), open?.cashRegisterId,
            open?.let { CashSessionRepository.amountsOf(it.openingCurrenciesJson).keys },
            x.others.associate { it.currency to it.expected } + (config.currencyCode to BigDecimal.valueOf(x.expectedCash)),
            config.lastPullAt, System.currentTimeMillis(),
        )
    }

    /** A payment as the sheet makes it: [code] null is the company's currency; a wallet or bank payment names its tile. */
    protected suspend fun pay(desk: PaymentDesk, amount: String, code: String? = null, tile: String? = null): SaleRepository.Tender {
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

    /** [wire] with the ids and times of this run as placeholders, held to the recording [name]. */
    protected fun recorded(name: String, wire: String) {
        val ids = linkedMapOf<String, String>()
        var time = 0
        val text = wire.replace(UUID) { m -> ids.getOrPut(m.value) { "\$id${ids.size + 1}" } }
            .replace(OCCURRED) { m -> "${m.groupValues[1]}\"{{t${++time}}}\"" } + "\n"
        val golden = File(dir, name)
        if (!golden.exists() || System.getenv("UPDATE_GOLDEN") == "1") golden.writeText(text)
        assertEquals(Json.parseToJsonElement(golden.readText()), Json.parseToJsonElement(text))
    }

    private companion object {
        val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        val OCCURRED = Regex("(\"occurredAt\"\\s*:\\s*)\"[^\"]+\"")
    }
}
