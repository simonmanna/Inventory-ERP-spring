package com.inventoryerp.hr.application;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.PageResult;
import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Organisation teams of any department, with a first and a last day for every member (docs/spec/performance.md, ORG-2 to
 * ORG-4). The leader is a member too. The team of a sales team is written by {@link HrSalesTeamLink} and read-only here.
 */
@Service
public class HrTeamService {

    private static final String LINKED = "This team is managed on the Sales Teams screen";
    private static final String CURRENT = "(m.\"startDate\" IS NULL OR m.\"startDate\" <= company_today())"
            + " AND (m.\"endDate\" IS NULL OR m.\"endDate\" >= company_today())";

    private final JdbcClient jdbc;
    private final AuditService audit;

    public HrTeamService(JdbcClient jdbc, AuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    /** A team as the form sends it; {@code code} empty: the next free one. */
    public record TeamInput(String code, String name, String description, String departmentId, String leaderId,
            Boolean isActive) {}

    /** New members and their first day ({@code null}: since the beginning). */
    public record MembersInput(List<String> employeeIds, LocalDate startDate) {}

    /** First and last day of one membership; {@code null} is open. */
    public record DaysInput(LocalDate startDate, LocalDate endDate) {}

    private static String org() {
        return TenantContext.organizationId();
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    /** The next free code with this prefix. One writer at a time per company, until the transaction ends. */
    static String nextCode(JdbcClient jdbc, String prefix) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext(?))").param("HrTeam:" + org()).query(rs -> { });
        int last = jdbc.sql("SELECT COALESCE(max(substring(code FROM ?)::int), 0) FROM \"HrTeam\" WHERE"
                        + " \"organizationId\" = ?").params("^" + prefix + "([0-9]{1,8})$", org()).query(Integer.class)
                .single();
        return prefix + String.format("%03d", last + 1);
    }

    // ---- reading -------------------------------------------------------------------------------------------------

    private static final String SELECT = "SELECT t.id, t.code, t.name, t.description, t.\"isActive\", t.\"crmTeamId\","
            + " t.\"departmentId\" IS NULL AS inherited, d.id AS \"deptId\", d.name AS \"deptName\", l.id AS \"leaderId\","
            + " l.\"employeeCode\" AS \"leaderCode\", trim(concat_ws(' ', l.\"firstName\", l.\"lastName\")) AS \"leaderName\","
            + " (SELECT count(DISTINCT m.\"employeeId\") FROM \"HrTeamMember\" m JOIN \"HrEmployee\" e ON e.id ="
            + " m.\"employeeId\" AND e.\"deletedAt\" IS NULL WHERE m.\"teamId\" = t.id AND " + CURRENT + ") AS members"
            + " FROM \"HrTeam\" t LEFT JOIN \"HrEmployee\" l ON l.id = t.\"leaderId\""
            + " LEFT JOIN \"HrDepartment\" d ON d.id = COALESCE(t.\"departmentId\", l.\"departmentId\")";

    /** Teams by name; inactive ones last. */
    @Transactional(readOnly = true)
    public PageResult<Map<String, Object>> list(String search, String departmentId, Boolean isActive, int page,
            int pageSize) {
        StringBuilder where = new StringBuilder(" WHERE t.\"organizationId\" = ?");
        List<Object> params = new ArrayList<>(List.of(org()));
        if (blank(search) != null) {
            where.append(" AND (t.name ILIKE ? OR t.code ILIKE ?)");
            String term = "%" + HrDb.escapeLike(search.trim()) + "%";
            params.addAll(List.of(term, term));
        }
        if (blank(departmentId) != null) {
            where.append(" AND COALESCE(t.\"departmentId\", l.\"departmentId\") = ?");
            params.add(departmentId);
        }
        if (isActive != null) {
            where.append(" AND t.\"isActive\" = ?");
            params.add(isActive);
        }
        long total = jdbc.sql("SELECT count(*) FROM \"HrTeam\" t LEFT JOIN \"HrEmployee\" l ON l.id = t.\"leaderId\"" + where)
                .params(params).query(Long.class).single();
        params.add(pageSize);
        params.add((page - 1) * pageSize);
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql(SELECT + where
                + " ORDER BY t.\"isActive\" DESC, t.name, t.id LIMIT ? OFFSET ?").params(params));
        return PageResult.of(rows.stream().map(HrTeamService::json).toList(), page, pageSize, total);
    }

    private static Map<String, Object> json(Map<String, Object> r) {
        return Obj.of("id", r.get("id"), "code", r.get("code"), "name", r.get("name"), "description", r.get("description"),
                "isActive", r.get("isActive"), "salesTeamId", r.get("crmTeamId"), "department", r.get("deptId") == null ? null
                        : Obj.of("id", r.get("deptId"), "name", r.get("deptName"), "inherited", r.get("inherited")),
                "leader", r.get("leaderId") == null ? null : Obj.of("id", r.get("leaderId"), "employeeCode",
                        r.get("leaderCode"), "name", r.get("leaderName")), "memberCount", r.get("members"));
    }

    /**
     * One team with everybody who is or was a member. For a sales team also {@code withoutEmployee}: its people who have
     * no employee record and therefore do not count.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> get(String id) {
        Map<String, Object> row = SqlRows.one(jdbc.sql(SELECT + " WHERE t.id = ? AND t.\"organizationId\" = ?")
                .params(id, org()));
        if (row == null) {
            throw ApiException.notFound("Team not found");
        }
        Map<String, Object> out = json(row);
        out.put("members", SqlRows.list(jdbc.sql("SELECT m.id, m.\"employeeId\", e.\"employeeCode\","
                        + " trim(concat_ws(' ', e.\"firstName\", e.\"lastName\")) AS name, d.name AS department, m.\"startDate\","
                        + " m.\"endDate\", (" + CURRENT + ") AS current, m.\"employeeId\" = t.\"leaderId\" AS leader"
                        + " FROM \"HrTeamMember\" m JOIN \"HrTeam\" t ON t.id = m.\"teamId\" JOIN \"HrEmployee\" e ON e.id ="
                        + " m.\"employeeId\" AND e.\"deletedAt\" IS NULL LEFT JOIN \"HrDepartment\" d ON d.id ="
                        + " e.\"departmentId\" WHERE m.\"teamId\" = ? AND m.\"organizationId\" = ?"
                        + " ORDER BY current DESC, name, m.\"startDate\" DESC NULLS LAST, m.id").params(id, org())).stream()
                .map(m -> Obj.of("id", m.get("id"), "employee", Obj.of("id", m.get("employeeId"), "employeeCode",
                        m.get("employeeCode"), "name", m.get("name"), "department", m.get("department")), "startDate",
                        text(m.get("startDate")), "endDate", text(m.get("endDate")), "current", m.get("current"), "leader",
                        Boolean.TRUE.equals(m.get("leader")))).toList());
        out.put("withoutEmployee", row.get("crmTeamId") == null ? List.of() : jdbc.sql("SELECT COALESCE(NULLIF("
                        + "trim(concat_ws(' ', u.\"firstName\", u.\"lastName\")), ''), u.email) FROM \"CrmTeam\" c JOIN"
                        + " \"User\" u ON u.\"organizationId\" = c.\"organizationId\" AND (u.id = c.\"leaderId\" OR u.id ="
                        + " ANY (c.\"memberIds\")) WHERE c.id = ? AND c.\"organizationId\" = ? AND NOT EXISTS (SELECT 1 FROM"
                        + " \"HrEmployee\" e WHERE e.\"userId\" = u.id AND e.\"organizationId\" = c.\"organizationId\" AND"
                        + " e.\"deletedAt\" IS NULL) ORDER BY 1")
                .params(row.get("crmTeamId"), org()).query(String.class).list());
        return out;
    }

    private static String text(Object date) {
        return date == null ? null : date.toString();
    }

    // ---- writing -------------------------------------------------------------------------------------------------

    /** The team for a change; refused when it belongs to a sales team. */
    private Map<String, Object> own(String id) {
        Map<String, Object> row = SqlRows.one(jdbc.sql("SELECT id, code, name, description, \"departmentId\", \"leaderId\","
                + " \"isActive\", \"crmTeamId\" FROM \"HrTeam\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                .params(id, org()));
        if (row == null) {
            throw ApiException.notFound("Team not found");
        }
        if (row.get("crmTeamId") != null) {
            throw ApiException.badRequest(LINKED);
        }
        return row;
    }

    private void requireEmployee(String id) {
        if (jdbc.sql("SELECT count(*) FROM \"HrEmployee\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL")
                .params(id, org()).query(Long.class).single() == 0) {
            throw ApiException.notFound("Employee not found");
        }
    }

    private TeamInput checked(TeamInput in) {
        String department = blank(in.departmentId());
        if (department != null && jdbc.sql("SELECT count(*) FROM \"HrDepartment\" WHERE id = ? AND \"organizationId\" = ?"
                + " AND \"deletedAt\" IS NULL").params(department, org()).query(Long.class).single() == 0) {
            throw ApiException.notFound("Department not found");
        }
        String leader = blank(in.leaderId());
        if (leader != null) {
            requireEmployee(leader);
        }
        return new TeamInput(blank(in.code()), in.name().trim(), blank(in.description()), department, leader,
                !Boolean.FALSE.equals(in.isActive()));
    }

    private static Map<String, Object> audited(TeamInput t) {
        return Obj.of("code", t.code(), "name", t.name(), "description", t.description(), "departmentId", t.departmentId(),
                "leaderId", t.leaderId(), "isActive", t.isActive());
    }

    @Transactional
    public Map<String, Object> create(TeamInput in) {
        TeamInput t = checked(in);
        String id = UUID.randomUUID().toString();
        String code = t.code() == null ? nextCode(jdbc, "TM-") : t.code();
        write(() -> jdbc.sql("INSERT INTO \"HrTeam\" (id, \"organizationId\", code, name, description, \"departmentId\","
                        + " \"leaderId\", \"isActive\", \"createdBy\") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")
                .params(id, org(), code, t.name(), t.description(), t.departmentId(), t.leaderId(), t.isActive(),
                        TenantContext.userId()).update(), code);
        if (t.leaderId() != null) {
            join(id, t.leaderId(), null);
        }
        audit.recordInTx(AuditInput.of("HrTeam", id, "create", null, Obj.merge(audited(t), Obj.of("code", code))));
        return get(id);
    }

    /** Replaces every field of the form. A new leader who is no member yet becomes one today. */
    @Transactional
    public Map<String, Object> update(String id, TeamInput in) {
        Map<String, Object> before = own(id);
        TeamInput t = checked(in);
        String code = t.code() == null ? (String) before.get("code") : t.code();
        write(() -> jdbc.sql("UPDATE \"HrTeam\" SET code = ?, name = ?, description = ?, \"departmentId\" = ?,"
                        + " \"leaderId\" = ?, \"isActive\" = ?, \"updatedAt\" = CURRENT_TIMESTAMP, \"updatedBy\" = ?"
                        + " WHERE id = ? AND \"organizationId\" = ?")
                .params(code, t.name(), t.description(), t.departmentId(), t.leaderId(), t.isActive(),
                        TenantContext.userId(), id, org()).update(), code);
        if (t.leaderId() != null && !member(id, t.leaderId())) {
            join(id, t.leaderId(), BusinessZone.today());
        }
        before.remove("crmTeamId");
        before.remove("id");
        audit.recordInTx(AuditInput.of("HrTeam", id, "update", before, Obj.merge(audited(t), Obj.of("code", code))));
        return get(id);
    }

    private static void write(Runnable statement, String code) {
        try {
            statement.run();
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("Team code \"" + code + "\" already exists");
        }
    }

    /** Deletes a team that was entered by mistake. A team somebody refers to stays; it can be switched off. */
    @Transactional
    public Map<String, Object> delete(String id) {
        Map<String, Object> before = own(id);
        try {
            jdbc.sql("DELETE FROM \"HrTeam\" WHERE id = ? AND \"organizationId\" = ?").params(id, org()).update();
        } catch (DataIntegrityViolationException e) {
            throw ApiException.conflict("This team is in use. Switch it off instead");
        }
        audit.recordInTx(AuditInput.of("HrTeam", id, "delete", Obj.of("code", before.get("code"), "name",
                before.get("name")), null));
        return Obj.of("ok", true);
    }

    // ---- members -------------------------------------------------------------------------------------------------

    private boolean member(String teamId, String employeeId) {
        return jdbc.sql("SELECT count(*) FROM \"HrTeamMember\" WHERE \"teamId\" = ? AND \"employeeId\" = ?"
                + " AND \"organizationId\" = ? AND \"endDate\" IS NULL").params(teamId, employeeId, org()).query(Long.class)
                .single() > 0;
    }

    private void join(String teamId, String employeeId, LocalDate firstDay) {
        assertFree(teamId, employeeId, null, firstDay, null);
        jdbc.sql("INSERT INTO \"HrTeamMember\" (id, \"organizationId\", \"teamId\", \"employeeId\", \"startDate\","
                        + " \"createdBy\") VALUES (?, ?, ?, ?, ?, ?)")
                .params(UUID.randomUUID().toString(), org(), teamId, employeeId, date(firstDay), TenantContext.userId())
                .update();
    }

    private static Date date(LocalDate d) {
        return d == null ? null : Date.valueOf(d);
    }

    /** Refuses days on which this person already is a member of this team. */
    private void assertFree(String teamId, String employeeId, String exceptId, LocalDate from, LocalDate to) {
        List<Map<String, Object>> clash = SqlRows.list(jdbc.sql("SELECT trim(concat_ws(' ', e.\"firstName\","
                        + " e.\"lastName\")) AS name FROM \"HrTeamMember\" m JOIN \"HrEmployee\" e ON e.id = m.\"employeeId\""
                        + " WHERE m.\"teamId\" = ? AND m.\"employeeId\" = ? AND m.\"organizationId\" = ? AND m.id <> ?"
                        + " AND (m.\"endDate\" IS NULL OR ?::date IS NULL OR m.\"endDate\" >= ?::date)"
                        + " AND (m.\"startDate\" IS NULL OR ?::date IS NULL OR m.\"startDate\" <= ?::date)")
                .params(teamId, employeeId, org(), exceptId == null ? "" : exceptId, date(from), date(from), date(to),
                        date(to)));
        if (!clash.isEmpty()) {
            throw ApiException.conflict(clash.getFirst().get("name") + " is already a member of this team in these days");
        }
    }

    @Transactional
    public Map<String, Object> addMembers(String id, MembersInput in) {
        own(id);
        for (String employeeId : new LinkedHashSet<>(in.employeeIds())) {
            requireEmployee(employeeId);
            join(id, employeeId, in.startDate());
        }
        audit.recordInTx(AuditInput.of("HrTeam", id, "update", null, Obj.of("addMembers", in.employeeIds(), "startDate",
                text(in.startDate()))));
        return get(id);
    }

    private Map<String, Object> membership(String teamId, String memberId) {
        Map<String, Object> row = SqlRows.one(jdbc.sql("SELECT id, \"employeeId\", \"startDate\", \"endDate\" FROM"
                + " \"HrTeamMember\" WHERE id = ? AND \"teamId\" = ? AND \"organizationId\" = ? FOR UPDATE")
                .params(memberId, teamId, org()));
        if (row == null) {
            throw ApiException.notFound("Member not found");
        }
        return row;
    }

    /** Sets the first and the last day of a membership; a last day takes somebody off the team. */
    @Transactional
    public Map<String, Object> changeDays(String id, String memberId, DaysInput in) {
        Map<String, Object> team = own(id);
        Map<String, Object> row = membership(id, memberId);
        if (in.startDate() != null && in.endDate() != null && in.endDate().isBefore(in.startDate())) {
            throw ApiException.badRequest("The last day is before the first day");
        }
        if (in.endDate() != null) {
            assertNotLeader(team, row);
        }
        assertFree(id, (String) row.get("employeeId"), memberId, in.startDate(), in.endDate());
        jdbc.sql("UPDATE \"HrTeamMember\" SET \"startDate\" = ?, \"endDate\" = ? WHERE id = ? AND \"organizationId\" = ?")
                .params(date(in.startDate()), date(in.endDate()), memberId, org()).update();
        audit.recordInTx(AuditInput.of("HrTeam", id, "update", Obj.of("member", row.get("employeeId"), "startDate",
                text(row.get("startDate")), "endDate", text(row.get("endDate"))), Obj.of("member", row.get("employeeId"),
                "startDate", text(in.startDate()), "endDate", text(in.endDate()))));
        return get(id);
    }

    /** Deletes a membership that was entered by mistake. Somebody who leaves the team gets a last day instead. */
    @Transactional
    public Map<String, Object> removeMember(String id, String memberId) {
        Map<String, Object> team = own(id);
        Map<String, Object> row = membership(id, memberId);
        assertNotLeader(team, row);
        jdbc.sql("DELETE FROM \"HrTeamMember\" WHERE id = ? AND \"organizationId\" = ?").params(memberId, org()).update();
        audit.recordInTx(AuditInput.of("HrTeam", id, "update", Obj.of("removeMember", row.get("employeeId"), "startDate",
                text(row.get("startDate")), "endDate", text(row.get("endDate"))), null));
        return get(id);
    }

    private static void assertNotLeader(Map<String, Object> team, Map<String, Object> member) {
        if (member.get("endDate") == null && member.get("employeeId").equals(team.get("leaderId"))) {
            throw ApiException.badRequest("This person leads the team. Choose another leader first");
        }
    }
}
