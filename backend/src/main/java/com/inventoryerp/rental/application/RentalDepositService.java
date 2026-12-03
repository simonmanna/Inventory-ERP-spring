package com.inventoryerp.rental.application;

import com.inventoryerp.accounting.application.AccountDeterminationService;
import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.accounting.application.TenderAccount;
import com.inventoryerp.invoicing.application.PaymentService;
import com.inventoryerp.invoicing.application.PaymentService.AllocationInput;
import com.inventoryerp.invoicing.application.PaymentService.PaymentInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.pos.application.PosDb;
import com.inventoryerp.rental.domain.RentalDeposit;
import com.inventoryerp.rental.domain.RentalDepositMovement;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The deposit ledger (port of {@code rental-deposit.service.ts}). The deposit is a liability, never revenue:
 * movements (collected / applied / refunded / forfeited) are append-only and the header totals are updated under a
 * {@code FOR UPDATE} lock on the deposit row. Every public method joins the caller's transaction (checkout, settle).
 *
 * <p>Wave C (C7, deviation from Nest approved 2026-12-03): every movement also posts to the GL on the rental deposit
 * liability (mapping {@code rental_deposit}, 2177): collect Dr tender / Cr deposits; refund Dr deposits / Cr tender;
 * forfeit Dr deposits / Cr forfeited-deposit income ({@code deposit_forfeit_income}, 4296); apply (settlement) a deposit
 * application on the settlement invoice, Dr deposits / Cr receivable. A deposit collected before C7 (a collection with
 * no journal entry) stays a sub-ledger-only deposit, as it was: its cash never reached the GL.
 */
@Service
public class RentalDepositService {

    /** FX-5: deposit kinds (owner decision 3). */
    public static final List<String> KINDS = List.of("advance", "refundable");

    private final PosDb db;
    private final AuditService audit;

    public RentalDepositService(RentalRows rows, AuditService audit) {
        this.db = rows.db();
        this.audit = audit;
    }

    // ------------------------------------------------------------------ Wave C (C7): GL postings

    private PostingService posting;
    private AccountResolverService accounts;
    private AccountDeterminationService determination;
    private PaymentService payments;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setGl(PostingService posting, AccountResolverService accounts, AccountDeterminationService determination,
            PaymentService payments) {
        this.posting = posting;
        this.accounts = accounts;
        this.determination = determination;
        this.payments = payments;
    }

    /** The rental deposit liability (created on first use, mapping {@code rental_deposit}). */
    public String liabilityAccount() {
        return accounts.ensureByCode("2177", "Rental Deposits Held", "current_liability", "rental_deposit");
    }

    /** Where a forfeited deposit is recognised (created on first use, mapping {@code deposit_forfeit_income}). */
    String forfeitIncomeAccount() {
        return accounts.ensureByCode("4296", "Forfeited Deposit Income", "other_income", "deposit_forfeit_income");
    }

    /** The agreement's deposit id, {@code null} when it has none. */
    public String depositIdFor(String agreementId) {
        return db.jdbc().sql("SELECT id FROM \"RentalDeposit\" WHERE \"organizationId\" = ? AND \"agreementId\" = ?")
                .params(RentalRows.org(), agreementId).query(String.class).optional().orElse(null);
    }

    /** Whether the deposit's movements post to the GL: every collection so far was posted (C7). */
    public boolean onGl(String depositId) {
        return posting != null && db.jdbc().sql("SELECT count(*) FROM \"RentalDepositMovement\" WHERE \"depositId\" = ?"
                + " AND type = 'collected' AND \"journalEntryId\" IS NULL").param(depositId).query(Long.class).single() == 0;
    }

    /** Post a collection, refund or forfeit and link the entry to its movement. */
    private void postMovement(Map<String, Object> deposit, Map<String, Object> movement, String type, Object method,
            BigDecimal amount) {
        String org = RentalRows.org();
        String liability = liabilityAccount();
        String partner = (String) deposit.get("partnerId");
        String label = "Rental deposit " + type + " — agreement " + deposit.get("agreementId");
        String journal;
        List<Line> lines;
        if ("forfeited".equals(type)) {
            journal = "GEN";
            lines = List.of(new Line(liability, amount, null, partner, label, null, null, null),
                    Line.credit(forfeitIncomeAccount(), amount, label));
        } else {
            TenderAccount.Resolved tender = TenderAccount.resolve(db.jdbc(), determination, org,
                    method == null ? "cash" : method.toString(), null, null);
            journal = tender.journalCode();
            Line cash = "collected".equals(type) ? Line.debit(tender.accountId(), amount, label)
                    : Line.credit(tender.accountId(), amount, label);
            Line held = "collected".equals(type) ? new Line(liability, null, amount, partner, label, null, null, null)
                    : new Line(liability, amount, null, partner, label, null, null, null);
            lines = List.of(cash, held);
        }
        String movementId = (String) movement.get("id");
        Map<String, Object> entry = posting.post(PostingRequest.of(journal, Instant.now(), label, "rental_deposit",
                movementId, "rental_deposit:" + movementId, lines));
        db.jdbc().sql("UPDATE \"RentalDepositMovement\" SET \"journalEntryId\" = ? WHERE id = ?")
                .params(entry.get("id"), movementId).update();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getByAgreement(String agreementId) {
        Map<String, Object> deposit = db.first(RentalDeposit.class, "\"agreementId\" = ? AND \"organizationId\" = ?",
                agreementId, RentalRows.org());
        if (deposit == null) {
            throw ApiException.notFound("No deposit for this agreement");
        }
        deposit.put("movements", db.list(RentalDepositMovement.class, "\"depositId\" = ? ORDER BY \"createdAt\" ASC, id",
                deposit.get("id")));
        return deposit;
    }

    /** Create the deposit ledger for an agreement (called at checkout). */
    @Transactional
    public Map<String, Object> createForAgreement(String agreementId, String partnerId) {
        return createForAgreement(agreementId, partnerId, null);
    }

    /**
     * As above with the deposit's kind. FX-5: a rental deposit is a refundable security deposit unless the agreement
     * says it is prepaid rent ({@code advance}).
     */
    @Transactional
    public Map<String, Object> createForAgreement(String agreementId, String partnerId, String kind) {
        String k = kind == null || kind.isBlank() ? "refundable" : kind.trim();
        if (!KINDS.contains(k)) {
            throw ApiException.badRequest("kind must be one of: advance, refundable");
        }
        return db.insert(RentalDeposit.class, Obj.of("organizationId", RentalRows.org(), "agreementId", agreementId,
                "partnerId", partnerId, "status", "held", "kind", k, "classifiedAt", PosDb.raw(RentalRows.NOW),
                "classifiedById", TenantContext.userId(), "classificationReason", "Set at checkout"));
    }

    /** FX-5: deposits not yet classified as advance or refundable (legacy rows), oldest first. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> classificationReview() {
        return db.list(RentalDeposit.class, "\"organizationId\" = ? AND \"kind\" IS NULL ORDER BY \"createdAt\", id",
                RentalRows.org());
    }

    /**
     * FX-5: classify (or reclassify) an agreement's deposit with a reason. Rental deposits are functional-currency
     * subledger balances, so the classification moves no GL value; it is audited and drives reporting.
     */
    @Transactional
    public Map<String, Object> classify(String agreementId, String kind, String reason) {
        if (kind == null || !KINDS.contains(kind)) {
            throw ApiException.badRequest("kind must be one of: advance, refundable");
        }
        if (reason == null || reason.isBlank()) {
            throw ApiException.badRequest("A reason is required to classify a deposit");
        }
        Map<String, Object> deposit = lock(agreementId);
        Object before = deposit.get("kind");
        db.update(RentalDeposit.class, Obj.of("kind", kind, "classifiedAt", PosDb.raw(RentalRows.NOW), "classifiedById",
                TenantContext.userId(), "classificationReason", reason.trim()), "id = ? AND \"organizationId\" = ?",
                deposit.get("id"), RentalRows.org());
        audit.recordInTx(AuditInput.of("RentalDeposit", (String) deposit.get("id"), "update", Obj.of("kind", before),
                Obj.of("kind", kind, "reason", reason.trim())));
        return getByAgreement(agreementId);
    }

    /** Record a collection ({@code method} mirrors the tender). */
    @Transactional
    public Map<String, Object> collect(String agreementId, Map<String, Object> dto) {
        BigDecimal amount = amount(dto);
        if (amount.signum() <= 0) {
            throw ApiException.badRequest("Deposit amount must be positive");
        }
        Map<String, Object> deposit = lock(agreementId);
        boolean gl = onGl((String) deposit.get("id"));
        Map<String, Object> movement = move(deposit, "collected", dto.get("method"), amount, dto.get("paymentId"),
                dto.get("note"));
        if (gl) {
            postMovement(deposit, movement, "collected", dto.get("method"), amount);
        }
        return set(deposit, "totalCollected", amount, status(deposit, amount, Z, Z, Z));
    }

    /** Apply deposit money to the settlement (liability → receivable). */
    @Transactional
    public Map<String, Object> apply(String agreementId, double value, String note) {
        return apply(agreementId, value, note, null, null);
    }

    /**
     * {@link #apply(String, double, String)} against the settlement invoice {@code invoiceId} (C7): on a deposit that
     * is on the GL, the application is a deposit payment on that invoice (Dr deposits / Cr receivable).
     */
    @Transactional
    public Map<String, Object> apply(String agreementId, double value, String note, String invoiceId,
            String branchId) {
        BigDecimal amount = RentalRows.dec(value);
        if (amount.signum() <= 0) {
            throw ApiException.badRequest("Amount must be positive");
        }
        Map<String, Object> deposit = lock(agreementId);
        BigDecimal available = availableAmount(deposit);
        if (amount.compareTo(available) > 0) {
            throw ApiException.badRequest("Cannot apply " + RentalRows.js(amount.doubleValue()) + ": only " + RentalRows.js(available.doubleValue())
                    + " deposit is still available");
        }
        Object paymentId = null;
        Object entryId = null;
        if (invoiceId != null && onGl((String) deposit.get("id"))) {
            Map<String, Object> pay = payments.createDepositApplication(new PaymentInput((String) deposit.get("partnerId"),
                    LocalDate.now(BusinessZone.get()).toString(), amount, PaymentService.DEPOSIT_METHOD,
                    liabilityAccount(), "Rental deposit — agreement " + agreementId, branchId,
                    List.of(new AllocationInput(null, invoiceId, amount)), null, false, null, null));
            paymentId = pay.get("id");
            entryId = pay.get("journalEntryId") != null ? pay.get("journalEntryId")
                    : db.jdbc().sql("SELECT \"journalEntryId\" FROM \"Payment\" WHERE id = ?").param(paymentId)
                            .query(String.class).optional().orElse(null);
        }
        Map<String, Object> movement = move(deposit, "applied", "applied", amount, paymentId, note);
        if (entryId != null) {
            db.jdbc().sql("UPDATE \"RentalDepositMovement\" SET \"journalEntryId\" = ? WHERE id = ?")
                    .params(entryId, movement.get("id")).update();
        }
        return set(deposit, "totalApplied", amount, status(deposit, Z, amount, Z, Z));
    }

    /** Refund deposit money back to the customer. */
    @Transactional
    public Map<String, Object> refund(String agreementId, Map<String, Object> dto) {
        BigDecimal amount = amount(dto);
        if (amount.signum() <= 0) {
            throw ApiException.badRequest("Amount must be positive");
        }
        Map<String, Object> deposit = lock(agreementId);
        BigDecimal available = availableAmount(deposit);
        if (amount.compareTo(available) > 0) {
            throw ApiException.badRequest("Cannot refund " + RentalRows.js(amount.doubleValue()) + ": only " + RentalRows.js(available.doubleValue())
                    + " deposit is available");
        }
        boolean gl = onGl((String) deposit.get("id"));
        Map<String, Object> movement = move(deposit, "refunded", dto.get("method"), amount, dto.get("paymentId"),
                dto.get("note"));
        if (gl) {
            postMovement(deposit, movement, "refunded", dto.get("method"), amount);
        }
        return set(deposit, "totalRefunded", amount, status(deposit, Z, Z, amount, Z));
    }

    /** Forfeit deposit money (damage over deposit, no-show, abandoned return). */
    @Transactional
    public Map<String, Object> forfeit(String agreementId, Map<String, Object> dto) {
        BigDecimal amount = amount(dto);
        if (amount.signum() <= 0) {
            throw ApiException.badRequest("Amount must be positive");
        }
        Map<String, Object> deposit = lock(agreementId);
        BigDecimal available = availableAmount(deposit);
        if (amount.compareTo(available) > 0) {
            throw ApiException.badRequest("Cannot forfeit " + RentalRows.js(amount.doubleValue()) + ": only " + RentalRows.js(available.doubleValue())
                    + " deposit is available");
        }
        boolean gl = onGl((String) deposit.get("id"));
        Map<String, Object> movement = move(deposit, "forfeited", "forfeited", amount, null, dto.get("note"));
        if (gl) {
            postMovement(deposit, movement, "forfeited", null, amount);
        }
        return set(deposit, "totalForfeited", amount, status(deposit, Z, Z, Z, amount));
    }

    /** Collected − applied − refunded − forfeited ({@code 0} when there is no deposit). */
    @Transactional(readOnly = true)
    public double availableFor(String agreementId) {
        Map<String, Object> deposit = db.first(RentalDeposit.class, "\"organizationId\" = ? AND \"agreementId\" = ?",
                RentalRows.org(), agreementId);
        return deposit == null ? 0 : available(deposit);
    }

    static double available(Map<String, Object> d) {
        return availableAmount(d).doubleValue();
    }

    /** FX-5: the open deposit in exact decimal arithmetic. */
    static BigDecimal availableAmount(Map<String, Object> d) {
        return n(d, "totalCollected").subtract(n(d, "totalApplied")).subtract(n(d, "totalRefunded"))
                .subtract(n(d, "totalForfeited"));
    }

    private static final BigDecimal Z = BigDecimal.ZERO;

    private static BigDecimal n(Map<String, Object> d, String k) {
        return SqlRows.dec(d, k);
    }

    private static BigDecimal amount(Map<String, Object> dto) {
        Object v = dto == null ? null : dto.get("amount");
        if (v == null || v.toString().isBlank()) {
            return Z;
        }
        try {
            return new BigDecimal(v.toString()).setScale(6, RoundingMode.HALF_UP);
        } catch (NumberFormatException e) {
            return Z;
        }
    }

    /** {@code SELECT ... FOR UPDATE} on the agreement's deposit row (concurrent settlement guard). */
    private Map<String, Object> lock(String agreementId) {
        String orgId = RentalRows.org();
        List<String> ids = db.jdbc().sql("SELECT id FROM \"RentalDeposit\" WHERE \"organizationId\" = ? AND"
                + " \"agreementId\" = ? FOR UPDATE").params(orgId, agreementId).query(String.class).list();
        if (ids.isEmpty()) {
            throw ApiException.notFound("No deposit for this agreement");
        }
        return db.first(RentalDeposit.class, "id = ? AND \"organizationId\" = ?", ids.getFirst(), orgId);
    }

    private Map<String, Object> move(Map<String, Object> deposit, String type, Object method, BigDecimal amount,
            Object paymentId, Object note) {
        return db.insert(RentalDepositMovement.class, Obj.of("organizationId", RentalRows.org(), "depositId", deposit.get("id"),
                "type", type, "method", method, "amount", amount, "paymentId", paymentId, "note", note));
    }

    private Map<String, Object> set(Map<String, Object> deposit, String total, BigDecimal amount, String status) {
        return db.update(RentalDeposit.class, Obj.of(total, SqlRows.dec(deposit, total).add(amount), "status", status),
                "id = ? AND \"organizationId\" = ?", deposit.get("id"), RentalRows.org());
    }

    private static String status(Map<String, Object> d, BigDecimal addCollected, BigDecimal addApplied,
            BigDecimal addRefunded, BigDecimal addForfeited) {
        return RentalMath.depositStatus(n(d, "totalCollected").add(addCollected), n(d, "totalApplied").add(addApplied),
                n(d, "totalRefunded").add(addRefunded), n(d, "totalForfeited").add(addForfeited));
    }
}
