package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.NOW;
import static com.inventoryerp.pos.application.PosSql.num;
import static com.inventoryerp.pos.application.PosSql.org;

import com.inventoryerp.accounting.application.AccountDeterminationService;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.accounting.application.TenderAccount;
import com.inventoryerp.kernel.approvals.SegregationOfDutiesService;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.common.Savepoints;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.settings.SettingResolverService;
import com.inventoryerp.kernel.settings.SettingResolverService.SettingContext;
import com.inventoryerp.kernel.web.JsonConfig;
import com.inventoryerp.pos.domain.CustomerTab;
import com.inventoryerp.pos.domain.CustomerTabLedger;
import com.inventoryerp.pos.domain.LoyaltyLedger;
import com.inventoryerp.pos.domain.LoyaltyProgram;
import com.inventoryerp.pos.domain.StoreCredit;
import com.inventoryerp.pos.domain.StoreCreditLedger;
import com.inventoryerp.shared.web.ApiException;
import java.time.Instant;
import com.inventoryerp.kernel.common.Money;
import java.math.BigDecimal;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Loyalty points, store credit and manual customer tabs (port of {@code pos-loyalty.service.ts}). */
@Service
public class PosLoyaltyService {

    private final PosDb db;
    private final JdbcClient jdbc;
    private final AuditService audit;
    private final PostingService posting;
    private final AccountDeterminationService determination;
    private final SettingResolverService settings;
    private final TransactionTemplate tx;
    private com.inventoryerp.accounting.application.AccountResolverService accounts;

    /** R-series: the loyalty-rewards expense account (setter: keeps the constructor unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setAccounts(com.inventoryerp.accounting.application.AccountResolverService accounts) {
        this.accounts = accounts;
    }

    public PosLoyaltyService(PosDb db, AuditService audit, PostingService posting,
            AccountDeterminationService determination, SettingResolverService settings, PlatformTransactionManager txm) {
        this.db = db;
        this.jdbc = db.jdbc();
        this.audit = audit;
        this.posting = posting;
        this.determination = determination;
        this.settings = settings;
        this.tx = new TransactionTemplate(txm);
    }

    private SegregationOfDutiesService sod;

    /** Accounting Wave D6 (setter: keeps the constructor unchanged): the {@code stored_value_write_off} pair. */
    @org.springframework.beans.factory.annotation.Autowired
    void setSod(SegregationOfDutiesService sod) {
        this.sod = sod;
    }

    public Map<String, Object> ensureProgram() {
        Map<String, Object> existing = getProgram();
        if (existing != null) {
            return existing;
        }
        return db.insert(LoyaltyProgram.class, Obj.of("organizationId", org(), "name", "Cafe Rewards",
                "pointsPerCurrency", PosSql.decOf(0.01), "currencyPerPoint", 100, "minPointsToRedeem", 50,
                "pointsExpireDays", 365, "isActive", true));
    }

    public Map<String, Object> getProgram() {
        return db.first(LoyaltyProgram.class, "\"organizationId\" = ? AND \"isActive\" = true", org());
    }

    private double points(String partnerId) {
        Map<String, Object> latest = db.first(LoyaltyLedger.class, "\"organizationId\" = ? AND \"partnerId\" = ?"
                + " ORDER BY \"createdAt\" DESC", org(), partnerId);
        return latest == null ? 0 : num(latest.get("balanceAfter"));
    }

    public Map<String, Object> getBalance(String partnerId) {
        double pts = points(partnerId);
        Instant now = Instant.now();
        Object expiring = jdbc.sql("SELECT sum(delta) FROM \"LoyaltyLedger\" WHERE \"organizationId\" = ? AND \"partnerId\" = ?"
                        + " AND delta > 0 AND \"expiresAt\" >= ? AND \"expiresAt\" <= ?")
                .params(org(), partnerId, SqlRows.ts(now), SqlRows.ts(now.plusSeconds(30L * 24 * 3600)))
                .query(PosSql.SCALAR).optional().orElse(null);
        Map<String, Object> program = getProgram();
        return Obj.of("points", PosSql.js(pts), "expiringSoon", PosSql.js(expiring),
                "programId", program == null ? null : program.get("id"));
    }

    public Map<String, Object> getEarnedLifetime(String partnerId) {
        Object sum = jdbc.sql("SELECT sum(delta) FROM \"LoyaltyLedger\" WHERE \"organizationId\" = ? AND \"partnerId\" = ?"
                + " AND delta > 0").params(org(), partnerId).query(PosSql.SCALAR).optional().orElse(null);
        return Obj.of("totalEarned", PosSql.js(sum));
    }

    /** Award points for a sale. */
    public Map<String, Object> earnPoints(String partnerId, String documentId, double amount, String reason) {
        Map<String, Object> program = ensureProgram();
        double earned = Math.floor(amount * num(program.get("pointsPerCurrency")));
        if (earned <= 0) {
            return Obj.of("points", 0, "balance", PosSql.js(points(partnerId)));
        }
        return pointsTx(() -> {
            lockCustomer("points", partnerId);
            return earnLocked(program, partnerId, documentId, earned, reason);
        });
    }

    private Map<String, Object> earnLocked(Map<String, Object> program, String partnerId, String documentId,
            double earned, String reason) {
        double newBalance = points(partnerId) + earned;
        int expireDays = PosSql.intOf(program.get("pointsExpireDays"));
        db.insert(LoyaltyLedger.class, Obj.of("organizationId", org(), "partnerId", partnerId, "delta", PosSql.decOf(earned),
                "balanceAfter", PosSql.decOf(newBalance), "reason", reason == null ? "sale" : reason, "documentId", documentId,
                "expiresAt", expireDays > 0 ? Instant.now().plusSeconds(expireDays * 24L * 3600) : null,
                "createdAt", nextLedgerTime(partnerId)));
        return Obj.of("points", PosSql.js(earned), "balance", PosSql.js(newBalance));
    }

    /** R-series: a manual award; a document that already earned points is not awarded again. */
    public Map<String, Object> earnManual(String partnerId, String documentId, double amount, String reason) {
        if (documentId != null && !documentId.isBlank() && jdbc.sql("SELECT count(*) FROM \"LoyaltyLedger\" WHERE"
                + " \"organizationId\" = ? AND \"partnerId\" = ? AND \"documentId\" = ? AND delta > 0")
                .params(org(), partnerId, documentId).query(Long.class).single() > 0) {
            throw ApiException.conflict("Points were already awarded for this document");
        }
        return earnPoints(partnerId, documentId, amount, reason);
    }

    /**
     * R-series (audit P1-5): a refund takes back the points its sale earned, in proportion ({@code fraction} of the
     * invoice refunded; the last refund takes all that is left). The balance never goes below zero: points the customer
     * already spent are not clawed back. Runs in the caller's transaction (a savepoint), never fails the refund.
     */
    public Map<String, Object> reverseForRefund(String partnerId, String invoiceId, BigDecimal fraction, boolean last) {
        if (partnerId == null || invoiceId == null) {
            return Obj.of("points", 0);
        }
        return pointsTx(() -> {
            lockCustomer("points", partnerId);
            BigDecimal earned = jdbc.sql("SELECT coalesce(sum(delta), 0) FROM \"LoyaltyLedger\" WHERE \"organizationId\" = ?"
                    + " AND \"partnerId\" = ? AND \"documentId\" = ? AND delta > 0").params(org(), partnerId, invoiceId)
                    .query(BigDecimal.class).single();
            BigDecimal reversed = jdbc.sql("SELECT coalesce(-sum(delta), 0) FROM \"LoyaltyLedger\" WHERE"
                    + " \"organizationId\" = ? AND \"partnerId\" = ? AND \"documentId\" = ? AND reason = 'refund_reversal'")
                    .params(org(), partnerId, invoiceId).query(BigDecimal.class).single();
            BigDecimal left = earned.subtract(reversed);
            if (left.signum() <= 0) {
                return Obj.of("points", 0);
            }
            BigDecimal take = last ? left : earned.multiply(fraction).setScale(0, java.math.RoundingMode.FLOOR).min(left);
            double balance = points(partnerId);
            double pts = Math.min(take.doubleValue(), Math.max(balance, 0));
            if (pts <= 0) {
                return Obj.of("points", 0);
            }
            double newBalance = balance - pts;
            db.insert(LoyaltyLedger.class, Obj.of("organizationId", org(), "partnerId", partnerId,
                    "delta", PosSql.decOf(-pts), "balanceAfter", PosSql.decOf(newBalance), "reason", "refund_reversal",
                    "documentId", invoiceId, "createdAt", nextLedgerTime(partnerId)));
            return Obj.of("points", PosSql.js(pts), "balance", PosSql.js(newBalance));
        });
    }

    public Map<String, Object> redeemPoints(String partnerId, double pointsIn, String documentId) {
        Map<String, Object> program = ensureProgram();
        double pts = Math.floor(pointsIn);
        int min = program.get("minPointsToRedeem") == null ? 50 : PosSql.intOf(program.get("minPointsToRedeem"));
        if (pts < min) {
            throw ApiException.badRequest("Minimum redemption is " + min + " points");
        }
        // Wave C (C1, audit P1-2): the points deduction and the store credit (with its journal) are one unit. Before,
        // the deduction committed first and a failed credit (no store-credit mapping, a locked period) lost the points.
        return pointsTx(() -> {
            lockCustomer("points", partnerId);
            Redemption redemption = redeemLocked(program, partnerId, pts, documentId);
            Map<String, Object> out = redemption.out();
            // R-series (audit P1-6): the points' value becomes store credit the till takes as a store_credit tender;
            // Wave C: valued in decimals at the base currency's scale, never through a double product.
            BigDecimal value = BigDecimal.valueOf(pts).multiply(Money.dec(program.get("currencyPerPoint")))
                    .setScale(posting.baseScale(), java.math.RoundingMode.HALF_UP);
            if (value.signum() > 0) {
                Map<String, Object> credited = creditFromLoyalty(partnerId, value, pts, redemption.ledgerId());
                out = new java.util.LinkedHashMap<>(out);
                out.put("storeCreditBalance", credited.get("balance"));
            }
            return out;
        });
    }

    /** Loyalty Rewards expense ({@code LOYALTY-REWARDS}), created with its mapping on first use. */
    private String loyaltyExpenseAccount() {
        return accounts.ensureByCode("LOYALTY-REWARDS", "Loyalty Rewards", "operating_expense", "loyalty_rewards_expense");
    }

    /**
     * Store credit funded by the loyalty-rewards expense (Dr Loyalty Rewards, Cr store-credit liability). Wave D4: the
     * journal is keyed on the redemption's points-ledger row ({@code store_credit:loyalty_redemption:<row>}); it had no
     * key.
     */
    private Map<String, Object> creditFromLoyalty(String partnerId, BigDecimal amount, double pts,
            String redemptionLedgerId) {
        return creditFunded(partnerId, amount, loyaltyExpenseAccount(), null,
                "Loyalty points redeemed · " + JsFormat.str(pts) + " points", "loyalty_redemption", null,
                "store_credit:loyalty_redemption:" + redemptionLedgerId);
    }

    /**
     * R-series (exchange flow): a refund paid as store credit instead of cash. Dr the sale's receivable (the customer),
     * Cr the store-credit liability; the customer then spends it with a {@code store_credit} tender.
     */
    public Map<String, Object> creditFromRefund(String partnerId, BigDecimal amount, String receivableAccountId,
            String refundId, String invoiceNumber) {
        return creditFunded(partnerId, amount, receivableAccountId, partnerId, "Refund " + invoiceNumber
                + " to store credit", "refund", refundId, null);
    }

    /**
     * R-series: a no-receipt return refunded as store credit; the debit empties the POS Returns Clearing liability the
     * return's journal credited.
     */
    public Map<String, Object> creditFromNoReceiptReturn(String partnerId, BigDecimal amount, String clearingAccountId,
            String returnId, String number) {
        return creditFunded(partnerId, amount, clearingAccountId, null, "No-receipt return " + number
                + " to store credit", "refund", returnId, null);
    }

    /** {@code postingKey}: the journal's key, or null to key it on {@code documentId} (no key without one). */
    private Map<String, Object> creditFunded(String partnerId, BigDecimal amount, String debitAccountId,
            String debitPartnerId, String description, String source, String documentId, String postingKey) {
        String orgId = org();
        return tx.execute(st -> {
            lockCustomer("credit", partnerId);
            jdbc.sql("SELECT id FROM \"StoreCredit\" WHERE \"organizationId\" = ? AND \"partnerId\" = ? FOR UPDATE")
                    .params(orgId, partnerId).query().listOfRows();
            Map<String, Object> row = db.first(StoreCredit.class, "\"organizationId\" = ? AND \"partnerId\" = ?",
                    orgId, partnerId);
            boolean reactivate = row != null && !Boolean.TRUE.equals(row.get("isActive"));
            if (row != null && documentId != null && jdbc.sql("SELECT count(*) FROM \"StoreCreditLedger\" WHERE"
                    + " \"organizationId\" = ? AND \"storeCreditId\" = ? AND reason = ? AND \"documentId\" = ?")
                    .params(orgId, row.get("id"), source, documentId).query(Long.class).single() > 0) {
                // Wave C: this refund / return already became store credit (a replay): nothing is issued twice
                return Obj.of("balance", PosSql.js(SqlRows.dec(row, "balance")));
            }
            if (row == null) {
                row = db.insert(StoreCredit.class, Obj.of("organizationId", orgId, "partnerId", partnerId,
                        "source", source));
            }
            String liability = TenderAccount.resolve(jdbc, determination, orgId, "store_credit", null, null).accountId();
            String amt = amount.stripTrailingZeros().toPlainString();
            // Wave C: a credit from a refund or return is keyed on that document, so a replay cannot issue it twice
            String key = postingKey != null ? postingKey
                    : documentId == null ? null : "store_credit:" + source + ":" + documentId;
            posting.post(new PostingRequest("GEN", Instant.now(), description, null, null, "store_credit_issue",
                    (String) row.get("id"), "primary", key, null, null, null, List.of(
                            new PostingRequest.Line(debitAccountId, amt, null, debitPartnerId, description, null, null,
                                    null),
                            new PostingRequest.Line(liability, null, amt, null, "Store credit issued", null, null, null))));
            BigDecimal newBalance = SqlRows.dec(row, "balance").add(amount);
            Map<String, Object> data = Obj.of("balance", newBalance);
            if (reactivate) {
                data.put("isActive", true);
                data.put("expiresAt", null);
            }
            db.update(StoreCredit.class, data, "id = ?", row.get("id"));
            db.insert(StoreCreditLedger.class, Obj.of("organizationId", orgId, "storeCreditId", row.get("id"),
                    "delta", amount, "balanceAfter", newBalance, "reason", source, "documentId", documentId,
                    "createdBy", PosSql.user()));
            audit.recordInTx(AuditInput.of("StoreCredit", (String) row.get("id"), "issue", null, Obj.of("partnerId",
                    partnerId, "amount", PosSql.js(amount), "source", source, "documentId", documentId,
                    "balanceAfter", PosSql.js(newBalance))));
            return Obj.of("balance", PosSql.js(newBalance));
        });
    }

    /** A points redemption: its points-ledger row and the response it produces. */
    private record Redemption(String ledgerId, Map<String, Object> out) {}

    private Redemption redeemLocked(Map<String, Object> program, String partnerId, double pts, String documentId) {
        double current = points(partnerId);
        if (pts > current) {
            throw ApiException.badRequest("Insufficient points — have " + JsFormat.str(current) + ", need " + JsFormat.str(pts));
        }
        double value = pts * num(program.get("currencyPerPoint"));
        double newBalance = current - pts;
        Map<String, Object> row = db.insert(LoyaltyLedger.class, Obj.of("organizationId", org(), "partnerId", partnerId,
                "delta", PosSql.decOf(-pts), "balanceAfter", PosSql.decOf(newBalance), "reason", "redemption",
                "documentId", documentId, "createdAt", nextLedgerTime(partnerId)));
        return new Redemption((String) row.get("id"), Obj.of("redeemed", PosSql.js(pts), "ugxValue", PosSql.js(value),
                "balance", PosSql.js(newBalance)));
    }

    // ─── store credit ───

    public Map<String, Object> getCredit(String partnerId) {
        Map<String, Object> row = db.first(StoreCredit.class, "\"organizationId\" = ? AND \"partnerId\" = ? AND \"isActive\" = true",
                org(), partnerId);
        if (row == null) {
            return Obj.of("balance", 0, "expiresAt", null);
        }
        return Obj.of("balance", PosSql.js(row.get("balance")),
                "expiresAt", row.get("expiresAt") == null ? null : JsonConfig.toJsIso((Instant) row.get("expiresAt")));
    }

    /**
     * Manager-issued, funded store credit (A-001). Accounting Wave D4: exact decimals (the balance was added up in
     * doubles) and a journal keyed on the issue's ledger row ({@code store_credit_issue:<row>}; it had no key). The
     * route requires an {@code Idempotency-Key}, so a retried request cannot issue twice.
     */
    public Map<String, Object> issueCredit(String partnerId, BigDecimal amount, String source, String fundingAccountId,
            String notes) {
        String orgId = org();
        if (amount == null || amount.signum() <= 0) {
            throw ApiException.badRequest("Amount must be positive");
        }
        Object capRaw = settings.resolve("pos.storeCreditIssueLimit", SettingContext.EMPTY);
        double cap = capRaw == null ? 0 : num(capRaw);
        if (!Double.isFinite(cap) || cap < 0) {
            throw ApiException.badRequest("Store credit issue limit is misconfigured");
        }
        if (cap == 0) {
            throw ApiException.forbidden("Manual store-credit issuance is disabled. Credit is created by refunds to store"
                    + " credit, or ask an accountant to raise the pos.storeCreditIssueLimit setting.");
        }
        if (amount.compareTo(BigDecimal.valueOf(cap)) > 0) {
            throw ApiException.badRequest("Store credit issue exceeds the configured limit of " + JsFormat.locale(cap));
        }
        if (fundingAccountId == null || fundingAccountId.isEmpty()) {
            throw ApiException.badRequest("Choose the account funding this store credit");
        }
        return tx.execute(st -> {
            // W7: the row lock below finds nothing for a customer's first credit; the customer lock covers that case.
            lockCustomer("credit", partnerId);
            jdbc.sql("SELECT id FROM \"StoreCredit\" WHERE \"organizationId\" = ? AND \"partnerId\" = ? FOR UPDATE")
                    .params(orgId, partnerId).query().listOfRows();
            // W8 (approved deviation): StoreCredit is unique per customer, so a credit spent to zero (inactive) is
            // reactivated on the same row, ledger history kept, instead of a second row that hit the unique key (409).
            Map<String, Object> row = db.first(StoreCredit.class, "\"organizationId\" = ? AND \"partnerId\" = ?",
                    orgId, partnerId);
            boolean reactivate = row != null && !Boolean.TRUE.equals(row.get("isActive"));
            if (row == null) {
                row = db.insert(StoreCredit.class, Obj.of("organizationId", orgId, "partnerId", partnerId, "source", source,
                        "notes", notes));
            }
            String liability = TenderAccount.resolve(jdbc, determination, orgId, "store_credit", null, null).accountId();
            Map<String, Object> funding = SqlRows.one(jdbc.sql("SELECT a.id, a.name, c.key AS \"categoryKey\" FROM \"Account\" a"
                    + " LEFT JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\" WHERE a.id = ? AND a.\"organizationId\" = ?"
                    + " AND a.\"isActive\" = true AND a.\"deletedAt\" IS NULL").params(fundingAccountId, orgId));
            if (funding == null) {
                throw ApiException.badRequest("Funding account is inactive or unavailable");
            }
            Object cat = funding.get("categoryKey");
            if (!List.of("cash", "petty_cash", "bank", "operating_expense", "other_expense", "current_asset")
                    .contains(cat == null ? "" : cat)) {
                throw ApiException.badRequest("Store credit must be funded from a cash, bank or expense account");
            }
            if ("cash".equals(cat) || "petty_cash".equals(cat)) {
                long drawer = jdbc.sql("SELECT count(*) FROM \"CashRegister\" WHERE \"organizationId\" = ?"
                        + " AND \"defaultAccountId\" = ? AND \"isActive\" = true AND \"deletedAt\" IS NULL")
                        .params(orgId, funding.get("id")).query(Long.class).single();
                if (drawer > 0) {
                    throw ApiException.badRequest(
                            "Store credit cannot be funded from a cash drawer account. Use a bank or expense account.");
                }
            }
            String amt = amount.stripTrailingZeros().toPlainString();
            BigDecimal newBalance = SqlRows.dec(row, "balance").add(amount);
            Map<String, Object> ledger = db.insert(StoreCreditLedger.class, Obj.of("organizationId", orgId,
                    "storeCreditId", row.get("id"), "delta", amount, "balanceAfter", newBalance, "reason", source,
                    "createdBy", PosSql.user()));
            posting.post(new PostingRequest("GEN", Instant.now(), "Store credit issued · " + source
                    + (notes != null && !notes.isEmpty() ? " · " + notes : ""), null, null, "store_credit_issue",
                    (String) row.get("id"), "primary", "store_credit_issue:" + ledger.get("id"), null, null, null,
                    List.of(new PostingRequest.Line((String) funding.get("id"), amt, null, null,
                                    "Store credit funding · " + funding.get("name"), null, null, null),
                            new PostingRequest.Line(liability, null, amt, null, "Store credit issued", null, null, null))));
            Map<String, Object> data = Obj.of("balance", newBalance);
            if (reactivate) {
                // a new issue carries no expiry (as on a new row); the spent credit's old expiry does not apply to it
                data.put("isActive", true);
                data.put("expiresAt", null);
            }
            if (notes != null && !notes.isEmpty()) {
                data.put("notes", notes);
            }
            db.update(StoreCredit.class, data, "id = ?", row.get("id"));
            audit.recordInTx(AuditInput.of("StoreCredit", (String) row.get("id"), "issue", null, Obj.of("partnerId", partnerId,
                    "amount", PosSql.js(amount), "source", source, "fundingAccountId", funding.get("id"), "notes", notes,
                    "balanceAfter", PosSql.js(newBalance))));
            return Obj.of("balance", PosSql.js(newBalance));
        });
    }

    /**
     * The manager's store-credit adjustment outside a sale: the released liability is written off to income. Accounting
     * Wave D4: exact decimals and a journal keyed on the adjustment's ledger row
     * ({@code store_credit_write_off:<row>}; it had no key). The route requires an {@code Idempotency-Key}.
     */
    public Map<String, Object> redeemCredit(String partnerId, BigDecimal amount, String documentId) {
        String orgId = org();
        if (amount == null || amount.signum() <= 0) {
            throw ApiException.badRequest("Amount must be positive");
        }
        return tx.execute(st -> {
            // W7: lock the customer and the credit row like issueCredit does, so a concurrent issue or redeem is not lost.
            lockCustomer("credit", partnerId);
            jdbc.sql("SELECT id FROM \"StoreCredit\" WHERE \"organizationId\" = ? AND \"partnerId\" = ? FOR UPDATE")
                    .params(orgId, partnerId).query(String.class).list();
            Map<String, Object> row = db.first(StoreCredit.class, "\"organizationId\" = ? AND \"partnerId\" = ?"
                    + " AND \"isActive\" = true", orgId, partnerId);
            if (row == null || SqlRows.dec(row, "balance").compareTo(amount) < 0) {
                throw ApiException.badRequest("Insufficient store credit");
            }
            // Accounting Wave D6: with the stored_value_write_off pair on, whoever put credit on this customer (issued
            // it, or refunded to it) cannot write it off. Rows written before D6 name nobody and bar nobody.
            if (sod != null) {
                sod.assertSeparated(SegregationOfDutiesService.STORED_VALUE_WRITE_OFF, "StoreCredit",
                        (String) row.get("id"), jdbc.sql("SELECT DISTINCT \"createdBy\" FROM \"StoreCreditLedger\""
                                + " WHERE \"storeCreditId\" = ? AND delta > 0 AND \"createdBy\" IS NOT NULL")
                                .param(row.get("id")).query(String.class).list());
            }
            BigDecimal newBalance = SqlRows.dec(row, "balance").subtract(amount);
            db.update(StoreCredit.class, Obj.of("balance", newBalance, "isActive", newBalance.signum() > 0), "id = ?",
                    row.get("id"));
            Map<String, Object> ledger = db.insert(StoreCreditLedger.class, Obj.of("organizationId", orgId,
                    "storeCreditId", row.get("id"), "delta", amount.negate(), "balanceAfter", newBalance, "reason",
                    "sale", "documentId", documentId, "createdBy", PosSql.user()));
            // Readiness 2026-12-08 (finding 6, deviation: Nest posted nothing): store credit spent on a sale goes
            // through the store_credit tender, which posts. This route is the manager's adjustment outside a sale
            // (pos:override): the liability it releases is income, or the Store Credit account no longer equals the
            // customers' balances.
            String amt = amount.stripTrailingZeros().toPlainString();
            posting.post(new PostingRequest("GEN", Instant.now(), "Store credit written off"
                    + (documentId != null && !documentId.isEmpty() ? " · " + documentId : ""), null, null,
                    "store_credit_write_off", (String) row.get("id"), "primary", "store_credit_write_off:"
                            + ledger.get("id"), null, null, null, List.of(
                            new PostingRequest.Line(TenderAccount.resolve(jdbc, determination, orgId, "store_credit", null, null)
                                    .accountId(), amt, null, null,
                                    "Store credit written off", null, null, null),
                            new PostingRequest.Line(writeOffAccount(), null, amt, null, "Store credit written off",
                                    null, null, null))));
            return Obj.of("balance", PosSql.js(newBalance));
        });
    }

    // ─── manual customer tabs ───

    public Map<String, Object> getTab(String partnerId) {
        return db.first(CustomerTab.class, "\"organizationId\" = ? AND \"partnerId\" = ? AND \"isOpen\" = true", org(),
                partnerId);
    }

    public Map<String, Object> openTab(String partnerId, Object creditLimit, String cashSessionId) {
        return tx.execute(st -> {
            lockCustomer("tab", partnerId);
            Map<String, Object> existing = getTab(partnerId);
            if (existing != null) {
                return existing;
            }
            Map<String, Object> closed = closedTab(partnerId);
            if (closed != null) {
                Map<String, Object> data = Obj.of("cashSessionId", cashSessionId);
                if (creditLimit != null) {
                    data.put("creditLimit", PosSql.dec(creditLimit));
                }
                return reopen(closed, data);
            }
            return db.insert(CustomerTab.class, Obj.of("organizationId", org(), "partnerId", partnerId,
                    "creditLimit", creditLimit == null ? 0 : PosSql.dec(creditLimit), "cashSessionId", cashSessionId,
                    "openedAt", PosDb.raw(NOW)));
        });
    }

    /** Store Credit Written Off (4298, other income), created with its mapping on the first write-off. */
    private String writeOffAccount() {
        return accounts.ensureByCode("4298", "Store Credit Written Off", "other_income", "store_credit_write_off");
    }

    /**
     * A charge on the customer's tab: a claim, no money moves. Readiness 2026-12-08: exact decimals (the balance was
     * added up in doubles).
     */
    public Map<String, Object> chargeTab(String partnerId, String documentId, BigDecimal amount, String reason) {
        String orgId = org();
        if (amount == null || amount.signum() <= 0) {
            throw ApiException.badRequest("Amount must be positive");
        }
        return tx.execute(st -> {
            lockCustomer("tab", partnerId);
            Map<String, Object> tab = getTab(partnerId);
            Map<String, Object> closed = tab == null ? closedTab(partnerId) : null;
            if (closed != null) {
                tab = reopen(closed, Obj.of());
            } else if (tab == null) {
                tab = db.insert(CustomerTab.class, Obj.of("organizationId", orgId, "partnerId", partnerId,
                        "openedAt", PosDb.raw(NOW)));
            }
            BigDecimal newBalance = PosSql.dec(tab.get("balance")).add(amount);
            BigDecimal limit = PosSql.dec(tab.get("creditLimit"));
            if (limit.signum() > 0 && newBalance.compareTo(limit) > 0) {
                throw ApiException.badRequest("Tab credit limit exceeded: owe " + JsFormat.toFixed(newBalance.doubleValue(), 0)
                        + ", limit " + JsFormat.toFixed(limit.doubleValue(), 0));
            }
            db.update(CustomerTab.class, Obj.of("balance", newBalance), "id = ?", tab.get("id"));
            db.insert(CustomerTabLedger.class, Obj.of("organizationId", orgId, "tabId", tab.get("id"),
                    "delta", amount, "balanceAfter", newBalance,
                    "reason", reason == null ? "sale" : reason, "documentId", documentId));
            return Obj.of("balance", PosSql.js(newBalance));
        });
    }

    /**
     * The customer's open tab, locked for the rest of the transaction ({@link PosTabPaymentService} takes the money
     * under this lock). 404 when the customer has no open tab.
     */
    Map<String, Object> lockOpenTab(String partnerId) {
        lockCustomer("tab", partnerId);
        Map<String, Object> tab = getTab(partnerId);
        if (tab == null) {
            throw ApiException.notFound("No open tab for this customer");
        }
        return tab;
    }

    /**
     * Take {@code amount} off the customer's tab: the tab's own ledger row, nothing else. The money itself is
     * recorded by {@link PosTabPaymentService#settle}, the only caller (readiness 2026-12-08, finding 5: this used to
     * be the whole "payment" — no payment row, no journal, no drawer movement).
     */
    Map<String, Object> settleTab(String partnerId, BigDecimal amount, String paymentId, String reason) {
        String orgId = org();
        if (amount == null || amount.signum() <= 0) {
            throw ApiException.badRequest("Amount must be positive");
        }
        return tx.execute(st -> {
            Map<String, Object> tab = lockOpenTab(partnerId);
            BigDecimal newBalance = PosSql.dec(tab.get("balance")).subtract(amount);
            db.update(CustomerTab.class, Obj.of("balance", newBalance), "id = ?", tab.get("id"));
            db.insert(CustomerTabLedger.class, Obj.of("organizationId", orgId, "tabId", tab.get("id"),
                    "delta", amount.negate(), "balanceAfter", newBalance,
                    "reason", reason == null ? "payment" : reason, "paymentId", paymentId));
            if (newBalance.signum() <= 0) {
                db.update(CustomerTab.class, Obj.of("isOpen", false, "closedAt", PosDb.raw(NOW)), "id = ?", tab.get("id"));
            }
            return Obj.of("balance", PosSql.js(newBalance));
        });
    }

    /** The customer's closed tab row (CustomerTab is unique per customer, so at most one). */
    private Map<String, Object> closedTab(String partnerId) {
        return db.first(CustomerTab.class, "\"organizationId\" = ? AND \"partnerId\" = ? AND \"isOpen\" = false",
                org(), partnerId);
    }

    /**
     * W8 (approved deviation): reopen a tab settled to zero on its own row (the unique key allows one per customer),
     * keeping its credit limit unless {@code data} sets one, its balance and its ledger history. Call under the tab
     * lock.
     */
    private Map<String, Object> reopen(Map<String, Object> closed, Map<String, Object> data) {
        data.put("isOpen", true);
        data.put("closedAt", null);
        data.put("openedAt", PosDb.raw(NOW));
        return db.update(CustomerTab.class, data, "id = ?", closed.get("id"));
    }

    /**
     * POS remediation W7: serialise read-balance-then-write per customer and ledger kind (points, credit, tab) for the rest of
     * the transaction. Without it two tills at once lost a tab charge or spent the same points twice.
     */
    /**
     * #114 review: the balance is the newest ledger row's {@code balanceAfter}, ordered by {@code createdAt}
     * (milliseconds). Under the customer lock each new row is stamped strictly after the newest one, so two rows never
     * tie and a row stamped ahead (another replica's clock) never hides a later one.
     */
    private Instant nextLedgerTime(String partnerId) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        Instant latest = jdbc.sql("SELECT max(\"createdAt\") FROM \"LoyaltyLedger\" WHERE \"organizationId\" = ?"
                + " AND \"partnerId\" = ?").params(org(), partnerId).query(Instant.class).optional().orElse(null);
        return latest == null || now.isAfter(latest) ? now : latest.plusMillis(1);
    }

    /**
     * #114 review: points work in its own transaction, or — called inside a caller's transaction (a sale's settle,
     * an offline replay) — in a savepoint, so a failure here rolls back only the points and never dooms the sale.
     */
    private <T> T pointsTx(Supplier<T> body) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return tx.execute(st -> body.get());
        }
        Object[] out = new Object[1];
        Savepoints.runIsolated(jdbc, () -> out[0] = body.get());
        @SuppressWarnings("unchecked")
        T result = (T) out[0];
        return result;
    }

    private void lockCustomer(String kind, String partnerId) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext(?))").param("pos-loyalty:" + kind + ":" + org() + ":" + partnerId)
                .query((rs, n) -> 1).list();
    }
}
