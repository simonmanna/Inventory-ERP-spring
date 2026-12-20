package com.inventoryerp.hr.application;

import com.inventoryerp.hr.application.HrAttendanceFigures.Day;
import com.inventoryerp.hr.application.HrAttendanceFigures.DayType;
import com.inventoryerp.hr.application.HrAttendanceFigures.Figures;
import com.inventoryerp.hr.application.HrAttendanceFigures.Person;
import com.inventoryerp.hr.application.HrAttendanceFigures.Range;
import com.inventoryerp.hr.application.HrAttendanceFigures.Row;
import com.inventoryerp.hr.application.HrAttendanceFigures.Rules;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.sql.Date;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Attendance and lateness as performance figures, and the list HR checks them with (docs/spec/performance.md section 7).
 * The calculation is in {@link HrAttendanceFigures}; this service brings the calendar, the approved leave, the status
 * history, the shifts and the attendance rows. {@code HrAttendanceService.summary} is the Nest route and stays as it is.
 */
@Service
public class HrAttendanceCheckService {

    /** The answers that apply until somebody confirms them (ATT-13). */
    static final Rules DEFAULTS = new Rules(true, true);
    private static final int MAX_DAYS = 366;

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final HrPeople people;
    private final HrLeavePolicyService leavePolicy;
    private final HrOvertimeService overtime;

    public HrAttendanceCheckService(JdbcClient jdbc, AuditService audit, HrPeople people,
            HrLeavePolicyService leavePolicy, HrOvertimeService overtime) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.people = people;
        this.leavePolicy = leavePolicy;
        this.overtime = overtime;
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    // ---- the two answers (ATT-13) --------------------------------------------------------------------------------

    /** Both answers, whether somebody confirmed them, who and when. */
    @Transactional(readOnly = true)
    public Map<String, Object> rules() {
        Map<String, Object> row = SqlRows.one(jdbc.sql("SELECT r.\"noRecordIsAbsence\", r.\"shiftsUsed\","
                + " r.\"confirmedAt\", trim(concat_ws(' ', u.\"firstName\", u.\"lastName\")) AS \"confirmedBy\""
                + " FROM \"HrAttendanceRule\" r LEFT JOIN \"User\" u ON u.id = r.\"confirmedById\""
                + " WHERE r.\"organizationId\" = ?").param(org()));
        return row == null ? Obj.of("confirmed", false, "noRecordIsAbsence", DEFAULTS.noRecordIsAbsence(), "shiftsUsed",
                DEFAULTS.shiftsUsed(), "confirmedAt", null, "confirmedBy", null)
                : Obj.merge(Obj.of("confirmed", true), row);
    }

    /** Whether somebody confirmed both answers; before that the figures may not count anywhere (ATT-13). */
    boolean confirmed() {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM \"HrAttendanceRule\" WHERE \"organizationId\" = ?)").param(org())
                .query(Boolean.class).single();
    }

    /** The answers in force: the confirmed ones, else the defaults. */
    Rules current() {
        return jdbc.sql("SELECT \"noRecordIsAbsence\", \"shiftsUsed\" FROM \"HrAttendanceRule\" WHERE \"organizationId\" = ?")
                .param(org()).query((rs, n) -> new Rules(rs.getBoolean(1), rs.getBoolean(2))).optional().orElse(DEFAULTS);
    }

    /** Confirms or changes both answers; results that are already fixed keep the old ones (ATT-14). */
    @Transactional
    public Map<String, Object> confirm(boolean noRecordIsAbsence, boolean shiftsUsed) {
        Map<String, Object> before = rules();
        jdbc.sql("INSERT INTO \"HrAttendanceRule\" (\"organizationId\", \"noRecordIsAbsence\", \"shiftsUsed\","
                        + " \"confirmedAt\", \"confirmedById\") VALUES (?, ?, ?, ?, ?) ON CONFLICT (\"organizationId\")"
                        + " DO UPDATE SET \"noRecordIsAbsence\" = EXCLUDED.\"noRecordIsAbsence\","
                        + " \"shiftsUsed\" = EXCLUDED.\"shiftsUsed\", \"confirmedAt\" = EXCLUDED.\"confirmedAt\","
                        + " \"confirmedById\" = EXCLUDED.\"confirmedById\"")
                .params(org(), noRecordIsAbsence, shiftsUsed, SqlRows.ts(Instant.now()), TenantContext.userId()).update();
        audit.recordInTx(AuditInput.of("HrAttendanceRule", org(), "update",
                Obj.of("confirmed", before.get("confirmed"), "noRecordIsAbsence", before.get("noRecordIsAbsence"),
                        "shiftsUsed", before.get("shiftsUsed")),
                Obj.of("confirmed", true, "noRecordIsAbsence", noRecordIsAbsence, "shiftsUsed", shiftsUsed)));
        return rules();
    }

    // ---- the check list (ATT-12) ---------------------------------------------------------------------------------

    /** What the check list asks for; {@code noRecordIsAbsence} previews the other answer. */
    public record Query(LocalDate from, LocalDate to, String departmentId, String teamId, String search,
            Boolean noRecordIsAbsence) {}

    private record Period(LocalDate from, LocalDate to, LocalDate last) {
        /** Whether a day of the period is completed: while it is open only those count (ATT-2). */
        boolean started() {
            return !last.isBefore(from);
        }
    }

    private static Period period(LocalDate from, LocalDate to) {
        if (from == null || to == null) {
            throw ApiException.badRequest("from and to are required");
        }
        if (to.isBefore(from)) {
            throw ApiException.badRequest("The last day is before the first day");
        }
        if (ChronoUnit.DAYS.between(from, to) >= MAX_DAYS) {
            throw ApiException.badRequest("Choose a period of at most one year");
        }
        LocalDate yesterday = BusinessZone.today().minusDays(1);
        return new Period(from, to, to.isAfter(yesterday) ? yesterday : to);
    }

    private Rules rules(Boolean noRecordIsAbsence) {
        Rules r = current();
        return noRecordIsAbsence == null ? r : new Rules(noRecordIsAbsence, r.shiftsUsed());
    }

    /** Every person of the period with their days, the totals of the group, and how many people have no record. */
    @Transactional(readOnly = true)
    public Map<String, Object> list(Query q) {
        Period p = period(q.from(), q.to());
        Rules rules = rules(q.noRecordIsAbsence());
        List<String> ids = people.of(p.from(), p.to()).values().stream()
                .filter(x -> q.departmentId() == null || q.departmentId().equals(x.departmentId()))
                .filter(x -> q.teamId() == null || x.teamIds().contains(q.teamId()))
                .map(HrPeople.Person::id).toList();
        List<Map<String, Object>> rows = new ArrayList<>();
        Figures total = Figures.NONE;
        int without = 0;
        Map<String, Map<String, Object>> names = names(ids, q.search());
        Map<String, Figures> figures = figures(names.keySet(), p.from(), p.to(), rules);
        for (Map.Entry<String, Map<String, Object>> e : names.entrySet()) {
            Figures f = figures.getOrDefault(e.getKey(), Figures.NONE);
            rows.add(Obj.merge(Obj.of("employee", e.getValue()), json(f)));
            if (f.hasRecords()) {
                total = total.plus(f);
            } else {
                without++;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", p.from().toString());
        out.put("to", p.to().toString());
        out.put("lastDay", p.started() ? p.last().toString() : null);
        out.put("rules", Obj.merge(rules(), Obj.of("applied", Obj.of("noRecordIsAbsence", rules.noRecordIsAbsence(),
                "shiftsUsed", rules.shiftsUsed()))));
        out.put("data", rows);
        out.put("totals", json(total));
        out.put("people", rows.size());
        out.put("withoutRecords", without);
        return out;
    }

    /** One person day by day, to check a figure by hand. */
    @Transactional(readOnly = true)
    public Map<String, Object> days(String employeeId, LocalDate from, LocalDate to, Boolean noRecordIsAbsence) {
        Period p = period(from, to);
        Map<String, Map<String, Object>> names = names(List.of(employeeId), null);
        if (names.isEmpty()) {
            throw ApiException.notFound("Employee not found");
        }
        Rules rules = rules(noRecordIsAbsence);
        Map<String, Person> persons = load(List.of(employeeId), p.from(), p.to());
        Person person = persons.get(employeeId);
        List<Day> days = person == null || !p.started() ? List.of()
                : HrAttendanceFigures.days(p.from(), p.last(), calendar(), person, rules);
        return Obj.of("employee", names.get(employeeId), "from", p.from().toString(), "to", p.to().toString(), "lastDay",
                p.started() ? p.last().toString() : null, "totals",
                json(person == null ? Figures.NONE : HrAttendanceFigures.figures(days, person.rows())), "days",
                days.stream().map(d -> Obj.of("date", d.date().toString(), "kind", d.kind().name().toLowerCase(), "late",
                        d.late(), "judged", d.judged(), "extra", d.extra(), "leaveWithoutRequest",
                        d.leaveWithoutRequest(), "status", person.rows().get(d.date()) == null ? null
                                : person.rows().get(d.date()).status())).toList());
    }

    private static Map<String, Object> json(Figures f) {
        return Obj.of("workingDays", f.workingDays(), "leave", f.leave(), "off", f.off(), "suspended", f.suspended(),
                "expected", f.expected(), "present", f.present(), "absent", f.absent(), "noRecord", f.noRecord(),
                "leftOut", f.leftOut(), "late", f.late(), "judged", f.judged(), "notJudged", f.notJudged(), "extra",
                f.extra(), "leaveWithoutRequest", f.leaveWithoutRequest(), "hasRecords", f.hasRecords(), "attendance",
                JsNumbers.js(f.attendance()), "lateness", JsNumbers.js(f.lateness()));
    }

    private Map<String, Map<String, Object>> names(Collection<String> ids, String search) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        String term = search == null || search.isBlank() ? null : "%" + search.trim() + "%";
        SqlRows.list(jdbc.sql("SELECT e.id, e.\"employeeCode\", trim(concat_ws(' ', e.\"firstName\", e.\"lastName\")) AS name,"
                        + " d.name AS department FROM \"HrEmployee\" e LEFT JOIN \"HrDepartment\" d ON d.id = e.\"departmentId\""
                        + " WHERE e.\"organizationId\" = :org AND e.\"deletedAt\" IS NULL AND e.id IN (:ids)"
                        + (term == null ? "" : " AND (e.\"employeeCode\" ILIKE :term OR concat_ws(' ', e.\"firstName\","
                                + " e.\"lastName\") ILIKE :term)") + " ORDER BY name, e.id")
                        .param("org", org()).param("ids", ids).param("term", term))
                .forEach(r -> out.put((String) r.get("id"), r));
        return out;
    }

    // ---- figures -------------------------------------------------------------------------------------------------

    /** The figures of everybody the check list shows for the period, without a record included. */
    Map<String, Figures> figures(LocalDate from, LocalDate to) {
        List<String> ids = List.copyOf(names(people.of(from, to).keySet(), null).keySet());
        Map<String, Figures> out = new HashMap<>(figures(ids, from, to, current()));
        ids.forEach(id -> out.putIfAbsent(id, Figures.NONE));
        return out;
    }

    /** The figures of these employees over the completed days of a period, by employee id. */
    Map<String, Figures> figures(Collection<String> employeeIds, LocalDate from, LocalDate to, Rules rules) {
        Period p = period(from, to);
        Map<String, Figures> out = new HashMap<>();
        if (employeeIds.isEmpty() || !p.started()) {
            return out;
        }
        Function<LocalDate, DayType> calendar = calendar();
        load(employeeIds, from, p.last()).forEach((id, person) -> out.put(id, HrAttendanceFigures.figures(
                HrAttendanceFigures.days(from, p.last(), calendar, person, rules), person.rows())));
        return out;
    }

    private Function<LocalDate, DayType> calendar() {
        Set<DayOfWeek> weekend = leavePolicy.weekend();
        Predicate<LocalDate> holiday = overtime.holidays();
        return d -> weekend.contains(d.getDayOfWeek()) ? DayType.DAY_OFF : holiday.test(d) ? DayType.HOLIDAY
                : DayType.WORKING;
    }

    private record Shift(int startsAt, int grace) {}

    private Map<String, Person> load(Collection<String> ids, LocalDate from, LocalDate to) {
        Map<String, List<Range>> leave = ranges(ids, "SELECT \"employeeId\", \"startDate\", \"endDate\" FROM"
                + " \"HrLeaveRequest\" WHERE \"organizationId\" = :org AND \"deletedAt\" IS NULL AND status = 'APPROVED'"
                + " AND \"employeeId\" IN (:ids) AND company_day(\"startDate\") <= :to AND company_day(\"endDate\") >= :from",
                from, to);
        Map<String, List<Range>> suspended = suspensions(ids);
        Map<String, Map<LocalDate, Row>> rows = rows(ids, from, to);
        Map<String, Person> out = new HashMap<>();
        jdbc.sql("SELECT id, \"hireDate\", \"terminationDate\", \"isActive\", \"employmentStatus\"::text FROM \"HrEmployee\""
                        + " WHERE \"organizationId\" = :org AND id IN (:ids)")
                .param("org", org()).param("ids", ids)
                .query(rs -> {
                    LocalDate left = day(rs.getTimestamp(3));
                    if (left == null && !rs.getBoolean(4) && !"SUSPENDED".equals(rs.getString(5))) {
                        return; // switched off on the form: nobody knows since when, so there is nothing to expect
                    }
                    String id = rs.getString(1);
                    out.put(id, new Person(new Range(day(rs.getTimestamp(2)), left), leave.getOrDefault(id, List.of()),
                            suspended.getOrDefault(id, List.of()), rows.getOrDefault(id, Map.of())));
                });
        return out;
    }

    private static LocalDate day(java.sql.Timestamp at) {
        return at == null ? null : BusinessZone.day((Instant) SqlRows.value(at));
    }

    private Map<String, List<Range>> ranges(Collection<String> ids, String sql, LocalDate from, LocalDate to) {
        Map<String, List<Range>> out = new HashMap<>();
        jdbc.sql(sql).param("org", org()).param("ids", ids).param("from", Date.valueOf(from)).param("to", Date.valueOf(to))
                .query(rs -> {
                    out.computeIfAbsent(rs.getString(1), k -> new ArrayList<>())
                            .add(new Range(day(rs.getTimestamp(2)), day(rs.getTimestamp(3))));
                });
        return out;
    }

    /**
     * Days without work between two status changes: suspended, or out of the company before coming back. The day of the
     * suspension already counts as suspended, the day of the return as a normal day again.
     */
    private Map<String, List<Range>> suspensions(Collection<String> ids) {
        Map<String, List<Range>> out = new HashMap<>();
        Map<String, LocalDate> since = new HashMap<>();
        jdbc.sql("SELECT \"employeeId\", \"toStatus\"::text, \"effectiveDate\" FROM \"HrEmployeeStatusHistory\""
                        + " WHERE \"organizationId\" = :org AND \"employeeId\" IN (:ids)"
                        + " ORDER BY \"employeeId\", \"effectiveDate\", \"createdAt\", id")
                .param("org", org()).param("ids", ids)
                .query(rs -> {
                    String id = rs.getString(1);
                    LocalDate day = day(rs.getTimestamp(3));
                    boolean suspended = "SUSPENDED".equals(rs.getString(2));
                    boolean left = "TERMINATED".equals(rs.getString(2)) || "RESIGNED".equals(rs.getString(2));
                    LocalDate open = since.remove(id);
                    if (open != null && !day.minusDays(1).isBefore(open)) {
                        out.computeIfAbsent(id, k -> new ArrayList<>()).add(new Range(open, day.minusDays(1)));
                    }
                    if (suspended || left) {
                        since.put(id, suspended ? day : day.plusDays(1));
                    }
                });
        since.forEach((id, day) -> out.computeIfAbsent(id, k -> new ArrayList<>()).add(new Range(day, null)));
        return out;
    }

    private Map<String, Map<LocalDate, Row>> rows(Collection<String> ids, LocalDate from, LocalDate to) {
        Map<String, Shift> shifts = new HashMap<>();
        jdbc.sql("SELECT id, \"startTime\", \"graceMinutes\" FROM \"HrShift\" WHERE \"organizationId\" = ?").param(org())
                .query(rs -> {
                    shifts.put(rs.getString(1), new Shift(minutes(rs.getString(2)), rs.getInt(3)));
                });
        record Assigned(String shiftId, Range days) {}
        Map<String, List<Assigned>> assigned = new HashMap<>();
        jdbc.sql("SELECT \"employeeId\", \"shiftId\", \"effectiveFrom\", \"effectiveTo\" FROM \"HrShiftAssignment\""
                        + " WHERE \"organizationId\" = :org AND \"deletedAt\" IS NULL AND \"isActive\" AND \"employeeId\""
                        + " IN (:ids) ORDER BY \"effectiveFrom\" DESC").param("org", org()).param("ids", ids)
                .query(rs -> {
                    assigned.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(new Assigned(rs.getString(2),
                            new Range(day(rs.getTimestamp(3)), day(rs.getTimestamp(4)))));
                });
        Map<String, Map<LocalDate, Row>> out = new HashMap<>();
        jdbc.sql("SELECT \"employeeId\", date, status::text, \"checkInAt\", \"lateMinutes\", \"shiftId\" FROM"
                        + " \"HrAttendance\" WHERE \"organizationId\" = :org AND \"deletedAt\" IS NULL AND \"employeeId\" IN"
                        + " (:ids) AND company_day(date) BETWEEN :from AND :to")
                .param("org", org()).param("ids", ids).param("from", Date.valueOf(from)).param("to", Date.valueOf(to))
                .query(rs -> {
                    LocalDate day = day(rs.getTimestamp(2));
                    java.sql.Timestamp in = rs.getTimestamp(4);
                    String shiftId = rs.getString(6);
                    if (shiftId == null) {
                        shiftId = assigned.getOrDefault(rs.getString(1), List.of()).stream()
                                .filter(a -> a.days().covers(day)).map(Assigned::shiftId).findFirst().orElse(null);
                    }
                    Shift shift = shiftId == null ? null : shifts.get(shiftId);
                    boolean lateClock = in != null && shift != null && HrDb.minutesOfDay((Instant) SqlRows.value(in),
                            BusinessZone.get())
                            > shift.startsAt() + shift.grace();
                    out.computeIfAbsent(rs.getString(1), k -> new HashMap<>()).put(day, new Row(rs.getString(3), in != null,
                            rs.getInt(5) > 0, shift != null, lateClock));
                });
        return out;
    }

    private static int minutes(String time) {
        String[] p = time.split(":");
        return Integer.parseInt(p[0].trim()) * 60 + (p.length > 1 ? Integer.parseInt(p[1].trim()) : 0);
    }
}
