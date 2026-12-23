package com.poscafe.pos.ui.screens.report

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.poscafe.pos.data.local.entity.ExpenseEntity
import com.poscafe.pos.data.local.entity.LocalRefundEntity
import com.poscafe.pos.data.local.entity.LocalSaleEntity
import com.poscafe.pos.data.repo.PosReport
import com.poscafe.pos.data.repo.PosSummary
import com.poscafe.pos.ui.screens.report.PosReportViewModel.Option
import com.poscafe.pos.ui.screens.report.PosReportViewModel.Period
import com.poscafe.pos.ui.theme.PosTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    private var retried = 0

    private fun show(
        ui: SummaryUi = ui(),
        dark: Boolean = false,
        fontScale: Float? = null,
        direction: LayoutDirection = LayoutDirection.Ltr,
    ) {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, fontScale ?: density.fontScale),
                LocalLayoutDirection provides direction,
            ) {
                PosTheme(darkTheme = dark) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                        SummaryContent(ui, SummaryActions(onFilter = { c, m -> filtered = c to m }, onRetry = { retried++ }))
                    }
                }
            }
        }
    }

    private fun seen(text: String) = compose.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `the first screen shows the period, filters and sales`() {
        show()
        // "Sales" is the card's title and, further down, the first of its three lines: the title comes first.
        listOf("Summary", "Today", "This Week", "This Month", "Custom", "Filters", "All cashiers · all payment methods", "Sales").forEach {
            compose.onAllNodesWithText(it, useUnmergedTree = true).onFirst().assertIsDisplayed()
        }
        compose.onNodeWithText("This till · ${today.format(DateTimeFormatter.ofPattern("EEE d MMM"))}", useUnmergedTree = true).assertIsDisplayed()
        compose.onAllNodesWithText("UGX 1,300,000", useUnmergedTree = true).onFirst().assertIsDisplayed()
        compose.onNodeWithContentDescription("Export CSV").assertIsDisplayed()
        snapshot("summary")
    }

    @Test
    @Config(qualifiers = "w411dp-h2000dp-xhdpi")
    fun `sales, expenses and sales against cost of goods, with the bottom line`() {
        show()
        // Sales: 1,435,000 rung up, a 135,000 receipt refunded: 1,300,000 kept against 1,145,000 yesterday.
        listOf(
            "UGX 1,300,000", "After refunds, tax included", "+13.5%", "Yesterday: UGX 1,145,000", "Receipts", "Average sale",
            "UGX 287,000", "Tax included", "UGX 198,306", "Sales", "UGX 1,435,000", "Refunds", "−UGX 135,000", "Net sales",
        ).forEach { assertTrue(it, seen(it)) }
        // The three lines read as one each: label and amount together.
        compose.onNodeWithText("UGX 1,435,000").assert(hasText("Sales"))
        compose.onNodeWithText("−UGX 135,000").assert(hasText("Refunds"))
        compose.onNodeWithText("Net sales").assert(hasText("UGX 1,300,000"))
        // Expenses: 223,000 against 60,000; transport typed twice is one category, the two smallest fold into Other.
        listOf("Expenses", "7 expenses recorded on this till", "UGX 223,000", "+271.7%", "Yesterday: UGX 60,000",
            "Electricity", "Transport", "UGX 75,000", "Repairs", "Cleaning", "Other", "UGX 18,000").forEach { assertTrue(it, seen(it)) }
        // Net of the refund (its 20,593 tax and the rice back on the shelf, cost 95,000): sales without tax 1,101,694
        // against 825,000 of cost, 276,694 gross profit, 25.1% margin.
        listOf("Sales vs cost of goods", "Sales without tax", "UGX 1,101,694", "Cost of goods", "UGX 825,000", "75% of sales",
            "Gross profit", "UGX 276,694", "Margin 25.1%").forEach { assertTrue(it, seen(it)) }
        listOf("Profit after expenses", "Gross profit − expenses", "UGX 53,694").forEach { assertTrue(it, seen(it)) }
        assertTrue(seen("Refunds come off the sales"))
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
        listOf("Loss after expenses", "−UGX 346,306", "Rent").forEach { assertTrue(it, seen(it)) }
        snapshot("summary-loss")
    }

    @Test
    fun `an empty period says so`() {
        show(ui(saleRows = emptyList(), expenseRows = emptyList(), refundRows = emptyList()))
        listOf("UGX 0", "No sales", "None", "No change", "No expenses recorded in this period.").forEach { assertTrue(it, seen(it)) }
        // The three lines still show, all at nought, and nothing in red.
        compose.onNodeWithText("Net sales").assert(hasText("UGX 0"))
        assertTrue(compose.onAllNodes(hasText("Refunds") and hasText("UGX 0")).fetchSemanticsNodes().size == 1)
        assertFalse(seen("−UGX"))
        snapshot("summary-empty")
    }

    @Test
    fun `dark theme`() {
        show(dark = true)
        compose.onAllNodesWithText("UGX 1,300,000", useUnmergedTree = true).onFirst().assertIsDisplayed()
        snapshot("summary-dark")
    }

    @Test
    @Config(qualifiers = "w360dp-h780dp-xxhdpi")
    fun `a small phone keeps every figure readable`() {
        show()
        compose.onNodeWithText("Summary", useUnmergedTree = true).assertIsDisplayed()
        compose.onAllNodesWithText("UGX 1,300,000", useUnmergedTree = true).onFirst().assertIsDisplayed()
        snapshot("summary-small")
    }

    @Test
    fun `a failed read says so and offers to try again`() {
        show(ui().copy(now = null, before = null, trend = emptyList(), failed = true))
        compose.onNodeWithText("The summary could not be loaded", useUnmergedTree = true).assertIsDisplayed()
        assertFalse(seen("UGX"))
        snapshot("summary-failed")
        compose.onNodeWithText("Try again", useUnmergedTree = true).performClick()
        assertEquals(1, retried)
    }

    @Test
    fun `a day with only a refund shows sales below zero and says why`() {
        val old = sale("old", today.minusDays(3), 10, listOf(rice to 1), listOf("cash" to 135_000.0))
        val refund = LocalRefundEntity("rf-old", "old", "inv-old", "refund", "Damaged", 135_000.0, null, "s1", at(today, 11), "pushed", null)
        show(ui(saleRows = listOf(old), expenseRows = emptyList(), refundRows = listOf(refund)))
        listOf("−UGX 135,000", "Refunds took back more than was sold in this period.", "Loss after expenses").forEach { assertTrue(it, seen(it)) }
    }

    @Test
    @Config(qualifiers = "w800dp-h1280dp-mdpi")
    fun `a tablet in portrait`() {
        show()
        compose.onAllNodesWithText("UGX 1,300,000", useUnmergedTree = true).onFirst().assertIsDisplayed()
        snapshot("summary-tablet")
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun `a tablet in landscape`() {
        show()
        compose.onAllNodesWithText("UGX 1,300,000", useUnmergedTree = true).onFirst().assertIsDisplayed()
        snapshot("summary-tablet-land")
    }

    @Test
    @Config(qualifiers = "w411dp-h2000dp-xhdpi")
    fun `large text still fits`() {
        show(fontScale = 1.6f)
        listOf("UGX 1,300,000", "Net sales", "UGX 276,694", "UGX 53,694").forEach { assertTrue(it, seen(it)) }
        snapshot("summary-large-text")
    }

    @Test
    @Config(qualifiers = "w411dp-h2000dp-xhdpi")
    fun `a right-to-left phone mirrors the layout`() {
        show(direction = LayoutDirection.Rtl)
        listOf("UGX 1,300,000", "+13.5%", "UGX 53,694").forEach { assertTrue(it, seen(it)) }
        snapshot("summary-rtl")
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
