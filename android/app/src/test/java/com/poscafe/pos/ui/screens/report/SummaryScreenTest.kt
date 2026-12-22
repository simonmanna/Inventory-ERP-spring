package com.poscafe.pos.ui.screens.report

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.poscafe.pos.data.local.entity.ExpenseEntity
import com.poscafe.pos.data.local.entity.LocalRefundEntity
import com.poscafe.pos.data.local.entity.LocalSaleEntity
import com.poscafe.pos.data.repo.PosReport
import com.poscafe.pos.data.repo.PosSummary
import com.poscafe.pos.ui.screens.report.PosReportViewModel.Option
import com.poscafe.pos.ui.screens.report.PosReportViewModel.Period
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
import java.time.format.DateTimeFormatter

/**
 * The Summary screen: sales, expenses, and sales against the cost of goods, with period chips and filters. Renders real
 * pixels (Robolectric native graphics); set POS_SNAPSHOT_DIR to keep the PNGs.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = android.app.Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
class SummaryScreenTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val zone: ZoneId = ZoneId.systemDefault()
    private val today: LocalDate = LocalDate.now(zone)
    private val yesterday: LocalDate = today.minusDays(1)
    private fun at(d: LocalDate, h: Int, m: Int = 0) = d.atTime(h, m).atZone(zone).toInstant().toEpochMilli()

    /** A small shop: product id → price and cost. */
    private data class Product(val id: String, val name: String, val price: Double, val cost: Double)
    private val rice = Product("p-rice", "Rice 25 kg", 135_000.0, 95_000.0)
    private val sugar = Product("p-sugar", "Sugar 25 kg", 180_000.0, 125_000.0)
    private val oil = Product("p-oil", "Cooking oil 20 L", 210_000.0, 150_000.0)
    private val chair = Product("p-chair", "Office chair", 320_000.0, 190_000.0)
    private val buds = Product("p-buds", "Wireless earbuds", 160_000.0, 85_000.0)
    private val catalog = listOf(rice, sugar, oil, chair, buds).associateBy { it.id }

    private fun sale(
        id: String,
        d: LocalDate,
        h: Int,
        lines: List<Pair<Product, Int>>,
        tenders: List<Pair<String, Double>>,
        cashier: String = "u1",
    ): LocalSaleEntity {
        val total = lines.sumOf { (p, q) -> p.price * q }
        return LocalSaleEntity(
            id = id, occurredAt = at(d, h), actorUserId = cashier, cashSessionLocalId = "s1", tableId = null,
            orderType = "takeaway", provisionalNumber = "D1-$id", subtotal = total, taxAmount = Math.round(total * 18 / 118).toDouble(),
            total = total,
            tendersJson = tenders.joinToString(",", "[", "]") { (method, amount) -> """{"method":"$method","amount":$amount}""" },
            linesJson = lines.joinToString(",", "[", "]") { (p, q) ->
                """{"productId":"${p.id}","description":"${p.name}","quantity":$q,"unitPrice":${p.price}}"""
            },
            syncStatus = "pushed", serverInvoiceId = "inv-$id", finalInvoiceNumber = "S-$id", lastError = null,
        )
    }

    private val sales = listOf(
        sale("1", today, 9, listOf(rice to 1), listOf("cash" to 135_000.0)),
        sale("2", today, 10, listOf(sugar to 1, oil to 1), listOf("mobile_money" to 390_000.0)),
        sale("3", today, 12, listOf(chair to 1), listOf("card" to 320_000.0), cashier = "u2"),
        sale("4", today, 14, listOf(buds to 2), listOf("cash" to 120_000.0, "card" to 200_000.0), cashier = "u2"),
        sale("5", today, 16, listOf(rice to 2), listOf("cash" to 270_000.0)),
        // Yesterday, for the comparison.
        sale("y1", yesterday, 11, listOf(chair to 1), listOf("card" to 320_000.0)),
        sale("y2", yesterday, 15, listOf(oil to 2), listOf("cash" to 420_000.0)),
        sale("y3", yesterday, 17, listOf(rice to 3), listOf("mobile_money" to 405_000.0)),
    )
    private val refunds = listOf(
        LocalRefundEntity("rf1", "1", "inv-1", "refund", "Bag torn", 135_000.0, null, "s1", at(today, 9, 40), "pushed", null),
    )

    private fun expense(id: String, category: String, amount: Double, d: LocalDate, h: Int, method: String = "cash", actor: String = "u1") =
        ExpenseEntity(id, category, null, amount, method, null, "s1", actor, at(d, h), at(d, h))

    private val expenses = listOf(
        expense("e1", "Transport", 45_000.0, today, 8),
        expense("e2", "transport", 30_000.0, today, 13, method = "mobile_money", actor = "u2"),
        expense("e3", "Electricity", 85_000.0, today, 11, method = "mobile_money"),
        expense("e4", "Cleaning", 20_000.0, today, 15),
        expense("e5", "Airtime", 10_000.0, today, 15, method = "mobile_money"),
        expense("e6", "Repairs", 25_000.0, today, 16),
        expense("e7", "Stationery", 8_000.0, today, 16),
        expense("y-e1", "Transport", 40_000.0, yesterday, 9),
        expense("y-e2", "Cleaning", 20_000.0, yesterday, 15),
    )

    private val lookups = PosReport.Lookups(
        cashierName = { mapOf("u1" to "Sarah Nakato", "u2" to "Peter Okello")[it] ?: "Unknown" },
        groupOf = { _, _ -> "Goods" },
        unitCostOf = { _, product -> catalog[product]?.cost ?: 0.0 },
    )

    private val options = SummaryViewModel.Options(
        cashiers = listOf(Option("u2", "Peter Okello"), Option("u1", "Sarah Nakato")),
        methods = listOf(Option("cash", "Cash"), Option("card", "Card"), Option("mobile_money", "Mobile money")),
    )

    private fun ui(
        saleRows: List<LocalSaleEntity> = sales,
        expenseRows: List<ExpenseEntity> = expenses,
        refundRows: List<LocalRefundEntity> = refunds,
        cashierId: String? = null,
        method: String? = null,
    ): SummaryUi {
        val w = ReportWindow.of(Period.Today, today)!!
        val (pf, pt) = w.previous
        fun startOf(d: LocalDate) = d.atStartOfDay(zone).toInstant().toEpochMilli()
        val f = PosReport.Filter(w.from, w.to, cashierId = cashierId, method = method)
        val r = PosReport.build(saleRows, refundRows, emptyList(), f, zone, lookups)
        val p = PosReport.build(saleRows, refundRows, emptyList(), f.copy(from = pf, to = pt), zone, lookups)
        return SummaryUi(
            window = w, cashierId = cashierId, method = method,
            now = PosSummary.figures(r, PosSummary.expenses(expenseRows, startOf(w.from), startOf(w.to.plusDays(1)), cashierId, method)),
            before = PosSummary.figures(p, PosSummary.expenses(expenseRows, startOf(pf), startOf(pt.plusDays(1)), cashierId, method)),
            trend = series(r, true, { it.amount }, { it.amount }),
            options = options, loading = false, zone = zone,
        )
    }

    private var filtered: Pair<String?, String?>? = null

    private fun show(ui: SummaryUi = ui(), dark: Boolean = false) {
        compose.setContent {
            PosTheme(darkTheme = dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    SummaryContent(ui, SummaryActions(onFilter = { c, m -> filtered = c to m }))
                }
            }
        }
    }

    private fun seen(text: String) = compose.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `the first screen shows the period, filters and sales`() {
        show()
        listOf("Summary", "Today", "This Week", "This Month", "Custom", "Filters", "All cashiers · all payment methods", "Sales").forEach {
            compose.onNodeWithText(it, useUnmergedTree = true).assertIsDisplayed()
        }
        compose.onNodeWithText("This till · ${today.format(DateTimeFormatter.ofPattern("EEE d MMM"))}", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("UGX 1,435,000", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("Export CSV").assertIsDisplayed()
        snapshot("summary")
    }

    @Test
    @Config(qualifiers = "w411dp-h2000dp-xhdpi")
    fun `sales, expenses and sales against cost of goods, with the bottom line`() {
        show()
        // Sales: 1,435,000 today against 1,145,000 yesterday; one refund.
        listOf(
            "UGX 1,435,000", "+25.3%", "Yesterday: UGX 1,145,000", "Receipts", "Average sale", "UGX 287,000",
            "Tax included", "UGX 218,899", "UGX 135,000 · 1",
        ).forEach { assertTrue(it, seen(it)) }
        // Expenses: 223,000 against 60,000; transport typed twice is one category, the two smallest fold into Other.
        listOf("Expenses", "7 expenses recorded on this till", "UGX 223,000", "+271.7%", "Yesterday: UGX 60,000",
            "Electricity", "Transport", "UGX 75,000", "Repairs", "Cleaning", "Other", "UGX 18,000").forEach { assertTrue(it, seen(it)) }
        // Sales without tax 1,216,101 against 920,000 of cost: 296,101 gross profit, 24.3% margin.
        listOf("Sales vs cost of goods", "Sales without tax", "UGX 1,216,101", "Cost of goods", "UGX 920,000", "76% of sales",
            "Gross profit", "UGX 296,101", "Margin 24.3%").forEach { assertTrue(it, seen(it)) }
        listOf("Profit after expenses", "Gross profit − expenses", "UGX 73,101").forEach { assertTrue(it, seen(it)) }
        assertTrue(seen("Expenses entered in the web ERP are not included"))
        snapshot("summary-full")
    }

    @Test
    @Config(qualifiers = "w411dp-h2000dp-xhdpi")
    fun `filters narrow sales and expenses alike`() {
        // Peter, card only: the chair (320,000) and the card part of the split earbuds sale (200,000); no card expenses.
        show(ui(cashierId = "u2", method = "card"))
        listOf("Filters · 2", "Peter Okello", "Card", "UGX 520,000", "No expenses recorded in this period.").forEach { assertTrue(it, seen(it)) }
        // The split sale carries 200/320 of its 170,000 cost: 190,000 + 106,250.
        assertTrue(seen("UGX 296,250"))
        snapshot("summary-filtered")
        compose.onNodeWithText("Peter Okello", useUnmergedTree = true).performClick()
        assertEquals(null to "card", filtered)
    }

    @Test
    @Config(qualifiers = "w411dp-h2000dp-xhdpi")
    fun `a period short of its expenses shows the loss in red`() {
        show(ui(expenseRows = expenses + expense("rent", "Rent", 400_000.0, today, 17)))
        listOf("Loss after expenses", "−UGX 326,899", "Rent").forEach { assertTrue(it, seen(it)) }
        snapshot("summary-loss")
    }

    @Test
    fun `an empty period says so`() {
        show(ui(saleRows = emptyList(), expenseRows = emptyList(), refundRows = emptyList()))
        listOf("UGX 0", "No sales", "None", "No change", "No expenses recorded in this period.").forEach { assertTrue(it, seen(it)) }
        assertTrue(compose.onAllNodesWithText("Refunds", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        snapshot("summary-empty")
    }

    @Test
    fun `dark theme`() {
        show(dark = true)
        compose.onNodeWithText("UGX 1,435,000", useUnmergedTree = true).assertIsDisplayed()
        snapshot("summary-dark")
    }

    @Test
    @Config(qualifiers = "w360dp-h780dp-xxhdpi")
    fun `a small phone keeps every figure readable`() {
        show()
        compose.onNodeWithText("Summary", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("UGX 1,435,000", useUnmergedTree = true).assertIsDisplayed()
        snapshot("summary-small")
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
