package com.inventoryerp.lossprevention.application;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.lossprevention.application.LpCommands.ReportQuery;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * How well each rule's cases turned out (AI-1, ADR-S102 §7). Precision counts adjudicated cases only:
 * confirmed ÷ (confirmed + false alarm). Explained and inconclusive cases, and cases nobody has reviewed yet, are shown
 * apart and never enter it. A rule with enough adjudicated cases and low precision gets an advisory note; nothing is
 * ever changed automatically.
 */
@Service
public class LpRulePerformanceService {

    /** Below this many adjudicated cases precision is shown but no advice is given. */
    public static final int MIN_ADJUDICATED = 10;
    public static final BigDecimal NOISY_BELOW = new BigDecimal("0.30");

    private final JdbcClient jdbc;
    private final LpScope scope;

    public LpRulePerformanceService(JdbcClient jdbc, LpScope scope) {
        this.jdbc = jdbc;
        this.scope = scope;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> performance(ReportQuery q) {
        LpReportService.Period p = LpReportService.period(q);
        scope.assertBranch(q.branchId());
        List<Object> params = new ArrayList<>();
        String w = scope.where("c", params) + " AND c.\"businessDate\" BETWEEN ? AND ?";
        params.add(java.sql.Date.valueOf(p.from()));
        params.add(java.sql.Date.valueOf(p.to()));
        if (LpScope.has(q.branchId())) {
            w += " AND c.\"branchId\" = ?";
            params.add(q.branchId());
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT c.\"ruleCode\", count(*) AS total,"
                + " count(*) FILTER (WHERE c.outcome = 'confirmed_variance') AS confirmed,"
                + " count(*) FILTER (WHERE c.outcome = 'false_alarm') AS \"falseAlarm\","
                + " count(*) FILTER (WHERE c.outcome = 'explained') AS explained,"
                + " count(*) FILTER (WHERE c.outcome = 'inconclusive') AS inconclusive,"
                + " count(*) FILTER (WHERE c.state <> 'closed') AS open,"
                + " count(*) FILTER (WHERE c.state <> 'closed' AND c.\"acknowledgedAt\" IS NULL AND c.\"reviewStartedAt\" IS NULL) AS unreviewed"
                + " FROM \"LpCase\" c" + w + " GROUP BY c.\"ruleCode\" ORDER BY c.\"ruleCode\"").params(params))) {
            long confirmed = ((Number) r.get("confirmed")).longValue();
            long falseAlarm = ((Number) r.get("falseAlarm")).longValue();
            long adjudicated = confirmed + falseAlarm;
            BigDecimal precision = adjudicated == 0 ? null : BigDecimal.valueOf(confirmed)
                    .divide(BigDecimal.valueOf(adjudicated), 4, RoundingMode.HALF_UP);
            String code = (String) r.get("ruleCode");
            LpRuleCatalog.Definition def = LpRuleCatalog.definition(code);
            boolean noisy = precision != null && adjudicated >= MIN_ADJUDICATED && precision.compareTo(NOISY_BELOW) < 0;
            rows.add(Obj.of("ruleCode", code, "title", def == null ? code : def.title(), "engine",
                    def == null ? null : def.engine(), "total", r.get("total"), "confirmed", confirmed, "falseAlarm",
                    falseAlarm, "explained", r.get("explained"), "inconclusive", r.get("inconclusive"), "open",
                    r.get("open"), "unreviewed", r.get("unreviewed"), "adjudicated", adjudicated, "precision",
                    precision, "noisy", noisy, "advice", noisy ? "Most adjudicated cases of this rule were false"
                            + " alarms. Review its threshold with the owner; nothing changes automatically." : null));
        }
        return Obj.of("from", p.from(), "to", p.to(), "rows", rows, "minAdjudicated", MIN_ADJUDICATED, "note",
                "Precision = confirmed ÷ (confirmed + false alarm), adjudicated cases only. Explained, inconclusive"
                        + " and unreviewed cases are not counted in it.");
    }
}
