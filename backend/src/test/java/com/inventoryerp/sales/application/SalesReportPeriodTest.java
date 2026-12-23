package com.inventoryerp.sales.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.sales.application.SalesReportKit.Filter;
import com.inventoryerp.sales.application.SalesReportKit.Span;
import com.inventoryerp.shared.web.ApiException;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** What a report compares its period with. 2026-12-21, 2026-06-01 and 2027-02-01 are Mondays. */
class SalesReportPeriodTest {

    @ParameterizedTest(name = "{4}: {0} to {1} is compared with {2} to {3}")
    @DisplayName("dates alone: a period is compared with the one before it, one still running with the same stretch of it")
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
        "2026-06-01, 2026-06-03, 2026-05-01, 2026-05-03, a month that starts on a Monday",
        "2026-06-01, 2026-06-07, 2026-05-25, 2026-05-31, a whole week that starts a month",
        "2025-01-01, 2026-12-31, 2023-01-01, 2024-12-31, two years",
    })
    void before(LocalDate from, LocalDate to, LocalDate wantFrom, LocalDate wantTo, String what) {
        assertThat(Span.of(from, to).before(from, to)).as(what).containsExactly(wantFrom, wantTo);
    }

    @ParameterizedTest(name = "{0} {1} to {2} is compared with {3} to {4}")
    @DisplayName("a period that says what it stands for is compared as that, whatever its days look like")
    @CsvSource({
        "month, 2026-06-01, 2026-06-03, 2026-05-01, 2026-05-03",
        "week, 2026-06-01, 2026-06-03, 2026-05-25, 2026-05-27",
        "days, 2026-06-01, 2026-06-07, 2026-05-25, 2026-05-31",
        "month, 2026-06-01, 2026-06-07, 2026-05-01, 2026-05-07",
        "days, 2026-12-01, 2026-12-07, 2026-11-24, 2026-11-30",
        "month, 2027-01-01, 2027-01-20, 2026-12-01, 2026-12-20",
        "quarter, 2027-01-01, 2027-01-20, 2026-10-01, 2026-10-20",
        "year, 2027-01-01, 2027-01-20, 2026-01-01, 2026-01-20",
        "quarter, 2027-01-01, 2027-02-10, 2026-10-01, 2026-11-10",
        "year, 2027-01-01, 2027-02-10, 2026-01-01, 2026-02-10",
        "year, 2027-01-01, 2027-03-31, 2026-01-01, 2026-03-31",
        "year, 2026-02-01, 2027-01-31, 2025-02-01, 2026-01-31",
        "week, 2026-12-21, 2026-12-21, 2026-12-14, 2026-12-14",
        "month, 2026-12-01, 2026-12-01, 2026-11-01, 2026-11-01",
        "day, 2026-12-01, 2026-12-01, 2026-11-30, 2026-11-30",
        "days, 2026-11-01, 2026-11-30, 2026-10-02, 2026-10-31",
    })
    void named(String span, LocalDate from, LocalDate to, LocalDate wantFrom, LocalDate wantTo) {
        Filter f = Filter.parse(Map.of("span", span, "from", from.toString(), "to", to.toString()));
        assertThat(f.span().id()).isEqualTo(span);
        assertThat(f.span().before(from, to)).containsExactly(wantFrom, wantTo);
    }

    @Test
    @DisplayName("the period before the one before is found the same way")
    void twice() {
        Filter older = Filter.parse(Map.of("span", "days", "from", "2025-12-01", "to", "2025-12-07")).previous().previous();
        assertThat(older.from()).isEqualTo("2025-11-17");
        assertThat(older.to()).isEqualTo("2025-11-23");
        Filter months = Filter.parse(Map.of("from", "2025-08-01", "to", "2025-09-30")).previous().previous();
        assertThat(months.from()).isEqualTo("2025-04-01");
        assertThat(months.to()).isEqualTo("2025-05-31");
    }

    @Test
    @DisplayName("a period that ends in the future is compared up to today: days with as many before, a month with the same stretch")
    void stillRunning() {
        LocalDate today = BusinessZone.today();
        Filter days = Filter.parse(Map.of("span", "days", "from", today.minusDays(9).toString(), "to", today.plusDays(12)
                .toString())).previous();
        assertThat(days.from()).isEqualTo(today.minusDays(19));
        assertThat(days.to()).isEqualTo(today.minusDays(10));
        LocalDate first = today.withDayOfMonth(1);
        Filter month = Filter.of(first, first.plusMonths(1).minusDays(1)).previous();
        assertThat(month.from()).isEqualTo(first.minusMonths(1));
        assertThat(month.to()).isBetween(today.minusMonths(1), first.minusDays(1));
    }

    @Test
    @DisplayName("without dates it is the year to date, also in January; other days ask again what they stand for")
    void yearToDate() {
        assertThat(Filter.parse(Map.of()).span().id()).isEqualTo("year");
        assertThat(Filter.parse(Map.of("to", "2026-01-20")).span().id()).isEqualTo("year");
        assertThat(Filter.parse(Map.of("from", "2026-01-01", "to", "2026-01-20")).span().id()).isEqualTo("month");
        assertThat(Filter.parse(Map.of()).withPeriod(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30)).span().id())
                .isEqualTo("month");
    }

    @Test
    @DisplayName("a name nobody knows, or one the days do not fit in, is refused")
    void refused() {
        assertThatThrownBy(() -> Filter.parse(Map.of("span", "fortnight", "from", "2026-12-01", "to", "2026-12-07")))
                .isInstanceOf(ApiException.class).hasMessageContaining("span must be one of");
        assertThatThrownBy(() -> Filter.parse(Map.of("span", "week", "from", "2026-12-01", "to", "2026-12-08")))
                .isInstanceOf(ApiException.class).hasMessageContaining("longer than one week");
        assertThatThrownBy(() -> Filter.parse(Map.of("span", "month", "from", "2026-12-01", "to", "2027-01-01")))
                .isInstanceOf(ApiException.class).hasMessageContaining("longer than one month");
    }
}
