package com.inventoryerp.kernel.approvals;

import com.inventoryerp.kernel.approvals.ApprovalDelegationService.DelegationInput;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.shared.validation.OneOf;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** {@code /approvals}, {@code /approval-policies}, {@code /approval-workflows}. */
public final class ApprovalControllers {

    private ApprovalControllers() {}

    /** {@code ApprovalStepDto}. */
    public record StepRequest(
            @NotNull(message = "must be an integer number") @Min(value = 1, message = "must not be less than 1") Integer stepOrder,
            @NotNull(message = "must be a string") String name,
            @NotNull(message = "each value in approverPermissions must be a string") List<String> approverPermissions,
            @NotNull(message = "must be an integer number") @Min(value = 1, message = "must not be less than 1") Integer requiredCount,
            BigDecimal minAmount,
            BigDecimal maxAmount,
            String branchId,
            String departmentId,
            @OneOf({"permission", "department_manager", "line_manager", "user", "role"}) String approverScope,
            Map<String, Object> conditions,
            List<String> approverUserIds,
            List<String> approverRoleIds) {

        ApprovalAdminService.Step toStep() {
            return new ApprovalAdminService.Step(stepOrder, name, approverPermissions, requiredCount, minAmount,
                    maxAmount, branchId, departmentId, approverScope, conditions, approverUserIds, approverRoleIds);
        }
    }

    /** {@code CreateApprovalPolicyDto}. */
    public record CreatePolicyRequest(
            @NotNull(message = "must be a string") String name,
            @NotNull(message = "must be a string") String entityType,
            BigDecimal minAmount,
            @NotNull(message = "each value in approverPermissions must be a string") List<String> approverPermissions,
            @NotNull(message = "must be an integer number") @Min(value = 1, message = "must not be less than 1") Integer requiredCount,
            Boolean isActive) {}

    /** {@code CreateApprovalWorkflowDto}. */
    public record CreateWorkflowRequest(
            @NotNull(message = "must be a string") String name,
            @NotNull(message = "must be a string") String entityType,
            BigDecimal minAmount,
            Boolean enforceDistinctApprovers,
            Boolean isActive,
            @NotNull(message = "must be an array") List<@Valid StepRequest> steps,
            String branchId,
            String departmentId,
            String description,
            Map<String, Object> conditions,
            Integer precedence,
            @OneOf({"low", "medium", "high", "critical"}) String priority) {

        ApprovalAdminService.RuleOptions rule() {
            return new ApprovalAdminService.RuleOptions(description, conditions, precedence, priority);
        }
    }

    /** {@code DecideDto}. */
    public record DecideRequest(
            @NotNull(message = "must be one of the following values: approved, rejected")
            @OneOf({"approved", "rejected"}) String status,
            String comment) {}

    /** Dry run of the rules for a sample document (ADR-S061). */
    public record SimulateRequest(
            @NotNull(message = "must be a string") String entityType,
            Map<String, Object> snapshot,
            String requesterId) {}

    /** Body of {@code POST /approvals/delegations}; without {@code userId} the caller delegates their own approvals. */
    public record DelegationRequest(
            String userId,
            @NotBlank(message = "should not be empty") String delegateId,
            @NotNull(message = "must be a date") LocalDate startDate,
            @NotNull(message = "must be a date") LocalDate endDate,
            @NotEmpty(message = "should not be empty") List<@NotBlank(message = "should not be empty") String> entityTypes,
            @NotBlank(message = "should not be empty") @Size(max = 500, message = "must be shorter than or equal to 500"
                    + " characters") String reason) {}

    /**
     * The approval hub. There is no route to file a request (deviation from Nest, owner decision 2026-12-20): a document
     * files its own through {@link ApprovalsService#requestApproval}, with the figures it really has.
     */
    @RestController
    @RequestMapping("/approvals")
    @Validated
    public static class ApprovalsController {
        private final ApprovalsService approvals;
        private final ApprovalHubService hub;
        private final ApprovalDelegationService delegations;

        public ApprovalsController(ApprovalsService approvals, ApprovalHubService hub,
                ApprovalDelegationService delegations) {
            this.approvals = approvals;
            this.hub = hub;
            this.delegations = delegations;
        }

        /** Approval hub inbox (ADR-S061); {@code scope=all} needs approvals:read. */
        @GetMapping("/inbox")
        public List<Map<String, Object>> inbox(
                @RequestParam(required = false) @OneOf({"mine", "requested", "all"}) String scope,
                @RequestParam(required = false) @OneOf({"pending", "approved", "rejected", "cancelled"}) String status,
                @RequestParam(required = false) String entityType,
                @RequestParam(required = false) @OneOf({"low", "medium", "high", "critical"}) String priority,
                @RequestParam(required = false) String q) {
            return hub.inbox(scope, status, entityType, priority, q);
        }

        /** Badge counts of the approval hub. */
        @GetMapping("/summary")
        public Map<String, Object> summary() {
            return hub.summary();
        }

        /** One request with every stage, assignees, decisions and document details; 404 unless the caller may read it. */
        @GetMapping("/{id}/timeline")
        public Map<String, Object> timeline(@PathVariable String id) {
            return hub.timeline(id);
        }

        /** The newest requests the caller may read. */
        @GetMapping
        public List<Map<String, Object>> list(
                @RequestParam(required = false) @OneOf({"pending", "approved", "rejected", "cancelled"}) String status,
                @RequestParam(required = false) String entityType) {
            return hub.list(status, entityType);
        }

        @GetMapping("/{id}")
        public Map<String, Object> findOne(@PathVariable String id) {
            return hub.findOne(id);
        }

        @PostMapping("/{id}/decide")
        @ResponseStatus(HttpStatus.CREATED)
        public Map<String, Object> decide(@PathVariable String id, @Valid @RequestBody DecideRequest dto) {
            return approvals.decide(id, dto.status(), dto.comment());
        }

        /**
         * Delegations (ADR-S104, APR-8) the caller gave and received; {@code scope=all} needs approvals:manage. People
         * delegate their own approvals; the service asks for approvals:manage when it is about somebody else.
         */
        @GetMapping("/delegations")
        public List<Map<String, Object>> delegations(
                @RequestParam(required = false) @OneOf({"mine", "all"}) String scope) {
            return delegations.list("all".equals(scope));
        }

        /** Document types that can be delegated, and the people to choose from. */
        @GetMapping("/delegations/options")
        public Map<String, Object> delegationOptions(@RequestParam(required = false) String search) {
            return delegations.options(search);
        }

        @PostMapping("/delegations")
        @ResponseStatus(HttpStatus.CREATED)
        public Map<String, Object> delegate(@Valid @RequestBody DelegationRequest dto) {
            return delegations.create(new DelegationInput(dto.userId(), dto.delegateId(), dto.startDate(), dto.endDate(),
                    dto.entityTypes(), dto.reason()));
        }

        @PostMapping("/delegations/{id}/end")
        @ResponseStatus(HttpStatus.OK)
        public Map<String, Object> endDelegation(@PathVariable String id) {
            return delegations.end(id);
        }
    }

    @RestController
    @RequestMapping("/approval-policies")
    public static class ApprovalPolicyController {
        private final ApprovalAdminService admin;

        public ApprovalPolicyController(ApprovalAdminService admin) {
            this.admin = admin;
        }

        @GetMapping
        @RequirePermissions(Permissions.APPROVALS__READ)
        public List<Map<String, Object>> list() {
            return admin.listPolicies();
        }

        @GetMapping("/{id}")
        @RequirePermissions(Permissions.APPROVALS__READ)
        public Map<String, Object> findOne(@PathVariable String id) {
            return admin.findPolicy(id);
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.APPROVALS__MANAGE)
        public Map<String, Object> create(@Valid @RequestBody CreatePolicyRequest dto) {
            return admin.createPolicy(dto.name(), dto.entityType(), dto.minAmount(), dto.approverPermissions(),
                    dto.requiredCount(), dto.isActive());
        }

        @PatchMapping("/{id}")
        @RequirePermissions(Permissions.APPROVALS__MANAGE)
        public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> dto) {
            ApprovalBodies.check(dto, "name", "minAmount", "approverPermissions", "requiredCount", "isActive");
            return admin.updatePolicy(id, new ApprovalAdminService.Patch(dto));
        }

        @DeleteMapping("/{id}")
        @RequirePermissions(Permissions.APPROVALS__MANAGE)
        public Map<String, Object> remove(@PathVariable String id) {
            admin.removePolicy(id);
            return Map.of("ok", true);
        }
    }

    @RestController
    @RequestMapping("/approval-workflows")
    public static class ApprovalWorkflowController {
        private final ApprovalAdminService admin;
        private final ApprovalBodies bodies;
        private final ControlledConfigService changes;
        private final JsonMapper mapper;
        private final ApprovalHubService hub;

        public ApprovalWorkflowController(ApprovalAdminService admin, ApprovalBodies bodies,
                ControlledConfigService changes, JsonMapper mapper, ApprovalHubService hub) {
            this.admin = admin;
            this.bodies = bodies;
            this.changes = changes;
            this.mapper = mapper;
            this.hub = hub;
        }

        /** Rules-builder catalogue: fields, operators, scopes, priorities, users and roles (ADR-S061). */
        @GetMapping("/meta")
        @RequirePermissions(Permissions.APPROVALS__READ)
        public Map<String, Object> meta(@RequestParam(required = false) String entityType) {
            return hub.meta(entityType);
        }

        /** Which rule and stages a sample document would get. Writes nothing. */
        @PostMapping("/simulate")
        @ResponseStatus(HttpStatus.OK)
        @RequirePermissions(Permissions.APPROVALS__READ)
        public Map<String, Object> simulate(@Valid @RequestBody SimulateRequest dto) {
            return hub.simulate(dto.entityType(), dto.snapshot() == null ? Map.of() : dto.snapshot(),
                    dto.requesterId());
        }

        @GetMapping
        @RequirePermissions(Permissions.APPROVALS__READ)
        public List<Map<String, Object>> list() {
            return admin.listWorkflows();
        }

        @GetMapping("/{id}")
        @RequirePermissions(Permissions.APPROVALS__READ)
        public Map<String, Object> findOne(@PathVariable String id) {
            return admin.findWorkflow(id);
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.APPROVALS__MANAGE)
        @SuppressWarnings("unchecked")
        public Map<String, Object> create(@Valid @RequestBody CreateWorkflowRequest dto) {
            Map<String, Object> held = changes.holdIfControlled(ApprovalConfigApplier.WORKFLOW_CREATE, null,
                    mapper.convertValue(dto, LinkedHashMap.class));
            if (held != null) {
                return held;
            }
            return admin.createWorkflow(dto.name(), dto.entityType(), dto.minAmount(), dto.branchId(),
                    dto.departmentId(), dto.enforceDistinctApprovers(), dto.isActive(),
                    dto.steps().stream().map(StepRequest::toStep).toList(), dto.rule());
        }

        @PatchMapping("/{id}")
        @RequirePermissions(Permissions.APPROVALS__MANAGE)
        public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> dto) {
            ApprovalBodies.check(dto, "name", "entityType", "minAmount", "branchId", "departmentId",
                    "enforceDistinctApprovers", "isActive", "steps", "description", "conditions", "precedence",
                    "priority");
            List<ApprovalAdminService.Step> steps = dto.get("steps") == null ? null : bodies.steps(dto.get("steps"));
            admin.findWorkflow(id);
            Map<String, Object> held = changes.holdIfControlled(ApprovalConfigApplier.WORKFLOW_UPDATE, id, dto);
            if (held != null) {
                return held;
            }
            return admin.updateWorkflow(id, new ApprovalAdminService.Patch(dto), steps);
        }

        @DeleteMapping("/{id}")
        @RequirePermissions(Permissions.APPROVALS__MANAGE)
        public Map<String, Object> remove(@PathVariable String id) {
            admin.findWorkflow(id);
            Map<String, Object> held = changes.holdIfControlled(ApprovalConfigApplier.WORKFLOW_DELETE, id, Map.of());
            if (held != null) {
                return held;
            }
            admin.removeWorkflow(id);
            return Map.of("ok", true);
        }
    }
}
