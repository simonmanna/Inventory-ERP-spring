package com.inventoryerp.decision.application;

import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Company settings of the Decision Center (DC-SET-1); the row is written on first use with the proposed defaults. */
@Service
public class DcSettingsService {

    /** The settings as the API sends them; decimals are numbers' text, as everywhere in the API. */
    public record Settings(BigDecimal minimumCash, BigDecimal discountRate, int historyMonths, int staleDays,
            int retentionDays) {}

    /** A change; null leaves a field as it is. */
    public record Change(BigDecimal minimumCash, BigDecimal discountRate, Integer historyMonths, Integer staleDays,
            Integer retentionDays) {}

    private final DcDb db;
    private final DcAudit audit;

    DcSettingsService(DcDb db, DcAudit audit) {
        this.db = db;
        this.audit = audit;
    }

    /** The current company's settings; the defaults when none were saved (nothing is written by reading). */
    @Transactional(readOnly = true)
    public Settings get() {
        Map<String, Object> r = db.row("SELECT \"minimumCash\", \"discountRate\", \"historyMonths\", \"staleDays\","
                + " \"retentionDays\" FROM \"DcSetting\" WHERE \"organizationId\" = ?", DcDb.org());
        if (r == null) {
            return new Settings(BigDecimal.ZERO, new BigDecimal("0.15"), 24, 14, 180);
        }
        return new Settings(DcDb.dec(r.get("minimumCash")), DcDb.dec(r.get("discountRate")), ((Number) r.get(
                "historyMonths")).intValue(), ((Number) r.get("staleDays")).intValue(), ((Number) r.get(
                "retentionDays")).intValue());
    }

    @Transactional
    public Settings update(Change c) {
        Settings cur = get();
        Settings next = new Settings(c.minimumCash() != null ? c.minimumCash() : cur.minimumCash(),
                c.discountRate() != null ? c.discountRate() : cur.discountRate(),
                c.historyMonths() != null ? c.historyMonths() : cur.historyMonths(),
                c.staleDays() != null ? c.staleDays() : cur.staleDays(),
                c.retentionDays() != null ? c.retentionDays() : cur.retentionDays());
        if (next.minimumCash().signum() < 0) {
            throw ApiException.badRequest("minimumCash must not be negative");
        }
        if (next.discountRate().signum() < 0 || next.discountRate().compareTo(BigDecimal.ONE) >= 0) {
            throw ApiException.badRequest("discountRate must be at least 0 and below 1");
        }
        if (next.historyMonths() < 12 || next.historyMonths() > 60) {
            throw ApiException.badRequest("historyMonths must be between 12 and 60");
        }
        if (next.staleDays() < 1 || next.staleDays() > 365) {
            throw ApiException.badRequest("staleDays must be between 1 and 365");
        }
        if (next.retentionDays() < 7 || next.retentionDays() > 3650) {
            throw ApiException.badRequest("retentionDays must be between 7 and 3650");
        }
        db.update("INSERT INTO \"DcSetting\" (\"organizationId\", \"minimumCash\", \"discountRate\", \"historyMonths\","
                + " \"staleDays\", \"retentionDays\", \"updatedBy\") VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT"
                + " (\"organizationId\") DO UPDATE SET \"minimumCash\" = EXCLUDED.\"minimumCash\", \"discountRate\" ="
                + " EXCLUDED.\"discountRate\", \"historyMonths\" = EXCLUDED.\"historyMonths\", \"staleDays\" ="
                + " EXCLUDED.\"staleDays\", \"retentionDays\" = EXCLUDED.\"retentionDays\", \"updatedBy\" ="
                + " EXCLUDED.\"updatedBy\", \"updatedAt\" = CURRENT_TIMESTAMP", DcDb.org(), next.minimumCash(),
                next.discountRate(), next.historyMonths(), next.staleDays(), next.retentionDays(), DcDb.user());
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("before", cur);
        detail.put("after", next);
        audit.record("setting", DcDb.org(), "update", detail);
        return next;
    }
}
