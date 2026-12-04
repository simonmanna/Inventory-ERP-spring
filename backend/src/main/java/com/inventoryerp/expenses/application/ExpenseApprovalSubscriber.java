package com.inventoryerp.expenses.application;

import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * EXP-R1: applies approval-engine decisions taken in the approvals inbox ({@code approval.decided}, outbox, at least
 * once) to expenses ({@code expense}) and expense claims ({@code expense_claim}). Before this, an inbox decision left
 * the expense or claim waiting forever, and a rejected expense could still be approved directly.
 */
@Component
public class ExpenseApprovalSubscriber {

    private final EventBus events;
    private final ExpensesService expenses;
    private final ExpenseClaimService claims;

    public ExpenseApprovalSubscriber(EventBus events, ExpensesService expenses, ExpenseClaimService claims) {
        this.events = events;
        this.expenses = expenses;
        this.claims = claims;
    }

    @PostConstruct
    void subscribe() {
        events.subscribe("approval.decided", this::onDecided);
    }

    void onDecided(JsonNode p) {
        String type = p.path("entityType").asString("");
        if (!"expense".equals(type) && !ExpenseClaimService.ENTITY.equals(type)) {
            return;
        }
        String orgId = p.path("organizationId").asString("");
        String requestId = p.path("requestId").asString("");
        String id = p.path("entityId").asString("");
        if (orgId.isEmpty() || id.isEmpty() || requestId.isEmpty()) {
            return;
        }
        boolean approved = "approved".equals(p.path("status").asString(""));
        TenantContext.run(TenantStore.organization(orgId), () -> {
            if ("expense".equals(type)) {
                expenses.applyInboxDecision(id, requestId, approved);
            } else {
                claims.applyInboxDecision(id, requestId, approved);
            }
        });
    }
}
