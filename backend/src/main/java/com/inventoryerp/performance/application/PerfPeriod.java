package com.inventoryerp.performance.application;

import com.inventoryerp.shared.web.ApiException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.Locale;

/**
 * The period of a scorecard (spec section 4): a week from the company's first weekday, a calendar month, or a quarter or
 * year of the financial year. Both days are included.
 */
public record PerfPeriod(Type type, LocalDate start, LocalDate end) {

    /** Shortest first: a KPI is refused on a period shorter than its own (KPI-11). */
    public enum Type {
        WEEK, MONTH, QUARTER, YEAR;

        public String value() {
            return name().toLowerCase(Locale.ROOT);
        }

        public static Type of(String value) {
            try {
                return valueOf(String.valueOf(value).toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest("periodType must be one of: week, month, quarter, year");
            }
        }
    }

    /**
     * The company's calendar.
     *
     * @param firstWeekday setting, default Monday (PER-2)
     * @param fiscalStartMonth 1 to 12, the existing "Fiscal Year Start" (PER-3)
     */
    public record Calendar(DayOfWeek firstWeekday, int fiscalStartMonth) {
        public static final Calendar DEFAULT = new Calendar(DayOfWeek.MONDAY, 1);
    }

    /** The period of a type that contains a day. */
    public static PerfPeriod containing(Type type, LocalDate day, Calendar calendar) {
        LocalDate start = switch (type) {
            case WEEK -> day.with(TemporalAdjusters.previousOrSame(calendar.firstWeekday()));
            case MONTH -> day.withDayOfMonth(1);
            case QUARTER -> day.withDayOfMonth(1).minusMonths(sinceFiscalStart(day, calendar) % 3);
            case YEAR -> day.withDayOfMonth(1).minusMonths(sinceFiscalStart(day, calendar));
        };
        return from(type, start);
    }

    private static int sinceFiscalStart(LocalDate day, Calendar calendar) {
        return Math.floorMod(day.getMonthValue() - calendar.fiscalStartMonth(), 12);
    }

    /** The period that begins on {@code start}, which is trusted: a stored period keeps its dates when a setting changes. */
    public static PerfPeriod from(Type type, LocalDate start) {
        return new PerfPeriod(type, start, plus(type, start, 1).minusDays(1));
    }

    private static LocalDate plus(Type type, LocalDate day, int n) {
        return switch (type) {
            case WEEK -> day.plusWeeks(n);
            case MONTH -> day.plusMonths(n);
            case QUARTER -> day.plusMonths(3L * n);
            case YEAR -> day.plusYears(n);
        };
    }

    /** The period {@code n} steps later, or earlier when negative. */
    public PerfPeriod shift(int n) {
        return from(type, plus(type, start, n));
    }

    public PerfPeriod next() {
        return shift(1);
    }

    public PerfPeriod previous() {
        return shift(-1);
    }

    /** The same period a year ago; for a week, 52 weeks earlier, so it has the same weekdays (TRD-1). */
    public PerfPeriod lastYear() {
        return type == Type.WEEK ? shift(-52) : from(type, start.minusYears(1));
    }

    public long days() {
        return ChronoUnit.DAYS.between(start, end) + 1;
    }

    /** Days of the period that are over on {@code today}: today itself is not. */
    public long completedDays(LocalDate today) {
        return Math.clamp(ChronoUnit.DAYS.between(start, today), 0, days());
    }

    public boolean contains(LocalDate day) {
        return !day.isBefore(start) && !day.isAfter(end);
    }

    /** The name as the head of a narrow column: "Nov 2026" instead of "November 2026". */
    public String shortLabel() {
        return type == Type.MONTH ? start.format(DateTimeFormatter.ofPattern("MMM yyyy", Locale.ENGLISH)) : label();
    }

    /** English name for reports, exports and notifications; the web writes its own in the user's language. */
    public String label() {
        return switch (type) {
            case WEEK -> "Week of " + start.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH));
            case MONTH -> start.format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH));
            case QUARTER -> start.format(DateTimeFormatter.ofPattern("MMM", Locale.ENGLISH)) + " – "
                    + end.format(DateTimeFormatter.ofPattern("MMM yyyy", Locale.ENGLISH));
            case YEAR -> start.getYear() == end.getYear() ? String.valueOf(start.getYear())
                    : start.getYear() + "/" + String.format(Locale.ROOT, "%02d", end.getYear() % 100);
        };
    }
}
