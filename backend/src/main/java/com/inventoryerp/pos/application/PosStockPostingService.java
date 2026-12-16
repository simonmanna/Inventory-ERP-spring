package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.NOW;
import static com.inventoryerp.pos.application.PosSql.org;
import static com.inventoryerp.pos.application.PosSql.user;

import com.inventoryerp.accounting.application.InventoryTieOutMonitor;
import com.inventoryerp.inventory.application.InventoryIntegrityService;
import com.inventoryerp.inventory.application.InventoryIntegrityService.IntegrityCheck;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.pos.domain.InventoryException;
import com.inventoryerp.pos.domain.StockPostingJob;
import com.inventoryerp.shared.web.ApiException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Posting Monitor back-office API over {@code StockPostingJob} / {@code InventoryException}, plus the per-shift
 * drain the cash-session close calls (port of {@code billing/stock-posting.service.ts} and
 * {@code StockPostingWorker.drainSession}).
 */
@Service
public class PosStockPostingService {

    private static final Logger log = LoggerFactory.getLogger("StockPostingWorker");

    /** A due job older than this means nothing is draining the queue. */
    private static final long STALLED_QUEUE_MS = 5 * 60_000L;

    private final PosDb db;
    private final AuditService audit;
    private final PosInvoiceService billing;
    private InventoryIntegrityService integrity;
    private KitchenWaste kitchenWaste;

    public PosStockPostingService(PosDb db, AuditService audit, PosInvoiceService billing) {
        this.db = db;
        this.audit = audit;
        this.billing = billing;
    }

    /** W1 review: an open kitchen-waste exception can be retried from the Posting Monitor. */
    @org.springframework.beans.factory.annotation.Autowired
    void setKitchenWaste(KitchenWaste kitchenWaste) {
        this.kitchenWaste = kitchenWaste;
    }

    /** IPR GL-3: resolving an integrity value finding re-runs its check. */
    @org.springframework.beans.factory.annotation.Autowired
    void setIntegrity(InventoryIntegrityService integrity) {
        this.integrity = integrity;
    }

    public List<Map<String, Object>> listJobs(String status) {
        if ("all".equals(status)) {
            return db.list(StockPostingJob.class, "\"organizationId\" = ? ORDER BY \"createdAt\" DESC LIMIT 200", org());
        }
        return db.list(StockPostingJob.class,
                "\"organizationId\" = ? AND status = ? ORDER BY \"createdAt\" DESC LIMIT 200", org(), status);
    }

    public List<Map<String, Object>> listExceptions(String status) {
        if ("all".equals(status)) {
            return db.list(InventoryException.class, "\"organizationId\" = ? ORDER BY \"createdAt\" DESC LIMIT 200",
                    org());
        }
        return db.list(InventoryException.class,
                "\"organizationId\" = ? AND status = ? ORDER BY \"createdAt\" DESC LIMIT 200", org(), status);
    }

    /** Queue depth plus a liveness verdict ({@code stalled} = due jobs nobody drains). */
    public Map<String, Object> counts() {
        String orgId = org();
        long now = System.currentTimeMillis();
        Timestamp staleAfter = Timestamp.from(Instant.ofEpochMilli(now - STALLED_QUEUE_MS));
        long pending = db.count(StockPostingJob.class, "\"organizationId\" = ? AND status = 'pending'", orgId);
        long processing = db.count(StockPostingJob.class, "\"organizationId\" = ? AND status = 'processing'", orgId);
        long failed = db.count(StockPostingJob.class, "\"organizationId\" = ? AND status = 'failed'", orgId);
        long doneWithReview = db.count(StockPostingJob.class,
                "\"organizationId\" = ? AND status = 'done' AND \"lastError\" IS NOT NULL", orgId);
        long openExceptions = db.count(InventoryException.class, "\"organizationId\" = ? AND status = 'open'", orgId);
        long overdue = db.count(StockPostingJob.class, "\"organizationId\" = ? AND status IN ('pending', 'processing')"
                + " AND \"nextRetryAt\" < ?", orgId, staleAfter);
        Map<String, Object> oldest = db.first(StockPostingJob.class,
                "\"organizationId\" = ? AND status IN ('pending', 'processing') ORDER BY \"createdAt\" ASC", orgId);

        Map<String, Object> jobs = new LinkedHashMap<>();
        jobs.put("pending", pending);
        jobs.put("processing", processing);
        jobs.put("failed", failed);
        jobs.put("doneWithReview", doneWithReview);
        jobs.put("overdue", overdue);
        jobs.put("oldestPendingAgeMs", oldest == null ? 0 : now - ((Instant) oldest.get("createdAt")).toEpochMilli());
        jobs.put("oldestPendingInvoice", oldest == null ? null : oldest.get("invoiceNumber"));
        // Post-parity: a checkout commits Order, Invoice and Payment in separate transactions (as in Nest). A sale whose
        // payment step failed leaves a billed, unpaid, non-credit invoice; surface it so the pending-sale recovery or a
        // refund resolves it instead of it sitting in AR unnoticed.
        Map<String, Object> unpaid = SqlRows.one(db.jdbc().sql("""
                SELECT count(*) AS n, min(i."invoiceNumber") FILTER (WHERE i."createdAt" = m.oldest) AS oldest
                  FROM "Invoice" i
                  CROSS JOIN (SELECT min("createdAt") AS oldest FROM "Invoice" WHERE "organizationId" = ? AND "orderId" IS NOT NULL
                                 AND "settlementStatus"::text = 'unsettled' AND "paymentMode"::text IS DISTINCT FROM 'credit'
                                 AND status::text NOT IN ('cancelled', 'refunded')
                                 AND "createdAt" < now() - interval '5 minutes') m
                 WHERE i."organizationId" = ? AND i."orderId" IS NOT NULL AND i."settlementStatus"::text = 'unsettled'
                   AND i."paymentMode"::text IS DISTINCT FROM 'credit' AND i.status::text NOT IN ('cancelled', 'refunded')
                   AND i."createdAt" < now() - interval '5 minutes'""").params(orgId, orgId));
        long unpaidSales = unpaid == null ? 0 : ((Number) unpaid.get("n")).longValue();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jobs", jobs);
        out.put("exceptions", Obj.of("open", openExceptions));
        out.put("unpaidSales", Obj.of("count", unpaidSales, "oldestInvoice", unpaid == null ? null : unpaid.get("oldest")));
        // POS readiness W2 (2026-12-14): product lines of posted sales that issued less stock than they sold
        // (InventoryIntegrityService.POS_SOLD_NOT_ISSUED) — revenue that kept no cost.
        long soldNotIssued = integrity == null ? 0 : integrity.posSoldNotIssued().failures();
        out.put("soldNotIssued", Obj.of("count", soldNotIssued));
        out.put("stalled", overdue > 0);
        out.put("health", failed > 0 || overdue > 0 ? "degraded"
                : openExceptions > 0 || unpaidSales > 0 || soldNotIssued > 0 ? "attention" : "ok");
        return out;
    }

    /**
     * Re-queue a job. A FAILED job restarts with a fresh attempt budget; a PENDING job (waiting for its next attempt)
     * is brought forward to the next drain. Either way {@code postedLineKeys} is kept, so a line that already posted
     * is never issued again (ADR-S072, deviation: Nest retried failed jobs only).
     * <p>Review R3: the change is a compare-and-set on the status (and, for a pending job, on it being unclaimed) that
     * was read, so a job a runner claimed, or completed, in between is never re-opened or restarted.
     */
    public Map<String, Object> retryJob(String id) {
        Map<String, Object> job = db.first(StockPostingJob.class, "id = ? AND \"organizationId\" = ?", id, org());
        if (job == null) {
            throw ApiException.notFound("Stock posting job not found");
        }
        Object status = job.get("status");
        boolean failed = "failed".equals(status);
        if (!failed && !"pending".equals(status)) {
            throw ApiException.badRequest("Only failed or pending jobs can be retried (this one is " + status + ")");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", "pending");
        data.put("attempts", 0);
        data.put("nextRetryAt", PosDb.raw(NOW));
        if (failed) {
            data.put("lastError", null);
        }
        int changed = db.updateMany(StockPostingJob.class, data, "id = ? AND \"organizationId\" = ? AND status = ?"
                + " AND \"claimToken\" IS NULL", id, org(), status);
        if (changed == 0) {
            Object now = db.jdbc().sql("SELECT status::text FROM \"StockPostingJob\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(id, org()).query(String.class).optional().orElse(null);
            throw ApiException.conflict("Stock posting job changed while retrying (now " + now
                    + "); refresh and try again");
        }
        Map<String, Object> updated = db.first(StockPostingJob.class, "id = ? AND \"organizationId\" = ?", id, org());
        audit.record(AuditInput.of("StockPostingJob", id, "update", null,
                Obj.of("retried", true, "from", status, "invoiceNumber", job.get("invoiceNumber"))));
        return Obj.of("id", updated.get("id"), "status", updated.get("status"));
    }

    /**
     * Abandon a FAILED job that can never post (review 2026-11-17, ACR-17; deviation: Nest had no way out). Its
     * exceptions were the only other exit, and resolving them left the job failed — which blocks the period close
     * forever. The note records how the sale's stock and cost of sales were corrected instead (a manual adjustment,
     * usually). The job keeps its error and history and is never claimed again; its open exceptions are discarded with
     * the same note. Compare-and-set on {@code failed}, as {@link #retryJob}.
     */
    @Transactional
    public Map<String, Object> abandonJob(String id, String note) {
        if (note == null || note.trim().length() < 10) {
            throw ApiException.badRequest("A note of at least 10 characters is required — record how the sale's stock"
                    + " and cost of sales were corrected");
        }
        Map<String, Object> job = db.first(StockPostingJob.class, "id = ? AND \"organizationId\" = ?", id, org());
        if (job == null) {
            throw ApiException.notFound("Stock posting job not found");
        }
        if (!"failed".equals(job.get("status"))) {
            throw ApiException.badRequest("Only failed jobs can be abandoned (this one is " + job.get("status") + ")");
        }
        String text = note.trim();
        int changed = db.jdbc().sql("UPDATE \"StockPostingJob\" SET status = 'abandoned', \"processedAt\" = " + NOW
                + " WHERE id = ? AND \"organizationId\" = ? AND status = 'failed' AND \"claimToken\" IS NULL")
                .params(id, org()).update();
        if (changed == 0) {
            Object now = db.jdbc().sql("SELECT status::text FROM \"StockPostingJob\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(id, org()).query(String.class).optional().orElse(null);
            throw ApiException.conflict("Stock posting job changed while abandoning (now " + now
                    + "); refresh and try again");
        }
        int discarded = 0;
        if (job.get("invoiceId") != null) {
            discarded = db.jdbc().sql("UPDATE \"InventoryException\" SET status = 'discarded', \"resolutionNote\" = ?,"
                    + " \"resolvedById\" = ?, \"resolvedAt\" = " + NOW + " WHERE \"organizationId\" = ? AND status = 'open'"
                    + " AND \"invoiceId\" = ?").params("Stock posting job abandoned: " + text, user(), org(),
                    job.get("invoiceId")).update();
        }
        audit.record(AuditInput.of("StockPostingJob", id, "update", Obj.of("status", "failed"), Obj.of("status",
                "abandoned", "note", text, "invoiceNumber", job.get("invoiceNumber"), "exceptionsDiscarded",
                discarded)));
        return Obj.of("id", id, "status", "abandoned", "exceptionsDiscarded", discarded);
    }

    public Map<String, Object> assignException(String id, String assignedToId) {
        Map<String, Object> row = db.first(InventoryException.class, "id = ? AND \"organizationId\" = ?", id, org());
        if (row == null) {
            throw ApiException.notFound("Inventory exception not found");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("assignedToId", assignedToId);
        return db.update(InventoryException.class, data, "id = ? AND \"organizationId\" = ?", id, org());
    }

    /**
     * POS remediation W1 review (addition, Nest had no retry): issue an open {@code kitchen_waste} exception's waste
     * again. Success resolves it ("Waste issued on retry"); a failure keeps it open with the new reason. The waste key
     * makes a retry idempotent, so stock never leaves twice.
     */
    @Transactional
    public Map<String, Object> retryException(String id) {
        String orgId = org();
        db.jdbc().sql("SELECT id FROM \"InventoryException\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                .params(id, orgId).query().listOfRows();
        Map<String, Object> row = db.first(InventoryException.class, "id = ? AND \"organizationId\" = ?", id, orgId);
        if (row == null) {
            throw ApiException.notFound("Inventory exception not found");
        }
        if (!"open".equals(row.get("status"))) {
            throw ApiException.badRequest("Already " + row.get("status"));
        }
        Map<String, Object> outcome = "kitchen_waste".equals(row.get("kind"))
                ? kitchenWaste.retryException(orgId, row) : null;
        if (outcome == null) {
            throw ApiException.badRequest("Only a kitchen-waste exception recorded with its line can be retried");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        if (Boolean.TRUE.equals(outcome.get("ok"))) {
            data.put("status", "resolved");
            data.put("resolutionNote", "Waste issued on retry");
            data.put("resolvedById", user());
            data.put("resolvedAt", PosDb.raw(NOW));
        } else {
            String reason = String.valueOf(outcome.get("reason"));
            data.put("reason", reason.length() > 1000 ? reason.substring(0, 1000) : reason);
        }
        Map<String, Object> updated = db.update(InventoryException.class, data, "id = ? AND \"organizationId\" = ?",
                id, orgId);
        audit.recordInTx(AuditInput.of("InventoryException", id, "update", null, Obj.of("retried", true,
                "status", updated.get("status"), "reason", outcome.get("reason"))));
        return Obj.of("id", updated.get("id"), "status", updated.get("status"), "reason", updated.get("reason"));
    }

    /** Close an exception with a note: {@code resolved} (drift corrected) or {@code discarded}. */
    public Map<String, Object> resolveException(String id, String status, String note) {
        if (note == null || note.trim().isEmpty()) {
            throw ApiException.badRequest("A note is required — record how the drift was corrected");
        }
        Map<String, Object> row = db.first(InventoryException.class, "id = ? AND \"organizationId\" = ?", id, org());
        if (row == null) {
            throw ApiException.notFound("Inventory exception not found");
        }
        if (!"open".equals(row.get("status"))) {
            throw ApiException.badRequest("Already " + row.get("status"));
        }
        assertIntegrityResolvable((String) row.get("kind"));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", status);
        data.put("resolutionNote", note.trim());
        data.put("resolvedById", user());
        data.put("resolvedAt", PosDb.raw(NOW));
        Map<String, Object> updated = db.update(InventoryException.class, data, "id = ? AND \"organizationId\" = ?", id,
                org());
        Map<String, Object> newValues = new LinkedHashMap<>();
        newValues.put("status", status);
        newValues.put("note", note.trim());
        newValues.put("invoiceNumber", row.get("invoiceNumber"));
        newValues.put("productId", row.get("productId"));
        newValues.put("menuItemId", row.get("menuItemId"));
        audit.record(AuditInput.of("InventoryException", id, "update", null, newValues));
        return Obj.of("id", updated.get("id"), "status", updated.get("status"), "resolvedAt", updated.get("resolvedAt"));
    }

    /**
     * IPR GL-3 (deviation from Nest, where {@code pos:override} closed any exception with a note): an inventory
     * integrity finding ({@code integrity_*}) is closed only by a holder of {@code inventory_valuation:manage}; a finding
     * on stock value ({@link InventoryTieOutMonitor#INTEGRITY_VALUE_KINDS}, the ones that hold a period close) is closed
     * only when its check, re-run now over the whole organisation, passes. Resolving or discarding the note no longer
     * hides a variance that is still there.
     */
    private void assertIntegrityResolvable(String kind) {
        if (kind == null || !kind.startsWith(InventoryTieOutMonitor.INTEGRITY_KIND_PREFIX)) {
            return;
        }
        if (!TenantContext.permissions().contains(Permissions.INVENTORY_VALUATION__MANAGE)) {
            throw ApiException.forbidden("Closing an inventory integrity finding needs the inventory_valuation:manage"
                    + " permission");
        }
        if (!InventoryTieOutMonitor.INTEGRITY_VALUE_KINDS.contains(kind) || integrity == null) {
            return;
        }
        String key = kind.substring(InventoryTieOutMonitor.INTEGRITY_KIND_PREFIX.length());
        IntegrityCheck check = integrity.valueChecks().stream().filter(c -> key.equals(c.key())).findFirst()
                .orElse(null);
        if (check != null && !check.ok()) {
            throw ApiException.badRequest("The integrity check " + key + " still fails (" + check.failures()
                    + " row(s)" + (check.note() != null ? "; " + check.note() : "") + "). Correct the cause, then close"
                    + " the finding.");
        }
    }

    /**
     * Post one shift's due jobs now, in the caller's tenant scope (the close screen calls this so a cashier never
     * waits for the 30 s tick). Jobs in retry backoff are left alone.
     */
    private static final int DRAIN_MAX_JOBS = 200;
    private static final java.time.Duration DRAIN_BUDGET = java.time.Duration.ofSeconds(15);

    public void drainSession(String cashSessionId) {
        List<String> ids = db.jdbc().sql("""
                SELECT j.id FROM "StockPostingJob" j
                 WHERE j."organizationId" = ? AND j.status = 'pending' AND j."nextRetryAt" <= date_trunc('milliseconds', clock_timestamp())::timestamp(3)
                   AND (j."invoiceId" IN (SELECT i.id FROM "Invoice" i WHERE i."organizationId" = ? AND i."cashSessionId" = ?)
                        OR (j."invoiceId" IS NULL AND j."orderId" IN (SELECT o.id FROM "Order" o WHERE o."organizationId" = ?
                            AND o."cashSessionId" = ?)))
                 ORDER BY j."createdAt" ASC LIMIT ?""")
                .params(org(), org(), cashSessionId, org(), cashSessionId, DRAIN_MAX_JOBS).query(String.class).list();
        // Post-parity: bounded (job count + wall time) so a stalled worker or app.jobs.enabled=false cannot turn the
        // close request into a time-out; whatever is left is posted by the 30 s worker and shows as pending postings.
        long deadline = System.nanoTime() + DRAIN_BUDGET.toNanos();
        for (String id : ids) {
            if (System.nanoTime() > deadline) {
                log.warn("shift {} drain stopped after its {} s budget; the worker posts the rest", cashSessionId,
                        DRAIN_BUDGET.toSeconds());
                break;
            }
            try {
                billing.processStockPostingJob(id);
            } catch (RuntimeException err) {
                log.warn("stock job {} (shift {}) failed: {}", id, cashSessionId, err.toString());
            }
        }
    }
}
