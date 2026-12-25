package com.inventoryerp.kernel.approvals;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.domain.ApprovalDecision;
import com.inventoryerp.kernel.domain.ApprovalPolicy;
import com.inventoryerp.kernel.domain.ApprovalRequest;
import com.inventoryerp.kernel.domain.ApprovalStatus;
import com.inventoryerp.kernel.domain.ApprovalStep;
import com.inventoryerp.kernel.domain.ApprovalWorkflow;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.security.PermissionService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.persistence.DbEnum;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.EntityJson;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Generic multi-step approval runner (port of {@code approvals.service.ts}). A request must clear every
 * step whose {@code [minAmount, maxAmount)} band contains the document amount, in stepOrder order; each
 * step needs {@code requiredCount} distinct approvers holding any of its permissions. No workflow for an
 * entity type, or none whose conditions hold ⇒ auto-approve ({@code null}). Public method signatures are used by other
 * modules.
 *
 * <p>CTRL-1: workflows and steps may also carry branch and department conditions, read from the snapshot keys
 * {@code branchId} and {@code departmentId} (the requester's department when the snapshot has none). A conditioned
 * workflow beats an unconditioned one for the same document. A step may be decided by the department manager instead
 * of permission holders, {@link ApprovalLimitService} caps what each approver may approve, and
 * {@link SegregationOfDutiesService} keeps the makers named in the snapshot key {@code makerIds} (comma separated) from
 * deciding on the sensitive pairs.
 *
 * <p>ADR-S061: rules also carry a condition tree ({@link ApprovalConditions}) evaluated on the snapshot, and a
 * {@code precedence} that orders rules of one document type before specificity. A stage may carry its own condition
 * (it is skipped when false) and may be assigned to named users ({@code approverScope = user}) or to the holders of
 * roles ({@code role}). Every named scope falls back to the permissions chosen on the stage when nobody but the
 * requester resolves. Requests carry a priority: the snapshot's {@code priority} when valid, else the rule's.
 *
 * <p>Fail closed (owner decision 2026-12-19): the requester never decides, a stage without a permission list takes
 * holders of {@code approvals:decide}, and an incomplete, broken or removed rule lets nobody approve
 * ({@link ApprovalBlock}). Such a request waits until its rule is repaired, approvers being looked up on every call, or
 * until another holder of {@code approvals:manage} sends it back.
 *
 * <p>ADR-S104: a stage may be decided by the requester's line manager, and the document types a module names in
 * {@link StrictApprovals} are approved more strictly and can be delegated ({@link ApprovalDelegationService}). Such a module
 * may also name a permission that lets its holders decide beside the rules, and one that lets an approver decide on their
 * own document.
 */
@Service
public class ApprovalsService {

    /** Step scope: the holders of one of the permissions chosen on the stage decide. The default. */
    public static final String PERMISSION = "permission";
    /** Step scope: the manager of the document's department decides, not permission holders. */
    public static final String DEPARTMENT_MANAGER = "department_manager";
    /** Step scope: the line manager of whoever submitted the document decides. */
    public static final String LINE_MANAGER = "line_manager";
    /** Scopes that name exactly one person. */
    static final Set<String> ONE_PERSON_SCOPES = Set.of(DEPARTMENT_MANAGER, LINE_MANAGER);
    /** Step scope: the users listed in {@code approverUserIds} decide. */
    public static final String USER = "user";
    /** Step scope: the holders of any role in {@code approverRoleIds} decide. */
    public static final String ROLE = "role";
    /** Every scope a stage can be saved with. */
    public static final List<String> APPROVER_SCOPES = List.of(PERMISSION, DEPARTMENT_MANAGER, LINE_MANAGER, USER,
            ROLE);
    /** Not a scope but an answer: nobody can decide now, see {@link ApprovalBlock}. */
    public static final String NOBODY = "nobody";
    /** {@code currentStep} of a request whose rule matched without a stage for it. Real stages start at 1. */
    static final int NO_STAGE = 0;
    /** Request priorities, lowest first. */
    public static final List<String> PRIORITIES = List.of("low", "medium", "high", "critical");

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final EntityManager em;
    private final AuditService audit;
    private final EventBus events;
    private final PermissionService permissions;
    private final ApprovalLimitService limits;
    private final SegregationOfDutiesService sod;
    private final ObjectProvider<ApprovalOrgDirectory> directory;
    private final ApprovalAssignees assignees;
    private final ApprovalDelegationService delegations;

    public ApprovalsService(EntityManager em, AuditService audit, EventBus events, PermissionService permissions,
            ApprovalLimitService limits, SegregationOfDutiesService sod,
            ObjectProvider<ApprovalOrgDirectory> directory, ApprovalAssignees assignees,
            ApprovalDelegationService delegations) {
        this.em = em;
        this.audit = audit;
        this.events = events;
        this.permissions = permissions;
        this.limits = limits;
        this.sod = sod;
        this.directory = directory;
        this.assignees = assignees;
        this.delegations = delegations;
    }

    record Workflow(ApprovalWorkflow row, List<ApprovalStep> steps) {}

    /** What the conditions are evaluated against. The requester's department is only looked up when one is needed. */
    final class Scope {
        final double amount;
        final String branchId;
        private final Map<String, Object> snapshot;
        private final String requesterId;
        private String departmentId;
        private boolean looked;

        Scope(Map<String, Object> snapshot, String requesterId) {
            this.snapshot = snapshot == null ? Map.of() : snapshot;
            this.amount = amountOf(snapshot);
            this.branchId = text(snapshot, "branchId");
            this.departmentId = text(snapshot, "departmentId");
            this.looked = this.departmentId != null;
            this.requesterId = requesterId;
        }

        String departmentId() {
            if (!looked) {
                looked = true;
                ApprovalOrgDirectory dir = directory.getIfAvailable();
                departmentId = dir == null || requesterId == null ? null : dir.departmentOf(requesterId);
            }
            return departmentId;
        }

        /** A field of the condition builder: the engine's own keys first, then a dot path into the snapshot. */
        Object value(String field) {
            return switch (field) {
                case "amount" -> snapshot.get("amount") == null ? null : amount;
                case "departmentId" -> departmentId();
                case "requesterId" -> requesterId;
                default -> ApprovalConditions.path(snapshot, field);
            };
        }

        boolean holds(String conditionsJson) {
            return conditionsJson == null || ApprovalConditions.matches(EntityJson.tree(conditionsJson), this::value);
        }

        String requesterId() {
            return requesterId;
        }

        /** The requester and everybody named in {@code makerIds}. */
        Set<String> makers() {
            Set<String> out = new LinkedHashSet<>();
            if (requesterId != null) {
                out.add(requesterId);
            }
            String named = text(snapshot, "makerIds");
            if (named != null) {
                out.addAll(List.of(named.split(",")));
            }
            return out;
        }

        boolean matches(String conditionBranchId, String conditionDepartmentId) {
            return (conditionBranchId == null || conditionBranchId.equals(branchId))
                    && (conditionDepartmentId == null || conditionDepartmentId.equals(departmentId()));
        }

        /** The snapshot to store: the looked-up department is frozen on it so later decisions see the same scope. */
        Map<String, Object> stamp(Map<String, Object> snapshot) {
            if (snapshot == null || text(snapshot, "departmentId") != null || !looked || departmentId == null) {
                return snapshot;
            }
            Map<String, Object> out = new LinkedHashMap<>(snapshot);
            out.put("departmentId", departmentId);
            return out;
        }
    }

    private static String text(Map<String, Object> snapshot, String key) {
        Object v = snapshot == null ? null : snapshot.get(key);
        return v == null || String.valueOf(v).isEmpty() ? null : String.valueOf(v);
    }

    private static int specificity(ApprovalWorkflow w) {
        return (w.getBranchId() != null ? 1 : 0) + (w.getDepartmentId() != null ? 1 : 0)
                + (ApprovalConditions.isEmpty(EntityJson.tree(w.getConditions())) ? 0 : 1);
    }

    private static int precedence(ApprovalWorkflow w) {
        return w.getPrecedence() == null ? 0 : w.getPrecedence();
    }

    /**
     * Active workflow for the scope: highest precedence first, then the most specific (branch, department and rule
     * conditions), then minAmount.
     */
    Workflow resolveWorkflow(String entityType, Scope scope) {
        double amount = scope.amount;
        List<ApprovalWorkflow> wfs = em.createQuery("select w from ApprovalWorkflow w where w.organizationId = :org"
                        + " and w.entityType = :type and w.isActive = true order by w.minAmount desc nulls last",
                        ApprovalWorkflow.class)
                .setParameter("org", TenantContext.organizationId())
                .setParameter("type", entityType)
                .getResultList();
        // Stable sort: workflows of equal specificity keep the minAmount order above.
        List<ApprovalWorkflow> ranked = new ArrayList<>(wfs);
        ranked.sort(Comparator.comparingInt(ApprovalsService::precedence)
                .thenComparingInt(ApprovalsService::specificity).reversed());
        for (ApprovalWorkflow w : ranked) {
            if (scope.matches(w.getBranchId(), w.getDepartmentId())
                    && (w.getMinAmount() == null || amount >= w.getMinAmount().doubleValue())
                    && scope.holds(w.getConditions())) {
                return new Workflow(w, steps(w.getId()));
            }
        }
        return null;
    }

    List<ApprovalStep> steps(String workflowId) {
        return em.createQuery("select s from ApprovalStep s where s.workflowId = :id order by s.stepOrder asc",
                        ApprovalStep.class)
                .setParameter("id", workflowId)
                .getResultList();
    }

    static List<ApprovalStep> applicableSteps(Workflow wf, Scope scope) {
        double amount = scope.amount;
        List<ApprovalStep> out = new ArrayList<>();
        for (ApprovalStep s : wf.steps()) {
            boolean lo = s.getMinAmount() == null || amount >= s.getMinAmount().doubleValue();
            if (lo && !aboveBand(s, scope) && conditionsHold(s, scope)) {
                out.add(s);
            }
        }
        return out;
    }

    private static boolean aboveBand(ApprovalStep s, Scope scope) {
        return s.getMaxAmount() != null && scope.amount >= s.getMaxAmount().doubleValue();
    }

    private static boolean conditionsHold(ApprovalStep s, Scope scope) {
        return scope.matches(s.getBranchId(), s.getDepartmentId()) && scope.holds(s.getConditions());
    }

    /**
     * Whether the matched rule asks for an approval: a stage applies, or none does although one should. A rule without
     * any stage is incomplete, and so is one whose amount bands stop below this document, because a smaller amount
     * would have needed an approval. Stages left out by their lower limit, branch, department or conditions are left
     * out on purpose.
     */
    static boolean needsApproval(Workflow wf, Scope scope) {
        return wf != null && (wf.steps().isEmpty() || !applicableSteps(wf, scope).isEmpty()
                || wf.steps().stream().anyMatch(s -> aboveBand(s, scope) && conditionsHold(s, scope)));
    }

    /** {@code Number(snapshot.amount ?? 0)}. */
    static double amountOf(Map<String, Object> snapshot) {
        Object a = snapshot == null ? null : snapshot.get("amount");
        if (a == null) {
            return 0;
        }
        if (a instanceof Number n) {
            return n.doubleValue();
        }
        return com.inventoryerp.kernel.common.JsNumbers.number(String.valueOf(a));
    }

    /**
     * Create a request (or {@code null} when no workflow/step applies). A {@link StrictApprovals} document is refused
     * instead when nobody could approve it, see {@link #nobodyApproves}.
     */
    @Transactional
    public Map<String, Object> requestApproval(String entityType, String entityId, Map<String, Object> snapshot,
            String policyId) {
        String orgId = TenantContext.organizationId();
        Scope scope = new Scope(snapshot, TenantContext.userId());
        Workflow wf = resolveWorkflow(entityType, scope);
        if (delegations.strict(entityType)) {
            String why = nobodyApproves(entityType, wf, scope);
            if (why != null) {
                throw ApiException.badRequest("Nobody can approve this yet: " + why);
            }
        } else if (!needsApproval(wf, scope)) {
            return null;
        }
        ApprovalStep first = applicableSteps(wf, scope).stream().findFirst().orElse(null);
        int stage = first == null ? NO_STAGE : first.getStepOrder();
        ApprovalRequest req = new ApprovalRequest();
        req.setOrganizationId(orgId);
        req.setEntityType(entityType);
        req.setEntityId(entityId);
        req.setSnapshot(EntityJson.toJson(scope.stamp(snapshot)));
        req.setWorkflowId(wf.row().getId());
        req.setCurrentStep(stage);
        req.setRequiredCount(first == null ? 1 : first.getRequiredCount());
        req.setCreatedById(TenantContext.userId());
        req.setPriority(priorityOf(snapshot, wf.row()));
        em.persist(req);
        em.flush();
        em.refresh(req);
        Map<String, Object> nv = new LinkedHashMap<>();
        nv.put("entityType", req.getEntityType());
        nv.put("entityId", req.getEntityId());
        nv.put("stepOrder", stage);
        audit.record(AuditInput.of("ApprovalRequest", req.getId(), "create", null, nv));
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("organizationId", orgId);
        ev.put("requestId", req.getId());
        ev.put("entityType", req.getEntityType());
        ev.put("entityId", req.getEntityId());
        ev.put("stepOrder", stage);
        events.publish("approval.requested", ev);
        return EntityJson.of(req);
    }

    /**
     * Why a {@link StrictApprovals} document of this requester could not be approved if it were submitted now (APR-5), or
     * {@code null} when every stage of its rule has enough people who may decide.
     */
    @Transactional(readOnly = true)
    public String nobodyApproves(String entityType, Map<String, Object> snapshot, String requesterId) {
        Scope scope = new Scope(snapshot, requesterId);
        return nobodyApproves(entityType, resolveWorkflow(entityType, scope), scope);
    }

    /**
     * The people to tell that a {@link StrictApprovals} document of this requester is late, because they would decide first;
     * empty when nobody could approve it.
     */
    @Transactional(readOnly = true)
    public Set<String> firstDeciders(String entityType, Map<String, Object> snapshot, String requesterId) {
        Scope scope = new Scope(snapshot, requesterId);
        Workflow wf = resolveWorkflow(entityType, scope);
        if (nobodyApproves(entityType, wf, scope) != null) {
            return Set.of();
        }
        ApprovalStep first = applicableSteps(wf, scope).getFirst();
        return toTell(entityType, deciders(entityType, wf, first, null, scope, requesterId), first.getRequiredCount(),
                requesterId);
    }

    private String nobodyApproves(String entityType, Workflow wf, Scope scope) {
        if (wf == null) {
            return ApprovalBlock.NO_RULE.text();
        }
        List<ApprovalStep> steps = applicableSteps(wf, scope);
        if (steps.isEmpty()) {
            return ApprovalBlock.STAGE_MISSING.text();
        }
        for (ApprovalStep step : steps) {
            Deciders d = deciders(entityType, wf, step, null, scope, scope.requesterId());
            if (d.blocked()) {
                return d.block().text();
            }
            String why = tooFew(step.getName(), step.getRequiredCount(), eligible(entityType, d).size());
            if (why != null) {
                return why;
            }
        }
        return null;
    }

    private static String tooFew(String stage, int needed, int people) {
        return people >= needed ? null : "stage \"" + stage + "\" needs " + needed + " approval(s) and "
                + (people == 0 ? "nobody" : "only " + people) + " can give one";
    }

    /**
     * Why nobody can finish the step a request waits at, as the rules and the people are now, or {@code null}: the people
     * left are fewer than the approvals it still needs (APR-10).
     */
    String stuck(ApprovalRequest r) {
        Waiting w = waitingOn(r.getId());
        if (w.deciders().blocked()) {
            return w.deciders().block().text();
        }
        Set<String> left = eligible(r.getEntityType(), w.deciders());
        int given = 0;
        for (ApprovalDecision d : decisions(r.getId())) {
            if (d.getStepOrder() == w.stepOrder()) {
                given++;
                left.remove(d.getApproverId());
                left.remove(d.getOnBehalfOfId());
            }
        }
        return tooFew(w.stageName(), w.requiredCount() - given, left.size());
    }

    /** The people who may decide, without their delegates: a person and their delegate count as one (APR-9). */
    Set<String> eligible(String entityType, Deciders d) {
        Set<String> people = new LinkedHashSet<>(d.users() != null ? d.users() : Set.of());
        String all = decidesAll(entityType);
        people.addAll(assignees.holdersOf(d.permissions().stream().filter(k -> !k.equals(all)).toList()));
        if (d.permissions().contains(all)) {
            people.addAll(decidersOfAll(entityType));
        }
        people.removeAll(d.excluded());
        return people;
    }

    /** Everybody whom {@link StrictApprovals#decidesAll} lets decide on every document of a type. */
    @Transactional(readOnly = true)
    public Set<String> decidersOfAll(String entityType) {
        StrictApprovals strict = delegations.strictness(entityType);
        if (strict == null || strict.decidesAll() == null) {
            return Set.of();
        }
        Set<String> people = assignees.holdersOf(List.of(strict.decidesAll()));
        people.removeIf(p -> !strict.everywhere(p));
        return people;
    }

    private String decidesAll(String entityType) {
        StrictApprovals strict = delegations.strictness(entityType);
        return strict == null || strict.decidesAll() == null ? "" : strict.decidesAll();
    }

    /**
     * Whom a waiting step is announced to: the people its rule names, without whoever submitted the document. Whoever may
     * decide beside them is told only when these are too few for the approvals it needs.
     */
    Set<String> toTell(String entityType, Deciders d, int requiredCount, String submitterId) {
        Set<String> named = new LinkedHashSet<>(d.users() != null ? d.users() : Set.of());
        named.remove(submitterId);
        if (named.size() >= requiredCount) {
            return named;
        }
        Set<String> people = eligible(entityType, d);
        people.remove(submitterId);
        return people;
    }

    /**
     * Decide the request's current step; one decision per (request, step, approver). Never the requester, except where a
     * module lets a permission decide that ({@link StrictApprovals#decidesOwn}). While nobody can approve
     * ({@link ApprovalBlock}), another holder of {@code approvals:manage} may still reject. A delegate's decision is recorded
     * with the person they stand in for, and counts as that person's.
     */
    @Transactional
    public Map<String, Object> decide(String requestId, String status, String comment) {
        return decide(requestId, status, comment, events::publish);
    }

    /**
     * ADR-S108: as {@link #decide(String, String, String)}, for a caller that acts on the decision in the same
     * transaction and can still be refused: the decision is announced when that transaction commits. If it rolls back,
     * nobody hears of a decision that was never taken.
     */
    @Transactional
    public Map<String, Object> decideWithin(String requestId, String status, String comment) {
        return decide(requestId, status, comment, events::publishOnCommit);
    }

    private Map<String, Object> decide(String requestId, String status, String comment,
            java.util.function.BiConsumer<String, Map<String, Object>> announce) {
        String userId = TenantContext.userId();
        if (userId == null) {
            throw ApiException.badRequest("Not authenticated");
        }
        String orgId = TenantContext.organizationId();
        List<ApprovalRequest> found = em.createQuery("select r from ApprovalRequest r where r.id = :id"
                        + " and r.organizationId = :org", ApprovalRequest.class)
                .setParameter("id", requestId)
                .setParameter("org", orgId)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getResultList();
        if (found.isEmpty()) {
            throw ApiException.notFound("Approval request not found");
        }
        ApprovalRequest req = found.getFirst();
        if (req.getStatus() != ApprovalStatus.PENDING) {
            throw ApiException.badRequest("Already resolved");
        }
        Workflow wf = req.getWorkflowId() == null ? null : workflow(req.getWorkflowId());
        ApprovalPolicy policy = req.getPolicyId() == null ? null : em.find(ApprovalPolicy.class, req.getPolicyId());
        List<ApprovalDecision> decisions = decisions(req.getId());
        Map<String, Object> snapshot = snapshot(req);
        Scope scope = new Scope(snapshot, req.getCreatedById());
        ApprovalStep step = currentStep(wf, req, scope);
        if (step != null) {
            req.setCurrentStep(step.getStepOrder()); // differs only when the rule got its stage after the submission
        }
        int requiredCount = step == null ? req.getRequiredCount() : step.getRequiredCount();
        Deciders deciders = deciders(req.getEntityType(), wf, step, policy, scope, req.getCreatedById());

        List<String> perms = permissions.current();
        Standing standing = caller().standing(req.getEntityType(), deciders, !"rejected".equals(status),
                spent(decisions, req.getCurrentStep(), wf));
        if (standing.refusal() != null) {
            throw ApiException.badRequest(standing.refusal());
        }
        boolean strict = delegations.strict(req.getEntityType());
        if (!strict && userId.equals(req.getCreatedById())) { // a strict type keeps its makers out in refusal()
            throw ApiException.badRequest("You cannot approve a request you created");
        }
        if (strict && "rejected".equals(status) && (comment == null || comment.isBlank())) {
            throw ApiException.badRequest("Give the reason for the rejection");
        }
        if (sod.enforced(req.getEntityType())) {
            sod.assertNotMaker(req.getEntityType(), "ApprovalRequest", req.getId(), userId, scope.makers());
        }
        if ("approved".equals(status)) {
            limits.assertWithin(req.getEntityType(), scope.amount, scope.branchId,
                    scope.departmentId(), userId, perms);
        }
        // sending a blocked request back is no second approval, so it is open to whoever approved an earlier step
        if (!deciders.blocked() && wf != null && Boolean.TRUE.equals(wf.row().getEnforceDistinctApprovers())
                && decisions.stream().anyMatch(d -> standing.tookPart(d) && d.getStepOrder() < req.getCurrentStep())) {
            throw ApiException.badRequest("You already approved an earlier step (segregation of duties)");
        }
        for (ApprovalDecision d : decisions) {
            if (standing.tookPart(d) && d.getStepOrder().equals(req.getCurrentStep())) {
                throw ApiException.badRequest(userId.equals(d.getApproverId()) ? "You already decided on this step"
                        : "A person and their delegate decide once on a step, and one of you already did");
            }
        }

        ApprovalDecision decision = new ApprovalDecision();
        decision.setOrganizationId(orgId);
        decision.setRequestId(req.getId());
        decision.setApproverId(userId);
        decision.setOnBehalfOfId(standing.onBehalfOf());
        decision.setStepOrder(req.getCurrentStep());
        decision.setStatus(DbEnum.fromValue(ApprovalStatus.class, status));
        decision.setComment(comment);
        em.persist(decision);
        em.flush();

        List<ApprovalDecision> stepDecisions = em.createQuery("select d from ApprovalDecision d where d.requestId = :id"
                        + " and d.stepOrder = :step", ApprovalDecision.class)
                .setParameter("id", req.getId())
                .setParameter("step", req.getCurrentStep())
                .getResultList();
        long approvals = stepDecisions.stream().filter(d -> d.getStatus() == ApprovalStatus.APPROVED).count();
        long rejections = stepDecisions.stream().filter(d -> d.getStatus() == ApprovalStatus.REJECTED).count();

        ApprovalStatus nextStatus = ApprovalStatus.PENDING;
        int nextStep = req.getCurrentStep();
        int nextRequired = requiredCount;
        Instant decidedAt = null;
        Integer advancedTo = null;
        int decidedStep = req.getCurrentStep();
        if (rejections > 0) {
            nextStatus = ApprovalStatus.REJECTED;
            decidedAt = Instant.now();
        } else if (approvals >= requiredCount) {
            List<ApprovalStep> remaining = wf == null ? List.of()
                    : applicableSteps(wf, scope).stream().filter(s -> s.getStepOrder() > req.getCurrentStep()).toList();
            if (!remaining.isEmpty()) {
                nextStep = remaining.getFirst().getStepOrder();
                nextRequired = remaining.getFirst().getRequiredCount();
                advancedTo = nextStep;
            } else {
                nextStatus = ApprovalStatus.APPROVED;
                decidedAt = Instant.now();
            }
        }
        req.setStatus(nextStatus);
        req.setCurrentStep(nextStep);
        req.setRequiredCount(nextRequired);
        if (decidedAt != null) {
            req.setDecidedAt(decidedAt);
        }
        em.flush();

        if (advancedTo != null) {
            Map<String, Object> ev = event(orgId, req);
            ev.put("stepOrder", advancedTo);
            announce.accept("approval.step_advanced", ev);
        }
        if (nextStatus != ApprovalStatus.PENDING) {
            Map<String, Object> ev = event(orgId, req);
            ev.put("status", nextStatus.value());
            announce.accept("approval.decided", ev);
        }
        Map<String, Object> nv = new LinkedHashMap<>();
        nv.put("status", nextStatus.value());
        nv.put("stepOrder", decidedStep);
        nv.put("comment", comment);
        if (standing.onBehalfOf() != null) {
            nv.put("onBehalfOf", standing.onBehalfOf());
        }
        Set<String> makers = scope.makers();
        if (strict && (makers.contains(userId) || makers.contains(standing.onBehalfOf()))) {
            nv.put("ownDocument", true);
        }
        audit.recordInTx(AuditInput.of("ApprovalRequest", req.getId(), "approved".equals(status) ? "approve" : "reject",
                null, nv));
        return EntityJson.of(req);
    }

    /**
     * Read-only: whether {@link #requestApproval} would open a request for this snapshot now. Writes nothing, so it may
     * run while the caller holds row or advisory locks.
     */
    @Transactional(readOnly = true)
    public boolean wouldRequireApproval(String entityType, Map<String, Object> snapshot) {
        Scope scope = new Scope(snapshot, TenantContext.userId());
        return needsApproval(resolveWorkflow(entityType, scope), scope);
    }

    /**
     * {@code {needsApproval: true, requestId}} when a pending request exists or was created,
     * {@code {needsApproval: false}} when already approved, {@code null} when no workflow applies.
     */
    @Transactional
    public Map<String, Object> checkOrRequestApproval(String entityType, String entityId, Map<String, Object> snapshot) {
        List<ApprovalRequest> existing = em.createQuery("select r from ApprovalRequest r where r.organizationId = :org"
                        + " and r.entityType = :type and r.entityId = :eid and r.status in :st and r.consumedAt is null"
                        + " order by r.createdAt desc", ApprovalRequest.class)
                .setParameter("org", TenantContext.organizationId())
                .setParameter("type", entityType)
                .setParameter("eid", entityId)
                .setParameter("st", List.of(ApprovalStatus.PENDING, ApprovalStatus.APPROVED))
                .setMaxResults(1)
                .getResultList();
        Map<String, Object> out = new LinkedHashMap<>();
        if (!existing.isEmpty()) {
            if (existing.getFirst().getStatus() == ApprovalStatus.APPROVED) {
                // P1-4 (ADR-PROCUREMENT-001): an approval covers the amount it was granted for. A larger amount on
                // the same entity (an edited order, a second supplier payment keyed by the partner) needs a new
                // decision — the earlier one is superseded, never stretched.
                double approved = amountOf(snapshot(existing.getFirst()));
                double now = amountOf(snapshot);
                if (now <= approved + 0.005) {
                    out.put("needsApproval", false);
                    // purchase readiness H6: the approved request, so a single-use caller can consume it
                    out.put("requestId", existing.getFirst().getId());
                    return out;
                }
                existing.getFirst().setStatus(ApprovalStatus.CANCELLED);
                em.flush();
                Map<String, Object> again = requestApproval(entityType, entityId, snapshot, null);
                if (again == null) {
                    out.put("needsApproval", false);
                    return out;
                }
                out.put("needsApproval", true);
                out.put("requestId", again.get("id"));
                return out;
            }
            out.put("needsApproval", true);
            out.put("requestId", existing.getFirst().getId());
            return out;
        }
        Map<String, Object> req = requestApproval(entityType, entityId, snapshot, null);
        if (req != null) {
            out.put("needsApproval", true);
            out.put("requestId", req.get("id"));
            return out;
        }
        return null;
    }

    /**
     * Purchase readiness H6 (owner-approved 2026-11-27): use up an approved request so it authorises exactly one action
     * (a supplier payment). Runs in the caller's transaction, so the approval is consumed only if the payment commits;
     * the conditional update takes the request's row lock, so two concurrent payments cannot both use it.
     */
    @Transactional
    public void consumeApproval(String requestId, String consumedRef) {
        int n = em.createNativeQuery("UPDATE \"ApprovalRequest\" SET \"consumedAt\" = now(), \"consumedRef\" = ?1,"
                        + " \"updatedAt\" = now() WHERE id = ?2 AND \"organizationId\" = ?3 AND status = 'approved'"
                        + " AND \"consumedAt\" IS NULL")
                .setParameter(1, consumedRef)
                .setParameter(2, requestId)
                .setParameter(3, TenantContext.organizationId())
                .executeUpdate();
        if (n == 0) {
            throw ApiException.conflict("Approval request " + requestId + " has already been used for another payment."
                    + " Request a new approval for this payment.");
        }
        Map<String, Object> nv = new LinkedHashMap<>();
        nv.put("consumedRef", consumedRef);
        audit.recordInTx(AuditInput.of("ApprovalRequest", requestId, "update", null, nv));
    }

    /**
     * {@link #checkOrRequestApproval} for a document whose amount can still change: an approval given for a lower
     * amount no longer counts. It is cancelled and a new request raised for the current amount.
     */
    @Transactional
    public Map<String, Object> checkOrRequestApprovalOfAmount(String entityType, String entityId,
            Map<String, Object> snapshot) {
        List<ApprovalRequest> approved = em.createQuery("select r from ApprovalRequest r where r.organizationId = :org"
                        + " and r.entityType = :type and r.entityId = :eid and r.status = :st", ApprovalRequest.class)
                .setParameter("org", TenantContext.organizationId())
                .setParameter("type", entityType)
                .setParameter("eid", entityId)
                .setParameter("st", ApprovalStatus.APPROVED)
                .getResultList();
        double amount = amountOf(snapshot);
        for (ApprovalRequest r : approved) {
            double was = amountOf(snapshot(r));
            if (amount > was) {
                r.setStatus(ApprovalStatus.CANCELLED);
                Map<String, Object> nv = new LinkedHashMap<>();
                nv.put("status", ApprovalStatus.CANCELLED.value());
                nv.put("approvedAmount", was);
                nv.put("currentAmount", amount);
                audit.recordInTx(AuditInput.of("ApprovalRequest", r.getId(), "cancel", null, nv));
            }
        }
        em.flush();
        return checkOrRequestApproval(entityType, entityId, snapshot);
    }

    /** Status of the latest request for a document, or {@code null} when it never needed one. */
    @Transactional(readOnly = true)
    public Map<String, Object> latestRequest(String entityType, String entityId) {
        List<ApprovalRequest> rows = em.createQuery("select r from ApprovalRequest r where r.organizationId = :org"
                        + " and r.entityType = :type and r.entityId = :eid order by r.createdAt desc",
                        ApprovalRequest.class)
                .setParameter("org", TenantContext.organizationId())
                .setParameter("type", entityType)
                .setParameter("eid", entityId)
                .setMaxResults(1)
                .getResultList();
        return rows.isEmpty() ? null : withIncludes(rows.getFirst());
    }

    /**
     * Withdraw a still-pending request because the thing it asks about no longer needs a decision (Phase A A2: a
     * weight claim superseded by corrected customer evidence). No-op when it is already resolved; audited.
     */
    @Transactional
    public void withdraw(String requestId, String reason) {
        int n = em.createNativeQuery("UPDATE \"ApprovalRequest\" SET status = 'cancelled', \"updatedAt\" = now()"
                        + " WHERE id = ?1 AND \"organizationId\" = ?2 AND status = 'pending'")
                .setParameter(1, requestId).setParameter(2, TenantContext.organizationId()).executeUpdate();
        if (n > 0) {
            audit.recordInTx(AuditInput.of("ApprovalRequest", requestId, "cancel", null,
                    java.util.Map.of("status", "cancelled", "reason", reason)));
        }
    }

    /**
     * ADR-S108: the document changed, so nothing decided about it before counts any more: a request that waits is
     * withdrawn and an approval that was given but not used yet is cancelled. No-op when it was refused or used;
     * audited.
     */
    @Transactional
    public void supersede(String requestId, String reason) {
        int n = em.createNativeQuery("UPDATE \"ApprovalRequest\" SET status = 'cancelled', \"updatedAt\" = now()"
                        + " WHERE id = ?1 AND \"organizationId\" = ?2 AND status IN ('pending', 'approved')"
                        + " AND \"consumedAt\" IS NULL")
                .setParameter(1, requestId).setParameter(2, TenantContext.organizationId()).executeUpdate();
        if (n > 0) {
            audit.recordInTx(AuditInput.of("ApprovalRequest", requestId, "cancel", null,
                    java.util.Map.of("status", "cancelled", "reason", reason)));
        }
    }

    /** Record a synchronously-authorized manager override as an already-approved request. */
    @Transactional
    public Map<String, Object> recordSynchronousOverride(String entityType, String entityId, String approverId,
            Map<String, Object> snapshot, String comment) {
        String orgId = TenantContext.organizationId();
        Scope scope = new Scope(snapshot, TenantContext.userId());
        Workflow wf = resolveWorkflow(entityType, scope);
        List<ApprovalStep> steps = wf == null ? List.of() : applicableSteps(wf, scope);
        int lastStep = steps.isEmpty() ? 1 : steps.getLast().getStepOrder();
        ApprovalRequest req = new ApprovalRequest();
        req.setOrganizationId(orgId);
        req.setEntityType(entityType);
        req.setEntityId(entityId);
        req.setSnapshot(EntityJson.toJson(snapshot));
        req.setWorkflowId(wf == null ? null : wf.row().getId());
        req.setCurrentStep(lastStep);
        req.setRequiredCount(1);
        req.setStatus(ApprovalStatus.APPROVED);
        req.setDecidedAt(Instant.now());
        req.setCreatedById(TenantContext.userId());
        req.setPriority(priorityOf(snapshot, wf == null ? null : wf.row()));
        em.persist(req);
        em.flush();
        ApprovalDecision d = new ApprovalDecision();
        d.setOrganizationId(orgId);
        d.setRequestId(req.getId());
        d.setApproverId(approverId);
        d.setStepOrder(lastStep);
        d.setStatus(ApprovalStatus.APPROVED);
        d.setComment(comment == null ? "Synchronous manager override" : comment);
        em.persist(d);
        em.flush();
        Map<String, Object> nv = new LinkedHashMap<>();
        nv.put("entityType", entityType);
        nv.put("synchronous", true);
        nv.put("approverId", approverId);
        audit.recordInTx(AuditInput.of("ApprovalRequest", req.getId(), "approve", null, nv));
        em.refresh(req);
        return EntityJson.of(req);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(String status, String entityType) {
        StringBuilder q = new StringBuilder("select r from ApprovalRequest r where r.organizationId = :org");
        if (status != null) {
            q.append(" and r.status = :status");
        }
        if (entityType != null) {
            q.append(" and r.entityType = :type");
        }
        var query = em.createQuery(q + " order by r.createdAt desc", ApprovalRequest.class)
                .setParameter("org", TenantContext.organizationId())
                .setMaxResults(100);
        if (status != null) {
            query.setParameter("status", DbEnum.fromValue(ApprovalStatus.class, status));
        }
        if (entityType != null) {
            query.setParameter("type", entityType);
        }
        return query.getResultList().stream().map(this::withIncludes).toList();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> findOne(String id) {
        List<ApprovalRequest> rows = em.createQuery("select r from ApprovalRequest r where r.id = :id"
                        + " and r.organizationId = :org", ApprovalRequest.class)
                .setParameter("id", id)
                .setParameter("org", TenantContext.organizationId())
                .getResultList();
        return rows.isEmpty() ? null : withIncludes(rows.getFirst());
    }

    /** Request + {@code decisions}, {@code policy}, {@code workflow.steps}. */
    private Map<String, Object> withIncludes(ApprovalRequest r) {
        Map<String, Object> out = EntityJson.of(r);
        out.put("decisions", EntityJson.list(decisions(r.getId())));
        out.put("policy", r.getPolicyId() == null ? null : EntityJson.of(em.find(ApprovalPolicy.class, r.getPolicyId())));
        Workflow wf = r.getWorkflowId() == null ? null : workflow(r.getWorkflowId());
        out.put("workflow", wf == null ? null : workflowJson(wf.row(), wf.steps()));
        return out;
    }

    static Map<String, Object> workflowJson(ApprovalWorkflow w, List<ApprovalStep> steps) {
        Map<String, Object> out = EntityJson.of(w);
        out.put("steps", EntityJson.list(steps));
        return out;
    }

    Workflow workflow(String id) {
        ApprovalWorkflow w = em.find(ApprovalWorkflow.class, id);
        return w == null ? null : new Workflow(w, steps(id));
    }

    private List<ApprovalDecision> decisions(String requestId) {
        return em.createQuery("select d from ApprovalDecision d where d.requestId = :id", ApprovalDecision.class)
                .setParameter("id", requestId)
                .getResultList();
    }

    /** The stored snapshot as plain JSON values (nested objects and arrays included, for rule conditions). */
    @SuppressWarnings("unchecked")
    static Map<String, Object> snapshot(ApprovalRequest r) {
        Object parsed = EntityJson.parseJson(r.getSnapshot());
        if (parsed instanceof JsonNode node && node.isObject()) {
            return MAPPER.convertValue(node, LinkedHashMap.class);
        }
        return Map.of();
    }

    Scope scope(Map<String, Object> snapshot, String requesterId) {
        return new Scope(snapshot, requesterId);
    }

    /**
     * The stage a request waits at, or {@code null} when its rule has none for it. A request that had no stage when it
     * was submitted takes the first one that covers it now.
     */
    static ApprovalStep currentStep(Workflow wf, ApprovalRequest req, Scope scope) {
        if (wf == null) {
            return null;
        }
        if (req.getCurrentStep() == NO_STAGE) {
            return applicableSteps(wf, scope).stream().findFirst().orElse(null);
        }
        return wf.steps().stream().filter(s -> s.getStepOrder().equals(req.getCurrentStep())).findFirst().orElse(null);
    }

    /** The snapshot's own priority when it names one, else the rule's, else medium. */
    static String priorityOf(Map<String, Object> snapshot, ApprovalWorkflow wf) {
        Object own = snapshot == null ? null : snapshot.get("priority");
        if (own != null && PRIORITIES.contains(String.valueOf(own).toLowerCase(java.util.Locale.ROOT))) {
            return String.valueOf(own).toLowerCase(java.util.Locale.ROOT);
        }
        return wf != null && wf.getPriority() != null ? wf.getPriority() : "medium";
    }

    /**
     * Who may decide a step: {@code users}, and whoever holds one of {@code permissions}. {@code kind} is
     * {@code department_manager}, {@code line_manager}, {@code user} or {@code role} when named users resolved,
     * {@code permission} when only a permission decides ({@code users} is then {@code null}), or {@code nobody} with the
     * {@code block} that keeps everyone from approving. Nobody in {@code excluded} decides, for themselves or for others
     * ({@link StrictApprovals}).
     */
    record Deciders(String kind, Set<String> users, List<String> permissions, ApprovalBlock block,
            Set<String> excluded) {

        static Deciders named(String kind, Set<String> users) {
            return new Deciders(kind, Set.copyOf(users), List.of(), null, Set.of());
        }

        Deciders without(Set<String> people) {
            return new Deciders(kind, users, permissions, block, Set.copyOf(people));
        }

        /** The same people, and the holders of {@code permission} beside them. */
        Deciders and(String permission) {
            Set<String> all = new LinkedHashSet<>(permissions);
            all.add(permission);
            return new Deciders(kind, users, List.copyOf(all), block, excluded);
        }

        /** Holders of any of these permissions; with none given, holders of {@code approvals:decide}. */
        static Deciders holders(List<String> permissions) {
            return new Deciders(PERMISSION, null,
                    permissions.isEmpty() ? List.of(Permissions.APPROVALS__DECIDE) : permissions, null, Set.of());
        }

        static Deciders nobody(ApprovalBlock block) {
            return new Deciders(NOBODY, Set.of(), List.of(), block, Set.of());
        }

        boolean blocked() {
            return block != null;
        }

        /**
         * Why this user may not decide, or {@code null}. A rule administrator may reject a blocked request, which sends
         * it back to the requester; approving it is refused to everyone.
         */
        String refusal(String userId, List<String> held, boolean approving) {
            if (excluded.contains(userId)) {
                return "You prepared this document or answer for it, so somebody else has to decide";
            }
            if (block != null) {
                return !approving && held.contains(Permissions.APPROVALS__MANAGE) ? null : block.refusal();
            }
            if (users != null && users.contains(userId) || permissions.stream().anyMatch(held::contains)) {
                return null;
            }
            return switch (kind) {
                case DEPARTMENT_MANAGER -> "Only the department manager can decide on this step";
                case LINE_MANAGER -> "Only the line manager can decide on this step";
                case USER, ROLE -> "You are not assigned to decide on this step";
                default -> "You are not allowed to decide on this step";
            };
        }
    }

    /**
     * By which right somebody decides: their own, or that of the person they stand in for ({@code onBehalfOf}).
     * {@code refusal} says why they may not.
     */
    record Standing(String refusal, String userId, String onBehalfOf) {

        /** Whether this person, or the one they stand in for, already took part in a decision (APR-9). */
        boolean tookPart(ApprovalDecision d) {
            String person = onBehalfOf == null ? userId : onBehalfOf;
            return userId.equals(d.getApproverId())
                    || person.equals(d.getOnBehalfOfId() == null ? d.getApproverId() : d.getOnBehalfOfId());
        }
    }

    /**
     * Whether a right was used already: on this step, or on an earlier one when the rule wants other people on every step.
     */
    static Predicate<Standing> spent(List<ApprovalDecision> decisions, int step, Workflow wf) {
        boolean distinct = wf != null && Boolean.TRUE.equals(wf.row().getEnforceDistinctApprovers());
        return s -> decisions.stream().anyMatch(d -> s.tookPart(d)
                && (d.getStepOrder() == step || distinct && d.getStepOrder() < step));
    }

    /**
     * The signed-in user as the engine sees them. Whom they stand in for and which permissions count is looked up once per
     * document type.
     */
    final class Caller {
        private final String userId = TenantContext.userId();
        private final List<String> held = permissions.current();
        private final Map<String, List<String>> principals = new HashMap<>();
        private final Map<String, List<String>> counting = new HashMap<>();

        Standing standing(String entityType, Deciders deciders, boolean approving) {
            return standing(entityType, deciders, approving, s -> false);
        }

        /** Somebody who stands in for several people acts for the first one whose right is not {@code spent}. */
        Standing standing(String entityType, Deciders deciders, boolean approving, Predicate<Standing> spent) {
            Standing own = new Standing(deciders.refusal(userId, counting(entityType, userId), approving), userId, null);
            if (own.refusal() == null || deciders.blocked() || deciders.excluded().contains(userId)) {
                return own;
            }
            List<Standing> rights = principals.computeIfAbsent(entityType, t -> delegations.principals(userId, t)).stream()
                    .filter(p -> deciders.refusal(p, counting(entityType, p), approving) == null)
                    .map(p -> new Standing(null, userId, p)).toList();
            return rights.stream().filter(spent.negate()).findFirst().orElse(rights.isEmpty() ? own : rights.getFirst());
        }

        /** The permissions of a person, without {@link StrictApprovals#decidesAll} where it is of no use to them. */
        private List<String> counting(String entityType, String person) {
            return counting.computeIfAbsent(entityType + ':' + person, k -> {
                List<String> all = Objects.equals(person, userId) ? held
                        : permissions.permissionsOf(TenantContext.organizationId(), person);
                String everything = decidesAll(entityType);
                return !all.contains(everything) || delegations.strictness(entityType).everywhere(person) ? all
                        : all.stream().filter(p -> !p.equals(everything)).toList();
            });
        }
    }

    Caller caller() {
        return new Caller();
    }

    /**
     * The deciders of a step, looked up now. A broken rule for configuration changes would also block its own repair,
     * so those requests are the one exception to {@link ApprovalBlock}: a second rule administrator decides them.
     */
    Deciders deciders(String entityType, Workflow wf, ApprovalStep step, ApprovalPolicy policy, Scope scope,
            String requesterId) {
        StrictApprovals strict = delegations.strictness(entityType);
        if (strict != null) {
            Set<String> excluded = without(scope.makers(), strict.decidesOwn());
            return withHolders(entityType, find(wf, step, policy, scope, excluded, true).without(excluded),
                    strict.decidesAll());
        }
        Deciders found = find(wf, step, policy, scope, requesterId == null ? Set.of() : Set.of(requesterId), false);
        return found.blocked() && ControlledConfigService.ENTITY_TYPE.equals(entityType)
                ? Deciders.holders(List.of(Permissions.APPROVALS__MANAGE)) : found;
    }

    /** These people but for the holders of {@code permission}. */
    private Set<String> without(Set<String> people, String permission) {
        Set<String> out = new LinkedHashSet<>(people);
        if (permission != null) {
            out.removeIf(p -> permissions.permissionsOf(TenantContext.organizationId(), p).contains(permission));
        }
        return out;
    }

    /**
     * Holders of {@code permission} decide beside the people a rule names, and instead of them when it names nobody who
     * can. A rule that is broken or gone stays closed, and so does one that has no such holder either: then its own reason
     * says what is missing.
     */
    private Deciders withHolders(String entityType, Deciders d, String permission) {
        if (permission == null || d.blocked() && !d.block().nobodyNamed()) {
            return d;
        }
        if (!d.blocked()) {
            return d.and(permission);
        }
        Deciders holders = Deciders.holders(List.of(permission)).without(d.excluded());
        return eligible(entityType, holders).isEmpty() ? d : holders;
    }

    /**
     * A named scope drops the requester and whoever else is {@code excluded}. When nobody else resolves, the permissions
     * chosen on the stage decide.
     */
    private Deciders find(Workflow wf, ApprovalStep step, ApprovalPolicy policy, Scope scope, Set<String> excluded,
            boolean strict) {
        if (wf == null) {
            return policy == null ? Deciders.nobody(ApprovalBlock.RULE_DELETED)
                    : Deciders.holders(nn(policy.getApproverPermissions()));
        }
        if (!readable(wf.row().getConditions())) {
            return Deciders.nobody(ApprovalBlock.RULE_UNREADABLE);
        }
        if (step == null) {
            return Deciders.nobody(ApprovalBlock.STAGE_MISSING);
        }
        String kind = step.getApproverScope() == null ? PERMISSION : step.getApproverScope();
        if (!readable(step.getConditions()) || !APPROVER_SCOPES.contains(kind)) {
            return Deciders.nobody(ApprovalBlock.RULE_UNREADABLE);
        }
        List<String> chosen = nn(step.getApproverPermissions());
        Set<String> named = new LinkedHashSet<>();
        ApprovalBlock none;
        switch (kind) {
            case DEPARTMENT_MANAGER -> {
                named.addAll(departmentManager(scope));
                none = ApprovalBlock.NO_DEPARTMENT_HEAD;
                if (strict && !named.isEmpty() && excluded.containsAll(named)) {
                    // APR-3: the head prepared it or is the subject of it, so it goes one level up
                    kind = LINE_MANAGER;
                    named.addAll(lineManager(scope));
                    none = ApprovalBlock.NO_LINE_MANAGER;
                }
            }
            case LINE_MANAGER -> {
                named.addAll(lineManager(scope));
                none = ApprovalBlock.NO_LINE_MANAGER;
            }
            case USER -> {
                named.addAll(assignees.activeUsers(nn(step.getApproverUserIds())));
                none = ApprovalBlock.NO_ASSIGNED_USER;
            }
            case ROLE -> {
                named.addAll(assignees.membersOf(nn(step.getApproverRoleIds())));
                none = ApprovalBlock.NO_ROLE_HOLDER;
            }
            default -> {
                return Deciders.holders(chosen);
            }
        }
        named.removeAll(excluded);
        if (!named.isEmpty()) {
            return Deciders.named(kind, named);
        }
        return chosen.isEmpty() ? Deciders.nobody(none) : Deciders.holders(chosen);
    }

    private static boolean readable(String conditionsJson) {
        return conditionsJson == null || ApprovalConditions.readable(EntityJson.tree(conditionsJson));
    }

    /** The active user who heads the document's department; empty without a department, a head or a login. */
    private Set<String> departmentManager(Scope scope) {
        ApprovalOrgDirectory dir = directory.getIfAvailable();
        String departmentId = scope.departmentId();
        String manager = dir == null || departmentId == null ? null : dir.departmentManagerOf(departmentId);
        return manager == null ? Set.of() : assignees.activeUsers(List.of(manager));
    }

    /** The active user whom the requester reports to; empty without an employee record, a line manager or a login. */
    private Set<String> lineManager(Scope scope) {
        ApprovalOrgDirectory dir = directory.getIfAvailable();
        String manager = dir == null || scope.requesterId() == null ? null : dir.lineManagerOf(scope.requesterId());
        return manager == null ? Set.of() : assignees.activeUsers(List.of(manager));
    }

    /** What a pending request waits for, as the notifications need it. */
    record Waiting(int stepOrder, String stageName, int requiredCount, String requesterId, Deciders deciders) {}

    /** Who can decide a request now; {@code null} when it is gone or already resolved. */
    @Transactional(readOnly = true)
    Waiting waitingOn(String requestId) {
        List<ApprovalRequest> rows = em.createQuery("select r from ApprovalRequest r where r.id = :id"
                        + " and r.organizationId = :org", ApprovalRequest.class)
                .setParameter("id", requestId)
                .setParameter("org", TenantContext.organizationId())
                .getResultList();
        if (rows.isEmpty() || rows.getFirst().getStatus() != ApprovalStatus.PENDING) {
            return null;
        }
        ApprovalRequest req = rows.getFirst();
        Workflow wf = req.getWorkflowId() == null ? null : workflow(req.getWorkflowId());
        ApprovalPolicy policy = req.getPolicyId() == null ? null : em.find(ApprovalPolicy.class, req.getPolicyId());
        Scope scope = new Scope(snapshot(req), req.getCreatedById());
        ApprovalStep step = currentStep(wf, req, scope);
        Deciders deciders = deciders(req.getEntityType(), wf, step, policy, scope, req.getCreatedById());
        return step == null
                ? new Waiting(req.getCurrentStep(), null, req.getRequiredCount(), req.getCreatedById(), deciders)
                : new Waiting(step.getStepOrder(), step.getName(), step.getRequiredCount(), req.getCreatedById(), deciders);
    }

    private static Map<String, Object> event(String orgId, ApprovalRequest req) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("organizationId", orgId);
        ev.put("requestId", req.getId());
        ev.put("entityType", req.getEntityType());
        ev.put("entityId", req.getEntityId());
        return ev;
    }

    static List<String> nn(List<String> l) {
        return l == null ? List.of() : l;
    }
}
