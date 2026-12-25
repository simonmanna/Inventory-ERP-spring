package com.inventoryerp.decision.application;

import com.inventoryerp.alerts.spi.AlertItem;
import com.inventoryerp.alerts.spi.AlertScan;
import com.inventoryerp.alerts.spi.AlertSource;
import com.inventoryerp.alerts.spi.AlertTypes;
import com.inventoryerp.kernel.modules.ModuleAccess;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** DC-DEC-7: implemented decisions whose review date is today or past, one alert each until reviewed. */
@Component
public class DcReviewDueAlertSource implements AlertSource {

    private final DcDb db;
    private final BaselineService baselines;
    private final ModuleAccess modules;

    DcReviewDueAlertSource(DcDb db, BaselineService baselines, ModuleAccess modules) {
        this.db = db;
        this.baselines = baselines;
        this.modules = modules;
    }

    @Override
    public String alertType() {
        return AlertTypes.DECISION_REVIEW_DUE;
    }

    @Override
    @Transactional(readOnly = true)
    public List<AlertItem> collect(AlertScan scan) {
        if (!modules.allowed("decision")) {
            return List.of();
        }
        List<AlertItem> out = new ArrayList<>();
        for (Map<String, Object> r : db.rows("SELECT id, title, \"reviewDate\" FROM \"DcDecision\" WHERE"
                + " \"organizationId\" = ? AND status = 'implemented' AND \"reviewDate\" <= ? ORDER BY \"reviewDate\","
                + " id LIMIT 100", DcDb.org(), baselines.today())) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("reviewDate", String.valueOf(r.get("reviewDate")));
            out.add(new AlertItem("decision:" + r.get("id"), AlertItem.WARNING, "Decision due for review: " + r.get(
                    "title"), "Compare what it was expected to give with what the books show, and record the outcome.",
                    "/decision/decisions/" + r.get("id"), data));
        }
        return out;
    }
}
