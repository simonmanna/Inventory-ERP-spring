package com.inventoryerp.decision.application;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * DC-RET-1: keeps the Decision Center's stored inputs from growing without end. In the current company it removes
 * archived scenarios that were never final and have not changed for the retention period (their versions and runs go
 * with them), then baselines older than the retention period that are not pinned and that no scenario or run refers
 * to. Final scenarios, their runs and their baselines are kept. DC-RET-2: forecast runs superseded by a newer run of the
 * same series and first month are removed after {@link #SUPERSEDED_DAYS} days (one run per series and month stays, for
 * the forecast-against-actual record), and finished jobs after the retention period. DC-RET-3: scoring jobs (with
 * their demand, customer and insight rows) after {@link #SUPERSEDED_DAYS} days, except the newest finished one; health
 * scorecards outlive their job, one per month (the newest) after {@link #SUPERSEDED_DAYS} days.
 */
@Service
public class DcRetentionService {

    /** Days a superseded forecast run is kept (DC-RET-2). */
    public static final int SUPERSEDED_DAYS = 7;

    private final DcDb db;
    private final DcSettingsService settings;
    private final DcAudit audit;

    DcRetentionService(DcDb db, DcSettingsService settings, DcAudit audit) {
        this.db = db;
        this.settings = settings;
        this.audit = audit;
    }

    /** Purges the current company; returns what was removed. */
    @Transactional
    public Map<String, Integer> purge() {
        int days = settings.get().retentionDays();
        String org = DcDb.org();
        int scenarios = db.update("DELETE FROM \"DcScenario\" WHERE \"organizationId\" = ? AND status = 'archived'"
                + " AND \"finalizedAt\" IS NULL AND \"updatedAt\" < CURRENT_TIMESTAMP - make_interval(days => ?)",
                org, days);
        int baselines = db.update("DELETE FROM \"DcBaselineSnapshot\" b WHERE b.\"organizationId\" = ? AND NOT b.pinned"
                + " AND b.\"createdAt\" < CURRENT_TIMESTAMP - make_interval(days => ?)"
                + " AND NOT EXISTS (SELECT 1 FROM \"DcScenario\" s WHERE s.\"baselineId\" = b.id)"
                + " AND NOT EXISTS (SELECT 1 FROM \"DcScenarioRun\" r WHERE r.\"baselineId\" = b.id)", org, days);
        int forecasts = db.update("DELETE FROM \"DcForecastRun\" r WHERE r.\"organizationId\" = ? AND r.\"createdAt\" <"
                + " CURRENT_TIMESTAMP - make_interval(days => ?) AND EXISTS (SELECT 1 FROM \"DcForecastRun\" n WHERE"
                + " n.\"organizationId\" = r.\"organizationId\" AND n.\"seriesKey\" = r.\"seriesKey\" AND n.\"firstMonth\" ="
                + " r.\"firstMonth\" AND (n.\"createdAt\", n.id) > (r.\"createdAt\", r.id))", org, SUPERSEDED_DAYS);
        // the newest finished scoring job is what the demand and customer screens show: never removed
        String keep = "(SELECT id FROM \"DcJob\" WHERE \"organizationId\" = ? AND kind = 'scores' AND status = 'done'"
                + " ORDER BY \"finishedAt\" DESC, id DESC LIMIT 1)";
        int scores = db.update("DELETE FROM \"DcJob\" WHERE \"organizationId\" = ? AND kind = 'scores' AND status IN"
                + " ('done', 'failed') AND \"createdAt\" < CURRENT_TIMESTAMP - make_interval(days => ?) AND id IS DISTINCT"
                + " FROM " + keep, org, SUPERSEDED_DAYS, org);
        int jobs = scores + db.update("DELETE FROM \"DcJob\" WHERE \"organizationId\" = ? AND status IN ('done',"
                + " 'failed') AND \"createdAt\" < CURRENT_TIMESTAMP - make_interval(days => ?) AND id IS DISTINCT FROM "
                + keep, org, days, org);
        int health = db.update("DELETE FROM \"DcHealthScore\" h WHERE h.\"organizationId\" = ? AND h.\"asOf\" <"
                + " CURRENT_DATE - ? AND EXISTS (SELECT 1 FROM \"DcHealthScore\" n WHERE n.\"organizationId\" ="
                + " h.\"organizationId\" AND n.month = h.month AND (n.\"asOf\", n.id) > (h.\"asOf\", h.id))", org,
                SUPERSEDED_DAYS);
        // DC-RET-4: advice no run has produced for the retention period goes, unless a decision was registered from it
        int recommendations = db.update("DELETE FROM \"DcRecommendation\" WHERE \"organizationId\" = ? AND NOT active"
                + " AND status <> 'registered' AND \"updatedAt\" < CURRENT_TIMESTAMP - make_interval(days => ?)", org,
                days);
        Map<String, Integer> out = new LinkedHashMap<>();
        out.put("scenarios", scenarios);
        out.put("baselines", baselines);
        out.put("forecasts", forecasts);
        out.put("jobs", jobs);
        out.put("health", health);
        out.put("recommendations", recommendations);
        if (scenarios + baselines + forecasts + jobs + health + recommendations > 0) {
            audit.record("retention", org, "purge", new LinkedHashMap<>(out));
        }
        return out;
    }
}
