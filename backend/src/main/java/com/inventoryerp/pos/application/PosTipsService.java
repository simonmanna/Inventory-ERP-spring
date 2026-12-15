package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.org;
import static com.inventoryerp.pos.application.PosSql.user;

import com.inventoryerp.accounting.application.AccountDeterminationService;
import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.CashSessionService;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.accounting.application.TenderAccount;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.idempotency.BusinessOutcome;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ADR-S100 — restaurant tips. A tip is not revenue: it is taken with a bill's payment (inside the same idempotent
 * transaction) and booked Dr the tender account / Cr <b>Tips Payable</b> (2190, mapping {@code pos_tips_payable},
 * created on first use). A cash tip is a drawer {@code pay_in} (reason "Tip on INV-…"), so the drawer's expected cash
 * grows by it; a card / mobile-money / bank tip posts straight to that tender account. Tips are paid out to staff from
 * the shift's drawer cash ({@code pay_out} Dr Tips Payable / Cr drawer), never more than the shift's outstanding tips.
 * Rows live in {@code PosTip} (V745); invoices, sales and Z sales totals never include them.
 */
@Service
public class PosTipsService {

    public static final String ACCOUNT_CODE = "2190";
    public static final String ACCOUNT_NAME = "Tips Payable";
    public static final String ACCOUNT_MAPPING = "pos_tips_payable";
    public static final List<String> METHODS = List.of("cash", "card", "mobile_money", "bank");

    private final JdbcClient jdbc;
    private final AccountResolverService accounts;
    private final AccountDeterminationService determination;
    private final PostingService posting;
    private final CashSessionService sessions;
    private final PosSettingsService settings;
    private final AuditService audit;
    private final TransactionTemplate tx;

    public PosTipsService(JdbcClient jdbc, AccountResolverService accounts, AccountDeterminationService determination,
            PostingService posting, CashSessionService sessions, PosSettingsService settings, AuditService audit,
            PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.determination = determination;
        this.posting = posting;
        this.sessions = sessions;
        this.settings = settings;
        this.audit = audit;
        this.tx = new TransactionTemplate(txm);
    }

    /** A settle body's {@code tip}. */
    public record Tip(BigDecimal amount, String method, String accountId, String staffUserId) {}

    /** The tip of a settle / checkout / payment body, or {@code null} when it carries none. */
    public static Tip parse(Object raw) {
        Map<String, Object> m = PosSql.map(raw);
        if (m == null) {
            return null;
        }
        BigDecimal amount = m.get("amount") == null ? null : PosSql.dec(m.get("amount"));
        if (amount == null || amount.signum() <= 0) {
            throw ApiException.badRequest("Tip amount must be positive");
        }
        Object method = m.get("method");
        if (method == null || !METHODS.contains(method.toString())) {
            throw ApiException.badRequest("Tip method must be one of the following values: cash, card, mobile_money, bank");
        }
        return new Tip(amount, method.toString(), (String) m.get("accountId"), (String) m.get("staffUserId"));
    }

    /** Refuse a tip that cannot be booked, before any money moves. */
    public void preflight(Tip tip, Object cashSessionId) {
        if (tip == null) {
            return;
        }
        if (!Boolean.TRUE.equals(settings.capabilities().get("tips"))) {
            throw ApiException.badRequest("Tips are not enabled at this point of sale");
        }
        if (!PosSql.truthy(cashSessionId)) {
            throw ApiException.badRequest("Select an open register to take a tip");
        }
        TenderAccount.resolve(jdbc, determination, org(), tip.method(), tip.accountId(), cashSessionId.toString());
    }

    /** Tips Payable (2190), created with its mapping on first use. */
    public String tipsPayableAccount() {
        return accounts.ensureByCode(ACCOUNT_CODE, ACCOUNT_NAME, "current_liability", ACCOUNT_MAPPING);
    }

    /**
     * Record the tip taken with {@code invoice}'s payment, inside the payment's transaction. One tip per bill: a
     * retried or replayed payment returns the tip already recorded.
     */
    public Map<String, Object> record(Map<String, Object> invoice, Tip tip, String cashSessionId) {
        String orgId = org();
        String invoiceId = (String) invoice.get("id");
        Map<String, Object> existing = SqlRows.one(jdbc.sql("SELECT * FROM \"PosTip\" WHERE \"organizationId\" = ? AND"
                + " \"invoiceId\" = ? AND kind = 'tip'").params(orgId, invoiceId));
        if (existing != null) {
            return existing;
        }
        preflight(tip, cashSessionId);
        String payable = tipsPayableAccount();
        TenderAccount.Resolved tender = TenderAccount.resolve(jdbc, determination, orgId, tip.method(),
                tip.accountId(), cashSessionId);
        String id = UUID.randomUUID().toString();
        String reason = "Tip on " + invoice.get("invoiceNumber");
        String movementId = null;
        String entryId = null;
        String branchId = (String) invoice.get("branchId");
        if ("cash".equals(tip.method())) {
            movementId = (String) sessions.recordSystemMovement(cashSessionId, "pay_in", tip.amount(), reason, payable)
                    .get("id");
        } else {
            String amt = tip.amount().stripTrailingZeros().toPlainString();
            Map<String, Object> entry = posting.post(new PostingRequest(tender.journalCode() == null ? "CASH"
                    : tender.journalCode(), sessions.businessPostingDate(cashSessionId), reason, null, null, "pos_tip", id,
                    null, "pos_tip:" + id,
                    branchId, null, null, List.of(PostingRequest.Line.debit(tender.accountId(), amt, null),
                            PostingRequest.Line.credit(payable, amt, null))));
            entryId = (String) entry.get("id");
        }
        jdbc.sql("INSERT INTO \"PosTip\" (id, \"organizationId\", \"cashSessionId\", \"branchId\", kind, \"invoiceId\","
                        + " \"paymentMethod\", \"accountId\", amount, \"staffUserId\", reason, \"cashMovementId\","
                        + " \"journalEntryId\", \"createdBy\") VALUES (?, ?, ?, ?, 'tip', ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                .params(id, orgId, cashSessionId, branchId, invoiceId, tip.method(),
                        "cash".equals(tip.method()) ? payableDrawer(cashSessionId) : tender.accountId(), tip.amount(),
                        tip.staffUserId(), reason, movementId, entryId, user())
                .update();
        audit.recordInTx(AuditInput.of("PosTip", id, "create", null, Obj.of("invoiceId", invoiceId, "method",
                tip.method(), "amount", PosSql.js(tip.amount()))));
        return SqlRows.one(jdbc.sql("SELECT * FROM \"PosTip\" WHERE id = ?").param(id));
    }

    /** Response view of a tip row: id, amount, method, staffUserId. */
    public static Map<String, Object> view(Map<String, Object> row) {
        return Obj.of("id", row.get("id"), "amount", PosSql.js(SqlRows.dec(row, "amount")), "method",
                row.get("paymentMethod"), "staffUserId", row.get("staffUserId"));
    }

    private String payableDrawer(String cashSessionId) {
        return jdbc.sql("SELECT coalesce(cs.\"drawerAccountId\", cr.\"defaultAccountId\") FROM \"CashSession\" cs LEFT JOIN"
                + " \"CashRegister\" cr ON cr.id = cs.\"cashRegisterId\" WHERE cs.id = ?").param(cashSessionId)
                .query(String.class).optional().orElse(null);
    }

    /**
     * Pay tips out to staff from the shift's drawer cash: a {@code pay_out} (Dr Tips Payable / Cr drawer), at most the
     * shift's outstanding tips (collected − paid out) and the drawer's expected cash. On the caller's own open shift
     * (or any open shift with a shared drawer).
     */
    public Map<String, Object> payout(String cashSessionId, BigDecimal amount, String reasonIn, String staffUserId) {
        if (amount == null || amount.signum() <= 0) {
            throw ApiException.badRequest("Tip pay-out amount must be positive");
        }
        String orgId = org();
        String reason = reasonIn == null || reasonIn.isBlank() ? "Tips paid out" : reasonIn.trim();
        return tx.execute(st -> {
            Map<String, Object> s = SqlRows.one(jdbc.sql("SELECT id, status::text AS status, \"userId\", \"branchId\""
                    + " FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(cashSessionId, orgId));
            if (s == null) {
                throw ApiException.notFound("Cash session not found");
            }
            if (!"open".equals(s.get("status"))) {
                throw ApiException.badRequest("Session is not open");
            }
            // W8 drill (owner: tips are cashed out at shift close): the pay-out is a supervisor's act, authorised by
            // cash_session:cash_out on the route, on any open shift of the organisation. Cashiers normally lack that
            // permission, so an owner-only rule left a cashier's tips unpayable. Capped at the shift's outstanding
            // tips; the paying user is recorded on the PosTip row and the cash movement.
            BigDecimal outstanding = outstanding(orgId, cashSessionId);
            if (amount.compareTo(outstanding) > 0) {
                throw ApiException.badRequest("Tips paid out cannot exceed the tips payable for this shift ("
                        + outstanding.stripTrailingZeros().toPlainString() + ")");
            }
            String payable = tipsPayableAccount();
            String movementId = (String) sessions.recordSystemMovement(cashSessionId, "pay_out", amount, reason, payable)
                    .get("id");
            String id = UUID.randomUUID().toString();
            jdbc.sql("INSERT INTO \"PosTip\" (id, \"organizationId\", \"cashSessionId\", \"branchId\", kind,"
                            + " \"paymentMethod\", \"accountId\", amount, \"staffUserId\", reason, \"cashMovementId\","
                            + " \"createdBy\") VALUES (?, ?, ?, ?, 'payout', 'cash', ?, ?, ?, ?, ?, ?)")
                    .params(id, orgId, cashSessionId, s.get("branchId"), payableDrawer(cashSessionId), amount,
                            staffUserId, reason, movementId, user())
                    .update();
            audit.recordInTx(AuditInput.of("PosTip", id, "create", null, Obj.of("kind", "payout", "cashSessionId",
                    cashSessionId, "amount", PosSql.js(amount), "staffUserId", staffUserId)));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("payoutId", id);
            out.put("cashMovementId", movementId);
            out.putAll(summaryOf(orgId, cashSessionId));
            BusinessOutcome.record(jdbc, out, true);
            return out;
        });
    }

    /**
     * Wave C: reverse a tip taken by mistake or charged back, on its shift while the shift is open. A card / mobile tip
     * reverses its journal entry (Dr Tips Payable / Cr tender); a cash tip goes back out of the drawer (Dr Tips Payable
     * / Cr drawer). Only tips still outstanding on the shift can be reversed: what staff were already paid stays paid.
     */
    public Map<String, Object> reverse(String tipId, String reasonIn) {
        String orgId = org();
        String reason = reasonIn == null || reasonIn.isBlank() ? "Tip reversed" : reasonIn.trim();
        return tx.execute(st -> {
            Map<String, Object> tip = lockTip(orgId, tipId);
            if (tip == null) {
                throw ApiException.notFound("Tip not found");
            }
            String refusal = refusal(orgId, tip);
            if (refusal != null) {
                throw ApiException.badRequest(refusal);
            }
            String id = applyReversal(orgId, tip, reason);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("reversalId", id);
            out.putAll(summaryOf(orgId, (String) tip.get("cashSessionId")));
            BusinessOutcome.record(jdbc, out, true);
            return out;
        });
    }

    /**
     * Wave D (D5, owner decision S3): a bill refunded in full gives its tip back with it. Every tip of the invoice that
     * can still be reversed is reversed as {@link #reverse} does; one that cannot (its shift is closed, staff were
     * already paid, or the drawer no longer holds the cash) is left as it is and listed, so the refund itself is never
     * refused because of a tip. A partial refund does not come here: its tip stays a manual decision. Runs inside the
     * refund's transaction. Returns {@code {reversed: [...], notReversed: [...]}}, or null when the bill has no tip.
     */
    public Map<String, Object> reverseForRefund(String invoiceId, String refundReason) {
        String orgId = org();
        String reason = "Bill refunded" + (refundReason == null || refundReason.isBlank() ? ""
                : " · " + refundReason.trim());
        List<Map<String, Object>> reversed = new ArrayList<>();
        List<Map<String, Object>> kept = new ArrayList<>();
        for (String tipId : jdbc.sql("SELECT id FROM \"PosTip\" WHERE \"organizationId\" = ? AND \"invoiceId\" = ? AND"
                + " kind = 'tip' ORDER BY \"createdAt\", id").params(orgId, invoiceId).query(String.class).list()) {
            Map<String, Object> tip = lockTip(orgId, tipId);
            if (tip == null) {
                continue;
            }
            String refusal = refusal(orgId, tip);
            BigDecimal amount = SqlRows.dec(tip, "amount");
            if (refusal == null && "cash".equals(tip.get("paymentMethod"))
                    && amount.compareTo(sessions.expectedCash((String) tip.get("cashSessionId"))) > 0) {
                refusal = "The drawer does not contain enough cash to give the tip back";
            }
            if (ALREADY_REVERSED.equals(refusal)) {
                continue;
            }
            Map<String, Object> row = Obj.of("tipId", tipId, "amount", PosSql.js(amount), "method",
                    tip.get("paymentMethod"));
            if (refusal == null) {
                row.put("reversalId", applyReversal(orgId, tip, reason));
                reversed.add(row);
            } else {
                row.put("reason", refusal);
                kept.add(row);
            }
        }
        if (reversed.isEmpty() && kept.isEmpty()) {
            return null;
        }
        return Obj.of("reversed", reversed, "notReversed", kept);
    }

    /**
     * The shifts that hold this invoice's tips. A refund locks them before the invoice (with its own shift, in id
     * order), since {@link #reverseForRefund} writes to them.
     */
    public List<String> shiftsOf(String invoiceId) {
        return jdbc.sql("SELECT DISTINCT \"cashSessionId\" FROM \"PosTip\" WHERE \"organizationId\" = ? AND"
                + " \"invoiceId\" = ? AND kind = 'tip'").params(org(), invoiceId).query(String.class).list();
    }

    private static final String ALREADY_REVERSED = "This tip is already reversed";

    /** The tip row, locked after its shift (the order every tip write uses); null when there is no such tip. */
    private Map<String, Object> lockTip(String orgId, String tipId) {
        String cashSessionId = jdbc.sql("SELECT \"cashSessionId\" FROM \"PosTip\" WHERE id = ? AND \"organizationId\" = ?"
                + " AND kind = 'tip'").params(tipId, orgId).query(String.class).optional().orElse(null);
        if (cashSessionId == null) {
            return null;
        }
        jdbc.sql("SELECT id FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                .params(cashSessionId, orgId).query().listOfRows();
        return SqlRows.one(jdbc.sql("SELECT * FROM \"PosTip\" WHERE id = ? AND \"organizationId\" = ? AND kind = 'tip'"
                + " FOR UPDATE").params(tipId, orgId));
    }

    /** Why a tip (locked by {@link #lockTip}) cannot be reversed now, or null when it can. */
    private String refusal(String orgId, Map<String, Object> tip) {
        String cashSessionId = (String) tip.get("cashSessionId");
        String status = jdbc.sql("SELECT status::text FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ?")
                .params(cashSessionId, orgId).query(String.class).optional().orElse(null);
        if (!"open".equals(status)) {
            return "A tip can only be reversed while its shift is open";
        }
        long done = jdbc.sql("SELECT count(*) FROM \"PosTip\" WHERE \"organizationId\" = ? AND \"reversalOfId\" = ?")
                .params(orgId, tip.get("id")).query(Long.class).single();
        if (done > 0) {
            return ALREADY_REVERSED;
        }
        BigDecimal outstanding = outstanding(orgId, cashSessionId);
        if (SqlRows.dec(tip, "amount").compareTo(outstanding) > 0) {
            return "Tips already paid out cannot be reversed; the shift's outstanding tips are "
                    + outstanding.stripTrailingZeros().toPlainString();
        }
        return null;
    }

    /** Books the reversal of a tip that {@link #refusal} allows; returns the id of the reversal row. */
    private String applyReversal(String orgId, Map<String, Object> tip, String reason) {
        String tipId = (String) tip.get("id");
        String cashSessionId = (String) tip.get("cashSessionId");
        BigDecimal amount = SqlRows.dec(tip, "amount");
        String movementId = null;
        String entryId = null;
        if ("cash".equals(tip.get("paymentMethod"))) {
            movementId = (String) sessions.recordSystemMovement(cashSessionId, "pay_out", amount, reason + " · "
                    + tip.get("reason"), tipsPayableAccount()).get("id");
        } else if (tip.get("journalEntryId") != null) {
            entryId = (String) posting.reverse((String) tip.get("journalEntryId"), null, reason + " · "
                    + tip.get("reason")).get("id");
        }
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"PosTip\" (id, \"organizationId\", \"cashSessionId\", \"branchId\", kind, \"invoiceId\","
                        + " \"paymentMethod\", \"accountId\", amount, \"staffUserId\", reason, \"cashMovementId\","
                        + " \"journalEntryId\", \"createdBy\", \"reversalOfId\")"
                        + " VALUES (?, ?, ?, ?, 'reversal', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                .params(id, orgId, cashSessionId, tip.get("branchId"), tip.get("invoiceId"), tip.get("paymentMethod"),
                        tip.get("accountId"), amount, tip.get("staffUserId"), reason, movementId, entryId, user(), tipId)
                .update();
        audit.recordInTx(AuditInput.of("PosTip", tipId, "cancel", null, Obj.of("reversalId", id, "amount",
                PosSql.js(amount), "method", tip.get("paymentMethod"), "reason", reason)));
        return id;
    }

    private BigDecimal outstanding(String orgId, String cashSessionId) {
        return jdbc.sql("SELECT coalesce(sum(CASE WHEN kind = 'tip' THEN amount ELSE -amount END), 0) FROM \"PosTip\""
                + " WHERE \"organizationId\" = ? AND \"cashSessionId\" = ?").params(orgId, cashSessionId)
                .query(BigDecimal.class).single();
    }

    /** The shift's tips: collected (by method), paid out, outstanding, and each row. */
    public Map<String, Object> summary(String cashSessionId) {
        String orgId = org();
        long found = jdbc.sql("SELECT count(*) FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ?")
                .params(cashSessionId, orgId).query(Long.class).single();
        if (found == 0) {
            throw ApiException.notFound("Cash session not found");
        }
        return summaryOf(orgId, cashSessionId);
    }

    private Map<String, Object> summaryOf(String orgId, String cashSessionId) {
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT id, kind, \"invoiceId\", \"paymentMethod\", amount,"
                + " \"staffUserId\", reason, \"createdAt\" FROM \"PosTip\" WHERE \"organizationId\" = ? AND"
                + " \"cashSessionId\" = ? ORDER BY \"createdAt\", id").params(orgId, cashSessionId));
        BigDecimal collected = BigDecimal.ZERO;
        BigDecimal paidOut = BigDecimal.ZERO;
        Map<String, BigDecimal> byMethod = new LinkedHashMap<>();
        METHODS.forEach(m -> byMethod.put(m, BigDecimal.ZERO));
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            BigDecimal amount = SqlRows.dec(r, "amount");
            if ("tip".equals(r.get("kind"))) {
                collected = collected.add(amount);
                byMethod.merge(String.valueOf(r.get("paymentMethod")), amount, BigDecimal::add);
            } else if ("reversal".equals(r.get("kind"))) {
                // Wave C: a reversed tip leaves the collected figures
                collected = collected.subtract(amount);
                byMethod.merge(String.valueOf(r.get("paymentMethod")), amount.negate(), BigDecimal::add);
            } else {
                paidOut = paidOut.add(amount);
            }
            Map<String, Object> v = new LinkedHashMap<>(r);
            v.put("amount", PosSql.js(amount));
            list.add(v);
        }
        Map<String, Object> methods = new LinkedHashMap<>();
        byMethod.forEach((k, v) -> methods.put(k, PosSql.js(v)));
        return Obj.of("cashSessionId", cashSessionId, "collected", PosSql.js(collected), "byMethod", methods,
                "paidOut", PosSql.js(paidOut), "outstanding", PosSql.js(collected.subtract(paidOut)), "tips", list);
    }
}
