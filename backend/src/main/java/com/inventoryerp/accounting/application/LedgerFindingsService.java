package com.inventoryerp.accounting.application;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Wave C (C3, accounting readiness 2026-12-03): the ledger integrity findings the nightly {@link LedgerIntegrityMonitor}
 * keeps, for the Ledger integrity screen, and the resolution of posting-key conflicts (I13), which before could only be
 * cleared with SQL. Nothing here corrects the ledger: a finding resolves itself on the next run once its check passes.
 */
@Service
public class LedgerFindingsService {

    private final JdbcClient jdbc;
    private final AuditService audit;

    public LedgerFindingsService(JdbcClient jdbc, AuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    /** Open findings first, then those resolved in the last 30 days; newest first. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> findings() {
        return SqlRows.list(jdbc.sql("SELECT id, \"checkKey\", status, failures, invariant, sample, \"firstSeenAt\","
                + " \"lastSeenAt\", \"resolvedAt\" FROM \"LedgerIntegrityFinding\" WHERE \"organizationId\" = ? AND"
                + " (status = 'open' OR \"resolvedAt\" >= now() - interval '30 days')"
                + " ORDER BY (status = 'open') DESC, \"lastSeenAt\" DESC LIMIT 200").param(TenantContext.organizationId()));
    }

    /** Unresolved posting-key conflicts (a key replayed with other lines; the second posting was not made). */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> conflicts() {
        return SqlRows.list(jdbc.sql("SELECT c.id, c.\"postingKey\", c.\"journalEntryId\", e.\"entryNumber\","
                + " c.\"sourceType\", c.\"sourceId\", c.\"requestedCurrency\", c.\"pairCount\", c.pairs, c.\"createdBy\","
                + " c.\"createdAt\" FROM \"PostingKeyConflict\" c LEFT JOIN \"JournalEntry\" e ON e.id = c.\"journalEntryId\""
                + " WHERE c.\"organizationId\" = ? AND c.\"resolvedAt\" IS NULL ORDER BY c.\"createdAt\" DESC LIMIT 500")
                .param(TenantContext.organizationId()));
    }

    /**
     * Mark a conflict reviewed: {@code resolution} says what was done (the missing posting made by hand, or why none is
     * needed). Audited. The I13 finding clears on the next integrity run once no conflict is open.
     */
    @Transactional
    public Map<String, Object> resolveConflict(String id, String resolution) {
        String org = TenantContext.organizationId();
        String text = resolution == null ? "" : resolution.trim();
        if (text.isEmpty()) {
            throw ApiException.badRequest("Say how the conflict was resolved");
        }
        Map<String, Object> row = SqlRows.one(jdbc.sql("SELECT * FROM \"PostingKeyConflict\" WHERE id = ? AND"
                + " \"organizationId\" = ? FOR UPDATE").params(id, org));
        if (row == null) {
            throw ApiException.notFound("Posting-key conflict not found");
        }
        if (row.get("resolvedAt") != null) {
            throw ApiException.badRequest("This conflict is already resolved");
        }
        jdbc.sql("UPDATE \"PostingKeyConflict\" SET \"resolvedAt\" = now(), \"resolvedBy\" = ?, resolution = ?"
                + " WHERE id = ?").params(TenantContext.userId(), text, id).update();
        audit.recordInTx(AuditInput.of("PostingKeyConflict", id, "update", null, Obj.of("action", "resolve",
                "postingKey", row.get("postingKey"), "resolution", text)));
        return SqlRows.one(jdbc.sql("SELECT * FROM \"PostingKeyConflict\" WHERE id = ?").param(id));
    }
}
