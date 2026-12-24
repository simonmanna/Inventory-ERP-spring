package com.poscafe.pos.ui.screens.report

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.poscafe.pos.data.local.entity.LocalCashMovementEntity
import com.poscafe.pos.data.local.entity.LocalCashSessionEntity
import com.poscafe.pos.data.local.entity.LocalRefundEntity
import com.poscafe.pos.data.local.entity.LocalSaleEntity
import com.poscafe.pos.data.repo.CashSessionRepository
import com.poscafe.pos.data.repo.PosReport
import com.poscafe.pos.ui.theme.PosTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/**
 * The POS report as the owner's mock-up draws it (2026-12-21): receipts with customer, time, amount and status, the
 * KPI cards, the tabs, the receipt detail and the alerts. Renders real pixels (Robolectric native graphics); set
 * POS_SNAPSHOT_DIR to keep the PNGs.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = android.app.Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
class PosReportScreenTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val zone: ZoneId = ZoneId.systemDefault()
    private val today: LocalDate = LocalDate.now(zone)
    private val yesterday: LocalDate = today.minusDays(1)
    private fun at(d: LocalDate, h: Int, m: Int) = d.atTime(h, m).atZone(zone).toInstant().toEpochMilli()

    /** A small Kampala shop: product id → name, price, cost, group. */
    private data class Product(val id: String, val name: String, val price: Double, val cost: Double, val group: String)
    private val phone = Product("p-a15", "Samsung Galaxy A15", 620_000.0, 520_000.0, "Phones & Electronics")
    private val buds = Product("p-buds", "Wireless earbuds", 160_000.0, 110_000.0, "Phones & Electronics")
    private val chair = Product("p-chair", "Office chair", 320_000.0, 230_000.0, "Furniture")
    private val lamp = Product("p-lamp", "Desk lamp", 75_000.0, 45_000.0, "Furniture")
    private val rice = Product("p-rice", "Rice 25 kg", 135_000.0, 112_000.0, "Groceries")
    private val sugar = Product("p-sugar", "Sugar 25 kg", 180_000.0, 150_000.0, "Groceries")
    private val oil = Product("p-oil", "Cooking oil 20 L", 210_000.0, 176_000.0, "Groceries")
    private val catalog = listOf(phone, buds, chair, lamp, rice, sugar, oil).associateBy { it.id }

    private fun sale(
        id: String,
        number: String,
        d: LocalDate,
        h: Int,
        m: Int,
        lines: List<Pair<Product, Int>>,
        tenders: List<Pair<String, Double>>,
        type: String = "takeaway",
        status: String = "pushed",
        cashier: String = "u1",
        session: String? = "s-open",
    ): LocalSaleEntity {
        val total = lines.sumOf { (p, q) -> p.price * q }
        return LocalSaleEntity(
            id = id, occurredAt = at(d, h, m), actorUserId = cashier, cashSessionLocalId = session, tableId = null,
            orderType = type, provisionalNumber = "D1-$id", subtotal = total, taxAmount = Math.round(total * 18 / 118).toDouble(),
            total = total,
            tendersJson = tenders.joinToString(",", "[", "]") { (method, amount) -> """{"method":"$method","amount":$amount}""" },
            linesJson = lines.joinToString(",", "[", "]") { (p, q) ->
                """{"productId":"${p.id}","description":"${p.name}","quantity":$q,"unitPrice":${p.price}}"""
            },
            syncStatus = status, serverInvoiceId = if (status == "pushed") "inv-$id" else null,
            finalInvoiceNumber = if (status == "pushed") number else null, lastError = if (status == "failed") "Product archived" else null,
        )
    }

    private val sales = listOf(
        sale("1045", "S-2026-1221-1045", today, 16, 45, listOf(chair to 1), listOf("cash" to 320_000.0)),
        sale("1044", "S-2026-1221-1044", today, 15, 32, listOf(phone to 1, buds to 1), listOf("card" to 780_000.0), type = "delivery", cashier = "u2"),
        sale("1043", "S-2026-1221-1043", today, 14, 20, listOf(rice to 2, sugar to 1), listOf("mobile_money" to 450_000.0)),
        sale("1042", "S-2026-1221-1042", today, 13, 15, listOf(oil to 1), listOf("cash" to 210_000.0), status = "queued"),
        sale("1041", "S-2026-1221-1041", today, 12, 40, listOf(phone to 1), listOf("card" to 620_000.0), cashier = "u2"),
        sale("1040", "S-2026-1221-1040", today, 11, 28, listOf(lamp to 2, buds to 1), listOf("cash" to 150_000.0, "mobile_money" to 160_000.0)),
        sale("1039", "S-2026-1221-1039", today, 10, 5, listOf(lamp to 1, sugar to 1), listOf("mobile_money" to 255_000.0), type = "dine_in"),
        sale("1038", "S-2026-1221-1038", today, 9, 12, listOf(rice to 1), listOf("cash" to 135_000.0)),
        // Yesterday, for the comparison.
        sale("0990", "S-2026-1220-0990", yesterday, 10, 0, listOf(phone to 1, chair to 1), listOf("card" to 940_000.0), session = "s-y"),
        sale("0991", "S-2026-1220-0991", yesterday, 13, 0, listOf(rice to 4, oil to 2), listOf("cash" to 960_000.0), session = "s-y"),
        sale("0992", "S-2026-1220-0992", yesterday, 17, 0, listOf(buds to 2, lamp to 3), listOf("mobile_money" to 545_000.0), session = "s-y"),
    )
    private val refunds = listOf(
        LocalRefundEntity("rf1", "1038", "inv-1038", "refund", "Bag torn", 135_000.0, null, "s-open", at(today, 9, 40), "pushed", null),
    )
    private val moves = listOf(
        LocalCashMovementEntity("mv1", "s-open", "pay_in", 50_000.0, "Float top-up", at(today, 8, 30), "pushed"),
        LocalCashMovementEntity("mv2", "s-open", "pay_out", 20_000.0, "Boda fuel for delivery", at(today, 15, 50), "pushed"),
    )
    private val customers = mapOf("1044" to "John Kamau", "1043" to "Mary Achieng", "1041" to "David Ochieng", "1039" to "Grace Nambi")
    private val lookups = PosReport.Lookups(
        cashierName = { mapOf("u1" to "Sarah Nakato", "u2" to "Peter Okello")[it] ?: "Unknown" },
        groupOf = { _, product -> catalog[product]?.group ?: "Other" },
        unitCostOf = { _, product -> catalog[product]?.cost ?: 0.0 },
        customerOf = { customers[it] },
    )

    private val openShift = LocalCashSessionEntity(
        id = "s-open", cashRegisterId = "r1", actorUserId = "u1", openedAt = at(today, 8, 0), closedAt = null,
        openingFloat = 100_000.0, closingCounted = null, varianceReason = null, status = "open", syncStatus = "pushed", serverId = "srv-1",
    )
    private val earlyShift = LocalCashSessionEntity(
        id = "s-early", cashRegisterId = "r2", actorUserId = "u2", openedAt = at(today, 6, 30), closedAt = at(today, 7, 55),
        openingFloat = 50_000.0, closingCounted = 48_000.0, varianceReason = "Change given twice", status = "closed",
        syncStatus = "pushed", serverId = "srv-2",
    )

    private fun shifts() = listOf(
        PosReportViewModel.ShiftRow(
            openShift, "Front till", "Sarah Nakato",
            CashSessionRepository.LocalZReport(openShift, 8, 3_080_000.0, 135_000.0, 50_000.0, 20_000.0, 810_000.0, null, null),
            listOf(
                PosReport.Bucket("card", "Card", 2, 0.0, 1_400_000.0),
                PosReport.Bucket("cash", "Cash", 4, 0.0, 815_000.0),
                PosReport.Bucket("mobile_money", "Mobile money", 3, 0.0, 865_000.0),
            ),
        ),
        PosReportViewModel.ShiftRow(
            earlyShift, "Back counter", "Peter Okello",
            CashSessionRepository.LocalZReport(earlyShift, 0, 0.0, 0.0, 0.0, 0.0, 50_000.0, 48_000.0, -2_000.0),
            emptyList(),
        ),
    )

    private fun ui(salesRows: List<LocalSaleEntity> = sales, standalone: Boolean = false): ReportUi {
        val f = PosReport.Filter(today, today)
        val r = PosReport.build(salesRows, refunds, moves, f, zone, lookups)
        val prev = PosReport.build(salesRows, refunds, moves, PosReport.Filter(yesterday, yesterday), zone, lookups)
        val shifts = shifts()
        return ReportUi(
            period = PosReportViewModel.Period.Today,
            preset = null,
            customLabel = "Custom",
            compareLabel = "vs yesterday",
            filter = f,
            result = r,
            previous = prev,
            shifts = shifts,
            options = PosReportViewModel.Options(
                cashiers = r.byCashier.map { PosReportViewModel.Option(it.key, it.label) },
                methods = r.byMethod.map { PosReportViewModel.Option(it.key, it.label) },
            ),
            attention = PosReportViewModel.attentionFor(r, shifts, f.from, standalone, zone),
            loading = false,
            zone = zone,
            standalone = standalone,
            canOpenSettings = true,
        )
    }

    private var home = 0
    private var salesNav = 0
    private var settings = 0

    private fun show(ui: ReportUi = ui(), dark: Boolean = false, tab: ReportTab = ReportTab.Records) {
        compose.setContent {
            PosTheme(darkTheme = dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    PosReportContent(
                        ui,
                        ReportActions(onHome = { home++ }, onSales = { salesNav++ }, onSettings = { settings++ }),
                        startTab = tab,
                    )
                }
            }
        }
    }

    @Test
    fun `sales records show receipts with customer, time, amount and status`() {
        show()
        listOf("POS", "Sales Records", "Today", "This Week", "Total Sales", "Total Profit", "Total Orders").forEach {
            compose.onNodeWithText(it, useUnmergedTree = true).assertIsDisplayed()
        }
        compose.onNodeWithText("#S-2026-1221-1045").assertIsDisplayed()
        compose.onNodeWithText("John Kamau").assertIsDisplayed()
        compose.onNodeWithText("UGX 780,000").assertIsDisplayed()
        // 8 receipts today, 3 yesterday.
        compose.onNodeWithText("8").assertIsDisplayed()
        // Total Sales on its card, and again as the first of the three lines under the cards.
        compose.onAllNodesWithText("UGX 3,080,000").assertCountEquals(2)
        compose.onNode(hasText("Sales") and hasText("UGX 3,080,000")).assertIsDisplayed()
        // The 135,000 refund given today comes off: 2,945,000 net sales.
        compose.onNodeWithText("−UGX 135,000").assert(hasText("Refunds")).assertIsDisplayed()
        compose.onNodeWithText("Net sales").assert(hasText("UGX 2,945,000")).assertIsDisplayed()
        // 3,080,000 against 2,445,000 yesterday; 8 receipts against 3.
        compose.onNodeWithText("+26.0%").assertIsDisplayed()
        compose.onNodeWithText("+166.7%").assertIsDisplayed()
        snapshot("report-records")
    }

    @Test
    @Config(qualifiers = "w411dp-h2000dp-xhdpi")
    fun `the full list, its status chips and footer`() {
        show()
        // Not synced yet: still its provisional number, with a pending pill.
        compose.onNodeWithText("#D1-1042").assertIsDisplayed()
        compose.onNodeWithText("Pending sync · 1").assertIsDisplayed()
        compose.onNodeWithText("Refunds · 1").assertIsDisplayed()
        compose.onNodeWithText("Refunded").assertIsDisplayed()
        compose.onNodeWithText("Showing 1 – 8 of 8 sales · UGX 3,080,000").assertIsDisplayed()
        snapshot("report-records-full")
        compose.onNodeWithText("Pending sync · 1").performClick()
        compose.onNodeWithText("#D1-1042").assertIsDisplayed()
        compose.onNodeWithText("#S-2026-1221-1045").assertDoesNotExist()
    }

    @Test
    fun `search finds a receipt by customer`() {
        show()
        compose.onNode(hasSetTextAction()).performTextInput("Kamau")
        compose.onNodeWithText("#S-2026-1221-1044").assertIsDisplayed()
        compose.onNodeWithText("#S-2026-1221-1045").assertDoesNotExist()
    }

    @Test
    fun `bottom bar leads home, to the till and to settings`() {
        show()
        compose.onNodeWithText("Home").performClick()
        // "Sales" is also the first line under the totals; the bottom bar's is the one that opens the till.
        compose.onNode(hasText("Sales") and hasClickAction()).performClick()
        compose.onNodeWithText("Settings").performClick()
        assertEquals(listOf(1, 1, 1), listOf(home, salesNav, settings))
    }

    @Test
    fun `alerts cover pending receipts, refunds and a short drawer`() {
        val u = ui()
        val titles = u.attention.map { it.title }
        assertTrue(titles.toString(), titles.any { it.startsWith("1 receipt waiting to sync") })
        assertTrue(titles.toString(), titles.any { it.startsWith("1 refund") })
        assertTrue(titles.toString(), titles.any { it == "Back counter closed UGX 2,000 short" })
        compose.setContent { PosTheme(darkTheme = false) { Box(Modifier.background(MaterialTheme.colorScheme.surface)) { AttentionList(u.attention) {} } } }
        compose.onNodeWithText("Needs attention").assertIsDisplayed()
        snapshot("report-alerts")
    }

    @Test
    fun `the bell counts the alerts`() {
        show()
        compose.onNodeWithContentDescription("3 alerts").assertIsDisplayed()
    }

    @Test
    fun `receipt detail shows lines, payments, profit and sync`() {
        val u = ui()
        val s = u.result!!.sales.first { it.id == "1044" }
        compose.setContent { PosTheme(darkTheme = false) { Box(Modifier.background(MaterialTheme.colorScheme.surface)) { ReceiptDetailContent(s, u) } } }
        listOf("John Kamau", "Peter Okello", "Samsung Galaxy A15", "Wireless earbuds", "Card", "Synced to the back office.").forEach {
            assertTrue(it, compose.onAllNodesWithText(it, substring = true).fetchSemanticsNodes().isNotEmpty())
        }
        snapshot("report-receipt-detail")
    }

    @Test
    @Config(qualifiers = "w411dp-h2400dp-xhdpi")
    fun `overview tab`() {
        show(tab = ReportTab.Overview)
        compose.onNodeWithText("Sales trend").assertIsDisplayed()
        // Net sales and refunds moved up to the three lines; the tiles left are after refunds.
        compose.onNodeWithText("Gross margin").assertIsDisplayed()
        compose.onNodeWithText("on 2.9M net sales").assertIsDisplayed()
        compose.onNodeWithText("Refunds & voids").assertDoesNotExist()
        compose.onNodeWithText("Payment mix").assertIsDisplayed()
        snapshot("report-overview")
    }

    @Test
    @Config(qualifiers = "w411dp-h2000dp-xhdpi")
    fun `items, groups, shifts and cash tabs`() {
        show(tab = ReportTab.Items)
        compose.onNodeWithText("Samsung Galaxy A15").assertIsDisplayed()
        snapshot("report-items")
        // The tab row scrolls sideways on a phone: bring each tab on screen before tapping it.
        compose.onNodeWithText("Item groups").performScrollTo().performClick()
        compose.onNodeWithText("Item group sales").assertIsDisplayed()
        snapshot("report-groups")
        compose.onNodeWithText("Shifts").performScrollTo().performClick()
        compose.onNodeWithText("Front till").assertIsDisplayed()
        snapshot("report-shifts")
        compose.onNodeWithText("Cash flow").performScrollTo().performClick()
        compose.onNodeWithText("Drawer movements").assertIsDisplayed()
        snapshot("report-cash")
    }

    @Test
    @Config(qualifiers = "w411dp-h1800dp-xhdpi")
    fun `dark theme`() {
        show(dark = true)
        compose.onNodeWithText("#S-2026-1221-1045").assertIsDisplayed()
        snapshot("report-records-dark")
    }

    @Test
    fun `a quiet day says so`() {
        show(ui(salesRows = emptyList()))
        compose.onNodeWithText("No sales in this period").assertIsDisplayed()
        snapshot("report-empty")
    }

    /** Writes the rendered window to $POS_SNAPSHOT_DIR (or build/report-snapshots) for a visual check. */
    private fun snapshot(name: String) {
        val dir = File(System.getenv("POS_SNAPSHOT_DIR") ?: "build/report-snapshots").apply { mkdirs() }
        compose.waitForIdle()
        // captureToImage() times out under Robolectric on this Compose version; draw the view directly.
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
