package com.inventoryerp.accounting.application;

import com.inventoryerp.accounting.application.LedgerIntegrityService.IntegrityCheck;
import com.inventoryerp.accounting.application.LedgerIntegrityService.IntegrityReport;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.notifications.NotificationsService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.EntityJson;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Nightly ledger integrity monitor (finance readiness audit 2026-11-23, step A0). Runs {@link LedgerIntegrityService}
 * for the current organisation and keeps one open {@code LedgerIntegrityFinding} per failing check: opened when the check
 * starts failing, refreshed while it keeps failing, resolved once it passes. Opening findings raises one in-app alert to
 * every user holding {@code report:accounting} (the ledger integrity report's permission; once per user per set of
 * checks per day). Wave D (D3, owner decision S6): a check that stays broken is not silent any more. While a finding
 * opened on an earlier day is still open, the same users get one reminder a day, and both the alert and the reminder
 * also go out by e-mail when an SMTP transport is configured. The inventory GL tie-out is left to
 * {@link InventoryTieOutMonitor}, which already alerts on it; the AR / AP tie-out (I8, finance audit A5) is one of
 * the checks recorded here. Nothing is corrected.
 *
 * <p>Wave D (D7): each run also keeps its report ({@code LedgerIntegrityRun}, one row per organisation), so the Ledger
 * integrity screen reads the last result instead of scanning the ledger on every request ({@link #latest}).
 */
@Service
public class LedgerIntegrityMonitor {

    /** Notification payload kind of the alert. */
    public static final String KIND = "ledger_integrity";

    /** Rows of a failing check kept on its finding. */
    static final int SAMPLE_ROWS = 20;

    /** Rows of a failing check kept on the stored report (Wave D7); {@code failures} keeps the full count. */
    public static final int STORED_ROWS = 200;

    private static final Logger log = LoggerFactory.getLogger(LedgerIntegrityMonitor.class);

    /** The report, and the checks whose findings this run opened and resolved. */
    public record Outcome(IntegrityReport report, List<String> opened, List<String> resolved) {}

    private final LedgerIntegrityService integrity;
    private final NotificationsService notifications;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final TransactionTemplate readOnly;
    private final JsonMapper mapper;

    public LedgerIntegrityMonitor(LedgerIntegrityService integrity, NotificationsService notifications, JdbcClient jdbc,
            PlatformTransactionManager txm, JsonMapper mapper) {
        this.integrity = integrity;
        this.notifications = notifications;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.readOnly = new TransactionTemplate(txm);
        this.readOnly.setReadOnly(true);
        this.mapper = mapper;
    }

    /** Run the checks for the current organisation (tenant scope set by the caller) and record the findings. */
    public Outcome check() {
        IntegrityReport report = integrity.run();
        String orgId = TenantContext.organizationId();
        List<String> opened = new ArrayList<>();
        List<String> resolved = new ArrayList<>();
        tx.executeWithoutResult(st -> {
            for (IntegrityCheck c : report.checks()) {
                if (LedgerIntegrityService.INVENTORY_GL.equals(c.key())) {
                    continue;
                }
                if (c.ok()) {
                    if (jdbc.sql("UPDATE \"LedgerIntegrityFinding\" SET status = 'resolved', \"resolvedAt\" = now()"
                                    + " WHERE \"organizationId\" = ? AND \"checkKey\" = ? AND status = 'open'")
                            .params(orgId, c.key()).update() > 0) {
                        resolved.add(c.key());
                    }
                    continue;
                }
                String sample = EntityJson.toJson(c.rows().subList(0, Math.min(SAMPLE_ROWS, c.rows().size())));
                int refreshed = jdbc.sql("UPDATE \"LedgerIntegrityFinding\" SET failures = ?, sample = ?::jsonb,"
                                + " \"lastSeenAt\" = now() WHERE \"organizationId\" = ? AND \"checkKey\" = ?"
                                + " AND status = 'open'")
                        .params(c.failures(), sample, orgId, c.key()).update();
                if (refreshed == 0 && jdbc.sql("INSERT INTO \"LedgerIntegrityFinding\" (id, \"organizationId\","
                                + " \"checkKey\", failures, invariant, sample) VALUES (?, ?, ?, ?, ?, ?::jsonb)"
                                + " ON CONFLICT DO NOTHING")
                        .params(UUID.randomUUID().toString(), orgId, c.key(), c.failures(), c.invariant(), sample)
                        .update() > 0) {
                    opened.add(c.key());
                }
            }
            store(orgId, report);
        });
        if (!opened.isEmpty()) {
            String list = report.checks().stream().filter(c -> opened.contains(c.key()))
                    .map(c -> c.key() + " (" + c.failures() + ")").collect(Collectors.joining(", "));
            alert(orgId, "Ledger integrity check failed", "The nightly ledger check found problems: " + list
                    + ". Accounting → Ledger integrity lists the entries, accounts and periods involved.",
                    Obj.of("kind", KIND, "checks", List.copyOf(opened)),
                    KIND + ":" + LocalDate.now(ZoneOffset.UTC) + ":" + String.join(",", opened));
        }
        remind(orgId);
        return new Outcome(report, List.copyOf(opened), List.copyOf(resolved));
    }

    /**
     * Wave D (D7): the report of the last run of the current organisation, as {@code GET /reports/accounting/integrity}
     * serves it: the same shape as a live report, each check with at most {@value #STORED_ROWS} rows. Before the first
     * run (a new company, or one without journal entries, which the nightly job skips) it has no checks and
     * {@code checkedAt} and {@code ok} are null.
     */
    public JsonNode latest() {
        String orgId = TenantContext.organizationId();
        String json = readOnly.execute(st -> jdbc.sql("SELECT report::text FROM \"LedgerIntegrityRun\" WHERE"
                + " \"organizationId\" = ?").param(orgId).query(String.class).optional().orElse(null));
        if (json == null) {
            return mapper.createObjectNode().putNull("checkedAt").putNull("ok").put("rowLimit", STORED_ROWS)
                    .set("checks", mapper.createArrayNode());
        }
        return mapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readTree(json);
    }

    /** Keep {@code report} as the organisation's last result (inside the run's transaction). */
    private void store(String orgId, IntegrityReport report) {
        String json = mapper.writeValueAsString(stored(report));
        jdbc.sql("INSERT INTO \"LedgerIntegrityRun\" (\"organizationId\", \"checkedAt\", ok, report) VALUES (?, ?, ?,"
                        + " ?::json) ON CONFLICT (\"organizationId\") DO UPDATE SET \"checkedAt\" = EXCLUDED.\"checkedAt\","
                        + " ok = EXCLUDED.ok, report = EXCLUDED.report")
                .params(orgId, FiscalPeriodControl.ts(report.checkedAt()), report.ok(), json).update();
    }

    /**
     * The report as it is kept: a check with more than {@value #STORED_ROWS} rows keeps the first ones and says
     * {@code truncated}; its {@code failures} stays the full count.
     */
    static IntegrityReport stored(IntegrityReport report) {
        List<IntegrityCheck> checks = report.checks().stream().map(c -> c.rows().size() <= STORED_ROWS ? c
                : new IntegrityCheck(c.key(), c.ok(), c.skipped(), c.invariant(), c.tolerance(), c.failures(), true,
                        List.copyOf(c.rows().subList(0, STORED_ROWS)), c.note())).toList();
        return new IntegrityReport(report.checkedAt(), report.ok(), Math.min(report.rowLimit(), STORED_ROWS), checks);
    }

    /**
     * Wave D (D3, decision S6): one reminder a day, per user, while a finding that opened on an earlier day (UTC) is
     * still open. A finding opened today was announced by its own alert.
     */
    private void remind(String orgId) {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        List<Map<String, Object>> open = SqlRows.list(jdbc.sql("SELECT \"checkKey\", failures, \"firstSeenAt\"::date AS"
                + " since FROM \"LedgerIntegrityFinding\" WHERE \"organizationId\" = ? AND status = 'open' AND"
                + " \"firstSeenAt\" < date_trunc('day', now() AT TIME ZONE 'UTC') ORDER BY \"firstSeenAt\","
                + " \"checkKey\"").param(orgId));
        if (open.isEmpty()) {
            return;
        }
        String list = open.stream().map(f -> f.get("checkKey") + " (" + f.get("failures") + ", since " + f.get("since")
                + ")").collect(Collectors.joining(", "));
        alert(orgId, "Ledger integrity: " + open.size() + (open.size() == 1 ? " check is" : " checks are")
                + " still failing", "Still open: " + list + ". A period cannot be closed while a finding is open (or"
                + " only with a recorded override). Accounting → Ledger integrity lists the entries, accounts and"
                + " periods involved.", Obj.of("kind", KIND, "reminder", true, "checks",
                open.stream().map(f -> String.valueOf(f.get("checkKey"))).toList()), KIND + ":reminder:" + today);
    }

    /**
     * The alert to the holders of {@code report:accounting}, in the app and by e-mail when mail is configured; when
     * nobody holds it, to the company's administrators instead of nobody (Wave C, C3). Never fails the check.
     */
    private void alert(String orgId, String title, String body, Map<String, Object> payload, String dedupe) {
        try {
            int reached = notifications.alertPermission(orgId, Permissions.REPORT__ACCOUNTING, "accounting", title, body,
                    payload, dedupe);
            if (reached == 0 && notifications.holdersOf(orgId, Permissions.REPORT__ACCOUNTING) == 0) {
                notifications.alertPermission(orgId, Permissions.ROLE__UPDATE, "accounting", title, body
                        + " (Sent to administrators: no user holds report:accounting.)", payload, dedupe + ":admins");
            }
        } catch (RuntimeException e) {
            log.error("[ledger-integrity] failed to send the alert: {}", e.toString());
        }
    }
}
