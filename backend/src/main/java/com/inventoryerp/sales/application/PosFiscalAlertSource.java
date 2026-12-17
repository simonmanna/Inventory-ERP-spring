package com.inventoryerp.sales.application;

import com.inventoryerp.alerts.spi.AlertItem;
import com.inventoryerp.alerts.spi.AlertScan;
import com.inventoryerp.alerts.spi.AlertSource;
import com.inventoryerp.alerts.spi.AlertTypes;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@code pos_fiscal_failed} (POS readiness W3): the POS fiscal queue ({@code FiscalDocument}, owner kind {@code pos}).
 * One alert for the operations that failed (critical: those receipts carry no fiscal number) and one for those still
 * unanswered after the threshold hours (warning). An organization without a fiscal provider has no rows and no alert.
 */
@Component
public class PosFiscalAlertSource implements AlertSource {

    private final JdbcClient jdbc;

    public PosFiscalAlertSource(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String alertType() {
        return AlertTypes.POS_FISCAL_FAILED;
    }

    @Override
    @Transactional(readOnly = true)
    public List<AlertItem> collect(AlertScan scan) {
        long minutes = scan.threshold() == null ? 60 : scan.threshold().multiply(BigDecimal.valueOf(60)).longValue();
        Instant since = Instant.now().minus(Duration.ofMinutes(Math.max(0, minutes)));
        Map<String, Object> r = SqlRows.one(jdbc.sql("SELECT count(*) FILTER (WHERE status = 'failed') AS failed,"
                + " count(*) FILTER (WHERE status <> 'failed' AND \"createdAt\" <= ?) AS stuck FROM \"FiscalDocument\""
                + " WHERE \"organizationId\" = ? AND \"ownerKind\" = 'pos'"
                + " AND status IN ('failed', 'pending', 'unknown', 'sent', 'review')")
                .params(SqlRows.ts(since), scan.organizationId()));
        long failed = r == null || r.get("failed") == null ? 0 : ((Number) r.get("failed")).longValue();
        long stuck = r == null || r.get("stuck") == null ? 0 : ((Number) r.get("stuck")).longValue();
        List<AlertItem> out = new ArrayList<>();
        if (failed > 0) {
            out.add(new AlertItem("fiscal:failed", AlertItem.CRITICAL,
                    (failed == 1 ? "1 POS fiscal operation" : failed + " POS fiscal operations") + " failed",
                    "Those receipts have no fiscal number. Open the fiscal queue and retry them, or resolve them by hand.",
                    "/pos/fiscal-queue", Obj.of("failed", failed)));
        }
        if (stuck > 0) {
            out.add(new AlertItem("fiscal:stuck", AlertItem.WARNING,
                    (stuck == 1 ? "1 POS fiscal operation is" : stuck + " POS fiscal operations are")
                            + " still unanswered",
                    "The tax authority has not answered. Check the connection to the fiscal provider, then open the"
                            + " fiscal queue.", "/pos/fiscal-queue", Obj.of("stuck", stuck)));
        }
        return out;
    }
}
