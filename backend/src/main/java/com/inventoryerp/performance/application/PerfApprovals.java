package com.inventoryerp.performance.application;

import com.inventoryerp.core.application.BranchScopeService;
import com.inventoryerp.kernel.approvals.StrictApprovals;
import com.inventoryerp.kernel.security.Permissions;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * The three document types of APR-1. They are approved strictly: no approver means no submission, a rejection has a reason,
 * and approvals can be delegated (ADR-S104 §6). Two permissions are added to the rules: one decides on everything (APR-14),
 * the other lifts the ban on deciding on one's own work (APR-4). Also in force while the module is switched off, because a
 * request may still be waiting then.
 */
@Component
class PerfApprovals implements StrictApprovals {

    static final String TARGETS = "performance_targets";
    static final String TARGET_CHANGE = "performance_target_change";
    static final String EVALUATION = "performance_evaluation";
    static final List<String> TYPES = List.of(TARGETS, TARGET_CHANGE, EVALUATION);

    private final BranchScopeService branches;

    PerfApprovals(BranchScopeService branches) {
        this.branches = branches;
    }

    @Override
    public Set<String> entityTypes() {
        return Set.copyOf(TYPES);
    }

    @Override
    public String decidesAll() {
        return Permissions.PERFORMANCE__APPROVE;
    }

    /** Not for somebody limited to branches: they keep what they own or manage, whatever their role may do (SEC-4). */
    @Override
    public boolean everywhere(String userId) {
        return !branches.restricted(userId);
    }

    @Override
    public String decidesOwn() {
        return Permissions.PERFORMANCE__APPROVE_OWN;
    }

    /** What the approvals inbox calls the document. */
    static String title(String entityType) {
        return switch (entityType) {
            case TARGETS -> "Performance targets";
            case TARGET_CHANGE -> "Performance target change";
            default -> "Performance evaluation";
        };
    }
}
