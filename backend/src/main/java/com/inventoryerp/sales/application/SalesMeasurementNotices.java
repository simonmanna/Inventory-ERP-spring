package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;
import static com.inventoryerp.sales.application.SalesDb.user;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.notifications.NotificationsService;
import com.inventoryerp.kernel.security.Permissions;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/**
 * Tells the people of a site measurement what happened to it (ADR-S111, step 3): in the app, never the person who did it,
 * and never with a price or a quotation number. The field app works its own notices out from the list of jobs.
 */
@Component
class SalesMeasurementNotices {

    static final String CATEGORY = "sales_measurement";

    private final SalesAlerts alerts;
    private final NotificationsService notifications;

    SalesMeasurementNotices(SalesAlerts alerts, NotificationsService notifications) {
        this.alerts = alerts;
        this.notifications = notifications;
    }

    /** The job was given to {@code technicianId}. */
    void toMeasure(Map<String, Object> s, Object technicianId) {
        tell(technicianId, s, "New job to measure: " + s.get("number"), about(s) + (s.get("plannedDate") == null ? ""
                : " · planned " + s.get("plannedDate").toString().substring(0, 10)));
    }

    /** The measurements can be quoted: a first version, a corrected one, or an answer to a question of sales. */
    void toQuote(Map<String, Object> s, String answer) {
        boolean again = ((Number) s.get("versionNo")).intValue() > 1;
        String title = again ? "Corrected measurements: " + s.get("number") : "Measurements to quote: " + s.get("number");
        if (s.get("salespersonId") != null) {
            tell(s.get("salespersonId"), s, title, answer == null ? about(s) : "Answer: " + answer);
            return;
        }
        // Nobody is named: everyone who quotes hears of it. Some may not see this branch, so no customer is named here.
        notifications.sendToOthersWith(org(), Permissions.SALES__MEASUREMENT_QUOTE, user(), CATEGORY, title,
                "No salesperson is chosen for this job yet.", payload(s));
    }

    /** The job was given to {@code salespersonId} after it had been submitted. */
    void assignedToQuote(Map<String, Object> s, Object salespersonId) {
        tell(salespersonId, s, "Measurements to quote: " + s.get("number"), about(s));
    }

    void sentBack(Map<String, Object> s, String question) {
        tell(s.get("technicianId"), s, "Question about " + s.get("number"), question);
    }

    /** Sales has to wait: what it was about to quote is being measured again. */
    void correcting(Map<String, Object> s, String reason) {
        tell(s.get("salespersonId"), s, "Being corrected: " + s.get("number"), reason);
    }

    void quoted(Map<String, Object> s) {
        tell(s.get("technicianId"), s, "Quoted: " + s.get("number"), about(s));
    }

    private void tell(Object to, Map<String, Object> s, String title, String body) {
        if (to != null && !Objects.equals(to, user())) {
            alerts.send(str(to), CATEGORY, title, body, payload(s));
        }
    }

    private static Map<String, Object> payload(Map<String, Object> s) {
        return Obj.of("entityType", "sales_measurement", "entityId", s.get("id"), "href", "/sales/measurements/" + s.get("id"));
    }

    private static String about(Map<String, Object> s) {
        return Stream.of(s.get("partnerName") == null ? s.get("prospectName") : s.get("partnerName"), s.get("siteName") == null
                ? s.get("siteText") : s.get("siteName")).filter(Objects::nonNull).map(Object::toString).collect(
                        Collectors.joining(" · "));
    }
}
