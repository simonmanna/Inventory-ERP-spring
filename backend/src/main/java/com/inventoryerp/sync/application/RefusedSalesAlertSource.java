package com.inventoryerp.sync.application;

import com.inventoryerp.accounting.application.CashSessionService;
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
import java.util.ArrayList;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@code pos_sales_refused}: money operations of a till (sales, refunds, payments, expenses, drawer movements) that the
 * server refused and that are still open. The goods and the money changed hands, the books do not know it.
 */
@Component
public class RefusedSalesAlertSource implements AlertSource {

    private final JdbcClient jdbc;

    public RefusedSalesAlertSource(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String alertType() {
        return AlertTypes.POS_SALES_REFUSED;
    }

    @Override
    @Transactional(readOnly = true)
    public List<AlertItem> collect(AlertScan scan) {
        long minutes = scan.threshold() == null ? 0 : scan.threshold().multiply(BigDecimal.valueOf(60)).longValue();
        List<String> types = CashSessionService.SYNC_MONEY_OP_TYPES;
        List<Object> params = new ArrayList<>(List.of(scan.organizationId(),
                SqlRows.ts(Instant.now().minus(Duration.ofMinutes(Math.max(0, minutes))))));
        params.addAll(types);
        long open = jdbc.sql("SELECT count(*) FROM \"SyncOpDeadLetter\" WHERE \"organizationId\" = ? AND status IN"
                + " ('open', 'investigating') AND \"createdAt\" <= ? AND \"opType\" IN ("
                + String.join(", ", java.util.Collections.nCopies(types.size(), "?")) + ")").params(params)
                .query(Long.class).single();
        return open == 0 ? List.of() : List.of(new AlertItem("sales:refused", AlertItem.CRITICAL,
                open == 1 ? "1 operation of a till was refused" : open + " operations of the tills were refused",
                "They were made without a connection and are not in the books. Book each one into an open shift, or record"
                        + " what happened to it.", "/settings/devices/rejected", Obj.of("open", open)));
    }
}
