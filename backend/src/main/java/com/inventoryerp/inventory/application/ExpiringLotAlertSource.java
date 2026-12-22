package com.inventoryerp.inventory.application;

import com.inventoryerp.alerts.spi.AlertItem;
import com.inventoryerp.alerts.spi.AlertScan;
import com.inventoryerp.alerts.spi.AlertSource;
import com.inventoryerp.alerts.spi.AlertTypes;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.settings.SettingResolverService.SettingContext;
import com.inventoryerp.kernel.settings.SettingResolverService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * IIP E2 (not in Nest): active lots with stock on hand that expire within the lead days, or have expired. The lead days
 * are the alert rule's threshold when the organization set one, else the {@code inventory.expiryAlertDays} setting
 * (default 30). One alert per lot and state (expiring, then expired) per period; the engine dedupes.
 */
@Component
public class ExpiringLotAlertSource implements AlertSource {

    static final String SETTING = "inventory.expiryAlertDays";
    private static final String LINK = "/inventory/reports/expiring";

    private final JdbcClient jdbc;
    private final SettingResolverService settings;

    public ExpiringLotAlertSource(JdbcClient jdbc, SettingResolverService settings) {
        this.jdbc = jdbc;
        this.settings = settings;
    }

    @Override
    public String alertType() {
        return AlertTypes.EXPIRING_LOT;
    }

    private int leadDays(AlertScan scan) {
        if (scan.threshold() != null) {
            return Math.max(0, scan.threshold().intValue());
        }
        Number configured = settings.resolveNumber(SETTING, SettingContext.EMPTY);
        return configured == null ? 30 : Math.max(0, configured.intValue());
    }

    private static String plain(BigDecimal v) {
        return v.signum() == 0 ? "0" : v.stripTrailingZeros().toPlainString();
    }

    @Override
    @Transactional(readOnly = true)
    public List<AlertItem> collect(AlertScan scan) {
        int days = leadDays(scan);
        java.sql.Timestamp until = java.sql.Timestamp.from(scan.asOf().plusDays(days + 1L)
                .atStartOfDay(com.inventoryerp.kernel.common.BusinessZone.get()).toInstant());
        List<AlertItem> out = new ArrayList<>();
        for (Map<String, Object> b : SqlRows.list(jdbc.sql("SELECT b.id, b.\"batchNumber\", b.\"expiryDate\","
                + " b.quantity, p.code, p.name, l.name AS location FROM \"InventoryBatch\" b JOIN \"Product\" p ON p.id ="
                + " b.\"productId\" JOIN \"InventoryLocation\" l ON l.id = b.\"locationId\" WHERE b.\"organizationId\" = ?"
                + " AND b.\"isActive\" = true AND b.quantity > 0 AND b.\"expiryDate\" IS NOT NULL AND b.\"expiryDate\""
                + " < ? AND p.\"deletedAt\" IS NULL ORDER BY b.\"expiryDate\", p.code LIMIT 500")
                .params(scan.organizationId(), until))) {
            LocalDate expires = toDate(b.get("expiryDate"));
            boolean expired = expires.isBefore(scan.asOf());
            BigDecimal qty = SqlRows.dec(b, "quantity");
            out.add(new AlertItem("lot:" + b.get("id") + (expired ? ":expired" : ":expiring"),
                    expired ? AlertItem.CRITICAL : AlertItem.WARNING,
                    b.get("code") + " " + b.get("name") + " lot " + b.get("batchNumber") + " at " + b.get("location")
                            + (expired ? " expired on " : " expires on ") + expires,
                    plain(qty) + " on hand. " + (expired ? "Write it off or move it to quarantine."
                            : "Sell or use it first, or plan a markdown."),
                    LINK, Obj.of("batchNumber", b.get("batchNumber"), "expiryDate", expires.toString(), "quantity",
                            qty, "leadDays", days)));
        }
        return out;
    }

    private static LocalDate toDate(Object v) {
        if (v instanceof LocalDate d) {
            return d;
        }
        if (v instanceof java.sql.Date d) {
            return d.toLocalDate();
        }
        if (v instanceof java.sql.Timestamp t) {
            return t.toInstant().atZone(com.inventoryerp.kernel.common.BusinessZone.get()).toLocalDate();
        }
        if (v instanceof java.time.Instant i) {
            return i.atZone(com.inventoryerp.kernel.common.BusinessZone.get()).toLocalDate();
        }
        if (v instanceof java.time.OffsetDateTime o) {
            return o.atZoneSameInstant(com.inventoryerp.kernel.common.BusinessZone.get()).toLocalDate();
        }
        return BusinessZone.date(String.valueOf(v));
    }
}
