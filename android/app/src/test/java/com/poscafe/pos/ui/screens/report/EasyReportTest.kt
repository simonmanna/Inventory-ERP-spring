package com.poscafe.pos.ui.screens.report

import com.poscafe.pos.data.local.entity.ExpenseEntity
import com.poscafe.pos.data.local.entity.LocalRefundEntity
import com.poscafe.pos.data.local.entity.LocalSaleEntity
import com.poscafe.pos.data.repo.PosReport
import com.poscafe.pos.data.repo.PosSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** The Easy Report's sentences, word for word. */
class EasyReportTest {

    private val zone: ZoneId = ZoneId.of("Africa/Kampala")
    private val day: LocalDate = LocalDate.of(2026, 12, 16) // a Wednesday
    private fun at(d: LocalDate, h: Int) = d.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()

    private val cost = mapOf("rice" to 95_000.0, "sugar" to 125_000.0)
    private val lookups = PosReport.Lookups({ "Sarah" }, { _, _ -> "Goods" }, { _, p -> cost[p] ?: 0.0 })

    private fun sale(id: String, d: LocalDate, h: Int, product: String, name: String, qty: Int, total: Double, method: String = "cash", tax: Double = 0.0) =
        LocalSaleEntity(
            id = id, occurredAt = at(d, h), actorUserId = "u1", cashSessionLocalId = "s1", tableId = null,
            orderType = "takeaway", provisionalNumber = "D1-$id", subtotal = total, taxAmount = tax, total = total,
            tendersJson = """[{"method":"$method","amount":$total}]""",
            linesJson = """[{"productId":"$product","description":"$name","quantity":$qty,"unitPrice":${total / qty}}]""",
            syncStatus = "pushed", serverInvoiceId = null, finalInvoiceNumber = null, lastError = null,
        )

    private fun refund(saleId: String, amount: Double, d: LocalDate) =
        LocalRefundEntity("r-$saleId", saleId, null, "refund", "Torn", amount, null, "s1", at(d, 18), "pushed", null)

    private fun expense(id: String, category: String, amount: Double, d: LocalDate) =
        ExpenseEntity(id, category, null, amount, "cash", null, "s1", "u1", at(d, 9), at(d, 9))

    private fun result(sales: List<LocalSaleEntity>, refunds: List<LocalRefundEntity>, from: LocalDate, to: LocalDate) =
        PosReport.build(sales, refunds, emptyList(), PosReport.Filter(from, to), zone, lookups)

    private fun figures(r: PosReport.Result, expenses: List<ExpenseEntity>, from: LocalDate, to: LocalDate) =
        PosSummary.figures(r, PosSummary.expenses(expenses, at(from, 0), at(to.plusDays(1), 0)))

    private fun sales(
        q: EasyQuestion,
        w: ReportWindow,
        sales: List<LocalSaleEntity>,
        refunds: List<LocalRefundEntity> = emptyList(),
        expenses: List<ExpenseEntity> = emptyList(),
    ): EasyAnswer {
        val (pf, pt) = w.previous
        val r = result(sales, refunds, w.from, w.to)
        return EasyReport.sales(q, r, figures(r, expenses, w.from, w.to), figures(result(sales, refunds, pf, pt), expenses, pf, pt))
    }

    private val today = ReportWindow.of(PosReportViewModel.Period.Today, day)!!

    @Test
    fun `today in plain sentences`() {
        val a = sales(
            EasyQuestion.Today, today,
            listOf(
                sale("1", day, 9, "rice", "Rice 25 kg", 1, 135_000.0),
                sale("2", day, 14, "sugar", "Sugar 25 kg", 2, 360_000.0, "mobile_money"),
                sale("y", day.minusDays(1), 10, "rice", "Rice 25 kg", 3, 405_000.0),
            ),
            expenses = listOf(expense("e", "Transport", 20_000.0, day)),
        )
        assertEquals("You sold UGX 495,000 today.", a.headline)
        assertEquals(
            listOf(
                "You made 2 sales.",
                "Customers paid UGX 360,000 by mobile money and UGX 135,000 in cash.",
                "Today is already UGX 90,000 more than all of yesterday.",
                "You sold the most between 2 pm and 3 pm.",
                "Your best seller was Sugar 25 kg (2 sold).",
                "You spent UGX 20,000 on expenses.",
            ),
            a.sentences,
        )
    }

    @Test
    fun `a day that is not over is never called worse than yesterday`() {
        val a = sales(
            EasyQuestion.Today, today,
            listOf(sale("1", day, 9, "rice", "Rice 25 kg", 1, 135_000.0), sale("y", day.minusDays(1), 10, "rice", "Rice 25 kg", 3, 405_000.0)),
        )
        assertTrue("All of yesterday was UGX 405,000." in a.sentences)
        assertFalse(a.sentences.any { "less" in it })
    }

    @Test
    fun `refunds come off and are explained`() {
        val two = listOf(sale("1", day, 9, "rice", "Rice 25 kg", 1, 135_000.0), sale("2", day, 9, "sugar", "Sugar 25 kg", 1, 180_000.0))
        val a = sales(EasyQuestion.Today, today, two, listOf(refund("1", 135_000.0, day)))
        assertEquals("You sold UGX 180,000 today.", a.headline)
        assertTrue("UGX 135,000 was given back for refunds or cancelled sales. It is already taken off." in a.sentences)

        val all = sales(EasyQuestion.Today, today, two.take(1), listOf(refund("1", 135_000.0, day)))
        assertEquals("Everything you sold today was given back.", all.headline)

        val old = sale("old", day.minusDays(5), 9, "rice", "Rice 25 kg", 1, 135_000.0)
        val below = sales(EasyQuestion.Today, today, listOf(old), listOf(refund("old", 135_000.0, day)))
        assertEquals("You gave back more money than you took today.", below.headline)
        assertTrue("You took UGX 0 and gave back UGX 135,000." in below.sentences)
    }

    @Test
    fun `nothing sold`() {
        assertEquals("You have not sold anything today yet.", sales(EasyQuestion.Today, today, emptyList()).headline)
        val yesterday = ReportWindow.of(PosReportViewModel.Preset.Yesterday, day)
        val a = sales(EasyQuestion.Yesterday, yesterday, emptyList())
        assertEquals("You did not sell anything yesterday.", a.headline)
        assertEquals(listOf("You sold nothing the day before."), a.sentences)
    }

    @Test
    fun `a week names its best day and the same days last week`() {
        val week = ReportWindow.of(PosReportViewModel.Period.Week, day, java.time.DayOfWeek.MONDAY)!!
        val a = sales(
            EasyQuestion.Week, week,
            listOf(
                sale("1", day, 9, "rice", "Rice 25 kg", 1, 135_000.0),
                sale("2", day.minusDays(1), 9, "rice", "Rice 25 kg", 2, 270_000.0),
                sale("l", day.minusDays(8), 9, "sugar", "Sugar 25 kg", 3, 540_000.0),
            ),
        )
        assertEquals("You sold UGX 405,000 this week.", a.headline)
        assertTrue("Your best day was Tuesday 15 December, with UGX 270,000." in a.sentences)
        assertTrue("You sold UGX 135,000 less than in the same days last week." in a.sentences)
        assertTrue("All of it was paid in cash." in a.sentences)
    }

    @Test
    fun `top products by money taken`() {
        val r = result(
            listOf(sale("1", day, 9, "rice", "Rice 25 kg", 3, 405_000.0), sale("2", day, 10, "sugar", "Sugar 25 kg", 1, 180_000.0)),
            emptyList(), day.minusDays(6), day,
        )
        val a = EasyReport.topProducts(r)
        assertEquals("Rice 25 kg is your best seller.", a.headline)
        assertEquals("In the last 7 days you sold 3 and took UGX 405,000.", a.sentences.first())
        assertEquals(listOf("1. Rice 25 kg (3 sold)", "2. Sugar 25 kg (1 sold)"), a.rows.map { it.name })
        assertEquals("UGX 405,000", a.rows.first().value)
        assertEquals("You have not sold anything in the last 7 days.", EasyReport.topProducts(result(emptyList(), emptyList(), day, day)).headline)
    }

    @Test
    fun `low stock, finished items first`() {
        val a = EasyReport.lowStock(StockNow(true, listOf(LowItem("Soap", 2.5), LowItem("Milk", -1.0), LowItem("Bread", 0.0))), zone)
        assertEquals("3 products are low or finished.", a.headline)
        assertEquals(listOf("2 of them have none left."), a.sentences)
        assertEquals(listOf("Bread" to "None left", "Milk" to "None left", "Soap" to "2.5 left"), a.rows.map { it.name to it.value })
        assertEquals("1 product is running low.", EasyReport.lowStock(StockNow(true, listOf(LowItem("Soap", 2.0))), zone).headline)
        assertEquals("1 product is finished.", EasyReport.lowStock(StockNow(true, listOf(LowItem("Soap", 0.0))), zone).headline)
        assertEquals("Your stock looks good.", EasyReport.lowStock(StockNow(true, emptyList()), zone).headline)
        assertEquals("This device has no stock numbers yet.", EasyReport.lowStock(StockNow(false, emptyList()), zone).headline)
        val many = EasyReport.lowStock(StockNow(true, (1..40).map { LowItem("Item $it", 1.0) }), zone)
        assertEquals(30, many.rows.size)
        assertEquals(listOf("Here are the first 30. Open Inventory to see them all."), many.sentences)
    }

    @Test
    fun `expenses and profit`() {
        val from = day.withDayOfMonth(1)
        val spent = listOf(expense("a", "Rent", 30_000.0, day), expense("b", "Transport", 10_000.0, day))
        val r = result(
            listOf(
                sale("1", day, 9, "rice", "Rice 25 kg", 1, 135_000.0, tax = 20_000.0),
                sale("2", day, 9, "new", "New item", 1, 5_000.0),
            ),
            emptyList(), from, day,
        )
        val f = figures(r, spent, from, day)
        val e = EasyReport.expenses(f, f)
        assertEquals("You spent UGX 40,000 this month.", e.headline)
        assertEquals(listOf("Rent" to "UGX 30,000", "Transport" to "UGX 10,000"), e.rows.map { it.name to it.value })

        // 140,000 sold − 20,000 tax − 95,000 goods − 40,000 expenses.
        val p = EasyReport.profit(r, f)
        assertEquals("You lost UGX 15,000 this month.", p.headline)
        assertEquals("Be careful: 1 product you sold has no cost price, so your real profit is lower.", p.sentences.first())
        assertEquals(
            listOf(
                "You sold" to "UGX 140,000", "Tax in those sales" to "−UGX 20,000", "Cost of the goods" to "−UGX 95,000",
                "Expenses" to "−UGX 40,000", "Loss" to "−UGX 15,000",
            ),
            p.rows.map { it.name to it.value },
        )
    }
}
