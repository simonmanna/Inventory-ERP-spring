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
 * the forecast-against-actual record), and finished jobs after the retention period.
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
        int jobs = db.update("DELETE FROM \"DcJob\" WHERE \"organizationId\" = ? AND status IN ('done', 'failed') AND"
                + " \"createdAt\" < CURRENT_TIMESTAMP - make_interval(days => ?)", org, days);
        Map<String, Integer> out = new LinkedHashMap<>();
        out.put("scenarios", scenarios);
        out.put("baselines", baselines);
        out.put("forecasts", forecasts);
        out.put("jobs", jobs);
        if (scenarios + baselines + forecasts + jobs > 0) {
            audit.record("retention", org, "purge", new LinkedHashMap<>(out));
        }
        return out;
    }
}
