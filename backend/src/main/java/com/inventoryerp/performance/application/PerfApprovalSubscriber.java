package com.inventoryerp.performance.application;

import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Applies decisions taken in the approvals inbox ({@code approval.decided} from the outbox, at least once). The event only
 * says which scorecard to look at; what was decided is read from the request itself.
 */
@Component
public class PerfApprovalSubscriber {

    private final EventBus events;
    private final PerfScorecardService scorecards;

    public PerfApprovalSubscriber(EventBus events, PerfScorecardService scorecards) {
        this.events = events;
        this.scorecards = scorecards;
    }

    @PostConstruct
    void subscribe() {
        events.subscribe("approval.decided", this::onDecided);
    }

    void onDecided(JsonNode p) {
        String org = p.path("organizationId").asString("");
        String scorecardId = p.path("entityId").asString("");
        if (PerfApprovals.TYPES.contains(p.path("entityType").asString("")) && !org.isEmpty() && !scorecardId.isEmpty()) {
            TenantContext.run(TenantStore.organization(org), () -> scorecards.settle(scorecardId));
        }
    }
}
