package com.poscafe.pos

import com.poscafe.pos.data.local.entity.LocalCashMovementEntity
import com.poscafe.pos.data.local.entity.LocalRefundEntity
import com.poscafe.pos.data.local.entity.LocalSaleEntity
import com.poscafe.pos.data.repo.PosReport
import com.poscafe.pos.data.repo.TillCurrencyEngine
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class PosReportTest {

    private val zone = ZoneOffset.UTC
    private val day = LocalDate.of(2026, 11, 3)
    private fun at(hour: Int, d: LocalDate = day) = d.atTime(hour, 15).toInstant(zone).toEpochMilli()

    private val lookups = PosReport.Lookups(
        cashierName = { mapOf("u1" to "Sarah", "u2" to "John")[it] ?: "Unknown" },
        groupOf = { menu, product -> if (product == "p-tea" || menu == "m-tea") "Drinks" else "Food" },
        unitCostOf = { menu, product -> if (product == "p-tea") 1000.0 else 0.0 },
    )

    private fun sale(
        id: String,
        hour: Int,
        total: Double,
        lines: String,
        tenders: String,
        cashier: String = "u1",
        session: String? = "s1",
        status: String = "pushed",
        orderType: String = "takeaway",
        date: LocalDate = day,
    ) = LocalSaleEntity(
        id = id, occurredAt = at(hour, date), actorUserId = cashier, cashSessionLocalId = session, tableId = null,
        orderType = orderType, provisionalNumber = "D1-$id", subtotal = total, taxAmount = total * 0.1, total = total,
        tendersJson = tenders, linesJson = lines, syncStatus = status, serverInvoiceId = null, finalInvoiceNumber = null,
        lastError = null,
    )

    private val tea2 = """[{"productId":"p-tea","description":"Tea","quantity":2,"unitPrice":5000}]"""
    private val teaAndToast = """[{"productId":"p-tea","description":"Tea","quantity":1,"unitPrice":5000},
        {"menuItemId":"m-toast","description":"Toast","quantity":1,"unitPrice":15000,"discountPercent":0}]"""

    private val sales = listOf(
        sale("a", 9, 10000.0, tea2, """[{"method":"cash","amount":10000}]"""),
        sale("b", 12, 20000.0, teaAndToast, """[{"method":"card","amount":5000},{"method":"cash","amount":15000}]""", cashier = "u2", orderType = "dine_in"),
        sale("c", 12, 9999.0, tea2, """[{"method":"cash","amount":9999}]""", status = "discarded"),
        sale("d", 10, 7000.0, tea2, """[{"method":"cash","amount":7000}]""", date = day.minusDays(1)),
    )
    private val refunds = listOf(
        LocalRefundEntity("r1", "a", null, "refund", "spilt", 10000.0, null, "s1", at(13), "pushed", null),
    )
    private val moves = listOf(
        LocalCashMovementEntity("m1", "s1", "pay_out", 3000.0, "Milk", at(11), "pushed"),
        LocalCashMovementEntity("m2", "s1", "pay_in", 1000.0, null, at(14), "pushed"),
    )

    private fun build(f: PosReport.Filter = PosReport.Filter(day, day)) = PosReport.build(sales, refunds, moves, f, zone, lookups)

    @Test
    fun `totals skip discarded and out-of-range sales`() {
        val r = build()
        assertEquals(2, r.count)
        assertEquals(30000.0, r.gross, 0.001)
        assertEquals(10000.0, r.refunds, 0.001)
        assertEquals(20000.0, r.net, 0.001)
        assertEquals(4.0, r.itemsSold, 0.001)
    }

    @Test
    fun `items and groups reconcile with gross`() {
        val r = build()
        assertEquals(r.gross, r.items.sumOf { it.amount }, 0.001)
        assertEquals(r.gross, r.groups.sumOf { it.amount }, 0.001)
        val drinks = r.groups.first { it.name == "Drinks" }
        assertEquals(15000.0, drinks.amount, 0.001)
        assertEquals(3.0, drinks.qty, 0.001)
        assertEquals(3000.0, drinks.cost, 0.001)
    }

    @Test
    fun `payment methods and cash flow`() {
        val r = build()
        assertEquals(25000.0, r.byMethod.first { it.key == "cash" }.amount, 0.001)
        assertEquals(5000.0, r.byMethod.first { it.key == "card" }.amount, 0.001)
        // Refund of an all-cash sale leaves the drawer in full.
        assertEquals(10000.0, r.cash.cashRefunds, 0.001)
        assertEquals(25000.0 - 10000.0 - 3000.0 + 1000.0, r.cash.net, 0.001)
    }

    @Test
    fun `hour and cashier buckets`() {
        val r = build()
        assertEquals(1, r.byHour[9].count)
        assertEquals(20000.0, r.byHour[12].amount, 0.001)
        assertEquals("John", r.byCashier.first().label)
    }

    @Test
    fun `group filter narrows lines and money`() {
        val r = build(PosReport.Filter(day, day, group = "Food"))
        assertEquals(1, r.count)
        assertEquals(15000.0, r.gross, 0.001)
        assertEquals(listOf("Toast"), r.items.map { it.name })
        // The refunded sale had no food, so its refund is out of this view.
        assertEquals(0.0, r.refunds, 0.001)
    }

    @Test
    fun `method filter counts only that leg`() {
        val r = build(PosReport.Filter(day, day, method = "card"))
        assertEquals(1, r.count)
        assertEquals(5000.0, r.gross, 0.001)
    }

    @Test
    fun `method filter gives a split sale its share of the cost`() {
        // Sale b: 20,000 holding 1,000 of cost, paid 5,000 by card and 15,000 in cash.
        val card = build(PosReport.Filter(day, day, method = "card"))
        assertEquals(250.0, card.cogs, 0.001)
        assertEquals(5000.0 - 500.0 - 250.0, card.profit, 0.001)
        val cash = build(PosReport.Filter(day, day, method = "cash"))
        assertEquals(2000.0 + 750.0, cash.cogs, 0.001)
        assertEquals(cash.profit, cash.byHour.sumOf { it.profit }, 0.001)
        // Unfiltered, every sale carries its whole cost.
        assertEquals(3000.0, build().cogs, 0.001)
    }

    @Test
    fun `receipt status - refunds and voids win over sync state`() {
        val later = LocalRefundEntity("r2", "b", null, "refund", "cold", 5000.0, null, "s1", at(18), "queued", null)
        val void = LocalRefundEntity("r3", "e", null, "void", "wrong item", 4000.0, "mgr", "s1", at(16), "pushed", null)
        val dropped = LocalRefundEntity("r4", "f", null, "refund", null, 6000.0, null, "s1", at(16), "discarded", null)
        val more = sales + listOf(
            sale("e", 15, 4000.0, tea2, """[{"method":"cash","amount":4000}]"""),
            sale("f", 15, 6000.0, tea2, """[{"method":"cash","amount":6000}]""", status = "queued"),
            sale("g", 16, 8000.0, tea2, """[{"method":"cash","amount":8000}]""", status = "failed"),
        )
        val r = PosReport.build(more, refunds + later + void + dropped, moves, PosReport.Filter(day, day), zone, lookups)
        val byId = r.sales.associateBy { it.id }
        assertEquals(PosReport.SaleStatus.Refunded, byId.getValue("a").status())
        assertEquals(PosReport.SaleStatus.PartRefunded, byId.getValue("b").status())
        assertEquals(PosReport.SaleStatus.Voided, byId.getValue("e").status())
        // A discarded refund never happened: the sale is just waiting to sync.
        assertEquals(PosReport.SaleStatus.Pending, byId.getValue("f").status())
        assertEquals(PosReport.SaleStatus.Failed, byId.getValue("g").status())
        // A standalone till has nothing to sync.
        assertEquals(PosReport.SaleStatus.Paid, byId.getValue("g").status(standalone = true))
        // ...and the discarded refund is out of the money too: 10000 + 5000 + 4000.
        assertEquals(19000.0, r.refunds, 0.001)
        assertEquals(1, r.voidCount)
    }

    @Test
    fun `receipts carry customer, cashier and the refunds given later`() {
        val withCustomers = PosReport.Lookups(
            cashierName = lookups.cashierName,
            groupOf = lookups.groupOf,
            unitCostOf = lookups.unitCostOf,
            customerOf = { id -> if (id == "b") "John Kamau" else null },
        )
        val r = PosReport.build(sales, refunds, moves, PosReport.Filter(day, day), zone, withCustomers)
        val b = r.sales.first { it.id == "b" }
        assertEquals("John Kamau", b.customer)
        assertEquals("John", b.cashier)
        assertEquals(null, r.sales.first { it.id == "a" }.customer)
        assertEquals(listOf("refund"), r.sales.first { it.id == "a" }.refundRows.map { it.type })
    }

    @Test
    fun `profit by hour and day adds up to the profit`() {
        val r = build()
        // Gross 30000, tax 3000, cost of 3 teas 3000: 24000 as sold. The 13:00 refund of sale a takes back its 7000
        // (10000 less 1000 tax less the 2000 of tea back on the shelf): 17000.
        assertEquals(17000.0, r.profit, 0.001)
        assertEquals(r.profit, r.byHour.sumOf { it.profit }, 0.001)
        assertEquals(r.profit, r.byDay.sumOf { it.profit }, 0.001)
        assertEquals(10000.0 - 1000.0 - 2000.0, r.byHour[9].profit, 0.001)
        // The refund lands in the hour it was given; the takings by hour stay as rung up.
        assertEquals(-7000.0, r.byHour[13].profit, 0.001)
        assertEquals(0.0, r.byHour[13].amount, 0.001)
    }

    @Test
    fun `net sales, tax, cost and profit are after refunds`() {
        val r = build()
        assertEquals(30000.0, r.gross, 0.001)
        assertEquals(10000.0, r.refunds, 0.001)
        assertEquals(20000.0, r.net, 0.001)
        assertEquals(1, r.refundCount)
        assertEquals(0, r.voidCount)
        // Sale a's 1000 tax goes back, and its two teas (cost 2000) went back on the shelf.
        assertEquals(1000.0, r.refundTax, 0.001)
        assertEquals(2000.0, r.netTax, 0.001)
        assertEquals(2000.0, r.refundCost, 0.001)
        assertEquals(1000.0, r.netCogs, 0.001)
        assertEquals(r.net - r.netTax - r.netCogs, r.profit, 0.001)
        // Thrown away instead, the teas (cost 2000) stay a cost: 2000 less profit.
        val wasted = refunds.map { it.copy(stockDisposition = "waste") }
        val w = PosReport.build(sales, wasted, moves, PosReport.Filter(day, day), zone, lookups)
        assertEquals(3000.0, w.netCogs, 0.001)
        assertEquals(15000.0, w.profit, 0.001)
    }

    @Test
    fun `a shift counts the refunds given in it, as its Z report does`() {
        // Sale a was rung up in shift s1; its refund is given in shift s2, after the change of shift.
        val late = listOf(refunds.single().copy(cashSessionLocalId = "s2"))
        val s1 = PosReport.build(sales, late, moves, PosReport.Filter(day, day, sessionId = "s1"), zone, lookups)
        assertEquals(30000.0, s1.gross, 0.001)
        assertEquals(0.0, s1.refunds, 0.001)
        assertEquals(24000.0, s1.profit, 0.001)
        val s2 = PosReport.build(sales, late, moves, PosReport.Filter(day, day, sessionId = "s2"), zone, lookups)
        assertEquals(0, s2.count)
        assertEquals(10000.0, s2.refunds, 0.001)
        assertEquals(-10000.0, s2.net, 0.001)
        assertEquals(-7000.0, s2.profit, 0.001)
        // Unfiltered it counts once.
        assertEquals(10000.0, PosReport.build(sales, late, moves, PosReport.Filter(day, day), zone, lookups).refunds, 0.001)
    }

    @Test
    fun `money in another currency has its own drawer`() {
        val paidInDollars = sale(
            "x", 9, 35000.0, tea2,
            """[{"method":"cash","amount":35000,"tenderCurrency":"USD","tenderAmount":10,"rateId":"b","rate":3900}]""",
        ).copy(changeJson = """[{"currency":"USD","amount":1,"rateId":"s","value":3950,"rate":3950},{"currency":"UGX","amount":100,"value":100}]""")
        val inShillings = sale("y", 10, 39300.0, tea2, """[{"method":"cash","amount":39300}]""")
        val back = LocalRefundEntity("r9", "x", null, "refund", "wrong", 35000.0, null, "s1", at(16), "pushed", null, cashAmount = 35000.0)
        val out = LocalCashMovementEntity("m9", "s1", "pay_out", 4.0, "To the safe", at(15), "pushed", currencyCode = "USD")
        val names = PosReport.Lookups({ "Sarah" }, { _, _ -> "Food" }, { _, _ -> 0.0 }, baseCurrency = "UGX")
        val r = PosReport.build(listOf(paidInDollars, inShillings), listOf(back), moves.takeLast(1) + out, PosReport.Filter(day, day), zone, names)

        // What was sold counts in shillings, whatever it was paid in.
        assertEquals(74300.0, r.gross, 0.001)
        assertEquals(74300.0, r.byMethod.single { it.key == "cash" }.amount, 0.001)
        // The shillings drawer: 39,300 in, 100 of change and the refund out, 1,000 paid in. The dollars are not in it.
        assertEquals(39200.0, r.cash.cashSales, 0.001)
        assertEquals(35000.0, r.cash.cashRefunds, 0.001)
        assertEquals(0.0, r.cash.payOuts, 0.001)
        assertEquals(5200.0, r.cash.net, 0.001)
        val usd = r.cash.others.single()
        assertEquals("USD 9 − 4 = 5", listOf(usd.sales, usd.payOuts, usd.net).map(TillCurrencyEngine::input).let { (a, b, c) -> "${usd.currency} $a − $b = $c" })
    }

    @Test
    fun `periods compare with the same span one step back`() {
        val thu = LocalDate.of(2026, 12, 17)
        assertEquals(thu.minusDays(1) to thu.minusDays(1), PosReport.previousWindow(thu, thu, PosReport.Compare.Day))
        // This week so far (Mon-Thu) against last week's Mon-Thu.
        assertEquals(
            LocalDate.of(2026, 12, 7) to LocalDate.of(2026, 12, 10),
            PosReport.previousWindow(LocalDate.of(2026, 12, 14), thu, PosReport.Compare.Week),
        )
        // This month so far against the same days of last month; a whole month against the whole month before.
        assertEquals(
            LocalDate.of(2026, 11, 1) to LocalDate.of(2026, 11, 17),
            PosReport.previousWindow(LocalDate.of(2026, 12, 1), thu, PosReport.Compare.Month),
        )
        assertEquals(
            LocalDate.of(2026, 2, 1) to LocalDate.of(2026, 2, 28),
            PosReport.previousWindow(LocalDate.of(2026, 3, 1), LocalDate.of(2026, 3, 31), PosReport.Compare.Month),
        )
        assertEquals(
            LocalDate.of(2026, 10, 1) to LocalDate.of(2026, 10, 31),
            PosReport.previousWindow(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30), PosReport.Compare.Month),
        )
        // Any other span against the equal span just before it.
        assertEquals(
            LocalDate.of(2026, 11, 18) to LocalDate.of(2026, 11, 24),
            PosReport.previousWindow(LocalDate.of(2026, 11, 25), LocalDate.of(2026, 12, 1), PosReport.Compare.Span),
        )
    }

    @Test
    fun `change is a percentage, or null with nothing before`() {
        assertEquals(12.5, PosReport.change(112.5, 100.0)!!, 0.0001)
        // A loss halved is a 50 % improvement, not a 50 % fall.
        assertEquals(50.0, PosReport.change(-50.0, -100.0)!!, 0.0001)
        assertEquals(null, PosReport.change(100.0, 0.0))
    }

    @Test
    fun `multi-day range fills empty days`() {
        val r = build(PosReport.Filter(day.minusDays(2), day))
        assertEquals(3, r.byDay.size)
        assertEquals(0.0, r.byDay[0].amount, 0.001)
        assertEquals(7000.0, r.byDay[1].amount, 0.001)
        assertEquals(3, r.count)
    }
}
