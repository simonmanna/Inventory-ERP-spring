package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.performance.application.PerfAccess.Viewer;
import com.inventoryerp.performance.spi.KpiFilter;
import com.inventoryerp.shared.web.ApiException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The choices of the goal editor: whose scorecard the reader may prepare, and what a goal can be limited to. A line
 * manager needs no HR, branch or budget permission for it; only names are shown.
 */
@Service
public class PerfLookups {

    private static final int LIMIT = 50;

    private final PerfDb db;
    private final PerfAccess access;

    PerfLookups(PerfDb db, PerfAccess access) {
        this.db = db;
        this.access = access;
    }

    /** The employees, teams or departments the reader prepares scorecards for (ORG-7), by name. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> owners(String level, String search) {
        Viewer viewer = access.viewer();
        Choice c = switch (level) {
            case "employee" -> new Choice("SELECT e.id, e.\"employeeCode\" AS code, " + PerfAccess.NAME + " AS name, d.name AS"
                    + " department, e.\"supervisorId\" IS NOT NULL AS \"hasManager\" FROM \"HrEmployee\" e LEFT JOIN"
                    + " \"HrDepartment\" d ON d.id = e.\"departmentId\" WHERE e.\"organizationId\" = ? AND e.\"deletedAt\" IS"
                    + " NULL AND e.\"isActive\"", viewer.people());
            case "team" -> new Choice("SELECT t.id, t.code, t.name, d.name AS department, t.\"leaderId\" IS NOT NULL AS"
                    + " \"hasManager\" FROM \"HrTeam\" t LEFT JOIN \"HrDepartment\" d ON d.id = t.\"departmentId\" WHERE"
                    + " t.\"organizationId\" = ? AND t.\"isActive\"", viewer.teams());
            case "department" -> new Choice("SELECT d.id, d.code, d.name, NULL AS department, d.\"managerId\" IS NOT NULL AS"
                    + " \"hasManager\" FROM \"HrDepartment\" d WHERE d.\"organizationId\" = ? AND d.\"deletedAt\" IS NULL"
                    + " AND d.\"isActive\"", viewer.departments());
            default -> throw ApiException.badRequest("level must be one of: employee, team, department");
        };
        StringBuilder sql = new StringBuilder("SELECT * FROM (" + c.sql() + ") x WHERE true");
        List<Object> params = new ArrayList<>(List.of(org()));
        if (!viewer.managesAll()) {
            sql.append(" AND x.id = ANY(?)");
            params.add(viewer.mayManage() ? c.own() : Set.of());
        }
        search(sql, params, search, "concat_ws(' ', x.code, x.name)");
        return db.rows(sql + " ORDER BY x.name, x.id LIMIT " + LIMIT, params.toArray());
    }

    /** Everybody who works here, by name: an action can be agreed with a colleague of any department (EVA-5). */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> employees(String search) {
        StringBuilder sql = new StringBuilder("SELECT x.id, x.code, x.name FROM (SELECT e.id, e.\"employeeCode\" AS code, "
                + PerfAccess.NAME + " AS name FROM \"HrEmployee\" e WHERE e.\"organizationId\" = ? AND e.\"deletedAt\" IS"
                + " NULL AND e.\"isActive\") x WHERE true");
        List<Object> params = new ArrayList<>(List.of(org()));
        search(sql, params, search, "concat_ws(' ', x.code, x.name)");
        return db.rows(sql + " ORDER BY x.name, x.id LIMIT " + LIMIT, params.toArray());
    }

    /** {@code own} are the ones the reader leads. */
    private record Choice(String sql, Set<String> own) {}

    private static void search(StringBuilder sql, List<Object> params, String search, String column) {
        if (search != null && !search.isBlank()) {
            sql.append(" AND ").append(column).append(" ILIKE ?");
            params.add("%" + search.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        }
    }

    /** What a goal can be limited to, by name; a person limited to branches gets only theirs (SEC-4). */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> filterOptions(String filter, String search) {
        KpiFilter f;
        try {
            f = KpiFilter.of(filter);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("Unknown filter " + filter);
        }
        StringBuilder sql = new StringBuilder("SELECT x.id, x.code, x.name FROM (" + switch (f) {
            case BRANCH -> "SELECT id, code, name FROM \"Branch\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL AND"
                    + " \"isActive\"";
            case CATEGORY -> "SELECT id, NULL AS code, name FROM \"ProductCategory\" WHERE \"organizationId\" = ? AND"
                    + " \"deletedAt\" IS NULL";
            case COST_CENTRE -> "SELECT id, code, name FROM \"CostCenter\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS"
                    + " NULL AND \"isActive\"";
            case PROJECT -> "SELECT id, code, name FROM \"Project\" WHERE \"organizationId\" = ?";
            case DEPARTMENT -> "SELECT id, code, name FROM \"HrDepartment\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS"
                    + " NULL";
            case BUDGET -> "SELECT id, NULL AS code, name FROM \"Budget\" WHERE \"organizationId\" = ? AND status ="
                    + " 'approved'";
        } + ") x WHERE true");
        List<Object> params = new ArrayList<>(List.of(org()));
        Viewer viewer = access.viewer();
        if (f == KpiFilter.BRANCH && viewer.limited()) {
            sql.append(" AND x.id = ANY(?)");
            params.add(viewer.branches().branchIds());
        }
        search(sql, params, search, "concat_ws(' ', x.code, x.name)");
        return db.rows(sql + " ORDER BY x.name, x.id LIMIT " + LIMIT, params.toArray()).stream()
                .map(r -> Obj.of("id", r.get("id"), "code", r.get("code"), "name", r.get("name"))).toList();
    }
}
