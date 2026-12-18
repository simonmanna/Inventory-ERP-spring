package com.inventoryerp.pos.application;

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
 * {@code pos_print_failed} (POS readiness W3): kitchen print jobs that need a person, one alert per printer (or
 * station) and state. {@code failed} is critical (the kitchen has no ticket), {@code uncertain} (may have printed) and
 * a ticket still {@code queued} after the threshold are warnings. The terminal and the kitchen screen already show a
 * banner; this reaches the people who are not looking at either.
 */
@Component
public class PosPrintAlertSource implements AlertSource {

    /** A queued ticket is normal for a moment: it alerts only after this long, whatever the threshold. */
    static final Duration QUEUE_GRACE = Duration.ofMinutes(10);

    private final JdbcClient jdbc;

    public PosPrintAlertSource(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String alertType() {
        return AlertTypes.POS_PRINT_FAILED;
    }

    @Override
    @Transactional(readOnly = true)
    public List<AlertItem> collect(AlertScan scan) {
        long minutes = scan.threshold() == null ? 0 : scan.threshold().multiply(BigDecimal.valueOf(60)).longValue();
        Instant now = Instant.now();
        Instant since = now.minus(Duration.ofMinutes(Math.max(0, minutes)));
        Instant queuedSince = now.minus(Duration.ofMinutes(Math.max(QUEUE_GRACE.toMinutes(), minutes)));
        List<AlertItem> out = new ArrayList<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT coalesce(j.\"printerId\", j.\"stationCode\", '-') AS target,"
                + " coalesce(max(p.name), max(j.\"stationCode\"), 'the printer') AS name, j.status, count(*) AS n,"
                + " max(j.\"lastError\") AS error FROM \"PosPrintJob\" j LEFT JOIN \"PosPrinter\" p ON p.id = j.\"printerId\""
                + " WHERE j.\"organizationId\" = ? AND ((j.status IN ('failed', 'uncertain') AND j.\"updatedAt\" <= ?)"
                + " OR (j.status = 'queued' AND j.\"createdAt\" <= ?)) GROUP BY 1, j.status ORDER BY 2, j.status")
                .params(scan.organizationId(), SqlRows.ts(since), SqlRows.ts(queuedSince)))) {
            String status = (String) r.get("status");
            long n = ((Number) r.get("n")).longValue();
            String tickets = n == 1 ? "1 kitchen ticket" : n + " kitchen tickets";
            String title = switch (status) {
                case "failed" -> tickets + " failed to print on " + r.get("name");
                case "uncertain" -> tickets + " may not have printed on " + r.get("name");
                default -> tickets + " still waiting for " + r.get("name");
            };
            String body = switch (status) {
                case "failed" -> "The kitchen has no ticket. Open the terminal or the kitchen screen and retry, or reprint"
                        + " as a copy." + (r.get("error") == null ? "" : " Last error: " + r.get("error"));
                case "uncertain" -> "Check with the kitchen, then mark the ticket as printed or reprint it as a copy.";
                default -> "The printer or its relay device is not taking jobs. Check that it is on and connected, or"
                        + " point the station at another printer.";
            };
            out.add(new AlertItem("print:" + r.get("target") + ":" + status,
                    "failed".equals(status) ? AlertItem.CRITICAL : AlertItem.WARNING, title, body, "/pos/kds",
                    Obj.of("target", r.get("target"), "status", status, "jobs", n)));
        }
        return out;
    }
}
