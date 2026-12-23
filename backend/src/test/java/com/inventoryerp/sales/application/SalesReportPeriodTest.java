package com.inventoryerp.sales.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** What a report compares its period with. 2026-12-21 is a Monday. */
class SalesReportPeriodTest {

    @ParameterizedTest(name = "{4}: {0} to {1} is compared with {2} to {3}")
    @DisplayName("a period is compared with the one before it, one still running with the same stretch of it")
    @CsvSource({
        "2026-12-22, 2026-12-22, 2026-12-21, 2026-12-21, a day",
        "2026-12-01, 2026-12-01, 2026-11-30, 2026-11-30, the first of a month",
        "2026-12-21, 2026-12-22, 2026-12-14, 2026-12-15, this week",
        "2026-12-14, 2026-12-20, 2026-12-07, 2026-12-13, last week",
        "2026-12-16, 2026-12-22, 2026-12-09, 2026-12-15, the last 7 days",
        "2026-12-01, 2026-12-07, 2026-11-01, 2026-11-07, this month on the 7th",
        "2026-12-07, 2026-12-09, 2026-11-30, 2026-12-02, a week up to Wednesday",
        "2026-12-01, 2026-12-22, 2026-11-01, 2026-11-22, this month",
        "2026-11-01, 2026-11-30, 2026-10-01, 2026-10-31, November",
        "2026-12-01, 2026-12-31, 2026-11-01, 2026-11-30, December",
        "2026-03-01, 2026-03-31, 2026-02-01, 2026-02-28, March",
        "2026-03-01, 2026-03-30, 2026-02-01, 2026-02-28, March but its last day",
        "2028-03-01, 2028-03-31, 2028-02-01, 2028-02-29, March of a leap year",
        "2026-10-01, 2026-11-15, 2026-07-01, 2026-08-15, this quarter",
        "2026-07-01, 2026-09-30, 2026-04-01, 2026-06-30, a quarter",
        "2026-01-01, 2026-12-22, 2025-01-01, 2025-12-22, this year",
        "2026-01-01, 2026-12-31, 2025-01-01, 2025-12-31, a year",
        "2026-04-01, 2027-03-10, 2025-04-01, 2026-03-10, the last 12 months",
        "2026-08-01, 2026-09-30, 2026-06-01, 2026-07-31, two whole months",
        "2026-07-01, 2026-12-31, 2026-01-01, 2026-06-30, half a year",
        "2026-08-01, 2026-09-15, 2026-06-16, 2026-07-31, a month and a half",
        "2026-11-23, 2026-12-22, 2026-10-24, 2026-11-22, the last 30 days",
        "2026-12-10, 2026-12-15, 2026-12-04, 2026-12-09, any other days",
    })
    void before(LocalDate from, LocalDate to, LocalDate wantFrom, LocalDate wantTo, String what) {
        assertThat(SalesReportKit.before(from, to)).as(what).containsExactly(wantFrom, wantTo);
    }
}
