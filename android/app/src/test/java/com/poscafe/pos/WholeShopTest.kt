package com.poscafe.pos

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.repo.WholeShop
import com.poscafe.pos.di.AppModule
import com.poscafe.pos.sync.SyncSnapshot
import com.poscafe.pos.ui.components.waitingLine
import com.poscafe.pos.ui.screens.report.dataAsOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** The whole shop's figures, how old they are, where requests go, and the line about what waits. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class WholeShopTest {

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject
    private val juba = ZoneId.of("Africa/Juba")

    @Test
    fun `figures are read from the two reports`() {
        val sales = json(
            """{"totals":{"grossSales":"120.00","netSales":"100.00","refunds":"20.00","orders":4,"avgOrderValue":"30.00","discounts":"1.00","taxes":"0.00"},
            "byMethod":[{"method":"cash","count":3,"total":"40.00"},{"method":null,"count":1,"total":"60.00"}]}""",
        )
        val f = WholeShop.read(sales, json("""{"totals":{"costOfSales":"70.00","grossProfit":"30.00","expenses":null,"netProfit":null}}"""), null)
        assertEquals(100.0, f.net, 0.0)
        assertEquals(4, f.receipts)
        assertEquals(listOf("other", "cash"), f.byMethod.map { it.method })
        assertEquals(WholeShop.Profit(70.0, 30.0, null, null), f.profit)
        assertNull(WholeShop.read(sales, null, null).profit)
    }

    @Test
    fun `only a copy says how old its data is`() {
        assertNull(WholeShop.asOf(json("""{"readOnly":false,"dataAsOf":null}""")))
        val at = WholeShop.asOf(json("""{"readOnly":true,"dataAsOf":"2027-01-02T11:05:30.120Z"}"""))!!
        assertEquals("Data as of 13:05", dataAsOf(at, juba, LocalDate.of(2027, 1, 2)))
        assertEquals("Data as of 2 Jan, 13:05", dataAsOf(at, juba, LocalDate.of(2027, 1, 3)))
    }

    @Test
    fun `the waiting line says how many, since when, and the last contact`() {
        val now = Instant.parse("2027-01-02T12:00:00Z").toEpochMilli()
        val s = SyncSnapshot(queued = 3, lastSyncAt = now - 5 * 60_000, waitingSince = now - 55 * 60_000)
        assertEquals("3 changes waiting since 13:05 · last contact 5 min ago", waitingLine(s, now, juba))
        assertEquals(
            "1 change waiting since 1 Jan, 14:00 · last contact never",
            waitingLine(SyncSnapshot(queued = 1, waitingSince = now - 24 * 3_600_000), now, juba),
        )
        assertNull(waitingLine(SyncSnapshot(), now, juba))
    }

    @Test
    fun `loss prevention and the whole shop are asked under the configured address once`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = DeviceConfig(context, context.getSharedPreferences("whole-shop", Context.MODE_PRIVATE))
        config.serverUrl = "https://erp.example.com/api/v1/"
        val asked = mutableListOf<String>()
        val client = AppModule.okHttp(config).newBuilder().addInterceptor { chain ->
            asked += chain.request().url.toString()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("{}".toResponseBody("application/json".toMediaType())).build()
        }.build()
        AppModule.lpApi(client, config).cases("Bearer x", mapOf("state" to "open"))
        AppModule.wholeShopApi(client).mode()
        AppModule.wholeShopApi(client).sales("Bearer x", "2027-01-01", "2027-01-02")
        assertEquals(
            listOf(
                "https://erp.example.com/api/v1/loss-prevention/cases?state=open",
                "https://erp.example.com/api/v1/server/mode",
                "https://erp.example.com/api/v1/pos/reports/sales-summary?fromDate=2027-01-01&toDate=2027-01-02&groupBy=day",
            ),
            asked,
        )
    }
}
