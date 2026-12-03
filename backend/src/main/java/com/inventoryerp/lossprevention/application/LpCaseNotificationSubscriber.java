package com.inventoryerp.lossprevention.application;

import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.notifications.NotificationsService;
import com.inventoryerp.kernel.notifications.NotificationsService.SendInput;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.shared.events.DomainEvents;
import jakarta.annotation.PostConstruct;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * AI-2 (ADR-S102): who is told about a case, and how. Runs after commit from the outbox worker; a failed send is
 * logged and never touches the case (the notification row records the failure; e-mail and SMS fall back silently in
 * development).
 *
 * <ul>
 *   <li>Opened, critical: investigators with the branch in their data scope; in-app and push.</li>
 *   <li>Assigned: the assignee; in-app, push and e-mail.</li>
 *   <li>Escalated: holders of {@code lp:assign} with the branch in scope; in-app, push and e-mail.</li>
 *   <li>SLA breached: the assignee, or else the {@code lp:assign} holders; in-app and push, plus SMS when critical.</li>
 * </ul>
 * Never the person the case is about. Every case event also signals the live stream.
 */
@Component
@ConditionalOnProperty(name = "app.modules.lossprevention", havingValue = "true")
public class LpCaseNotificationSubscriber {

    private static final Logger log = LoggerFactory.getLogger(LpCaseNotificationSubscriber.class);
    static final String CATEGORY = "loss_prevention";
    static final int MAX_RECIPIENTS = 50;

    private final EventBus events;
    private final NotificationsService notifications;
    private final JdbcClient jdbc;
    private final LpLiveStream stream;
    private final LpCaseService cases;

    public LpCaseNotificationSubscriber(EventBus events, NotificationsService notifications, JdbcClient jdbc,
            LpLiveStream stream, LpCaseService cases) {
        this.events = events;
        this.notifications = notifications;
        this.jdbc = jdbc;
        this.stream = stream;
        this.cases = cases;
    }

    @PostConstruct
    void subscribe() {
        events.subscribe(DomainEvents.LP_CASE_OPENED, p -> handle(DomainEvents.LP_CASE_OPENED, p));
        events.subscribe(DomainEvents.LP_CASE_ASSIGNED, p -> handle(DomainEvents.LP_CASE_ASSIGNED, p));
        events.subscribe(DomainEvents.LP_CASE_ESCALATED, p -> handle(DomainEvents.LP_CASE_ESCALATED, p));
        events.subscribe(DomainEvents.LP_CASE_SLA_BREACHED, p -> handle(DomainEvents.LP_CASE_SLA_BREACHED, p));
        events.subscribe(DomainEvents.LP_CASE_ACKNOWLEDGED, p -> signal(p));
        events.subscribe(DomainEvents.LP_CASE_CLOSED, p -> signal(p));
        events.subscribe(DomainEvents.LP_AGENT_HEALTH_CHANGED, p -> signal(p));
    }

    private static String text(JsonNode p, String field) {
        JsonNode v = p == null ? null : p.get(field);
        return v == null || v.isNull() ? null : v.asString();
    }

    void signal(JsonNode p) {
        String org = text(p, "organizationId");
        if (org != null) {
            stream.changed(org);
        }
    }

    void handle(String type, JsonNode p) {
        signal(p);
        String org = text(p, "organizationId");
        String caseId = text(p, "caseId");
        if (org == null || caseId == null) {
            return;
        }
        try {
            TenantContext.run(TenantStore.organization(org), () -> notify(type, org, caseId, p));
        } catch (RuntimeException err) {
            log.warn("loss-prevention notification {} for case {} failed: {}", type, caseId, err.toString());
        }
    }

    /** Users of the org holding {@code permission} whose data scope reaches {@code branchId} (or is unrestricted). */
    List<String> recipients(String org, String permission, String branchId, String exclude) {
        return jdbc.sql("""
                SELECT DISTINCT u.id FROM "User" u JOIN "_UserRoles" ur ON ur."B" = u.id JOIN "Role" r ON r.id = ur."A"
                WHERE u."organizationId" = ? AND u."isActive" AND u."deletedAt" IS NULL AND ? = ANY(r.permissions)
                  AND u.id IS DISTINCT FROM ?
                  AND (? IS NULL OR NOT EXISTS (SELECT 1 FROM "UserDataScope" s WHERE s."organizationId" = u."organizationId"
                         AND s."userId" = u.id)
                       OR EXISTS (SELECT 1 FROM "UserDataScope" s LEFT JOIN "InventoryLocation" l ON l.id = s."locationId"
                         WHERE s."organizationId" = u."organizationId" AND s."userId" = u.id
                           AND coalesce(s."branchId", l."branchId") = ?))
                ORDER BY u.id LIMIT ?""")
                .params(java.util.Arrays.asList(org, permission, exclude, branchId, branchId, MAX_RECIPIENTS))
                .query(String.class).list();
    }

    private void notify(String type, String org, String caseId, JsonNode p) {
        Map<String, Object> c = jdbc.sql("SELECT \"caseNumber\", title, severity, \"branchId\", \"assigneeId\","
                + " \"subjectUserId\", state FROM \"LpCase\" WHERE id = ? AND \"organizationId\" = ?")
                .params(caseId, org).query().listOfRows().stream().findFirst().orElse(null);
        if (c == null) {
            return;
        }
        String number = (String) c.get("caseNumber");
        String branch = c.get("branchId") == null || c.get("branchId").toString().isEmpty() ? null
                : c.get("branchId").toString();
        String subject = (String) c.get("subjectUserId");
        String severity = (String) c.get("severity");
        String link = "/ai-operations?tab=cases&case=" + caseId;
        List<String> to;
        List<String> channels;
        String title;
        switch (type) {
            case DomainEvents.LP_CASE_OPENED -> {
                if (!"critical".equals(severity)) {
                    return;
                }
                to = recipients(org, "lp:investigate", branch, subject);
                channels = List.of("in_app", "push");
                title = "Critical loss-prevention case " + number;
            }
            case DomainEvents.LP_CASE_ASSIGNED -> {
                String assignee = text(p, "assigneeId");
                if (assignee == null || assignee.equals(subject)) {
                    return;
                }
                to = List.of(assignee);
                channels = List.of("in_app", "push", "email");
                title = "Case " + number + " assigned to you";
            }
            case DomainEvents.LP_CASE_ESCALATED -> {
                to = recipients(org, "lp:assign", branch, subject);
                channels = List.of("in_app", "push", "email");
                title = "Case " + number + " escalated";
            }
            case DomainEvents.LP_CASE_SLA_BREACHED -> {
                String assignee = (String) c.get("assigneeId");
                to = assignee != null && !assignee.equals(subject) ? List.of(assignee)
                        : recipients(org, "lp:assign", branch, subject);
                channels = "critical".equals(severity) ? List.of("in_app", "push", "sms") : List.of("in_app", "push");
                title = "Case " + number + " not acknowledged in time";
            }
            default -> {
                return;
            }
        }
        // The body names the rule's title only: never a person, never a conclusion.
        String body = c.get("title") + " (" + severity + "). Open it in AI Operations.";
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("caseId", caseId);
        payload.put("caseNumber", number);
        payload.put("link", link);
        payload.put("event", type);
        int sent = 0;
        for (String user : to) {
            for (String channel : channels) {
                try {
                    notifications.send(new SendInput(org, user, channel, CATEGORY, title, body, payload));
                    if ("in_app".equals(channel)) {
                        sent++;
                    }
                } catch (RuntimeException err) {
                    log.warn("loss-prevention {} notification to user {} for case {} failed: {}", channel, user,
                            number, err.toString());
                }
            }
        }
        if (!to.isEmpty()) {
            cases.notified(caseId, type, to, channels, sent);
        }
    }
}
