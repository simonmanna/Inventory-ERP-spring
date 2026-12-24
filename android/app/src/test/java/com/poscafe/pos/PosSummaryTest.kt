package com.poscafe.pos

import com.poscafe.pos.data.local.entity.ExpenseEntity
import com.poscafe.pos.data.local.entity.LocalRefundEntity
import com.poscafe.pos.data.local.entity.LocalSaleEntity
import com.poscafe.pos.data.repo.PosReport
import com.poscafe.pos.data.repo.PosSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/** The Summary screen's figures: sales and cost as the POS report counts them, less refunds, plus the till's expenses. */
class PosSummaryTest {

    private val zone = ZoneOffset.UTC
    private val day = LocalDate.of(2026, 12, 22)
    private fun at(hour: Int, d: LocalDate = day) = d.atTime(hour, 0).toInstant(zone).toEpochMilli()
    private val start = at(0)
    private val end = at(0, day.plusDays(1))

    private fun expense(
        id: String,
        category: String,
        amount: Double,
        hour: Int = 10,
        method: String = "cash",
        actor: String? = "u1",
        d: LocalDate = day,
    ) = ExpenseEntity(id, category, null, amount, method, null, null, actor, at(hour, d), at(hour, d))

    private val lookups = PosReport.Lookups(
        cashierName = { it },
        groupOf = { _, _ -> "Goods" },
        unitCostOf = { _, product -> if (product == "p-rice") 95_000.0 else 0.0 },
    )

    private fun sale(id: String, hour: Int, qty: Int, tenders: String) = LocalSaleEntity(
        id = id, occurredAt = at(hour), actorUserId = "u1", cashSessionLocalId = "s1", tableId = null,
        orderType = "takeaway", provisionalNumber = "D1-$id", subtotal = 135_000.0 * qty, taxAmount = 20_000.0 * qty,
        total = 135_000.0 * qty, tendersJson = tenders,
        linesJson = """[{"productId":"p-rice","description":"Rice 25 kg","quantity":$qty,"unitPrice":135000}]""",
        syncStatus = "pushed", serverInvoiceId = null, finalInvoiceNumber = null, lastError = null,
    )

    private val result = PosReport.build(
        listOf(
            sale("a", 9, 1, """[{"method":"cash","amount":135000}]"""),
            sale("b", 14, 2, """[{"method":"mobile_money","amount":270000}]"""),
        ),
        emptyList(), emptyList(), PosReport.Filter(day, day), zone, lookups,
    )

    @Test
    fun `sales and gross profit are the POS report's`() {
        val f = PosSummary.figures(result, PosSummary.expenses(emptyList(), start, end))
        assertEquals(result.gross, f.sales, 0.001)
        assertEquals(405_000.0, f.sales, 0.001)
        assertEquals(2, f.receipts)
        assertEquals(202_500.0, f.avgSale, 0.001)
        assertEquals(405_000.0 - 60_000.0, f.salesExTax, 0.001)
        assertEquals(285_000.0, f.cogs, 0.001)
        assertEquals(result.profit, f.grossProfit, 0.001)
        assertEquals(60_000.0, f.grossProfit, 0.001)
        assertEquals(60_000.0 / 345_000.0 * 100, f.margin!!, 0.001)
        assertEquals(285_000.0 / 345_000.0 * 100, f.costShare!!, 0.001)
    }

    @Test
    fun `profit after expenses takes the expenses off the gross profit`() {
        val spent = PosSummary.expenses(listOf(expense("e1", "Transport", 45_000.0), expense("e2", "Rent", 40_000.0)), start, end)
        val f = PosSummary.figures(result, spent)
        assertEquals(85_000.0, f.expenses.total, 0.001)
        assertEquals(60_000.0 - 85_000.0, f.afterExpenses, 0.001)
    }

    @Test
    fun `expenses follow the period, the cashier and the payment method`() {
        val rows = listOf(
            expense("in", "Transport", 45_000.0),
            expense("before", "Transport", 99_000.0, d = day.minusDays(1)),
            expense("after", "Transport", 99_000.0, d = day.plusDays(1)),
            expense("other-cashier", "Airtime", 10_000.0, actor = "u2"),
            expense("by-phone", "Electricity", 85_000.0, method = "mobile_money"),
        )
        assertEquals(140_000.0, PosSummary.expenses(rows, start, end).total, 0.001)
        assertEquals(130_000.0, PosSummary.expenses(rows, start, end, cashierId = "u1").total, 0.001)
        assertEquals(55_000.0, PosSummary.expenses(rows, start, end, method = "cash").total, 0.001)
        assertEquals(45_000.0, PosSummary.expenses(rows, start, end, cashierId = "u1", method = "cash").total, 0.001)
        assertEquals(0, PosSummary.expenses(rows, start, end, method = "card").count)
    }

    @Test
    fun `categories merge however they were typed and fold the small ones into Other`() {
        val rows = listOf(
            expense("1", "Electricity", 85_000.0),
            expense("2", "Transport", 45_000.0),
            expense("3", "transport ", 30_000.0),
            expense("4", "TRANSPORT", 5_000.0),
            expense("5", "Repairs", 25_000.0),
            expense("6", "Cleaning", 20_000.0),
            expense("7", "Airtime", 10_000.0),
            expense("8", "Stationery", 8_000.0),
        )
        val e = PosSummary.expenses(rows, start, end)
        assertEquals(listOf("Electricity", "Transport", "Repairs", "Cleaning", "Other"), e.categories.map { it.name })
        assertEquals(80_000.0, e.categories[1].amount, 0.001)
        assertEquals(3, e.categories[1].count)
        assertEquals(PosSummary.Category("Other", 18_000.0, 2), e.categories.last())
        assertEquals(e.total, e.categories.sumOf { it.amount }, 0.001)
    }

    @Test
    fun `a capitalised spelling wins whichever came first, and a blank category is Other`() {
        val rows = listOf(expense("1", "transport", 10.0), expense("2", "TRANSPORT", 20.0), expense("3", "Transport", 30.0), expense("4", "  ", 5.0))
        val e = PosSummary.expenses(rows, start, end)
        assertEquals(listOf(PosSummary.Category("Transport", 60.0, 3), PosSummary.Category("Other", 5.0, 1)), e.categories)
    }

    @Test
    fun `one category past the top four keeps its own name`() {
        val rows = listOf("A" to 50.0, "B" to 40.0, "C" to 30.0, "D" to 20.0, "E" to 10.0).mapIndexed { i, (c, a) -> expense("$i", c, a) }
        assertEquals(listOf("A", "B", "C", "D", "E"), PosSummary.expenses(rows, start, end).categories.map { it.name })
    }

    private val a = sale("a", 9, 1, """[{"method":"cash","amount":135000}]""")
    private val b = sale("b", 14, 2, """[{"method":"mobile_money","amount":270000}]""")

    private fun refund(
        id: String,
        saleId: String,
        type: String,
        amount: Double,
        lines: String? = null,
        disposition: String? = null,
        hour: Int = 16,
    ) = LocalRefundEntity(id, saleId, null, type, "reason", amount, null, "s1", at(hour), "pushed", null, lines, disposition)

    private fun withRefunds(vararg refunds: LocalRefundEntity, filter: PosReport.Filter = PosReport.Filter(day, day)) =
        PosSummary.figures(
            PosReport.build(listOf(a, b), refunds.toList(), emptyList(), filter, zone, lookups),
            PosSummary.expenses(emptyList(), start, end),
        )

    @Test
    fun `a void takes its whole sale back - sales, tax, cost and profit`() {
        val f = withRefunds(refund("v", "a", "void", 135_000.0))
        assertEquals(405_000.0, f.sales, 0.001)
        assertEquals(135_000.0, f.refunds, 0.001)
        assertEquals(1, f.refundCount)
        assertEquals(270_000.0, f.netSales, 0.001)
        assertEquals(40_000.0, f.netTax, 0.001)
        assertEquals(230_000.0, f.salesExTax, 0.001)
        assertEquals(190_000.0, f.netCogs, 0.001)
        // Only the kept sale's profit is left: 270,000 - 40,000 tax - 190,000 cost.
        assertEquals(40_000.0, f.grossProfit, 0.001)
        assertEquals(40_000.0, f.afterExpenses, 0.001)
        // The POS report's Total Profit is the same figure.
        val r = PosReport.build(listOf(a, b), listOf(refund("v", "a", "void", 135_000.0)), emptyList(), PosReport.Filter(day, day), zone, lookups)
        assertEquals(f.grossProfit, r.profit, 0.001)
        assertEquals(1, r.voidCount)
    }

    @Test
    fun `a partial refund gives back its lines' cost only when the goods go back on the shelf`() {
        val oneOfTwo = """[{"lineIndex":0,"quantity":1.0}]"""
        val restocked = withRefunds(refund("r", "b", "refund", 135_000.0, oneOfTwo, "restock"))
        assertEquals(270_000.0, restocked.netSales, 0.001)
        assertEquals(40_000.0, restocked.netTax, 0.001)
        assertEquals(190_000.0, restocked.netCogs, 0.001)
        assertEquals(40_000.0, restocked.grossProfit, 0.001)

        // Wasted goods are gone: their cost stays, so the refund is a loss.
        val wasted = withRefunds(refund("r", "b", "refund", 135_000.0, oneOfTwo, "waste"))
        assertEquals(285_000.0, wasted.netCogs, 0.001)
        assertEquals(230_000.0 - 285_000.0, wasted.grossProfit, 0.001)

        // Older refunds have no disposition: the goods went back, as the till did then.
        assertEquals(190_000.0, withRefunds(refund("r", "b", "refund", 135_000.0, oneOfTwo)).netCogs, 0.001)
    }

    @Test
    fun `under a payment-method filter a refund takes back only that method's share`() {
        val split = sale("c", 11, 2, """[{"method":"cash","amount":70000},{"method":"card","amount":200000}]""")
        val void = refund("v", "c", "void", 270_000.0)
        val f = PosSummary.figures(
            PosReport.build(listOf(split), listOf(void), emptyList(), PosReport.Filter(day, day, method = "card"), zone, lookups),
            PosSummary.expenses(emptyList(), start, end),
        )
        assertEquals(200_000.0, f.sales, 0.001)
        assertEquals(200_000.0, f.refunds, 0.001)
        assertEquals(0.0, f.netSales, 0.001)
        assertEquals(0.0, f.netTax, 0.001)
        assertEquals(0.0, f.netCogs, 0.001)
        assertEquals(0.0, f.grossProfit, 0.001)
    }

    @Test
    fun `under a filter a refund today of an earlier sale still comes off when that sale matches`() {
        val earlier = sale("old", 10, 1, """[{"method":"cash","amount":135000}]""").copy(occurredAt = at(10, day.minusDays(1)))
        val refundToday = refund("r", "old", "refund", 135_000.0)
        fun f(filter: PosReport.Filter) = PosSummary.figures(
            PosReport.build(listOf(a, b, earlier), listOf(refundToday), emptyList(), filter, zone, lookups),
            PosSummary.expenses(emptyList(), start, end),
        )
        val everyone = f(PosReport.Filter(day, day))
        assertEquals(405_000.0 - 135_000.0, everyone.netSales, 0.001)
        // Every sale is u1's: their view nets the refund exactly like the whole till does.
        val mine = f(PosReport.Filter(day, day, cashierId = "u1"))
        assertEquals(everyone.netSales, mine.netSales, 0.001)
        assertEquals(everyone.grossProfit, mine.grossProfit, 0.001)
        assertEquals(1, mine.refundCount)
        val theirs = f(PosReport.Filter(day, day, cashierId = "u2"))
        assertEquals(0.0, theirs.netSales, 0.001)
        assertEquals(0, theirs.refundCount)
        // The refunded sale was paid in cash: the cash view nets it, the mobile-money view does not.
        assertEquals(0.0, f(PosReport.Filter(day, day, method = "cash")).netSales, 0.001)
        assertEquals(270_000.0, f(PosReport.Filter(day, day, method = "mobile_money")).netSales, 0.001)
    }

    @Test
    fun `a refund of a discarded sale never counts`() {
        val discarded = sale("d", 10, 1, """[{"method":"cash","amount":135000}]""").copy(syncStatus = "discarded")
        val f = PosSummary.figures(
            PosReport.build(listOf(a, discarded), listOf(refund("r", "d", "void", 135_000.0)), emptyList(), PosReport.Filter(day, day), zone, lookups),
            PosSummary.expenses(emptyList(), start, end),
        )
        assertEquals(135_000.0, f.netSales, 0.001)
        assertEquals(0, f.refundCount)
    }

    @Test
    fun `a refund of a sale no longer on the till takes its amount off the sales`() {
        val f = withRefunds(refund("r", "gone", "refund", 50_000.0))
        assertEquals(355_000.0, f.netSales, 0.001)
        assertEquals(60_000.0, f.netTax, 0.001)
        assertEquals(285_000.0, f.netCogs, 0.001)
    }

    @Test
    fun `a discarded expense never counts`() {
        val rows = listOf(expense("kept", "Transport", 45_000.0), expense("gone", "Transport", 99_000.0).copy(syncStatus = "discarded"))
        val e = PosSummary.expenses(rows, start, end)
        assertEquals(45_000.0, e.total, 0.001)
        assertEquals(1, e.count)
    }

    @Test
    fun `nothing sold has no margin`() {
        val empty = PosReport.build(emptyList(), emptyList(), emptyList(), PosReport.Filter(day, day), zone, lookups)
        val f = PosSummary.figures(empty, PosSummary.expenses(emptyList(), start, end))
        assertEquals(0.0, f.sales, 0.001)
        assertNull(f.margin)
        assertNull(f.costShare)
        assertEquals(0.0, f.afterExpenses, 0.001)
    }
}
