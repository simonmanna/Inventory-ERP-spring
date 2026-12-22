package com.inventoryerp.hr.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Attendance and lateness of one person in a period (docs/spec/performance.md section 7, rules ATT-1 to ATT-14). Pure:
 * the caller brings the calendar and the records, and passes completed days only.
 */
final class HrAttendanceFigures {

    private HrAttendanceFigures() {}

    /** What the calendar says about a day for everybody. */
    enum DayType { WORKING, DAY_OFF, HOLIDAY }

    /** What a day counts as for one person. */
    enum Kind {
        /** Before the first or after the last day of employment. */
        NOT_EMPLOYED,
        /** A weekly day off. */
        DAY_OFF,
        HOLIDAY,
        SUSPENDED,
        /** Covered by an approved leave request. */
        LEAVE,
        /** Recorded as "Off day", for staff on a rota. */
        OFF,
        PRESENT,
        ABSENT,
        /** Expected, and nobody recorded anything: an absence. */
        NO_RECORD,
        /** The same day when the company answered that it is not an absence (ATT-14). */
        LEFT_OUT
    }

    /** Both answers of the company (ATT-13): is a day without a record an absence, and are shifts used. */
    record Rules(boolean noRecordIsAbsence, boolean shiftsUsed) {}

    /** First and last day, both included; {@code null} is open. */
    record Range(LocalDate from, LocalDate to) {
        boolean covers(LocalDate day) {
            return (from == null || !day.isBefore(from)) && (to == null || !day.isAfter(to));
        }
    }

    /**
     * The attendance row of a day.
     *
     * @param status     PRESENT, ABSENT, LATE, EARLY_LEAVE, ON_LEAVE or OFF_DAY
     * @param clockedIn  whether there is a clock-in
     * @param lateByHand whether late minutes are recorded
     * @param hasShift   whether the person had a shift that day
     * @param lateByClock whether the clock-in is after the start of that shift plus its grace minutes
     */
    record Row(String status, boolean clockedIn, boolean lateByHand, boolean hasShift, boolean lateByClock) {

        /** A row that HR or the clock wrote about attendance; leave and off days alone say nothing about it (ATT-11). */
        boolean aboutAttendance() {
            return clockedIn || !"ON_LEAVE".equals(status) && !"OFF_DAY".equals(status);
        }

        boolean present() {
            return !"ABSENT".equals(status) && (clockedIn || "PRESENT".equals(status) || "LATE".equals(status)
                    || "EARLY_LEAVE".equals(status));
        }
    }

    /** One person: employment, approved leave, suspensions and the attendance rows by day. */
    record Person(Range employed, List<Range> leave, List<Range> suspended, Map<LocalDate, Row> rows) {}

    /**
     * One day of one person.
     *
     * @param late   the person was present and late
     * @param judged the person was present and it is known whether they were late (ATT-7)
     * @param extra  worked on a day off, a holiday or a leave day (ATT-8)
     * @param leaveWithoutRequest marked "On leave" without an approved request (ATT-3)
     */
    record Day(LocalDate date, Kind kind, boolean late, boolean judged, boolean extra, boolean leaveWithoutRequest) {}

    /** The counts of one person or, added up, of a group (ATT-9). */
    record Figures(int workingDays, int leave, int off, int suspended, int expected, int present, int absent,
            int noRecord, int leftOut, int late, int judged, int extra, int leaveWithoutRequest, boolean hasRecords) {

        static final Figures NONE = new Figures(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, false);

        /** Days present that cannot be judged for lateness: a clock-in without a shift. */
        int notJudged() {
            return present - judged;
        }

        /** Present ÷ expected in percent, one decimal; {@code null} is "No data". */
        BigDecimal attendance() {
            return hasRecords ? percent(present, expected) : null;
        }

        /** Late ÷ days that can be judged in percent, one decimal; {@code null} is "No data". */
        BigDecimal lateness() {
            return hasRecords ? percent(late, judged) : null;
        }

        Figures plus(Figures o) {
            return new Figures(workingDays + o.workingDays, leave + o.leave, off + o.off, suspended + o.suspended,
                    expected + o.expected, present + o.present, absent + o.absent, noRecord + o.noRecord,
                    leftOut + o.leftOut, late + o.late, judged + o.judged, extra + o.extra,
                    leaveWithoutRequest + o.leaveWithoutRequest, hasRecords || o.hasRecords);
        }
    }

    private static BigDecimal percent(int part, int whole) {
        return whole == 0 ? null : BigDecimal.valueOf(part).multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(whole), 1, RoundingMode.HALF_UP);
    }

    /** Every day from {@code from} to {@code to}, both included. */
    static List<Day> days(LocalDate from, LocalDate to, Function<LocalDate, DayType> calendar, Person person,
            Rules rules) {
        List<Day> out = new ArrayList<>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            out.add(day(d, calendar.apply(d), person, rules));
        }
        return out;
    }

    private static Day day(LocalDate date, DayType type, Person person, Rules rules) {
        Row row = person.rows().get(date);
        boolean present = row != null && row.present();
        if (!person.employed().covers(date)) {
            return new Day(date, Kind.NOT_EMPLOYED, false, false, false, false);
        }
        boolean onLeave = person.leave().stream().anyMatch(r -> r.covers(date));
        boolean stray = row != null && "ON_LEAVE".equals(row.status()) && !onLeave;
        if (type != DayType.WORKING) {
            return new Day(date, type == DayType.HOLIDAY ? Kind.HOLIDAY : Kind.DAY_OFF, false, false, present, stray);
        }
        if (person.suspended().stream().anyMatch(r -> r.covers(date))) {
            return new Day(date, Kind.SUSPENDED, false, false, false, stray);
        }
        if (onLeave) {
            return new Day(date, Kind.LEAVE, false, false, present, false);
        }
        if (row != null && "OFF_DAY".equals(row.status())) {
            return new Day(date, Kind.OFF, false, false, present, false);
        }
        if (row == null) {
            return new Day(date, rules.noRecordIsAbsence() ? Kind.NO_RECORD : Kind.LEFT_OUT, false, false, false, false);
        }
        if (!present) {
            return new Day(date, Kind.ABSENT, false, false, false, stray);
        }
        boolean shift = rules.shiftsUsed() && row.hasShift() && row.clockedIn();
        boolean late = "LATE".equals(row.status()) || row.lateByHand() || shift && row.lateByClock();
        // without a clock-in HR recorded the day by hand and chose "Present" over "Late"
        return new Day(date, Kind.PRESENT, late, late || shift || !row.clockedIn(), false, stray);
    }

    /** Adds up the days of one person; {@code rows} decides whether there is any data at all (ATT-11). */
    static Figures figures(List<Day> days, Map<LocalDate, Row> rows) {
        int working = 0;
        int leave = 0;
        int off = 0;
        int suspended = 0;
        int present = 0;
        int absent = 0;
        int noRecord = 0;
        int leftOut = 0;
        int late = 0;
        int judged = 0;
        int extra = 0;
        int stray = 0;
        boolean records = false;
        for (Day d : days) {
            switch (d.kind()) {
                case LEAVE -> leave++;
                case OFF -> off++;
                case SUSPENDED -> suspended++;
                case PRESENT -> present++;
                case ABSENT -> absent++;
                case NO_RECORD -> noRecord++;
                case LEFT_OUT -> leftOut++;
                default -> { }
            }
            if (d.kind() != Kind.NOT_EMPLOYED && d.kind() != Kind.DAY_OFF && d.kind() != Kind.HOLIDAY) {
                working++;
            }
            late += d.late() ? 1 : 0;
            judged += d.judged() ? 1 : 0;
            extra += d.extra() ? 1 : 0;
            stray += d.leaveWithoutRequest() ? 1 : 0;
            Row row = rows.get(d.date());
            records |= d.kind() != Kind.NOT_EMPLOYED && row != null && row.aboutAttendance();
        }
        int expected = present + absent + noRecord;
        return new Figures(working, leave, off, suspended, expected, present, absent + noRecord, noRecord, leftOut, late,
                judged, extra, stray, records);
    }
}
