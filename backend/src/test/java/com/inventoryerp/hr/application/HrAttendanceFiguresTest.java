package com.inventoryerp.hr.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.hr.application.HrAttendanceFigures.Day;
import com.inventoryerp.hr.application.HrAttendanceFigures.DayType;
import com.inventoryerp.hr.application.HrAttendanceFigures.Figures;
import com.inventoryerp.hr.application.HrAttendanceFigures.Kind;
import com.inventoryerp.hr.application.HrAttendanceFigures.Person;
import com.inventoryerp.hr.application.HrAttendanceFigures.Range;
import com.inventoryerp.hr.application.HrAttendanceFigures.Row;
import com.inventoryerp.hr.application.HrAttendanceFigures.Rules;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Attendance and lateness (docs/spec/performance.md section 7). September 2026 has 22 weekdays; the 9th is a holiday
 * here, so the example of the specification can be counted on a calendar.
 */
class HrAttendanceFiguresTest {

    static final LocalDate FROM = LocalDate.of(2026, 9, 1);
    static final LocalDate TO = LocalDate.of(2026, 9, 30);
    static final LocalDate HOLIDAY = LocalDate.of(2026, 9, 9);
    static final Rules RULES = new Rules(true, true);
    static final Range ALWAYS = new Range(null, null);

    /** Recorded by hand. */
    static final Row PRESENT = new Row("PRESENT", false, false, false, false);
    static final Row LATE = new Row("LATE", false, false, false, false);
    static final Row ABSENT = new Row("ABSENT", false, false, false, false);
    static final Row ON_LEAVE = new Row("ON_LEAVE", false, false, false, false);
    static final Row OFF_DAY = new Row("OFF_DAY", false, false, false, false);
    /** Clocked in on time, with and without a shift. */
    static final Row CLOCK = new Row("PRESENT", true, false, true, false);
    static final Row CLOCK_NO_SHIFT = new Row("PRESENT", true, false, false, false);

    static DayType calendar(LocalDate d) {
        return d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY ? DayType.DAY_OFF
                : d.equals(HOLIDAY) ? DayType.HOLIDAY : DayType.WORKING;
    }

    static LocalDate sept(int day) {
        return LocalDate.of(2026, 9, day);
    }

    static Person person(Map<LocalDate, Row> rows, List<Range> leave) {
        return new Person(ALWAYS, leave, List.of(), rows);
    }

    static Figures figures(Person p, Rules rules) {
        return HrAttendanceFigures.figures(HrAttendanceFigures.days(FROM, TO, HrAttendanceFiguresTest::calendar, p, rules),
                p.rows());
    }

    static Kind kind(Person p, LocalDate day, Rules rules) {
        return day(p, day, rules).kind();
    }

    static Day day(Person p, LocalDate day, Rules rules) {
        return HrAttendanceFigures.days(day, day, HrAttendanceFiguresTest::calendar, p, rules).getFirst();
    }

    /** Every working day of the month recorded, except the given ones. */
    static Map<LocalDate, Row> month(Row row, int... except) {
        Map<LocalDate, Row> out = new HashMap<>();
        for (LocalDate d = FROM; !d.isAfter(TO); d = d.plusDays(1)) {
            if (calendar(d) == DayType.WORKING) {
                out.put(d, row);
            }
        }
        for (int e : except) {
            out.remove(sept(e));
        }
        return out;
    }

    /** The example: 22 weekdays, 1 holiday, leave on the 14th to the 16th, nothing recorded on the 21st, 2 days late. */
    static Person example() {
        Map<LocalDate, Row> rows = month(PRESENT, 14, 15, 16, 21);
        rows.put(sept(3), LATE);
        rows.put(sept(24), LATE);
        return person(rows, List.of(new Range(sept(14), sept(16))));
    }

    @Test
    @DisplayName("ATT-1/2/5/6/7: 22 weekdays, 1 holiday, 3 days of leave: 18 expected, 17 present = 94.4 %, 2 late = 11.8 %")
    void example_month() {
        Figures f = figures(example(), RULES);
        assertThat(f.workingDays()).as("weekdays without the holiday").isEqualTo(21);
        assertThat(f.leave()).isEqualTo(3);
        assertThat(f.expected()).isEqualTo(18);
        assertThat(f.present()).isEqualTo(17);
        assertThat(f.absent()).isEqualTo(1);
        assertThat(f.noRecord()).isEqualTo(1);
        assertThat(f.late()).isEqualTo(2);
        assertThat(f.attendance()).isEqualByComparingTo("94.4");
        assertThat(f.lateness()).isEqualByComparingTo("11.8");
    }

    @Test
    @DisplayName("ATT-14: a day without a record that is no absence is left out of the expected days: 17 of 17 = 100 %")
    void otherAnswer() {
        Figures f = figures(example(), new Rules(false, true));
        assertThat(f.expected()).isEqualTo(17);
        assertThat(f.leftOut()).isEqualTo(1);
        assertThat(f.absent()).isZero();
        assertThat(f.attendance()).isEqualByComparingTo("100.0");
        assertThat(f.lateness()).isEqualByComparingTo("11.8");
    }

    @Test
    @DisplayName("ATT-9: a team adds up the days: 46 of 49 = 93.9 %, not the average of 94.4, 100 and 80")
    void team() {
        Figures a = new Figures(21, 3, 0, 0, 18, 17, 1, 1, 0, 2, 17, 0, 0, true);
        Figures b = new Figures(21, 0, 0, 0, 21, 21, 0, 0, 0, 0, 21, 0, 0, true);
        Figures c = new Figures(10, 0, 0, 0, 10, 8, 2, 2, 0, 0, 8, 0, 0, true);
        Figures team = Figures.NONE.plus(a).plus(b).plus(c);
        assertThat(team.expected()).isEqualTo(49);
        assertThat(team.present()).isEqualTo(46);
        assertThat(team.attendance()).isEqualByComparingTo("93.9");
        assertThat(team.hasRecords()).isTrue();
    }

    @Test
    @DisplayName("ATT-2: before the first day, after the last day, suspended and off days are not expected")
    void notExpected() {
        Map<LocalDate, Row> rows = month(PRESENT);
        rows.put(sept(22), OFF_DAY);
        Person p = new Person(new Range(sept(8), sept(25)), List.of(), List.of(new Range(sept(17), sept(18))), rows);
        assertThat(kind(p, sept(7), RULES)).isEqualTo(Kind.NOT_EMPLOYED);
        assertThat(kind(p, sept(28), RULES)).isEqualTo(Kind.NOT_EMPLOYED);
        assertThat(kind(p, sept(17), RULES)).isEqualTo(Kind.SUSPENDED);
        assertThat(kind(p, sept(22), RULES)).isEqualTo(Kind.OFF);
        Figures f = figures(p, RULES);
        // 8, 10, 11, 14, 15, 16, 21, 23, 24, 25: the 9th is the holiday
        assertThat(f.expected()).isEqualTo(10);
        assertThat(f.present()).isEqualTo(10);
        assertThat(f.suspended()).isEqualTo(2);
        assertThat(f.off()).isEqualTo(1);
    }

    @Test
    @DisplayName("ATT-3: only an approved request is leave; a row \"On leave\" without one is an absence HR can see")
    void leaveWithoutRequest() {
        Map<LocalDate, Row> rows = month(PRESENT);
        rows.put(sept(14), ON_LEAVE);
        Person without = person(rows, List.of());
        Day d = day(without, sept(14), RULES);
        assertThat(d.kind()).isEqualTo(Kind.ABSENT);
        assertThat(d.leaveWithoutRequest()).isTrue();
        assertThat(figures(without, RULES).leaveWithoutRequest()).isEqualTo(1);

        Day with = day(person(rows, List.of(new Range(sept(14), sept(14)))), sept(14), RULES);
        assertThat(with.kind()).isEqualTo(Kind.LEAVE);
        assertThat(with.leaveWithoutRequest()).isFalse();
    }

    @Test
    @DisplayName("ATT-4: marked Absent stays absent, also with a clock-in; early leave and a clock-in count as present")
    void present() {
        Map<LocalDate, Row> rows = Map.of(
                sept(1), new Row("ABSENT", true, false, true, false),
                sept(2), new Row("EARLY_LEAVE", false, false, false, false),
                sept(3), new Row("ON_LEAVE", true, false, true, false));
        Person p = person(rows, List.of());
        assertThat(kind(p, sept(1), RULES)).isEqualTo(Kind.ABSENT);
        assertThat(kind(p, sept(2), RULES)).isEqualTo(Kind.PRESENT);
        assertThat(kind(p, sept(3), RULES)).isEqualTo(Kind.PRESENT);
    }

    @Test
    @DisplayName("ATT-7: 17 days present, 2 late, 5 clocked in without a shift: 2 of 12 = 16.7 %")
    void withoutShift() {
        Map<LocalDate, Row> rows = month(CLOCK, 14, 15, 16, 21);
        for (int d : new int[] {1, 2, 4, 7, 8}) {
            rows.put(sept(d), CLOCK_NO_SHIFT);
        }
        rows.put(sept(10), new Row("PRESENT", true, false, true, true));
        rows.put(sept(11), new Row("PRESENT", true, true, false, false));
        Figures f = figures(person(rows, List.of(new Range(sept(14), sept(16)))), RULES);
        assertThat(f.present()).isEqualTo(17);
        assertThat(f.late()).as("after the shift start, and by late minutes").isEqualTo(2);
        assertThat(f.notJudged()).isEqualTo(5);
        assertThat(f.lateness()).isEqualByComparingTo("16.7");
    }

    @Test
    @DisplayName("ATT-7: no day can be judged: lateness is \"No data\", attendance is not")
    void nothingToJudge() {
        Figures f = figures(person(month(CLOCK_NO_SHIFT), List.of()), RULES);
        assertThat(f.attendance()).isEqualByComparingTo("100.0");
        assertThat(f.lateness()).isNull();
    }

    @Test
    @DisplayName("ATT-13: without shifts the clock does not decide; days that HR recorded by hand still do")
    void shiftsNotUsed() {
        Rules noShifts = new Rules(true, false);
        Map<LocalDate, Row> rows = month(PRESENT);
        rows.put(sept(1), new Row("PRESENT", true, false, true, true));
        rows.put(sept(2), LATE);
        Figures f = figures(person(rows, List.of()), noShifts);
        assertThat(f.late()).isEqualTo(1);
        assertThat(f.notJudged()).as("the clock-in").isEqualTo(1);
        assertThat(f.lateness()).as("1 of 20").isEqualByComparingTo("5.0");
    }

    @Test
    @DisplayName("ATT-8: work on a day off, a holiday or a leave day is extra and does not raise the rate")
    void extra() {
        Map<LocalDate, Row> rows = month(PRESENT, 21);
        rows.put(sept(5), CLOCK);
        rows.put(HOLIDAY, CLOCK);
        rows.put(sept(14), CLOCK);
        Figures f = figures(person(rows, List.of(new Range(sept(14), sept(14)))), RULES);
        assertThat(f.extra()).isEqualTo(3);
        assertThat(f.expected()).isEqualTo(20);
        assertThat(f.present()).isEqualTo(19);
        assertThat(f.attendance()).isEqualByComparingTo("95.0");
    }

    @Test
    @DisplayName("ATT-11: no record, or only leave and off days, is \"No data\" and never 0 %")
    void noData() {
        assertThat(figures(person(Map.of(), List.of()), RULES).attendance()).isNull();
        Figures onlyLeave = figures(person(Map.of(sept(1), ON_LEAVE, sept(2), OFF_DAY), List.of()), RULES);
        assertThat(onlyLeave.hasRecords()).isFalse();
        assertThat(onlyLeave.attendance()).isNull();
        Figures absentAllMonth = figures(person(month(ABSENT), List.of()), RULES);
        assertThat(absentAllMonth.attendance()).as("recorded as absent is data").isEqualByComparingTo("0.0");
        assertThat(absentAllMonth.lateness()).isNull();
    }

    @Test
    @DisplayName("ATT-11: records from before the first day of employment are no data for the period")
    void recordsOutsideEmployment() {
        Person p = new Person(new Range(sept(10), null), List.of(), List.of(), Map.of(sept(1), PRESENT));
        assertThat(figures(p, RULES).hasRecords()).isFalse();
    }

    @Test
    @DisplayName("a whole month of leave: nothing expected, no rate")
    void onLeaveAllMonth() {
        Map<LocalDate, Row> rows = Map.of(sept(1), CLOCK);
        Figures f = figures(person(rows, List.of(new Range(FROM, TO))), RULES);
        assertThat(f.expected()).isZero();
        assertThat(f.extra()).isEqualTo(1);
        assertThat(f.attendance()).isNull();
    }
}
