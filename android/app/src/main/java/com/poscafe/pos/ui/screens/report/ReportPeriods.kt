package com.poscafe.pos.ui.screens.report

import com.poscafe.pos.data.repo.PosReport
import com.poscafe.pos.ui.screens.report.PosReportViewModel.Period
import com.poscafe.pos.ui.screens.report.PosReportViewModel.Preset
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.time.temporal.WeekFields
import java.util.Locale

/**
 * The days a period chip or quick pick stands for, and the window its changes are measured against. The POS report and
 * the summary share it, so their chips mean the same days.
 */
internal data class ReportWindow(
    val period: Period,
    val preset: Preset?,
    val from: LocalDate,
    val to: LocalDate,
    val compare: PosReport.Compare,
) {
    /** Label of the fourth chip: the quick pick or dates in use, else "Custom". */
    val customLabel: String
        get() = when {
            period != Period.Custom -> Period.Custom.label
            preset != null -> preset.label
            from == to -> from.format(SHORT_DAY)
            else -> "${from.format(SHORT_DAY)} – ${to.format(SHORT_DAY)}"
        }

    /** How the changes read: "vs yesterday", "vs last week", ... */
    val compareLabel: String
        get() = when (compare) {
            PosReport.Compare.Day -> if (period == Period.Today) "vs yesterday" else "vs the day before"
            PosReport.Compare.Week -> "vs last week"
            PosReport.Compare.Month -> if (period == Period.Month) "vs last month" else "vs the month before"
            PosReport.Compare.Span -> "vs previous ${ChronoUnit.DAYS.between(from, to) + 1} days"
        }

    /** The window the changes are measured against ([PosReport.previousWindow]). */
    val previous: Pair<LocalDate, LocalDate> get() = PosReport.previousWindow(from, to, compare)

    companion object {
        /** Today, this week or this month up to [today]; null for Custom, which opens the quick picks instead. */
        fun of(
            p: Period,
            today: LocalDate,
            firstDayOfWeek: DayOfWeek = WeekFields.of(Locale.getDefault()).firstDayOfWeek,
        ): ReportWindow? = when (p) {
            Period.Today -> ReportWindow(p, null, today, today, PosReport.Compare.Day)
            // The week starts on the device's first day of the week (Monday in most of the world).
            Period.Week -> ReportWindow(p, null, today.with(TemporalAdjusters.previousOrSame(firstDayOfWeek)), today, PosReport.Compare.Week)
            Period.Month -> ReportWindow(p, null, today.withDayOfMonth(1), today, PosReport.Compare.Month)
            Period.Custom -> null
        }

        fun of(p: Preset, today: LocalDate): ReportWindow = when (p) {
            Preset.Yesterday -> ReportWindow(Period.Custom, p, today.minusDays(1), today.minusDays(1), PosReport.Compare.Day)
            Preset.Last7 -> ReportWindow(Period.Custom, p, today.minusDays(6), today, PosReport.Compare.Span)
            Preset.Last30 -> ReportWindow(Period.Custom, p, today.minusDays(29), today, PosReport.Compare.Span)
            Preset.LastMonth -> today.minusMonths(1).let { m ->
                ReportWindow(Period.Custom, p, m.withDayOfMonth(1), m.withDayOfMonth(m.lengthOfMonth()), PosReport.Compare.Month)
            }
        }

        /** Any two days, in either order. */
        fun range(from: LocalDate, to: LocalDate) =
            ReportWindow(Period.Custom, null, minOf(from, to), maxOf(from, to), PosReport.Compare.Span)

        private val SHORT_DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM")
    }
}
