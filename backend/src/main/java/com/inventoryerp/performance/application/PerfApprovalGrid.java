package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.approvals.ApprovalAdminService;
import com.inventoryerp.kernel.approvals.ApprovalAdminService.RuleOptions;
import com.inventoryerp.kernel.approvals.ApprovalAdminService.Step;
import com.inventoryerp.kernel.approvals.ApprovalAssignees;
import com.inventoryerp.kernel.approvals.ApprovalHubService;
import com.inventoryerp.kernel.approvals.ApprovalRuleEditor;
import com.inventoryerp.kernel.approvals.ApprovalsService;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.EntityJson;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The approval matrix of APR-2: who decides for each level and document type. A cell is an ordinary rule of the approval
 * engine whose only condition is the level, so the Approval Workflows screen shows and changes the same thing.
 */
@Service
public class PerfApprovalGrid {

    static final List<String> LEVELS = List.of("employee", "team", "department", "company");
    /** Whose holders the approver {@code permission} of a step stands for. */
    private static final List<String> MAY_APPROVE = List.of(Permissions.PERFORMANCE__APPROVE);

    /**
     * One step of a cell. {@code approver} is department_manager, line_manager, role, user, or permission: the holders of
     * {@code performance:approve}.
     */
    public record StepInput(String approver, List<String> roleIds, List<String> userIds, int requiredCount) {}

    /** The steps of one cell in their order; none means "To be chosen". */
    public record CellInput(String level, String entityType, List<StepInput> steps) {}

    private final ApprovalAdminService rules;
    private final ApprovalRuleEditor editor;
    private final ApprovalsService approvals;
    private final ApprovalHubService hub;
    private final ApprovalAssignees people;
    private final PerfDb db;

    PerfApprovalGrid(ApprovalAdminService rules, ApprovalRuleEditor editor, ApprovalsService approvals,
            ApprovalHubService hub, ApprovalAssignees people, PerfDb db) {
        this.rules = rules;
        this.editor = editor;
        this.approvals = approvals;
        this.hub = hub;
        this.people = people;
        this.db = db;
    }

    /**
     * Employees and teams: the department manager. Departments and the company: whoever holds the permission to approve,
     * because nobody else is known to be above them (APR-13).
     */
    void createDefaults() {
        for (String level : LEVELS) {
            String approver = "employee".equals(level) || "team".equals(level) ? ApprovalsService.DEPARTMENT_MANAGER
                    : ApprovalsService.PERMISSION;
            for (String type : PerfApprovals.TYPES) {
                rules.createWorkflow(name(level, type), type, null, null, null, false, true, List.of(step(1,
                        new StepInput(approver, null, null, 1))), new RuleOptions(null, condition(level), null, null));
            }
        }
    }

    private static Map<String, Object> condition(String level) {
        return Obj.of("logic", "and", "rules", List.of(Obj.of("field", "level", "operator", "eq", "value", level)));
    }

    private static String name(String level, String entityType) {
        return PerfApprovals.title(entityType) + " – " + level;
    }

    private static Step step(int order, StepInput in) {
        String name = switch (in.approver()) {
            case ApprovalsService.DEPARTMENT_MANAGER -> "Department manager";
            case ApprovalsService.LINE_MANAGER -> "Line manager";
            case ApprovalsService.ROLE -> "Role";
            case ApprovalsService.PERMISSION -> "Permission to approve";
            default -> "Named people";
        };
        return new Step(order, name, ApprovalsService.PERMISSION.equals(in.approver()) ? MAY_APPROVE : List.of(),
                in.requiredCount(), null, null, null, null, in.approver(), null,
                ApprovalsService.USER.equals(in.approver()) ? in.userIds() : null,
                ApprovalsService.ROLE.equals(in.approver()) ? in.roleIds() : null);
    }

    /**
     * The grid: every cell with its steps and what is missing, the people who may decide on everything (APR-14), rules for
     * these documents that are not a cell, requests nobody can decide on (APR-10), and who is missing in the organisation
     * for the defaults to work.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> get() {
        List<Map<String, Object>> active = activeRules();
        List<Map<String, Object>> cells = new ArrayList<>();
        List<Object> used = new ArrayList<>();
        for (String level : LEVELS) {
            for (String type : PerfApprovals.TYPES) {
                Map<String, Object> rule = cellRule(active, level, type);
                if (rule != null) {
                    used.add(rule.get("id"));
                }
                cells.add(Obj.of("level", level, "entityType", type, "workflowId", rule == null ? null : rule.get("id"),
                        "steps", rule == null ? List.of() : steps(rule), "problem", problem(rule, level, type)));
            }
        }
        List<Map<String, Object>> others = active.stream().filter(r -> !used.contains(r.get("id")))
                .map(r -> Obj.of("id", r.get("id"), "name", r.get("name"), "entityType", r.get("entityType"))).toList();
        return Obj.of("cells", cells, "approvers", approvers(), "otherRules", others, "stuck",
                hub.stuck(PerfApprovals.TYPES), "missing", missing());
    }

    /** Who may decide on everything, by name; {@code own}: their own proposals too. */
    private List<Map<String, Object>> approvers() {
        Set<String> own = people.holdersOf(List.of(Permissions.PERFORMANCE__APPROVE_OWN));
        return people.users(approvals.decidersOfAll(PerfApprovals.TARGETS)).values().stream()
                .sorted(Comparator.comparing(p -> p.name().toLowerCase(Locale.ROOT)))
                .map(p -> Obj.of("id", p.id(), "name", p.name().isEmpty() ? p.email() : p.name(), "own",
                        own.contains(p.id()))).toList();
    }

    private List<Map<String, Object>> activeRules() {
        return rules.listWorkflows().stream().filter(r -> PerfApprovals.TYPES.contains(r.get("entityType"))
                && Boolean.TRUE.equals(r.get("isActive"))).toList();
    }

    /** The rule of a cell: nothing limits it but the level. The oldest one, should somebody have made a second. */
    private static Map<String, Object> cellRule(List<Map<String, Object>> active, String level, String entityType) {
        Object wanted = EntityJson.tree(EntityJson.toJson(condition(level)));
        Map<String, Object> found = null;
        for (Map<String, Object> r : active) { // newest first
            if (entityType.equals(r.get("entityType")) && r.get("branchId") == null && r.get("departmentId") == null
                    && r.get("minAmount") == null && r.get("conditions") != null
                    && Objects.equals(EntityJson.tree(EntityJson.toJson(r.get("conditions"))), wanted)) {
                found = r;
            }
        }
        return found;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> steps(Map<String, Object> rule) {
        return ((List<Map<String, Object>>) rule.get("steps")).stream().map(s -> Obj.of("approver",
                s.get("approverScope") == null ? ApprovalsService.PERMISSION : s.get("approverScope"), "name",
                s.get("name"), "permissions", list(s.get("approverPermissions")), "roleIds",
                list(s.get("approverRoleIds")), "userIds", list(s.get("approverUserIds")), "requiredCount",
                s.get("requiredCount"))).toList();
    }

    private static Object list(Object v) {
        return v == null ? List.of() : v;
    }

    /** Why nobody could approve, as far as that is the same for every scorecard of the level; else null. */
    private String problem(Map<String, Object> rule, String level, String entityType) {
        if (rule == null) {
            return "to_be_chosen";
        }
        boolean dependsOnSubmitter = steps(rule).stream().anyMatch(s ->
                ApprovalsService.DEPARTMENT_MANAGER.equals(s.get("approver"))
                        || ApprovalsService.LINE_MANAGER.equals(s.get("approver")));
        return dependsOnSubmitter ? null : approvals.nobodyApproves(entityType, Obj.of("level", level), null);
    }

    /** Departments without a manager who can sign in, teams without a leader, and people without a line manager. */
    private Map<String, Object> missing() {
        return Obj.of("departments", db.rows("SELECT d.id, d.name FROM \"HrDepartment\" d LEFT JOIN \"HrEmployee\" m ON"
                        + " m.id = d.\"managerId\" AND m.\"deletedAt\" IS NULL WHERE d.\"organizationId\" = ? AND"
                        + " d.\"deletedAt\" IS NULL AND d.\"isActive\" AND m.\"userId\" IS NULL ORDER BY d.name", org()),
                "teams", db.rows("SELECT id, name FROM \"HrTeam\" WHERE \"organizationId\" = ? AND \"isActive\" AND"
                        + " \"leaderId\" IS NULL ORDER BY name", org()),
                "employeesWithoutLineManager", db.count("SELECT count(*) FROM \"HrEmployee\" WHERE \"organizationId\" = ?"
                        + " AND \"deletedAt\" IS NULL AND \"isActive\" AND \"supervisorId\" IS NULL", org()));
    }

    /**
     * Saves the cells sent and leaves the others alone. {@code held} counts the changes that wait for a second person
     * because this company controls configuration changes.
     */
    @Transactional
    public Map<String, Object> save(List<CellInput> cells) {
        int held = 0;
        List<Map<String, Object>> active = activeRules();
        for (CellInput cell : cells) {
            if (!LEVELS.contains(cell.level()) || !PerfApprovals.TYPES.contains(cell.entityType())) {
                throw ApiException.badRequest("Unknown level or document type");
            }
            List<Step> steps = new ArrayList<>();
            for (StepInput s : cell.steps()) {
                steps.add(step(steps.size() + 1, s));
            }
            Map<String, Object> rule = cellRule(active, cell.level(), cell.entityType());
            boolean waits = false;
            if (steps.isEmpty()) {
                waits = rule != null && editor.delete((String) rule.get("id"));
            } else if (rule == null) {
                waits = editor.create(name(cell.level(), cell.entityType()), cell.entityType(), condition(cell.level()),
                        steps);
            } else if (!same(rule, cell)) {
                waits = editor.replaceSteps((String) rule.get("id"), steps);
            }
            held += waits ? 1 : 0;
        }
        Map<String, Object> out = new LinkedHashMap<>(get());
        out.put("held", held);
        return out;
    }

    private static boolean same(Map<String, Object> rule, CellInput cell) {
        List<Map<String, Object>> now = steps(rule);
        if (now.size() != cell.steps().size()) {
            return false;
        }
        for (int i = 0; i < now.size(); i++) {
            StepInput s = cell.steps().get(i);
            Map<String, Object> n = now.get(i);
            if (!Objects.equals(n.get("approver"), s.approver()) || ((Number) n.get("requiredCount")).intValue()
                    != s.requiredCount() || !text(n.get("roleIds")).equals(text(s.roleIds()))
                    || !text(n.get("userIds")).equals(text(s.userIds()))
                    || ApprovalsService.PERMISSION.equals(s.approver())
                            && !text(n.get("permissions")).equals(text(MAY_APPROVE))) {
                return false;
            }
        }
        return true;
    }

    private static String text(Object ids) {
        return String.valueOf(list(ids));
    }
}
