package com.inventoryerp.accounting.application;

import com.inventoryerp.kernel.approvals.ApprovalsService;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Controlled reopening of a locked bank reconciliation (owner decision 2026-12-22, V875). Reopening is a new event on
 * the lock, not an edit of it: the lock row keeps what it proved and is marked reopened once, the freeze falls back to
 * the lock before it, and correcting the account ends in a new lock row. Only the latest lock of an account can be
 * reopened, with a reason and {@code bank_reconciliation:reopen}, and only while the books of its day are open. Every
 * attempt is audited, refused ones included.
 */
@Service
public class BankReconciliationReopenService {

    /** Approval entity type: held for approval once the company sets up a workflow for it. */
    public static final String APPROVAL = "bank_reconciliation_reopen";
    static final String AUDIT_ENTITY = "BankReconciliationStatement";
    private static final int MIN_REASON = 10;
    private static final int MAX_REASON = 2000;

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final ApprovalsService approvals;
    private final TransactionTemplate newTx;

    public BankReconciliationReopenService(JdbcClient jdbc, AuditService audit, ApprovalsService approvals,
            PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.approvals = approvals;
        this.newTx = new TransactionTemplate(txm);
        this.newTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Every lock of the account, newest first, the reopened ones included; {@code latest} marks the one in force. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> history(String bankAccountId) {
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT s.*, " + person("l") + " AS \"lockedByName\", "
                + person("r") + " AS \"reopenedByName\", s.\"reopenedAt\" IS NULL AND NOT EXISTS (SELECT 1 FROM"
                + " \"BankReconciliationStatement\" n WHERE n.\"organizationId\" = s.\"organizationId\" AND"
                + " n.\"bankAccountId\" = s.\"bankAccountId\" AND n.\"reopenedAt\" IS NULL AND n.\"statementDate\" >"
                + " s.\"statementDate\") AS latest FROM \"BankReconciliationStatement\" s LEFT JOIN \"User\" l ON l.id ="
                + " s.\"lockedBy\" LEFT JOIN \"User\" r ON r.id = s.\"reopenedBy\" WHERE s.\"organizationId\" = ? AND"
                + " s.\"bankAccountId\" = ? ORDER BY s.\"lockedAt\" DESC, s.id LIMIT 100")
                .params(TenantContext.organizationId(), bankAccountId));
        for (Map<String, Object> r : rows) {
            for (String f : List.of("closingBalance", "ledgerBalance", "outstandingBook", "unrecordedStatement",
                    "difference")) {
                r.put(f, JsNumbers.dec(SqlRows.dec(r, f)));
            }
        }
        return rows;
    }

    private static String person(String alias) {
        return "nullif(concat_ws(' ', " + alias + ".\"firstName\", " + alias + ".\"lastName\"), '')";
    }

    /** Reopen lock {@code id}; a refusal is audited after the rollback, so it survives it. */
    @Transactional
    public Map<String, Object> reopen(String id, String reason) {
        try {
            return doReopen(id, reason);
        } catch (ApiException refused) {
            audit.record(AuditInput.of(AUDIT_ENTITY, id, "reject", null, Obj.of("attempt", "reopen", "reason",
                    cut(reason), "refusal", refused.getMessage())));
            throw refused;
        }
    }

    private static String cut(String reason) {
        return reason == null || reason.length() <= MAX_REASON ? reason : reason.substring(0, MAX_REASON);
    }

    private Map<String, Object> doReopen(String id, String reasonIn) {
        // checked here and not on the route, so that an attempt without the permission is recorded too
        if (!TenantContext.permissions().contains(Permissions.BANK_RECONCILIATION__REOPEN)) {
            throw ApiException.forbidden("Missing required permission(s): " + Permissions.BANK_RECONCILIATION__REOPEN);
        }
        String reason = reasonIn == null ? "" : reasonIn.strip();
        if (reason.length() < MIN_REASON) {
            throw ApiException.badRequest("Explain why the reconciliation is reopened, in at least " + MIN_REASON
                    + " characters");
        }
        if (reason.length() > MAX_REASON) {
            throw ApiException.badRequest("The reason must be at most " + MAX_REASON + " characters");
        }
        String org = TenantContext.organizationId();
        String accountId = jdbc.sql("SELECT \"bankAccountId\" FROM \"BankReconciliationStatement\" WHERE id = ? AND"
                + " \"organizationId\" = ?").params(id, org).query(String.class).optional()
                .orElseThrow(() -> ApiException.notFound("Bank reconciliation not found"));
        // the lock every import, match and sign-off of the account takes
        BankReconciliationService.lockBankAccount(jdbc, org, accountId);
        Map<String, Object> row = SqlRows.one(jdbc.sql("SELECT s.*, a.code, to_char(s.\"statementDate\", 'YYYY-MM-DD') AS"
                + " day FROM \"BankReconciliationStatement\" s JOIN \"Account\" a ON a.id = s.\"bankAccountId\" WHERE s.id = ?"
                + " AND s.\"organizationId\" = ?").params(id, org));
        if (row.get("reopenedAt") != null) {
            throw ApiException.badRequest("This reconciliation is already reopened");
        }
        String day = (String) row.get("day");
        String later = activeLock(org, accountId, "> ?::date", day, "min");
        if (later != null) {
            throw ApiException.badRequest("Only the latest reconciliation can be reopened: account " + row.get("code")
                    + " is also reconciled through " + later);
        }
        assertBooksOpen(org, day);
        String requestId = requireApproval(id, row, org, accountId, day);

        String before = activeLock(org, accountId, "< ?::date", day, "max");
        jdbc.sql("UPDATE \"BankReconciliationStatement\" SET \"reopenedAt\" = " + NOW + ", \"reopenedBy\" = ?,"
                + " \"reopenReason\" = ?, \"reopenRequestId\" = ? WHERE id = ? AND \"organizationId\" = ?")
                .params(TenantContext.userId(), reason, requestId, id, org).update();
        if (requestId != null) {
            approvals.consumeApproval(requestId, "bank_reconciliation_reopen:" + id);
        }
        List<String> withdrawn = withdrawSignOffs(org, day, before);
        audit.recordInTx(AuditInput.of(AUDIT_ENTITY, id, "reopen", Obj.of("status", "locked", "bankAccountId", accountId,
                "statementDate", day, "lockedBy", row.get("lockedBy"), "lockedAt", String.valueOf(row.get("lockedAt")),
                "closingBalance", JsNumbers.dec(SqlRows.dec(row, "closingBalance")), "ledgerBalance",
                JsNumbers.dec(SqlRows.dec(row, "ledgerBalance"))), Obj.of("status", "reopened", "attempt", "reopen",
                        "reason", reason, "approvalRequestId", requestId, "lockedThrough", before,
                        "withdrawnSignOffPeriods", withdrawn)));
        return Obj.of("id", id, "bankAccountId", accountId, "status", "reopened", "statementDate", day, "reopenReason",
                reason, "lockedThrough", before, "withdrawnSignOffs", withdrawn.size());
    }

    private static final String NOW = "date_trunc('milliseconds', clock_timestamp())::timestamp(3)";

    private String activeLock(String org, String accountId, String when, String day, String pick) {
        return jdbc.sql("SELECT to_char(" + pick + "(\"statementDate\"), 'YYYY-MM-DD') FROM \"BankReconciliationStatement\""
                + " WHERE \"organizationId\" = ? AND \"bankAccountId\" = ? AND \"reopenedAt\" IS NULL AND"
                + " \"statementDate\"::date " + when).params(org, accountId, day)
                .query((rs, n) -> java.util.Optional.ofNullable(rs.getString(1))).single().orElse(null);
    }

    /** Closed books rest on the reconciliation: they are reopened first, by their own control. */
    private void assertBooksOpen(String org, String day) {
        String period = jdbc.sql("SELECT name || ' is ' || status::text FROM \"FiscalPeriod\" WHERE \"organizationId\" = ?"
                + " AND \"deletedAt\" IS NULL AND status::text <> 'open' AND \"startDate\"::date <= ?::date AND"
                + " \"endDate\"::date >= ?::date ORDER BY \"startDate\" LIMIT 1").params(org, day, day)
                .query(String.class).optional().orElse(null);
        if (period != null) {
            throw ApiException.badRequest("Fiscal period " + period + " and rests on this reconciliation; reopen the"
                    + " period first");
        }
        Timestamp locked = jdbc.sql("SELECT \"booksLockDate\" FROM \"Organization\" WHERE id = ? AND"
                + " \"booksLockDate\"::date >= ?::date").params(org, day).query(Timestamp.class).optional().orElse(null);
        if (locked != null) {
            throw ApiException.badRequest("The books are locked through " + locked.toLocalDateTime().toLocalDate()
                    + "; this reconciliation cannot be reopened");
        }
    }

    /**
     * The approved request this reopening uses up, or null when the company has no workflow for it. The request amount is
     * the account's balance in the company's currency, so a workflow can ask for approval of large accounts only.
     */
    private String requireApproval(String id, Map<String, Object> row, String org, String accountId, String day) {
        BigDecimal value = jdbc.sql("SELECT coalesce(sum(l.\"baseDebit\" - l.\"baseCredit\"), 0) FROM \"JournalLine\" l JOIN"
                + " \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE l.\"organizationId\" = ? AND l.\"accountId\" = ? AND"
                + " e.status::text IN ('posted', 'reversed') AND company_day(e.\"postingDate\") <= ?::date")
                .params(org, accountId, day).query(BigDecimal.class).single().abs();
        String label = "bank reconciliation of " + row.get("code") + " through " + day;
        Map<String, Object> snapshot = Obj.of("amount", JsNumbers.js(value), "document", label);
        // in its own transaction, so the request survives the refusal
        Map<String, Object> approval = newTx.execute(s -> approvals.checkOrRequestApproval(APPROVAL, id, snapshot));
        if (approval == null) {
            return null;
        }
        if (Boolean.TRUE.equals(approval.get("needsApproval"))) {
            throw ApiException.forbidden("Reopening the " + label + " requires approval. Request ID: "
                    + approval.get("requestId") + ". Please have an authorized person approve it, then reopen again.");
        }
        return (String) approval.get("requestId");
    }

    /** The "Bank accounts reconciled" step no longer holds for the open periods the lock covered. */
    private List<String> withdrawSignOffs(String org, String day, String before) {
        List<String> periods = jdbc.sql("DELETE FROM \"PeriodCloseSignOff\" s USING \"FiscalPeriod\" p WHERE"
                + " s.\"organizationId\" = ? AND s.key = 'bank_reconciled' AND p.id = s.\"periodId\" AND p.status::text = 'open'"
                + " AND p.\"startDate\"::date <= ?::date AND p.\"endDate\"::date > coalesce(?::date, '-infinity'::date)"
                + " RETURNING s.\"periodId\"").params(org, day, before).query(String.class).list();
        for (String p : periods) {
            audit.recordInTx(AuditInput.of("FiscalPeriod", p, "update", null, Obj.of("closeChecklist", "bank_reconciled",
                    "signed", false, "note", "A bank reconciliation was reopened")));
        }
        return periods;
    }
}
