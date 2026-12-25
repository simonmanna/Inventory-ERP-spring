package com.inventoryerp.decision.application;

import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * DC-DEC-3: applies the approvals inbox's final answer on a decision ({@code approval.decided} for entity type
 * {@value DcDecisionService#APPROVAL_ENTITY}, at-least-once) in the payload's company as the last approver;
 * {@link DcDecisionService#applyApproval} is idempotent.
 */
@Component
public class DcDecisionApprovalSubscriber {

    private final EventBus events;
    private final JdbcClient jdbc;
    private final DcDecisionService decisions;

    DcDecisionApprovalSubscriber(EventBus events, JdbcClient jdbc, DcDecisionService decisions) {
        this.events = events;
        this.jdbc = jdbc;
        this.decisions = decisions;
    }

    @PostConstruct
    void subscribe() {
        events.subscribe("approval.decided", this::onDecided);
    }

    void onDecided(JsonNode p) {
        if (!DcDecisionService.APPROVAL_ENTITY.equals(p.path("entityType").asString(""))) {
            return;
        }
        String orgId = p.path("organizationId").asString("");
        String requestId = p.path("requestId").asString("");
        String decisionId = p.path("entityId").asString("");
        if (orgId.isEmpty() || requestId.isEmpty() || decisionId.isEmpty()) {
            return;
        }
        boolean approved = "approved".equals(p.path("status").asString(""));
        String decider = jdbc.sql("SELECT \"approverId\" FROM \"ApprovalDecision\" WHERE \"requestId\" = ? ORDER BY"
                + " \"decidedAt\" DESC LIMIT 1").param(requestId).query(String.class).optional().orElse(null);
        String comment = jdbc.sql("SELECT comment FROM \"ApprovalDecision\" WHERE \"requestId\" = ? ORDER BY"
                + " \"decidedAt\" DESC LIMIT 1").param(requestId).query(String.class).optional().orElse(null);
        TenantContext.run(TenantStore.user(orgId, decider),
                () -> decisions.applyApproval(decisionId, requestId, approved, decider, comment));
    }
}
