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

/**
 * DC-INS-9: the early warnings of the latest scoring job (cash below the minimum, budget overrun, stock-out of A/B
 * products, credit limit breach) as alerts, one per warning; the subject key repeats until the warning goes away.
 */
@Component
public class DcWarningAlertSource implements AlertSource {

    private final DcDb db;
    private final DcJobs jobs;
    private final ModuleAccess modules;

    DcWarningAlertSource(DcDb db, DcJobs jobs, ModuleAccess modules) {
        this.db = db;
        this.jobs = jobs;
        this.modules = modules;
    }

    @Override
    public String alertType() {
        return AlertTypes.DECISION_WARNING;
    }

    @Override
    @Transactional(readOnly = true)
    public List<AlertItem> collect(AlertScan scan) {
        if (!modules.allowed("decision")) {
            return List.of();
        }
        DcJobs.Job job = jobs.latestDone(DcIntelligenceService.KIND);
        if (job == null) {
            return List.of();
        }
        List<AlertItem> out = new ArrayList<>();
        for (Map<String, Object> r : db.rows("SELECT rule, severity, \"subjectId\", \"subjectName\", period, value,"
                + " expected, impact FROM \"DcInsight\" WHERE \"jobId\" = ? AND \"organizationId\" = ? AND kind ="
                + " 'warning' ORDER BY CASE severity WHEN 'critical' THEN 0 ELSE 1 END, rule, \"subjectId\"", job.id(),
                DcDb.org())) {
            String rule = (String) r.get("rule");
            String name = DcDb.str(r.get("subjectName"));
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("rule", rule);
            data.put("period", r.get("period"));
            data.put("value", r.get("value"));
            data.put("expected", r.get("expected"));
            data.put("impact", r.get("impact"));
            String[] text = text(rule, name, DcDb.str(r.get("period")));
            out.add(new AlertItem(rule + ":" + r.get("subjectId"), "critical".equals(r.get("severity"))
                    ? AlertItem.CRITICAL : AlertItem.WARNING, text[0], text[1], text[2], data));
        }
        return out;
    }

    static String[] text(String rule, String name, String period) {
        return switch (rule) {
            case "CASH_BELOW_MINIMUM" -> new String[] {"Cash may fall below the minimum" + (period == null
                    || "now".equals(period) ? "" : " in " + period), "Cash and bank are, or are forecast to be, under"
                            + " the minimum cash set in the Decision Center.", "/decision/insights"};
            case "BUDGET_OVERRUN" -> new String[] {"Expenses heading over budget: " + name, "At this month's pace,"
                    + " expenses will be more than 5 % over the budget.", "/decision/insights"};
            case "STOCKOUT_RISK" -> new String[] {"May run out before a delivery: " + name, "At the pace of the last"
                    + " 90 days, stock runs out before a new order could arrive.", "/decision/demand"};
            case "CREDIT_LIMIT_BREACH" -> new String[] {"May pass the credit limit: " + name, "If this customer buys"
                    + " and pays as usual, the amount owed passes the credit limit within 30 days.",
                "/decision/customers"};
            default -> new String[] {rule, "", "/decision/insights"};
        };
    }
}
