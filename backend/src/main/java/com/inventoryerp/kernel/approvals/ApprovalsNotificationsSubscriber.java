package com.inventoryerp.kernel.approvals;

import com.inventoryerp.kernel.approvals.ApprovalsService.Deciders;
import com.inventoryerp.kernel.approvals.ApprovalsService.Waiting;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.notifications.NotificationsService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import jakarta.annotation.PostConstruct;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Wires approval events to in-app notifications (port of {@code approvals-notifications.subscriber.ts}):
 * requested / step_advanced → the people {@link ApprovalsService#deciders} lets decide the current step, or the rule
 * administrators when nobody can; decided → the requester. Runs in the outbox worker (no tenant context, so it enters
 * the event's organization), deduplicated by {@code payload.dedupeKey}.
 */
@Component
public class ApprovalsNotificationsSubscriber {

    private static final Logger log = LoggerFactory.getLogger(ApprovalsNotificationsSubscriber.class);

    private final EventBus events;
    private final JdbcClient jdbc;
    private final NotificationsService notifications;
    private final ApprovalsService approvals;

    public ApprovalsNotificationsSubscriber(EventBus events, JdbcClient jdbc, NotificationsService notifications,
            ApprovalsService approvals) {
        this.events = events;
        this.jdbc = jdbc;
        this.notifications = notifications;
        this.approvals = approvals;
    }

    @PostConstruct
    void subscribe() {
        events.subscribe("approval.requested", this::onPending);
        events.subscribe("approval.step_advanced", this::onPending);
        events.subscribe("approval.decided", this::onDecided);
    }

    void onPending(JsonNode p) {
        String orgId = p.path("organizationId").asString("");
        String requestId = p.path("requestId").asString("");
        String entityType = p.path("entityType").asString("");
        try {
            TenantContext.run(TenantStore.organization(orgId), () -> notifyPending(orgId, requestId, entityType));
        } catch (RuntimeException err) {
            log.warn("onPending failed for {}: {}", requestId, err.toString());
        }
    }

    private void notifyPending(String orgId, String requestId, String entityType) {
        Waiting waiting = approvals.waitingOn(requestId);
        if (waiting == null) {
            return;
        }
        Deciders deciders = waiting.deciders();
        String document = humanize(entityType);
        if (deciders.blocked()) {
            for (String userId : holders(orgId, List.of(Permissions.APPROVALS__MANAGE))) {
                send(orgId, userId, "approval.blocked:", requestId, waiting, "Approval blocked: " + document,
                        "A " + document + " is waiting, but nobody can approve it: " + deciders.block().text()
                                + ". Repair the approval rule or send the request back.");
            }
            return;
        }
        String name = waiting.stageName() == null || waiting.stageName().isEmpty() ? "" : " — " + waiting.stageName();
        for (String userId : deciders.users() != null ? deciders.users() : holders(orgId, deciders.permissions())) {
            if (!userId.equals(waiting.requesterId())) {
                send(orgId, userId, "approval.pending:", requestId, waiting, "Approval needed: " + document,
                        "A " + document + " is awaiting your approval (step " + waiting.stepOrder() + name + ").");
            }
        }
    }

    private void send(String orgId, String userId, String dedupePrefix, String requestId, Waiting waiting, String title,
            String body) {
        String dedupeKey = dedupePrefix + requestId + ":" + waiting.stepOrder() + ":" + userId;
        if (alreadyNotified(orgId, dedupeKey)) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("dedupeKey", dedupeKey);
        payload.put("requestId", requestId);
        payload.put("stepOrder", waiting.stepOrder());
        payload.put("href", "/approvals?request=" + requestId);
        notifications.send(new NotificationsService.SendInput(orgId, userId, "in_app", "approval", title, body,
                payload));
    }

    /** Active users with a role that grants any of the permissions. */
    private List<String> holders(String orgId, List<String> permissions) {
        return jdbc.sql("""
                        SELECT u.id FROM "User" u WHERE u."organizationId" = :org AND u."isActive" = true
                          AND u."deletedAt" IS NULL AND EXISTS (
                          SELECT 1 FROM "_UserRoles" ur JOIN "Role" r ON r.id = ur."A"
                          WHERE ur."B" = u.id AND r.permissions && CAST(:perms AS text[]))""")
                .param("org", orgId)
                .param("perms", "{" + String.join(",", permissions.stream()
                        .map(s -> "\"" + s.replace("\"", "\\\"") + "\"").toList()) + "}")
                .query(String.class)
                .list();
    }

    void onDecided(JsonNode p) {
        String orgId = p.path("organizationId").asString("");
        String requestId = p.path("requestId").asString("");
        String status = p.path("status").asString("");
        String entityType = p.path("entityType").asString("");
        try {
            String createdById = jdbc.sql("SELECT \"createdById\" FROM \"ApprovalRequest\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(requestId, orgId)
                    .query((rs, n) -> new String[] {rs.getString(1)})
                    .optional()
                    .map(a -> a[0])
                    .orElse(null);
            if (createdById == null) {
                return;
            }
            String dedupeKey = "approval.decided:" + requestId + ":" + status;
            if (alreadyNotified(orgId, dedupeKey)) {
                return;
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("dedupeKey", dedupeKey);
            payload.put("requestId", requestId);
            payload.put("href", "/approvals?request=" + requestId);
            notifications.send(new NotificationsService.SendInput(orgId, createdById, "in_app", "approval",
                    "Approval " + status + ": " + humanize(entityType),
                    "Your " + humanize(entityType) + " request was " + status + ".", payload));
        } catch (RuntimeException err) {
            log.warn("onDecided failed for {}: {}", requestId, err.toString());
        }
    }

    private boolean alreadyNotified(String orgId, String dedupeKey) {
        return jdbc.sql("SELECT count(*) FROM \"Notification\" WHERE \"organizationId\" = ? AND payload->>'dedupeKey' = ?")
                .params(orgId, dedupeKey)
                .query(Long.class)
                .single() > 0;
    }

    private static String humanize(String entityType) {
        return entityType.replace("_", " ");
    }
}
