package com.poscafe.pos.ui.screens.report

import com.poscafe.pos.data.repo.PosReport
import com.poscafe.pos.data.repo.PosSummary
import com.poscafe.pos.ui.screens.report.PosReportViewModel.Period
import com.poscafe.pos.ui.screens.report.PosReportViewModel.Preset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate

/** The period windows the report and the summary share, and the summary's CSV. */
class SummaryLogicTest {

    private val today = LocalDate.of(2026, 12, 22) // a Tuesday

    @Test
    fun `chips stand for today, this week and this month so far`() {
        val day = ReportWindow.of(Period.Today, today)!!
        assertEquals(today to today, day.from to day.to)
        assertEquals("vs yesterday", day.compareLabel)
        assertEquals(today.minusDays(1) to today.minusDays(1), day.previous)

        val week = ReportWindow.of(Period.Week, today, DayOfWeek.MONDAY)!!
        assertEquals(LocalDate.of(2026, 12, 21), week.from)
        assertEquals("vs last week", week.compareLabel)

        val month = ReportWindow.of(Period.Month, today)!!
        assertEquals(LocalDate.of(2026, 12, 1) to today, month.from to month.to)
        assertEquals(LocalDate.of(2026, 11, 1) to LocalDate.of(2026, 11, 22), month.previous)
        assertEquals("Custom", month.customLabel)

        assertNull(ReportWindow.of(Period.Custom, today))
    }

    @Test
    fun `quick picks and dates relabel the Custom chip`() {
        val lastMonth = ReportWindow.of(Preset.LastMonth, today)
        assertEquals(LocalDate.of(2026, 11, 1) to LocalDate.of(2026, 11, 30), lastMonth.from to lastMonth.to)
        assertEquals("Last month", lastMonth.customLabel)
        assertEquals("vs the month before", lastMonth.compareLabel)

        val range = ReportWindow.range(LocalDate.of(2026, 12, 20), LocalDate.of(2026, 12, 14))
        assertEquals(LocalDate.of(2026, 12, 14), range.from)
        assertEquals("14 Dec – 20 Dec", range.customLabel)
        assertEquals("vs previous 7 days", range.compareLabel)
        assertEquals(LocalDate.of(2026, 12, 7) to LocalDate.of(2026, 12, 13), range.previous)
    }

    @Test
    fun `csv lists the period, filters and every figure, net of refunds`() {
        val f = PosSummary.Figures(
            sales = 1_435_000.0, receipts = 5, tax = 218_899.0, refunds = 135_000.0, refundCount = 1, refundTax = 20_593.0,
            cogs = 920_000.0, refundCost = 95_000.0,
            expenses = PosSummary.Expenses(223_000.0, 7, listOf(PosSummary.Category("Electricity", 85_000.0, 1), PosSummary.Category("Transport, local", 75_000.0, 2))),
        )
        val csv = summaryCsv(ReportWindow.of(Period.Today, today)!!, "Peter Okello", PosReport.methodLabel("cash"), f)
        val lines = csv.trim().lines()
        assertEquals("Section,Label,Amount", lines.first())
        assertTrue(lines.contains("Period,2026-12-22 to 2026-12-22,"))
        assertTrue(lines.contains("Filter,Cashier: Peter Okello,"))
        assertTrue(lines.contains("Filter,Paid by: Cash,"))
        assertTrue(lines.contains("Sales,Sales before refunds,1435000.00"))
        assertTrue(lines.contains("Sales,Refunds,135000.00"))
        assertTrue(lines.contains("Sales,Net sales incl. tax,1300000.00"))
        assertTrue(lines.contains("Sales,Tax,198306.00"))
        assertTrue(lines.contains("Expenses,\"Transport, local\",75000.00"))
        assertTrue(lines.contains("Sales vs cost of goods,Sales excl. tax,1101694.00"))
        assertTrue(lines.contains("Sales vs cost of goods,Cost of goods,825000.00"))
        assertTrue(lines.contains("Sales vs cost of goods,Gross profit,276694.00"))
        assertTrue(lines.contains("Sales vs cost of goods,Margin %,25.1"))
        assertTrue(lines.contains("Bottom line,Profit after expenses,53694.00"))
    }

    @Test
    fun `csv keeps typed text from running as a spreadsheet formula`() {
        val f = PosSummary.Figures(
            sales = 100.0, receipts = 1, tax = 0.0, refunds = 0.0, refundCount = 0, cogs = 300.0,
            expenses = PosSummary.Expenses(
                30.0, 3,
                listOf(
                    PosSummary.Category("=HYPERLINK(\"http://x\",\"pay\")", 10.0, 1),
                    PosSummary.Category("+tip", 10.0, 1),
                    PosSummary.Category("@cash", 10.0, 1),
                ),
            ),
        )
        val lines = summaryCsv(ReportWindow.of(Period.Today, today)!!, "-Mallory", null, f).trim().lines()
        assertTrue(lines.contains("Expenses,\"'=HYPERLINK(\"\"http://x\"\",\"\"pay\"\")\",10.00"))
        assertTrue(lines.contains("Expenses,'+tip,10.00"))
        assertTrue(lines.contains("Expenses,'@cash,10.00"))
        // Inside a label the sign is harmless text.
        assertTrue(lines.contains("Filter,Cashier: -Mallory,"))
        // A loss stays a number a spreadsheet can add up.
        assertTrue(lines.contains("Bottom line,Profit after expenses,-230.00"))
    }
}
