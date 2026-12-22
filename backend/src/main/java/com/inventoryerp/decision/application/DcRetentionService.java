package com.inventoryerp.decision.application;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * DC-RET-1: keeps the Decision Center's stored inputs from growing without end. In the current company it removes
 * archived scenarios that were never final and have not changed for the retention period (their versions and runs go
 * with them), then baselines older than the retention period that are not pinned and that no scenario or run refers
 * to. Final scenarios, their runs and their baselines are kept.
 */
@Service
public class DcRetentionService {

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
        Map<String, Integer> out = new LinkedHashMap<>();
        out.put("scenarios", scenarios);
        out.put("baselines", baselines);
        if (scenarios + baselines > 0) {
            audit.record("retention", org, "purge", new LinkedHashMap<>(out));
        }
        return out;
    }
}
