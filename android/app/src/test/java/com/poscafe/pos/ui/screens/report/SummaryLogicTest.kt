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
    fun `csv lists the period, filters and every figure`() {
        val f = PosSummary.Figures(
            sales = 1_435_000.0, receipts = 5, tax = 218_899.0, refunds = 135_000.0, refundCount = 1, cogs = 920_000.0,
            expenses = PosSummary.Expenses(223_000.0, 7, listOf(PosSummary.Category("Electricity", 85_000.0, 1), PosSummary.Category("Transport, local", 75_000.0, 2))),
        )
        val csv = summaryCsv(ReportWindow.of(Period.Today, today)!!, "Peter Okello", PosReport.methodLabel("cash"), f)
        val lines = csv.trim().lines()
        assertEquals("Section,Label,Amount", lines.first())
        assertTrue(lines.contains("Period,2026-12-22 to 2026-12-22,"))
        assertTrue(lines.contains("Filter,Cashier: Peter Okello,"))
        assertTrue(lines.contains("Filter,Paid by: Cash,"))
        assertTrue(lines.contains("Sales,Sales incl. tax,1435000.00"))
        assertTrue(lines.contains("Expenses,\"Transport, local\",75000.00"))
        assertTrue(lines.contains("Sales vs cost of goods,Gross profit,296101.00"))
        assertTrue(lines.contains("Sales vs cost of goods,Margin %,24.3"))
        assertTrue(lines.contains("Bottom line,Profit after expenses,73101.00"))
    }
}
