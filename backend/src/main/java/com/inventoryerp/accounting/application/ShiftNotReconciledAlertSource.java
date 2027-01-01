package com.inventoryerp.accounting.application;

import com.inventoryerp.alerts.spi.AlertItem;
import com.inventoryerp.alerts.spi.AlertScan;
import com.inventoryerp.alerts.spi.AlertSource;
import com.inventoryerp.alerts.spi.AlertTypes;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** {@code shift_not_reconciled}: closed shifts that have waited longer than the threshold for somebody to reconcile them. */
@Component
public class ShiftNotReconciledAlertSource implements AlertSource {

    private final JdbcClient jdbc;

    public ShiftNotReconciledAlertSource(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String alertType() {
        return AlertTypes.SHIFT_NOT_RECONCILED;
    }

    @Override
    @Transactional(readOnly = true)
    public List<AlertItem> collect(AlertScan scan) {
        long minutes = scan.threshold() == null ? 0 : scan.threshold().multiply(BigDecimal.valueOf(60)).longValue();
        long waiting = jdbc.sql("SELECT count(*) FROM \"CashSession\" WHERE \"organizationId\" = ?"
                + " AND status::text = 'closed' AND \"closedAt\" <= ?").params(scan.organizationId(),
                        SqlRows.ts(Instant.now().minus(Duration.ofMinutes(Math.max(0, minutes))))).query(Long.class).single();
        return waiting == 0 ? List.of() : List.of(new AlertItem("shifts:unreconciled", AlertItem.WARNING,
                waiting == 1 ? "1 closed shift is not reconciled" : waiting + " closed shifts are not reconciled",
                "Check the count of each shift against what it should hold, then reconcile it.", "/pos/cash-registers",
                Obj.of("waiting", waiting)));
    }
}
