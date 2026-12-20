package com.inventoryerp.hr;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The attendance check list (docs/spec/performance.md, ATT-12) on records entered the way HR enters them. September
 * 2026 has 22 weekdays; the 9th is made a company holiday, so the figures can be counted on a calendar.
 */
class HrAttendanceCheckIT extends ApiTestSupport {

    static final LocalDate FROM = LocalDate.of(2026, 9, 1);
    static final LocalDate TO = LocalDate.of(2026, 9, 30);
    static final LocalDate HOLIDAY = LocalDate.of(2026, 9, 9);
    static final String SEPTEMBER = "from=2026-09-01&to=2026-09-30";

    String holiday;
    String leaveType;

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    static Map<String, Object> body(Object... keyValues) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            m.put((String) keyValues[i], keyValues[i + 1]);
        }
        return m;
    }

    @BeforeAll
    void fixtures() {
        holiday = ok(201, "POST", "/hr/holidays", body("name", "Company day " + sfx(), "date", HOLIDAY.toString()))
                .get("id").asString();
        leaveType = ok(201, "POST", "/hr/leave/types", body("code", "AC" + sfx(), "name", "Annual " + sfx(),
                "daysPerYear", 21)).get("id").asString();
    }

    @AfterAll
    void cleanUp() {
        ok(200, "DELETE", "/hr/holidays/" + holiday, null);
        jdbc.sql("DELETE FROM \"HrAttendanceRule\" WHERE \"organizationId\" = ?").param(demoOrg).update();
    }

    String department() {
        return ok(201, "POST", "/hr/departments", body("code", "AC" + sfx(), "name", "Check " + sfx())).get("id").asString();
    }

    String employee(String name, String department) {
        return ok(201, "POST", "/hr/employees", body("firstName", name, "lastName", sfx(), "departmentId", department,
                "hireDate", "2026-01-05")).get("id").asString();
    }

    void record(String employee, LocalDate day, String status) {
        ok(201, "POST", "/hr/attendance/manual", body("employeeId", employee, "date", day.toString(), "status", status));
    }

    /** Present on every working day of September, except the given days of the month. */
    void present(String employee, Integer... except) {
        for (LocalDate d = FROM; !d.isAfter(TO); d = d.plusDays(1)) {
            if (d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY && !d.equals(HOLIDAY)
                    && !List.of(except).contains(d.getDayOfMonth())) {
                record(employee, d, "PRESENT");
            }
        }
    }

    void leave(String employee, int from, int to, boolean approved) {
        String id = ok(201, "POST", "/hr/leave/requests", body("employeeId", employee, "leaveTypeId", leaveType,
                "startDate", FROM.withDayOfMonth(from).toString(), "endDate", FROM.withDayOfMonth(to).toString(), "days",
                to - from + 1, "reason", "Family")).get("id").asString();
        if (approved) {
            ok(201, "POST", "/hr/leave/requests/" + id + "/approve", Map.of());
        }
    }

    JsonNode list(String query) {
        return ok(200, "GET", "/hr/attendance/performance-summary?" + query, null);
    }

    static JsonNode row(JsonNode list, String employee) {
        return list.get("data").valueStream().filter(r -> r.get("employee").get("id").asString().equals(employee))
                .findFirst().orElseThrow();
    }

    static void figures(JsonNode f, int expected, int present, int late, String attendance, String lateness) {
        assertThat(f.get("expected").asInt()).as("expected").isEqualTo(expected);
        assertThat(f.get("present").asInt()).as("present").isEqualTo(present);
        assertThat(f.get("absent").asInt()).as("absent").isEqualTo(expected - present);
        assertThat(f.get("late").asInt()).as("late").isEqualTo(late);
        assertThat(f.get("attendance").decimalValue()).as("attendance").isEqualByComparingTo(attendance);
        assertThat(f.get("lateness").decimalValue()).as("lateness").isEqualByComparingTo(lateness);
    }

    @Test
    @DisplayName("ATT example: 22 weekdays, 1 holiday, 3 days of approved leave, 17 of 18 present, 2 late: 94.4 % and 11.8 %")
    void example() {
        String dept = department();
        String e = employee("Eva", dept);
        leave(e, 14, 16, true);
        present(e, 14, 15, 16, 21);
        record(e, FROM.withDayOfMonth(3), "LATE");
        record(e, FROM.withDayOfMonth(24), "LATE");

        JsonNode l = list(SEPTEMBER + "&departmentId=" + dept);
        assertThat(l.get("lastDay").asString()).isEqualTo("2026-09-30");
        JsonNode r = row(l, e);
        assertThat(r.get("workingDays").asInt()).isEqualTo(21);
        assertThat(r.get("leave").asInt()).isEqualTo(3);
        assertThat(r.get("noRecord").asInt()).isEqualTo(1);
        figures(r, 18, 17, 2, "94.4", "11.8");
        figures(l.get("totals"), 18, 17, 2, "94.4", "11.8");

        // ATT-14: the other answer, previewed without changing anything
        figures(row(list(SEPTEMBER + "&departmentId=" + dept + "&noRecordIsAbsence=false"), e), 17, 17, 2, "100.0", "11.8");
        figures(row(list(SEPTEMBER + "&departmentId=" + dept), e), 18, 17, 2, "94.4", "11.8");

        JsonNode days = ok(200, "GET", "/hr/attendance/performance-summary/" + e + "?" + SEPTEMBER, null);
        assertThat(days.get("days").size()).isEqualTo(30);
        assertThat(kinds(days, "holiday")).containsExactly("2026-09-09");
        assertThat(kinds(days, "leave")).containsExactly("2026-09-14", "2026-09-15", "2026-09-16");
        assertThat(kinds(days, "no_record")).containsExactly("2026-09-21");
        assertThat(kinds(days, "present")).hasSize(17);
        assertThat(days.get("totals").get("attendance").decimalValue()).isEqualByComparingTo("94.4");
    }

    static List<String> kinds(JsonNode days, String kind) {
        return days.get("days").valueStream().filter(d -> d.get("kind").asString().equals(kind))
                .map(d -> d.get("date").asString()).toList();
    }

    @Test
    @DisplayName("ATT-3/12: a pending request is no leave, and a row \"On leave\" alone is listed for HR")
    void pendingLeave() {
        String dept = department();
        String e = employee("Peter", dept);
        leave(e, 14, 15, false);
        present(e, 14, 15);
        record(e, FROM.withDayOfMonth(14), "ON_LEAVE");
        JsonNode r = row(list(SEPTEMBER + "&departmentId=" + dept), e);
        assertThat(r.get("leave").asInt()).isZero();
        assertThat(r.get("leaveWithoutRequest").asInt()).isEqualTo(1);
        figures(r, 21, 19, 0, "90.5", "0.0");
    }

    @Test
    @DisplayName("ATT-7: the clock against the shift and its grace minutes, also without a clock-out; no shift: not judged")
    void clock() {
        String dept = department();
        String e = employee("Carla", dept);
        String shift = ok(201, "POST", "/hr/shifts", body("code", "SH" + sfx(), "name", "Morning", "startTime", "08:00",
                "endTime", "17:00", "graceMinutes", 10)).get("id").asString();
        clockIn(e, 1, "08:10", shift);
        clockIn(e, 2, "08:11", shift);
        clockIn(e, 3, "11:00", null);
        JsonNode r = row(list("from=2026-09-01&to=2026-09-03&departmentId=" + dept), e);
        assertThat(r.get("notJudged").asInt()).isEqualTo(1);
        figures(r, 3, 3, 1, "100.0", "50.0");

        // an assignment for the day counts when the row names no shift itself
        jdbc.sql("INSERT INTO \"HrShiftAssignment\" (id, \"organizationId\", \"employeeId\", \"shiftId\","
                        + " \"effectiveFrom\", \"updatedAt\") VALUES (?, ?, ?, ?, '2026-09-03T00:00:00Z', now())")
                .params(UUID.randomUUID().toString(), demoOrg, e, shift).update();
        figures(row(list("from=2026-09-01&to=2026-09-03&departmentId=" + dept), e), 3, 3, 2, "100.0", "66.7");
    }

    /** A clock-in without a clock-out, at this time in the company. */
    void clockIn(String employee, int day, String time, String shift) {
        jdbc.sql("INSERT INTO \"HrAttendance\" (id, \"organizationId\", \"employeeId\", date, \"checkInAt\", \"shiftId\","
                        + " \"updatedAt\") VALUES (?, ?, ?, (?::date)::timestamp, ((? || ' ' || ?)::timestamp AT TIME ZONE"
                        + " 'Africa/Kampala') AT TIME ZONE 'UTC', ?, now())")
                .params(UUID.randomUUID().toString(), demoOrg, employee, "2026-09-0" + day, "2026-09-0" + day, time, shift)
                .update();
    }

    @Test
    @DisplayName("ATT-9/11: a group adds up the days; people without a record are counted beside it")
    void group() {
        String dept = department();
        String a = employee("Anna", dept);
        String b = employee("Ben", dept);
        String none = employee("Norbert", dept);
        present(a, 21);
        present(b);
        JsonNode l = list(SEPTEMBER + "&departmentId=" + dept);
        figures(row(l, a), 21, 20, 0, "95.2", "0.0");
        figures(row(l, b), 21, 21, 0, "100.0", "0.0");
        assertThat(row(l, none).get("hasRecords").asBoolean()).isFalse();
        assertThat(row(l, none).get("attendance").isNull()).isTrue();
        assertThat(l.get("people").asInt()).isEqualTo(3);
        assertThat(l.get("withoutRecords").asInt()).isEqualTo(1);
        figures(l.get("totals"), 42, 41, 0, "97.6", "0.0");
    }

    @Test
    @DisplayName("ATT-2: days before the first day, after the last day and during a suspension are not expected")
    void employment() {
        String dept = department();
        String e = ok(201, "POST", "/hr/employees", body("firstName", "Sam", "lastName", sfx(), "departmentId", dept,
                "hireDate", "2026-09-07")).get("id").asString();
        present(e, 1, 2, 3, 4, 17, 18);
        String history = "INSERT INTO \"HrEmployeeStatusHistory\" (id, \"organizationId\", \"employeeId\", \"fromStatus\","
                + " \"toStatus\", \"effectiveDate\", reason) VALUES (?, ?, ?, ?::\"HrEmploymentStatus\","
                + " ?::\"HrEmploymentStatus\", ?::timestamp, 'Test')";
        jdbc.sql(history).params(UUID.randomUUID().toString(), demoOrg, e, "ACTIVE", "SUSPENDED", "2026-09-17").update();
        jdbc.sql(history).params(UUID.randomUUID().toString(), demoOrg, e, "SUSPENDED", "ACTIVE", "2026-09-19").update();
        JsonNode r = row(list(SEPTEMBER + "&departmentId=" + dept), e);
        assertThat(r.get("suspended").asInt()).isEqualTo(2);
        // 7 to 30 September: 18 weekdays, minus the holiday and 2 days of suspension
        figures(r, 15, 15, 0, "100.0", "0.0");
    }

    @Test
    @DisplayName("ORG-5: who moves counts for the new department for the whole period, and for the old one before")
    void transfer() {
        String before = department();
        String after = department();
        String e = employee("Tom", before);
        present(e);
        record(e, LocalDate.of(2026, 8, 3), "PRESENT");
        ok(201, "POST", "/hr/employees/" + e + "/transfer", body("toDepartmentId", after, "effectiveDate", "2026-09-15",
                "reason", "New role"));
        assertThat(row(list(SEPTEMBER + "&departmentId=" + after), e).get("present").asInt()).isEqualTo(21);
        assertThat(list(SEPTEMBER + "&departmentId=" + before).get("people").asInt()).isZero();
        String august = "from=2026-08-01&to=2026-08-31&departmentId=";
        assertThat(row(list(august + before), e).get("present").asInt()).isEqualTo(1);
        assertThat(list(august + after).get("people").asInt()).isZero();
    }

    @Test
    @DisplayName("ORG-5: the list of a team holds who was in it last during the period")
    void team() {
        String dept = department();
        String lead = employee("Lea", dept);
        String mover = employee("Mo", dept);
        String first = ok(201, "POST", "/hr/teams", body("name", "First " + sfx(), "leaderId", lead)).get("id").asString();
        String second = ok(201, "POST", "/hr/teams", body("name", "Second " + sfx())).get("id").asString();
        JsonNode t = ok(201, "POST", "/hr/teams/" + first + "/members", body("employeeIds", List.of(mover), "startDate",
                "2026-08-01"));
        String entry = t.get("members").valueStream().filter(m -> m.get("employee").get("id").asString().equals(mover))
                .findFirst().orElseThrow().get("id").asString();
        ok(200, "PUT", "/hr/teams/" + first + "/members/" + entry, body("startDate", "2026-08-01", "endDate", "2026-09-14"));
        ok(201, "POST", "/hr/teams/" + second + "/members", body("employeeIds", List.of(mover), "startDate", "2026-09-15"));
        assertThat(people(list(SEPTEMBER + "&teamId=" + first))).containsExactly(lead);
        assertThat(people(list(SEPTEMBER + "&teamId=" + second))).containsExactly(mover);
        assertThat(people(list("from=2026-08-01&to=2026-08-31&teamId=" + first))).containsExactlyInAnyOrder(lead, mover);
    }

    static List<String> people(JsonNode list) {
        return list.get("data").valueStream().map(r -> r.get("employee").get("id").asString()).toList();
    }

    @Test
    @DisplayName("ATT-2: while the period is open only completed days count")
    void openPeriod() {
        LocalDate today = demoToday();
        JsonNode l = list("from=" + today.minusDays(3) + "&to=" + today.plusDays(10));
        assertThat(l.get("lastDay").asString()).isEqualTo(today.minusDays(1).toString());
        assertThat(list("from=" + today + "&to=" + today.plusDays(3)).get("lastDay").isNull()).isTrue();
        assertThat(as("GET", "/hr/attendance/performance-summary?from=2026-09-30&to=2026-09-01", null).status()).isEqualTo(400);
        assertThat(as("GET", "/hr/attendance/performance-summary?from=2025-01-01&to=2026-09-01", null).status()).isEqualTo(400);
    }

    @Test
    @DisplayName("ATT-13: the two rules start unconfirmed with their defaults; confirming keeps who and when")
    void rules() {
        jdbc.sql("DELETE FROM \"HrAttendanceRule\" WHERE \"organizationId\" = ?").param(demoOrg).update();
        JsonNode r = ok(200, "GET", "/hr/attendance/performance-rules", null);
        assertThat(r.get("confirmed").asBoolean()).isFalse();
        assertThat(r.get("noRecordIsAbsence").asBoolean()).isTrue();
        assertThat(r.get("shiftsUsed").asBoolean()).isTrue();
        r = ok(200, "PUT", "/hr/attendance/performance-rules", body("noRecordIsAbsence", false, "shiftsUsed", false));
        assertThat(r.get("confirmed").asBoolean()).isTrue();
        assertThat(r.get("confirmedBy").asString()).isNotBlank();
        JsonNode applied = list(SEPTEMBER).get("rules").get("applied");
        assertThat(applied.get("noRecordIsAbsence").asBoolean()).isFalse();
        assertThat(applied.get("shiftsUsed").asBoolean()).isFalse();
        assertThat(as("PUT", "/hr/attendance/performance-rules", body("shiftsUsed", true)).status()).isEqualTo(400);
        assertThat(jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE \"organizationId\" = ? AND entity ="
                + " 'HrAttendanceRule'").param(demoOrg).query(Long.class).single()).isPositive();
        jdbc.sql("DELETE FROM \"HrAttendanceRule\" WHERE \"organizationId\" = ?").param(demoOrg).update();
    }

    @Test
    @DisplayName("another company sees none of it")
    void tenancy() {
        String e = employee("Uma", department());
        assertThat(call("GET", "/hr/attendance/performance-summary/" + e + "?" + SEPTEMBER, null, otherToken).status())
                .isEqualTo(404);
        JsonNode theirs = call("GET", "/hr/attendance/performance-summary?" + SEPTEMBER, null, otherToken).body();
        assertThat(people(theirs)).doesNotContain(e);
    }
}
