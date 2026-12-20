package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.performance.application.PerfPeriod;
import com.inventoryerp.performance.application.PerfPeriod.Calendar;
import com.inventoryerp.performance.application.PerfPeriod.Type;
import java.time.DayOfWeek;
import java.time.LocalDate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Periods of a scorecard (docs/spec/performance.md section 4). */
class PerfPeriodTest {

    static PerfPeriod of(Type type, String day, DayOfWeek first, int fiscalStart) {
        return PerfPeriod.containing(type, LocalDate.parse(day), new Calendar(first, fiscalStart));
    }

    @ParameterizedTest(name = "PER-2/3: {0} of {1}, week from {2}, year from month {3}: {4} to {5}")
    @CsvSource({
        "WEEK, 2027-01-01, MONDAY, 1, 2026-12-28, 2027-01-03", // across New Year
        "WEEK, 2026-12-28, MONDAY, 1, 2026-12-28, 2027-01-03",
        "WEEK, 2026-12-27, SUNDAY, 1, 2026-12-27, 2027-01-02",
        "WEEK, 2026-12-26, SUNDAY, 1, 2026-12-20, 2026-12-26",
        "MONTH, 2028-02-29, MONDAY, 1, 2028-02-01, 2028-02-29",
        "QUARTER, 2026-12-31, MONDAY, 1, 2026-10-01, 2026-12-31",
        "QUARTER, 2026-07-01, MONDAY, 7, 2026-07-01, 2026-09-30", // the first quarter of a July year
        "QUARTER, 2026-06-30, MONDAY, 7, 2026-04-01, 2026-06-30",
        "QUARTER, 2027-01-15, MONDAY, 2, 2026-11-01, 2027-01-31", // across New Year
        "YEAR, 2026-12-20, MONDAY, 1, 2026-01-01, 2026-12-31",
        "YEAR, 2026-12-20, MONDAY, 7, 2026-07-01, 2027-06-30",
        "YEAR, 2026-06-30, MONDAY, 7, 2025-07-01, 2026-06-30"})
    void containing(Type type, String day, DayOfWeek first, int fiscalStart, String start, String end) {
        PerfPeriod p = of(type, day, first, fiscalStart);
        assertThat(p.start()).isEqualTo(start);
        assertThat(p.end()).isEqualTo(end);
        assertThat(p.contains(LocalDate.parse(day))).isTrue();
        assertThat(PerfPeriod.from(type, p.start())).isEqualTo(p);
    }

    @Test
    @DisplayName("TRD-1: the previous period, and the same one a year ago")
    void neighbours() {
        PerfPeriod march = of(Type.MONTH, "2028-03-31", DayOfWeek.MONDAY, 1);
        assertThat(march.previous().end()).isEqualTo("2028-02-29");
        assertThat(march.lastYear().start()).isEqualTo("2027-03-01");
        PerfPeriod week = of(Type.WEEK, "2027-01-01", DayOfWeek.MONDAY, 1);
        assertThat(week.lastYear().start()).isEqualTo("2025-12-29"); // 52 weeks earlier, again a Monday
        assertThat(of(Type.YEAR, "2026-12-20", DayOfWeek.MONDAY, 7).previous()).isEqualTo(
                of(Type.YEAR, "2025-12-20", DayOfWeek.MONDAY, 7).lastYear().next());
        assertThat(march.next().next().previous()).isEqualTo(march.next());
    }

    @Test
    @DisplayName("CAL-9: today is not a completed day")
    void completedDays() {
        PerfPeriod p = of(Type.MONTH, "2026-11-01", DayOfWeek.MONDAY, 1);
        assertThat(p.days()).isEqualTo(30);
        assertThat(p.completedDays(LocalDate.parse("2026-10-15"))).isZero();
        assertThat(p.completedDays(LocalDate.parse("2026-11-01"))).isZero();
        assertThat(p.completedDays(LocalDate.parse("2026-11-13"))).isEqualTo(12);
        assertThat(p.completedDays(LocalDate.parse("2026-12-01"))).isEqualTo(30);
        assertThat(p.completedDays(LocalDate.parse("2027-05-01"))).isEqualTo(30);
    }

    @Test
    void labelsAndNames() {
        assertThat(of(Type.WEEK, "2027-01-01", DayOfWeek.MONDAY, 1).label()).isEqualTo("Week of 28 Dec 2026");
        assertThat(of(Type.MONTH, "2026-12-20", DayOfWeek.MONDAY, 1).label()).isEqualTo("December 2026");
        assertThat(of(Type.QUARTER, "2026-07-20", DayOfWeek.MONDAY, 7).label()).isEqualTo("Jul – Sep 2026");
        assertThat(of(Type.YEAR, "2026-07-20", DayOfWeek.MONDAY, 7).label()).isEqualTo("2026/27");
        assertThat(of(Type.YEAR, "2026-07-20", DayOfWeek.MONDAY, 1).label()).isEqualTo("2026");
        assertThat(Type.of("quarter")).isEqualTo(Type.QUARTER);
        assertThatThrownBy(() -> Type.of("day")).hasMessageContaining("week, month, quarter, year");
    }
}
