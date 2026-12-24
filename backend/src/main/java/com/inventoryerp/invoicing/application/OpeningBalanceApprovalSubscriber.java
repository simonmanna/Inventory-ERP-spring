package com.inventoryerp.invoicing.application;

import com.inventoryerp.invoicing.application.OpeningBalanceEntryService.Decision;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.shared.web.ApiException;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S108: applies a decision about an opening balance entry that was taken in the approvals inbox
 * ({@code approval.decided} from the outbox, at least once). The entry is posted as the person who approved it, so the
 * ledger and the audit trail name them.
 */
@Component
class OpeningBalanceApprovalSubscriber {

    private static final Logger log = LoggerFactory.getLogger(OpeningBalanceApprovalSubscriber.class);

    private final EventBus events;
    private final OpeningBalanceEntryService entries;

    OpeningBalanceApprovalSubscriber(EventBus events, OpeningBalanceEntryService entries) {
        this.events = events;
        this.entries = entries;
    }

    @PostConstruct
    void subscribe() {
        events.subscribe("approval.decided", this::onDecided);
    }

    void onDecided(JsonNode p) {
        String org = p.path("organizationId").asString("");
        String request = p.path("requestId").asString("");
        String entry = p.path("entityId").asString("");
        if (!OpeningBalanceEntryService.APPROVAL.equals(p.path("entityType").asString("")) || org.isEmpty()
                || request.isEmpty() || entry.isEmpty()) {
            return;
        }
        TenantContext.run(TenantStore.organization(org), () -> {
            Decision decision = entries.lastDecision(request);
            if (decision == null) {
                return; // the decision itself was rolled back
            }
            TenantContext.run(TenantStore.user(org, decision.userId()), () -> {
                try {
                    entries.onDecision(entry, request, decision.comment());
                } catch (ApiException e) {
                    // Approved, but it cannot be posted yet, such as before the cut-off date. The entry keeps waiting
                    // with its approval; whoever may approve posts it later and sees the reason there.
                    log.info("Opening balance entry {} is approved but not posted: {}", entry, e.getMessage());
                }
            });
        });
    }
}
