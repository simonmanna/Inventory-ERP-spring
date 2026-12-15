package com.inventoryerp.accounting.web;

import com.inventoryerp.accounting.application.DetailedReportService;
import com.inventoryerp.accounting.application.FinancialReportsService;
import com.inventoryerp.accounting.application.LedgerIntegrityMonitor;
import com.inventoryerp.accounting.application.LedgerIntegrityService;
import com.inventoryerp.accounting.application.LedgerIntegrityService.IntegrityReport;
import com.inventoryerp.accounting.application.PosGlReconciliationService;
import com.inventoryerp.accounting.application.ReportSnapshotService;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** {@code /reports/accounting} (port of {@code accounting-reporting.controller.ts}): financial statements and controls. */
@RestController
@RequestMapping("/reports/accounting")
@RequirePermissions(Permissions.REPORT__ACCOUNTING)
public class AccountingReportingController {

    private final FinancialReportsService reports;
    private final DetailedReportService detailed;
    private final PosGlReconciliationService posGlRecon;
    private final ReportSnapshotService snapshots;
    private final LedgerIntegrityService integrity;
    private final com.inventoryerp.accounting.application.LedgerFindingsService findings;
    private final LedgerIntegrityMonitor monitor;

    public AccountingReportingController(FinancialReportsService reports, DetailedReportService detailed,
            PosGlReconciliationService posGlRecon, ReportSnapshotService snapshots, LedgerIntegrityService integrity,
            com.inventoryerp.accounting.application.LedgerFindingsService findings, LedgerIntegrityMonitor monitor) {
        this.findings = findings;
        this.monitor = monitor;
        this.reports = reports;
        this.detailed = detailed;
        this.posGlRecon = posGlRecon;
        this.snapshots = snapshots;
        this.integrity = integrity;
    }

    /** Per-account opening balance, every posted line with a running balance, and the closing balance. */
    @GetMapping("/detailed")
    public Map<String, Object> detailedReport(@RequestParam(required = false) String from,
            @RequestParam(required = false) String to, @RequestParam(required = false) String accountIds,
            @RequestParam(required = false) String classification, @RequestParam(required = false) String branchId,
            @RequestParam(required = false) String costCenterId, @RequestParam(required = false) String journalId,
            @RequestParam(required = false) String partnerId, @RequestParam(required = false) String includeZero,
            @RequestParam(required = false) String summaryOnly, @RequestParam(required = false) String maxLines) {
        return detailed.detailed(new DetailedReportService.Query(from, to, accountIds, classification, branchId,
                costCenterId, journalId, partnerId, "true".equals(includeZero), "true".equals(summaryOnly),
                maxLines != null && !maxLines.isEmpty() ? JsNumbers.number(maxLines) : null));
    }

    @GetMapping("/trial-balance")
    public Map<String, Object> trialBalance(@RequestParam(required = false) String from,
            @RequestParam(required = false) String to, @RequestParam(required = false) String view) {
        return reports.trialBalance(from, to, view);
    }

    @GetMapping("/account-ledger/{accountId}")
    public Map<String, Object> accountLedger(@PathVariable String accountId, @RequestParam(required = false) String from,
            @RequestParam(required = false) String to, @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer pageSize) {
        return reports.accountLedger(accountId, from, to, page, pageSize);
    }

    @GetMapping("/general-ledger")
    public Map<String, Object> generalLedger(@RequestParam(required = false) String from,
            @RequestParam(required = false) String to, @RequestParam(required = false) String page,
            @RequestParam(required = false) String pageSize, @RequestParam(required = false) String accountId) {
        int size = Math.max(1, Math.min(500, JsNumbers.orDefault(pageSize, 100)));
        return reports.generalLedger(from, to, Math.max(1, JsNumbers.orDefault(page, 1)), size, accountId);
    }

    @GetMapping("/profit-and-loss")
    public Map<String, Object> profitAndLoss(@RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        return reports.pnl(from, to);
    }

    @GetMapping("/balance-sheet/detailed")
    public Map<String, Object> balanceSheetDetailed(@RequestParam(required = false) String asOf) {
        return reports.balanceSheetDetailed(asOf);
    }

    @GetMapping("/balance-sheet")
    public Map<String, Object> balanceSheetReport(@RequestParam(required = false) String asOf) {
        return reports.balanceSheet(asOf);
    }

    /** Accepts both {@code from/to} and the POS-report names {@code fromDate/toDate}. */
    @GetMapping("/cash-flow")
    public Map<String, Object> cashFlowReport(@RequestParam(required = false) String from,
            @RequestParam(required = false) String to, @RequestParam(required = false) String fromDate,
            @RequestParam(required = false) String toDate) {
        return reports.cashFlow(from != null ? from : fromDate, to != null ? to : toDate);
    }

    @GetMapping("/tieout")
    public Map<String, Object> tieout(@RequestParam(required = false) String asOf) {
        return snapshots.latestTieOut(asOf);
    }

    /** Independent POS → GL reconciliation (C-20) + inventory/COGS lag monitor (C-08). */
    @GetMapping("/pos-gl-reconciliation")
    public Map<String, Object> posGlReconciliation(@RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        return posGlRecon.reconcile(from, to);
    }

    /**
     * Spring-only (finance readiness audit A0): the ledger integrity checks — entries balance, FX lines, trial balance,
     * account classification, period coverage, closed periods, reversal links, VAT settlements, the sub-ledger
     * tie-outs. Wave D (D7): the result of the last run (the nightly job, or {@code POST /integrity/run}), not a scan of
     * the ledger per request; at most 200 rows per check. Before the first run {@code checkedAt} and {@code ok} are
     * null and there are no checks.
     */
    @GetMapping("/integrity")
    public tools.jackson.databind.JsonNode integrity() {
        return monitor.latest();
    }

    /**
     * Wave D (D7), Spring-only: run the checks now and return the report without recording anything (what
     * {@code GET /integrity} did before): at most 5,000 rows per check. A heavy read of the whole ledger, so it needs
     * the period-end permission too, like {@code POST /integrity/run}.
     */
    @GetMapping("/integrity/live")
    @RequirePermissions(Permissions.FISCAL_PERIOD__UPDATE)
    public IntegrityReport integrityLive() {
        return integrity.run();
    }

    /** Wave C (C3), Spring-only: the nightly check's findings (open, and resolved in the last 30 days). */
    @GetMapping("/integrity/findings")
    public List<Map<String, Object>> integrityFindings() {
        return findings.findings();
    }

    /**
     * Wave C (C3), Spring-only: run the checks now and record the findings, as the nightly job does (after a correction,
     * to clear a finding without waiting a day). A heavy read of the whole ledger, so it needs the period-end
     * permission too.
     */
    @PostMapping("/integrity/run")
    @RequirePermissions(Permissions.FISCAL_PERIOD__UPDATE)
    public Map<String, Object> runIntegrity() {
        LedgerIntegrityMonitor.Outcome out = monitor.check();
        return Map.of("ok", out.report().ok(), "opened", out.opened(), "resolved", out.resolved(), "checkedAt",
                out.report().checkedAt());
    }

    /** Wave C (C3), Spring-only: posting keys replayed with other lines (I13), not yet reviewed. */
    @GetMapping("/integrity/posting-key-conflicts")
    public List<Map<String, Object>> postingKeyConflicts() {
        return findings.conflicts();
    }

    /** Wave C (C3): the resolution of one posting-key conflict. */
    public record ResolveConflictRequest(
            @jakarta.validation.constraints.NotBlank(message = "resolution should not be empty")
            @jakarta.validation.constraints.Size(max = 500, message = "resolution must be shorter than or equal to 500"
                    + " characters") String resolution) {}

    /** Wave C (C3), Spring-only: mark a posting-key conflict reviewed (posting permission; audited). */
    @PostMapping("/integrity/posting-key-conflicts/{id}/resolve")
    @RequirePermissions(Permissions.JOURNAL_ENTRY__POST)
    public Map<String, Object> resolveConflict(@PathVariable String id,
            @jakarta.validation.Valid @RequestBody ResolveConflictRequest dto) {
        return findings.resolveConflict(id, dto.resolution());
    }

    /**
     * Operator-triggered: rebuild the snapshots of the current org now, then the AR/AP tie-out. Finance audit A4
     * (deviation; Nest: {@code report:accounting} only): a heavy write over the whole ledger, so it also needs
     * {@code fiscal_period:update}, the period-end permission, not only the read permission of the reports.
     */
    @PostMapping("/rebuild-snapshots")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions({Permissions.REPORT__ACCOUNTING, Permissions.FISCAL_PERIOD__UPDATE})
    public Map<String, Object> rebuildSnapshots() {
        Instant asOf = Instant.now();
        String organizationId = TenantContext.organizationId();
        snapshots.rebuildForOrg(organizationId, asOf);
        snapshots.runTieOut(organizationId, asOf);
        return Map.of("rebuiltAt", asOf);
    }
}
