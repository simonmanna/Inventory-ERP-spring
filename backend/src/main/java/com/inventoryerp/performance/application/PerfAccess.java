package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.core.application.BranchScopeService;
import com.inventoryerp.core.application.BranchScopeService.DataScope;
import com.inventoryerp.kernel.approvals.ApprovalHubService;
import com.inventoryerp.kernel.approvals.ApprovalHubService.Concerning;
import com.inventoryerp.kernel.security.PermissionService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Who may open and who may prepare a scorecard (spec section 13). Opening follows the position in the organisation and
 * the approval rules; preparing also needs a permission. Scorecards somebody may not open do not exist for them, so every
 * query on scorecards carries {@link #visible}.
 */
@Component
class PerfAccess {

    /** SQL for the display name of an employee {@code e}. */
    static final String NAME = name("e");

    static String name(String alias) {
        return "trim(concat_ws(' ', " + alias + ".\"firstName\", " + alias + ".\"lastName\"))";
    }

    /** A condition on the scorecard {@code s}, to follow a WHERE. */
    record Condition(String sql, List<Object> params) {}

    /**
     * The signed-in person.
     *
     * @param employeeId their employee record, null without one
     * @param people everybody who reports to them, directly or through others (ORG-9)
     * @param teams the teams they lead
     * @param departments the departments they manage
     * @param branches the branches they are limited to; somebody limited keeps only what they own or manage (SEC-4)
     */
    record Viewer(String userId, String employeeId, Set<String> people, Set<String> teams, Set<String> departments,
            boolean generalManager, DataScope branches, Set<String> permissions) {

        boolean limited() {
            return branches.restricted();
        }

        boolean has(String permission) {
            return permissions.contains(permission);
        }

        boolean seesAll() {
            return !limited() && (has(Permissions.PERFORMANCE__READ) || managesAll());
        }

        /** Prepares and evaluates for everyone. */
        boolean managesAll() {
            return !limited() && has(Permissions.PERFORMANCE__MANAGE_ALL);
        }

        /** Holds one of the manager permissions; for whom depends on {@link #leads}. */
        boolean mayManage() {
            return has(Permissions.PERFORMANCE__MANAGE) || has(Permissions.PERFORMANCE__MANAGE_ALL);
        }

        /** Prepares and evaluates for this owner (ORG-7, SEC-1). */
        boolean manages(String level, String ownerId) {
            if (managesAll()) {
                return true;
            }
            return mayManage() && leads(level, ownerId);
        }

        boolean manages(Map<String, Object> scorecard) {
            return manages((String) scorecard.get("level"), (String) scorecard.get("ownerId"));
        }

        /** Their position puts them above this owner, whatever they are allowed to do. */
        private boolean leads(String level, String ownerId) {
            return switch (level) {
                case "employee" -> people.contains(ownerId);
                case "team" -> teams.contains(ownerId);
                case "department" -> departments.contains(ownerId);
                default -> generalManager && !limited();
            };
        }

        /** It is their own result, or that of the team, department or company they lead. */
        boolean answersFor(Map<String, Object> scorecard) {
            return employeeId != null && employeeId.equals(scorecard.get("responsibleId"));
        }

        /**
         * Reopens and cancels (SEC-1). Whoever answers for the scorecard also needs the permission for their own proposals
         * (APR-4): a result they do not like would otherwise be gone without anybody else.
         */
        boolean undoes(Map<String, Object> scorecard) {
            return has(Permissions.PERFORMANCE__APPROVE)
                    && (has(Permissions.PERFORMANCE__APPROVE_OWN) || !answersFor(scorecard));
        }

        /** Anybody the manager role applies to somewhere; decides whether "New scorecard" is offered. */
        boolean managesSomebody() {
            return managesAll() || mayManage()
                    && (!people.isEmpty() || !teams.isEmpty() || !departments.isEmpty() || generalManager && !limited());
        }

        /**
         * Above this owner, so a rating that can still change is shown; the owner sees it once it is approved (SEC-2).
         * {@code ownerDepartmentId} is the department of the employee or team.
         */
        boolean above(Map<String, Object> scorecard) {
            String ownerId = (String) scorecard.get("ownerId");
            return seesAll() || leads((String) scorecard.get("level"), ownerId) || !ownerId.equals(employeeId)
                    && scorecard.get("ownerDepartmentId") != null && departments.contains(scorecard.get("ownerDepartmentId"));
        }
    }

    private final PerfDb db;
    private final PermissionService permissions;
    private final BranchScopeService branches;
    private final ApprovalHubService approvals;
    private final PerfSetup setup;

    PerfAccess(PerfDb db, PermissionService permissions, BranchScopeService branches, ApprovalHubService approvals,
            PerfSetup setup) {
        this.db = db;
        this.permissions = permissions;
        this.branches = branches;
        this.approvals = approvals;
        this.setup = setup;
    }

    Viewer viewer() {
        String userId = TenantContext.userId();
        String me = db.strings("SELECT id FROM \"HrEmployee\" WHERE \"organizationId\" = ? AND \"userId\" = ? AND"
                + " \"deletedAt\" IS NULL ORDER BY \"createdAt\" LIMIT 1", org(), userId).stream().findFirst().orElse(null);
        DataScope limits = branches.scope();
        Set<String> held = Set.copyOf(permissions.current());
        if (me == null) {
            return new Viewer(userId, null, Set.of(), Set.of(), Set.of(), false, limits, held);
        }
        return new Viewer(userId, me, reports(me),
                set(db.strings("SELECT id FROM \"HrTeam\" WHERE \"organizationId\" = ? AND \"leaderId\" = ?", org(), me)),
                set(db.strings("SELECT id FROM \"HrDepartment\" WHERE \"organizationId\" = ? AND \"managerId\" = ? AND"
                        + " \"deletedAt\" IS NULL", org(), me)),
                me.equals(setup.settings().generalManagerId()), limits, held);
    }

    /** Everybody below {@code employeeId}; UNION ends a circle that older data may still contain. */
    private Set<String> reports(String employeeId) {
        return set(db.strings("""
                WITH RECURSIVE r AS (
                    SELECT id FROM "HrEmployee"
                     WHERE "organizationId" = ? AND "supervisorId" = ? AND "deletedAt" IS NULL
                    UNION
                    SELECT e.id FROM "HrEmployee" e JOIN r ON e."supervisorId" = r.id
                     WHERE e."organizationId" = ? AND e."deletedAt" IS NULL)
                SELECT id FROM r WHERE id <> ?""", org(), employeeId, org(), employeeId));
    }

    private static Set<String> set(List<String> ids) {
        return Set.copyOf(new HashSet<>(ids));
    }

    /** Whose decision a scorecard waits for, and whose it had. */
    Concerning approving() {
        return approvals.concerning(PerfApprovals.TYPES);
    }

    /** SEC-2 and SEC-4 as a condition on {@code "PerfScorecard" s}. */
    Condition visible(Viewer v) {
        Condition above = above(v);
        Condition own = own(v);
        List<Object> params = new ArrayList<>(above.params());
        params.addAll(own.params());
        return v.seesAll() ? above : new Condition("(" + above.sql() + " OR " + own.sql() + ")", params);
    }

    /** Those above the owner and those who decide: they also see an evaluation that is not final yet. */
    Condition above(Viewer v) {
        if (v.seesAll()) {
            return new Condition("TRUE", List.of());
        }
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("(s.\"employeeId\" = ANY(?) OR s.\"teamId\" = ANY(?)"
                + " OR s.\"departmentId\" = ANY(?)");
        params.add(v.people());
        params.add(v.teams());
        params.add(v.departments());
        if (!v.departments().isEmpty()) {
            sql.append(" OR EXISTS (SELECT 1 FROM \"HrEmployee\" x WHERE x.id = s.\"employeeId\" AND x.id <> ?"
                    + " AND x.\"departmentId\" = ANY(?)) OR EXISTS (SELECT 1 FROM \"HrTeam\" t LEFT JOIN \"HrEmployee\" l"
                    + " ON l.id = t.\"leaderId\" WHERE t.id = s.\"teamId\""
                    + " AND COALESCE(t.\"departmentId\", l.\"departmentId\") = ANY(?))");
            params.add(v.employeeId());
            params.add(v.departments());
            params.add(v.departments());
        }
        if (v.generalManager() && !v.limited()) {
            sql.append(" OR s.level = 'company'");
        }
        Concerning mine = approving();
        Set<String> decides = new HashSet<>(mine.waiting());
        decides.addAll(mine.decided());
        if (!decides.isEmpty()) {
            sql.append(" OR s.id = ANY(?)");
            params.add(decides);
        }
        return new Condition(sql.append(")").toString(), params);
    }

    /** Their own and their teams', once the targets have been approved. */
    Condition own(Viewer v) {
        return v.employeeId() == null ? new Condition("FALSE", List.of()) : new Condition("""
                s."approvedAt" IS NOT NULL AND (s."employeeId" = ? OR EXISTS (
                    SELECT 1 FROM "HrTeamMember" m WHERE m."teamId" = s."teamId" AND m."employeeId" = ?
                       AND COALESCE(m."startDate", s."startDate") <= s."endDate"
                       AND COALESCE(m."endDate", s."endDate") >= s."startDate"))""", List.of(v.employeeId(), v.employeeId()));
    }

    /** Which of these scorecards somebody may open. */
    Set<String> opens(Collection<?> scorecardIds, Viewer v) {
        if (scorecardIds.isEmpty()) {
            return Set.of();
        }
        Condition visible = visible(v);
        List<Object> params = new ArrayList<>(List.of(org(), scorecardIds));
        params.addAll(visible.params());
        return set(db.strings("SELECT s.id FROM \"PerfScorecard\" s WHERE s.\"organizationId\" = ? AND s.id = ANY(?) AND "
                + visible.sql(), params.toArray()));
    }
}
