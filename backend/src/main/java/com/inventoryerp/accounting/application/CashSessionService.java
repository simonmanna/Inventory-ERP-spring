package com.inventoryerp.accounting.application;

import static com.inventoryerp.accounting.application.PostingService.plain;

import com.inventoryerp.kernel.approvals.SegregationOfDutiesService;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.auth.CredentialGuard;
import com.inventoryerp.kernel.auth.PasswordService;
import com.inventoryerp.kernel.common.Money;
import com.inventoryerp.kernel.common.OccurredAt;
import com.inventoryerp.kernel.common.OfflineReplay;
import com.inventoryerp.kernel.crud.AfterCommit;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.idempotency.BusinessOutcome;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.EntityJson;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Cashier shifts (port of {@code cash-session.service.ts}): open / close / force-close / handover, drawer
 * movements, banking, variance review, reconcile and daily reports. Every drawer movement, deposit and closing
 * variance posts to the GL in the same transaction as the drawer write; money operations record their
 * idempotency outcome in that transaction too.
 */
@Service
public class CashSessionService {

    private static final Logger log = LoggerFactory.getLogger(CashSessionService.class);

    /** Open body. */
    public record OpenInput(String openingSourceAccountId, Map<String, Object> openingAccounts, String cashRegisterId,
            BigDecimal openingFloat, String notes, Map<String, Object> openingDenomination, Boolean autoAdjust,
            String occurredAt, String adjustmentReason, String approvedById, String approverEmail, String managerPin,
            List<Map<String, Object>> openingCurrencies) {

        /** Without counts of other currencies: each such drawer opens with its ledger balance (ADR-S106). */
        public OpenInput(String openingSourceAccountId, Map<String, Object> openingAccounts, String cashRegisterId,
                BigDecimal openingFloat, String notes, Map<String, Object> openingDenomination, Boolean autoAdjust,
                String occurredAt, String adjustmentReason, String approvedById, String approverEmail,
                String managerPin) {
            this(openingSourceAccountId, openingAccounts, cashRegisterId, openingFloat, notes, openingDenomination,
                    autoAdjust, occurredAt, adjustmentReason, approvedById, approverEmail, managerPin, null);
        }
    }

    /** Close / force-close body. */
    public record CloseInput(Map<String, Object> closingAccounts, Map<String, Object> uncountedAccounts,
            BigDecimal pendingSyncCount, BigDecimal closingCounted, String notes, String varianceReason,
            String varianceStatus, Boolean autoAdjustCash, String approvedById, String approverEmail, String managerPin,
            Map<String, Object> closingDenomination, String occurredAt, String sessionId, String syncOverrideReason,
            List<Map<String, Object>> closingCurrencies) {
        /** Without counts of other currencies (ADR-S106): refused when such a drawer should hold money. */
        public CloseInput(Map<String, Object> closingAccounts, Map<String, Object> uncountedAccounts,
                BigDecimal pendingSyncCount, BigDecimal closingCounted, String notes, String varianceReason,
                String varianceStatus, Boolean autoAdjustCash, String approvedById, String approverEmail,
                String managerPin, Map<String, Object> closingDenomination, String occurredAt, String sessionId,
                String syncOverrideReason) {
            this(closingAccounts, uncountedAccounts, pendingSyncCount, closingCounted, notes, varianceReason,
                    varianceStatus, autoAdjustCash, approvedById, approverEmail, managerPin, closingDenomination,
                    occurredAt, sessionId, syncOverrideReason, null);
        }

        /** Without a sync dead-letter override (ADR-S083 S5). */
        public CloseInput(Map<String, Object> closingAccounts, Map<String, Object> uncountedAccounts,
                BigDecimal pendingSyncCount, BigDecimal closingCounted, String notes, String varianceReason,
                String varianceStatus, Boolean autoAdjustCash, String approvedById, String approverEmail,
                String managerPin, Map<String, Object> closingDenomination, String occurredAt, String sessionId) {
            this(closingAccounts, uncountedAccounts, pendingSyncCount, closingCounted, notes, varianceReason,
                    varianceStatus, autoAdjustCash, approvedById, approverEmail, managerPin, closingDenomination,
                    occurredAt, sessionId, null);
        }
    }

    /**
     * ADR-S083 S5: sync op types that move money. Their unresolved dead letters block a cash-session close. Kept equal
     * to {@code SyncOpCatalog.moneyTypes()} by {@code SyncOpCatalogTest} (accounting may not depend on sync).
     */
    public static final List<String> SYNC_MONEY_OP_TYPES = List.of("cash_session.movement", "sale.checkout",
            "tab.settle", "sale.refund", "sale.void", "expense.create", "payment.receive");

    /** Manual drawer movement. */
    public record MovementInput(String counterpartAccountId, String correctionOfSessionId, String movementType,
            BigDecimal amount, String reason, String occurredAt, String approvedById, String approverEmail,
            String managerPin, String currency) {

        /** A movement of the functional drawer. */
        public MovementInput(String counterpartAccountId, String correctionOfSessionId, String movementType,
                BigDecimal amount, String reason, String occurredAt, String approvedById, String approverEmail,
                String managerPin) {
            this(counterpartAccountId, correctionOfSessionId, movementType, amount, reason, occurredAt, approvedById,
                    approverEmail, managerPin, null);
        }
    }

    /** Banking body. */
    public record BankDepositInput(String destinationAccountId, BigDecimal amount, String bankName, String reference,
            BigDecimal remainingFloat, String notes, BigDecimal exchangeRate, String currency,
            BigDecimal receivedAmount) {

        /** Out of the functional drawer. */
        public BankDepositInput(String destinationAccountId, BigDecimal amount, String bankName, String reference,
                BigDecimal remainingFloat, String notes, BigDecimal exchangeRate) {
            this(destinationAccountId, amount, bankName, reference, remainingFloat, notes, exchangeRate, null, null);
        }

        /** Into a functional-currency bank. */
        public BankDepositInput(String destinationAccountId, BigDecimal amount, String bankName, String reference,
                BigDecimal remainingFloat, String notes) {
            this(destinationAccountId, amount, bankName, reference, remainingFloat, notes, null);
        }
    }

    private CurrencyService currencies;

    /** FX-4: rates for banking a shift into a foreign-currency bank. */
    @org.springframework.beans.factory.annotation.Autowired
    void setCurrencies(CurrencyService currencies) {
        this.currencies = currencies;
    }

    /**
     * FX-4: the bank line of a deposit of {@code amount} functional cash. A bank held in a foreign currency receives the
     * foreign units the cash buys at the rate (stated, else table, context treasury); the functional value is unchanged,
     * so no FX arises at conversion. Returns the line and the rate used ({@code null} for a functional bank).
     */
    private Map.Entry<PostingRequest.Line, CurrencyService.Resolution> bankLine(String bank, BigDecimal amount,
            BigDecimal exchangeRate) {
        PostingRequest.Line line = PostingRequest.Line.debit(bank, plain(amount), null);
        ForeignCash.Denomination held = ForeignCash.of(jdbc, TenantContext.organizationId(), bank);
        if (held == null) {
            return new java.util.AbstractMap.SimpleEntry<>(line, null);
        }
        ForeignCash.requireDesignated(held);
        CurrencyService.Resolution rate = currencies.resolveStated(held.currency(), posting.baseCurrency(), exchangeRate,
                Instant.now(), "treasury");
        BigDecimal units = amount.divide(rate.rate(), 2, java.math.RoundingMode.HALF_UP);
        return new java.util.AbstractMap.SimpleEntry<>(line.inCurrency(held.currency(), plain(units)), rate);
    }

    /**
     * Who approves a handover, as the company set it.
     *
     * @param required whether every handover needs a manager
     * @param cashierMayApprove whether that manager may be the one who hands over or takes over the till
     */
    public record HandoverApproval(boolean required, boolean cashierMayApprove) {

        /** What applies until a company says otherwise: always a manager, who is neither of the two. */
        public static final HandoverApproval DEFAULT = new HandoverApproval(true, false);
    }

    /** Handover body (POS shift handover); the PIN of {@code approvedById} has been checked by the caller. */
    public record HandoverInput(String cashRegisterId, BigDecimal closingCounted, String incomingUserId,
            String varianceReason, BigDecimal openingFloat, String notes, String approvedById,
            Map<String, Object> closingDenomination, Map<String, Object> closingAccounts,
            Map<String, Object> uncountedAccounts, List<Map<String, Object>> closingCurrencies,
            HandoverApproval approval) {

        /** Without counts of other currencies (ADR-S106). */
        public HandoverInput(String cashRegisterId, BigDecimal closingCounted, String incomingUserId,
                String varianceReason, BigDecimal openingFloat, String notes, String approvedById,
                Map<String, Object> closingDenomination, Map<String, Object> closingAccounts,
                Map<String, Object> uncountedAccounts) {
            this(cashRegisterId, closingCounted, incomingUserId, varianceReason, openingFloat, notes, approvedById,
                    closingDenomination, closingAccounts, uncountedAccounts, null, HandoverApproval.DEFAULT);
        }
    }

    private CashSessionCurrencies sessionCurrencies;

    /** ADR-S106 (setter: keeps the constructor of this widely used service unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setSessionCurrencies(CashSessionCurrencies sessionCurrencies) {
        this.sessionCurrencies = sessionCurrencies;
    }

    private TillCashBook cashBook;

    /** ADR-S106 section 20 (setter: as above). */
    @org.springframework.beans.factory.annotation.Autowired
    void setCashBook(TillCashBook cashBook) {
        this.cashBook = cashBook;
    }

    private record Approval(String verifiedManagerId, String approverId, String approverEmail, String managerPin) {}

    private record Closing(Map<String, Object> reconciliation, Map<String, Map<String, Object>> closingAccounts,
            BigDecimal expected, BigDecimal difference, String reason, String varianceStatus, String approvedById,
            String autoDirection, BigDecimal autoAmount, List<CashSessionCurrencies.Close> currencies) {

        Closing withRecomputed(Map<String, Object> rec, BigDecimal exp, BigDecimal diff) {
            return new Closing(rec, closingAccounts, exp, diff, reason, varianceStatus, approvedById, autoDirection,
                    autoAmount, currencies);
        }
    }

    private final JdbcClient jdbc;
    private final EventBus events;
    private final AuditService audit;
    private final PasswordService password;
    private final PostingService posting;
    private final AccountDeterminationService determination;
    private final SessionReconciliation recon;
    private final PosPaymentMethodService paymentMethods;
    private final ObjectProvider<CashSessionHooks> hooks;
    private final TransactionTemplate tx;
    private final BigDecimal largeVarianceThreshold;

    private final CredentialGuard credentialGuard;
    private final SegregationOfDutiesService sod;

    public CashSessionService(JdbcClient jdbc, EventBus events, AuditService audit, PasswordService password,
            PostingService posting, AccountDeterminationService determination, SessionReconciliation recon,
            PosPaymentMethodService paymentMethods, ObjectProvider<CashSessionHooks> hooks,
            PlatformTransactionManager txm,
            @Value("${CASH_VARIANCE_APPROVAL_THRESHOLD:}") String threshold, CredentialGuard credentialGuard,
            SegregationOfDutiesService sod) {
        this.credentialGuard = credentialGuard;
        this.sod = sod;
        this.jdbc = jdbc;
        this.events = events;
        this.audit = audit;
        this.password = password;
        this.posting = posting;
        this.determination = determination;
        this.recon = recon;
        this.paymentMethods = paymentMethods;
        this.hooks = hooks;
        this.tx = new TransactionTemplate(txm);
        double raw = com.inventoryerp.kernel.common.JsNumbers.number(threshold);
        this.largeVarianceThreshold = Money.dec(!Double.isNaN(raw) && !Double.isInfinite(raw) && raw > 0 ? raw : 20000);
    }

    private <T> T inTx(Supplier<T> body) {
        return tx.execute(s -> body.get());
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    /**
     * Cash variance at or above which a manager must approve the close. Post-parity (owner-approved 2026-11-10): the
     * organization setting {@code cash.varianceApprovalThreshold} (a positive number in the organization's currency)
     * wins over the deployment-wide {@code CASH_VARIANCE_APPROVAL_THRESHOLD} (default 20000), so a USD or EUR
     * organization is not left with a 20,000 threshold.
     */
    BigDecimal varianceApprovalThreshold(String organizationId) {
        String raw = jdbc.sql("SELECT value::text FROM \"Setting\" WHERE \"organizationId\" = ? AND \"scopeType\" = 'organization'"
                        + " AND \"scopeId\" = '' AND key = 'cash.varianceApprovalThreshold' LIMIT 1")
                .param(organizationId).query(String.class).optional().orElse(null);
        if (raw != null) {
            try {
                BigDecimal v = new BigDecimal(raw.replace("\"", "").trim());
                if (v.signum() > 0) {
                    return v;
                }
            } catch (NumberFormatException ignored) {
                // fall back to the deployment default
            }
        }
        return largeVarianceThreshold;
    }

    /** The first argument with non-blank text, trimmed; {@code null} when none. */
    private static String firstText(String... values) {
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return null;
    }

    private static ApiException bad(Map<String, Object> body) {
        return ApiException.withBody(HttpStatus.BAD_REQUEST, body);
    }

    private static Map<String, Object> body(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    /**
     * ADR-S083 S5 (O0 correction 3): a shift does not close while a money operation that belongs to it was rejected
     * by sync (dead letter {@code open} or {@code investigating}, legacy and quarantined ones included). It belongs to
     * the shift when its payload names the shift, or when it came from the device that opened the shift, after that, and
     * names no other shift: what an earlier shift left behind does not hold up the next one. A supervisor may override
     * with a reason ({@link #supervisor}); the override is audited with the dead letters it passed.
     */
    private void assertNoUnresolvedSyncMoney(Map<String, Object> s, CloseInput dto, String actorId) {
        String overrideReason = dto.syncOverrideReason();
        String sessionId = (String) s.get("id");
        Object deviceId = s.get("deviceId");
        List<Map<String, Object>> blocking = SqlRows.list(jdbc.sql("SELECT id, \"opId\", \"opType\", \"failureCode\""
                + " FROM \"SyncOpDeadLetter\" WHERE \"organizationId\" = ? AND status IN ('open', 'investigating') AND"
                + " \"opType\" IN (" + String.join(", ", java.util.Collections.nCopies(SYNC_MONEY_OP_TYPES.size(), "?"))
                + ") AND (payload->>'cashSessionId' = ? OR payload->>'sessionId' = ? OR (?::text IS NOT NULL AND"
                + " \"deviceId\" = ?::text AND (\"occurredAt\" IS NULL OR \"occurredAt\" >= ?) AND NOT EXISTS (SELECT 1"
                + " FROM \"CashSession\" other WHERE other.\"organizationId\" = \"SyncOpDeadLetter\".\"organizationId\""
                + " AND other.id IN (payload->>'cashSessionId', payload->>'sessionId') AND other.id <> ?)))"
                + " ORDER BY \"createdAt\"")
                .params(concat(List.of(org()), SYNC_MONEY_OP_TYPES, java.util.Arrays.asList(sessionId, sessionId, deviceId,
                        deviceId, openedAt(s), sessionId)))); // deviceId is null for a shift not opened from a device
        if (blocking.isEmpty()) {
            return;
        }
        List<Object> ids = blocking.stream().map(r -> r.get("id")).toList();
        if (overrideReason == null || overrideReason.trim().isEmpty()) {
            throw ApiException.withBody(HttpStatus.CONFLICT, Obj.of("code", "SYNC_DEAD_LETTERS_OPEN", "message",
                    "This shift has " + blocking.size() + " rejected sync operation(s) involving money. Resolve them under"
                            + " Sync dead letters, or close with a supervisor override and a reason.",
                    "deadLetterIds", ids, "statusCode", 409, "error", "Conflict"));
        }
        String supervisor = supervisor(s, dto, actorId, "Closing over rejected sync operations needs a supervisor"
                + " (pos:override)");
        audit.recordInTx(AuditInput.of("CashSession", sessionId, "update", null, Obj.of("kind",
                "sync_dead_letter_override", "reason", overrideReason.trim(), "approvedById", supervisor,
                "deadLetters", blocking)));
    }

    /**
     * Readiness 2026-12-08 (finding 3, deviation: Nest only warned). A shift opened from a registered sync device
     * pushes its pending operations later and the replay knows the shift (ADR-S083), so those still only warn. A
     * browser till has no such channel: a payment it still holds is cash in the drawer the books do not know. Closing
     * showed that cash as "over", and the late payment was then refused against the closed shift. Such a close now
     * needs a supervisor ({@link #supervisor}) and a reason, and is audited with the count.
     */
    private void assertPendingSyncOverride(Map<String, Object> s, long pending, CloseInput dto, String actorId) {
        String overrideReason = dto.syncOverrideReason();
        if (s.get("deviceId") != null) {
            return;
        }
        if (overrideReason == null || overrideReason.trim().isEmpty()) {
            throw ApiException.withBody(HttpStatus.CONFLICT, Obj.of("code", "SYNC_PENDING_OPS", "message",
                    "This till still holds " + pending + " payment(s) the server has not confirmed. Sync or resolve them"
                            + " first, or close with a supervisor override and a reason.",
                    "pendingSyncCount", pending, "statusCode", 409, "error", "Conflict"));
        }
        String supervisor = supervisor(s, dto, actorId, "Closing over unconfirmed payments needs a supervisor"
                + " (pos:override)");
        audit.recordInTx(AuditInput.of("CashSession", (String) s.get("id"), "update", null, Obj.of("kind",
                "sync_pending_override", "reason", overrideReason.trim(), "approvedById", supervisor,
                "pendingSyncCount", pending)));
    }

    /**
     * Who answers for a close over money the books do not know: whoever closes the shift, when they hold
     * {@code pos:override}, else the manager they name, with that manager's PIN.
     */
    private String supervisor(Map<String, Object> s, CloseInput dto, String actorId, String refusal) {
        String permission = com.inventoryerp.kernel.security.Permissions.POS__OVERRIDE;
        if (TenantContext.has(permission)) {
            return actorId;
        }
        if (blank(dto.approvedById()) && blank(dto.approverEmail())) {
            throw ApiException.forbidden(refusal);
        }
        return (String) assertManagerApproval(dto.approvedById(), dto.approverEmail(), dto.managerPin(),
                (String) s.get("userId"), permission, "Closing over payments the books do not know").get("id");
    }

    private static java.sql.Timestamp openedAt(Map<String, Object> s) {
        return s.get("openedAt") instanceof Instant opened ? SqlRows.ts(opened) : null;
    }

    private static List<Object> concat(List<?>... parts) {
        List<Object> out = new java.util.ArrayList<>();
        for (List<?> p : parts) {
            out.addAll(p);
        }
        return out;
    }

    private Map<String, Object> session(String id) {
        return SqlRows.one(jdbc.sql("SELECT * FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ?").params(id, org()));
    }

    private void drainStockPostings(String cashSessionId) {
        if (cashSessionId == null) {
            return;
        }
        CashSessionHooks h = hooks.getIfAvailable();
        if (h == null) {
            return;
        }
        try {
            h.drainStockPostings(cashSessionId);
        } catch (RuntimeException e) {
            log.warn("stock posting drain for session {} failed: {}", cashSessionId, e.toString());
        }
    }

    // ------------------------------------------------------------------ open

    /** Open a new session; fails if the register already has one open. */
    public Map<String, Object> open(OpenInput dto) {
        String organizationId = org();
        String userId = TenantContext.userId();
        if (userId == null) {
            throw ApiException.badRequest("No user in tenant context");
        }
        BigDecimal openingFloat = dto.openingFloat() == null ? BigDecimal.ZERO : dto.openingFloat();
        assertDenominationTotal(dto.openingDenomination(), openingFloat, "opening float");
        return inTx(() -> {
            if (openingFloat.signum() < 0) {
                throw ApiException.badRequest("Invalid counted opening float");
            }
            jdbc.sql("SELECT id FROM \"CashRegister\" WHERE \"id\" = ? AND \"organizationId\" = ? FOR UPDATE")
                    .params(dto.cashRegisterId(), organizationId).query(String.class).list();
            Map<String, Object> register = SqlRows.one(jdbc.sql("SELECT * FROM \"CashRegister\" WHERE id = ?"
                    + " AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(dto.cashRegisterId(), organizationId));
            if (register == null || !Boolean.TRUE.equals(register.get("isActive"))) {
                throw ApiException.notFound("Active cash register not found");
            }
            long existing = jdbc.sql("SELECT count(*) FROM \"CashSession\" WHERE \"organizationId\" = ? AND \"cashRegisterId\" = ?"
                    + " AND status = 'open'").params(organizationId, dto.cashRegisterId()).query(Long.class).single();
            if (existing > 0) {
                throw ApiException.badRequest("A session is already open on register " + register.get("code"));
            }
            // POS readiness W2 (2026-12-14): the location a register names is where its sales issue stock, with no
            // fallback. One that was switched off or deleted since would fail the stock of every sale of the shift.
            if (register.get("locationId") != null && jdbc.sql("SELECT count(*) FROM \"InventoryLocation\" WHERE id = ?"
                    + " AND \"organizationId\" = ? AND \"isActive\" = true AND \"deletedAt\" IS NULL")
                    .params(register.get("locationId"), organizationId).query(Long.class).single() == 0) {
                throw ApiException.badRequest("The stock location of register " + register.get("code")
                        + " is no longer active. Choose an active location on the register before opening a shift");
            }
            String drawerId = (String) register.get("defaultAccountId");
            String drawerCategory = drawerId == null ? null : categoryOf(drawerId);
            if (drawerCategory == null || !List.of("cash", "petty_cash").contains(drawerCategory)) {
                throw ApiException.badRequest("Configure an active drawer cash account before opening");
            }
            long shared = jdbc.sql("SELECT count(*) FROM \"CashRegister\" WHERE \"organizationId\" = ? AND id <> ?"
                            + " AND \"isActive\" = true AND \"defaultAccountId\" = ? AND \"deletedAt\" IS NULL")
                    .params(organizationId, register.get("id"), drawerId).query(Long.class).single();
            if (shared > 0) {
                throw ApiException.badRequest("Each register needs a distinct drawer cash account");
            }
            lockAccount(drawerId);
            BigDecimal ledger = SessionReconciliation.accountLedgerBalance(jdbc, organizationId, drawerId);
            BigDecimal funding = openingFloat.subtract(ledger);
            boolean autoAdjust = Boolean.TRUE.equals(dto.autoAdjust());
            String clearingId = autoAdjust ? drawerAdjustmentClearing(drawerId) : null;
            // ADR-S106 rule 11: the drawers of other currencies open with the shift. One the request does not name
            // opens with its ledger balance; a count below the ledger follows the rule of the functional drawer.
            List<CashSessionCurrencies.Opening> otherDrawers = sessionCurrencies.planOpening(
                    (String) register.get("id"), (String) register.get("code"), dto.openingCurrencies(), autoAdjust);
            List<Map<String, Object>> otherShortages = otherDrawers.stream().filter(o -> o.funding().signum() < 0)
                    .map(o -> body("currency", o.currency(), "drawerLedger", plain(o.ledger()), "shortage",
                            plain(o.funding().abs()))).toList();
            if (funding.signum() < 0 && !autoAdjust) {
                throw ApiException.badRequest("Opening count is below the drawer ledger. Reconcile the prior count or"
                        + " record the removal before opening");
            }
            // Post-parity hardening (owner-approved 2026-11-10): an opening count below the drawer ledger moves the
            // missing cash to the clearing account. Nest let any opener do that silently (and the web ticks
            // auto-adjust by default), so cash missing between shifts vanished with no reason or approver. It now needs
            // a reason and a cash_session:approve_variance holder: the opener when they hold it, else a manager PIN.
            String adjustmentReason = null;
            String adjustmentApprover = null;
            if (funding.signum() < 0 || !otherShortages.isEmpty()) {
                BigDecimal shortage = funding.signum() < 0 ? funding.abs() : BigDecimal.ZERO;
                adjustmentReason = firstText(dto.adjustmentReason(), dto.notes());
                if (adjustmentReason == null) {
                    Map<String, Object> refusal = body("code", "OPENING_SHORTAGE_REASON_REQUIRED", "message",
                            "Explain why the drawer holds less than its ledger before opening",
                            "drawerLedger", plain(ledger), "shortage", plain(shortage));
                    if (!otherShortages.isEmpty()) {
                        refusal.put("currencies", otherShortages);
                    }
                    throw bad(refusal);
                }
                if (permissionsOf(userId).contains(Permissions.CASH_SESSION__APPROVE_VARIANCE)) {
                    adjustmentApprover = userId;
                } else if (dto.approvedById() == null && dto.approverEmail() == null) {
                    Map<String, Object> refusal = body("code", "MANAGER_APPROVAL_REQUIRED", "message",
                            "Removing cash from the drawer at opening requires manager approval",
                            "drawerLedger", plain(ledger), "shortage", plain(shortage));
                    if (!otherShortages.isEmpty()) {
                        refusal.put("currencies", otherShortages);
                    }
                    throw bad(refusal);
                } else {
                    adjustmentApprover = (String) assertManagerApproval(dto.approvedById(), dto.approverEmail(), dto.managerPin(), userId,
                            Permissions.CASH_SESSION__APPROVE_VARIANCE, "removing cash from the drawer at opening").get("id");
                }
            }
            if (funding.signum() > 0 && dto.openingSourceAccountId() != null) {
                String sourceCategory = categoryOf(dto.openingSourceAccountId());
                if (sourceCategory == null || dto.openingSourceAccountId().equals(drawerId)
                        || !List.of("cash", "petty_cash", "bank").contains(sourceCategory)) {
                    throw ApiException.badRequest("Choose a different cash safe or bank funding account");
                }
                lockAccount(dto.openingSourceAccountId());
                if (funding.compareTo(SessionReconciliation.accountLedgerBalance(jdbc, organizationId,
                        dto.openingSourceAccountId())) > 0) {
                    throw ApiException.badRequest("The funding account has insufficient recorded funds");
                }
            } else if (funding.signum() > 0 && !autoAdjust) {
                throw ApiException.badRequest("Choose the source of added float and enter its reason");
            }
            Instant occurredAt = OccurredAt.resolveRecorded(dto.occurredAt(), "cash_session.open");
            Instant at = occurredAt != null ? occurredAt : Instant.now();
            ZoneId zone = OrgDates.orgTimezone(jdbc, organizationId);
            String id = UUID.randomUUID().toString();
            Map<String, Map<String, Object>> openingAccounts = recon.accountObservations(organizationId, dto.openingAccounts());
            jdbc.sql("INSERT INTO \"CashSession\" (id, \"organizationId\", \"businessDate\", \"cashRegisterId\", \"branchId\","
                            + " \"drawerAccountId\", \"registerLocationId\", \"userId\", status, \"openingFloat\", \"openingAccounts\","
                            + " \"openingDenomination\", notes, \"openedAt\", \"updatedAt\")"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'open', ?, ?::jsonb, ?::jsonb, ?, ?, now())")
                    .params(id, organizationId, java.sql.Date.valueOf(OrgDates.tradingDate(at, zone).atZone(java.time.ZoneOffset.UTC).toLocalDate()),
                            dto.cashRegisterId(), register.get("branchId"), drawerId, register.get("locationId"), userId,
                            openingFloat, EntityJson.toJson(openingAccounts), sanitizeDenomination(dto.openingDenomination()),
                            dto.notes(), occurredAt != null ? FiscalPeriodControl.ts(occurredAt)
                                    : FiscalPeriodControl.ts(Instant.now()))
                    .update();
            if (funding.signum() > 0) {
                if (dto.openingSourceAccountId() != null) {
                    posting.post(PostingRequest.of("CASH", at, "Opening float: " + dto.notes(), "cash_session_opening", id,
                            "cash_session_opening:" + id, List.of(PostingRequest.Line.debit(drawerId, plain(funding), null),
                                    PostingRequest.Line.credit(dto.openingSourceAccountId(), plain(funding), null))));
                } else {
                    posting.post(PostingRequest.of("CASH", at, "Opening adjustment: cash added to the drawer (owner cash-in)"
                            + " to match the declared opening float", "cash_session_opening", id, "cash_session_opening:" + id,
                            List.of(PostingRequest.Line.debit(drawerId, plain(funding), null),
                                    PostingRequest.Line.credit(clearingId, plain(funding), null))));
                }
            } else if (funding.signum() < 0) {
                posting.post(PostingRequest.of("CASH", at, "Opening adjustment: cash withdrawn from the drawer to match the"
                        + " declared opening float — " + adjustmentReason, "cash_session_opening", id, "cash_session_opening:" + id,
                        List.of(PostingRequest.Line.debit(clearingId, plain(funding.abs()), null),
                                PostingRequest.Line.credit(drawerId, plain(funding.abs()), null))));
            }
            sessionCurrencies.open(id, (String) register.get("branchId"), otherDrawers, clearingId, at,
                    adjustmentReason);
            Map<String, Object> values = body("cashRegisterId", dto.cashRegisterId(), "openingFloat", plain(openingFloat));
            if (!otherDrawers.isEmpty()) {
                values.put("currencies", otherDrawers.stream().map(o -> body("currency", o.currency(), "openingFloat",
                        plain(o.amount()), "drawerLedger", plain(o.ledger()))).toList());
                if (!otherShortages.isEmpty() && funding.signum() >= 0) {
                    values.put("adjustmentReason", adjustmentReason);
                    values.put("adjustmentApprovedById", adjustmentApprover);
                }
            }
            if (funding.signum() != 0) {
                values.put("autoAdjusted", autoAdjust);
                values.put("drawerLedger", plain(ledger));
                values.put("adjustment", plain(funding.abs()));
                values.put("adjustmentKind", funding.signum() > 0 ? "cash_in" : "withdrawal");
                if (adjustmentReason != null) {
                    values.put("adjustmentReason", adjustmentReason);
                    values.put("adjustmentApprovedById", adjustmentApprover);
                }
            }
            audit.recordInTx(AuditInput.of("CashSession", id, "create", null, values));
            AfterCommit.run(() -> events.publish("cash.session.opened", Map.of("organizationId", organizationId,
                    "sessionId", id, "cashRegisterId", dto.cashRegisterId())));
            Map<String, Object> session = session(id);
            BusinessOutcome.record(jdbc, session, true);
            return session;
        });
    }

    // ------------------------------------------------------------------ close

    /** Close a shift (any {@code cash_session:close} holder may close any open shift); {@code force} for managers. */
    public Map<String, Object> close(CloseInput dto, boolean force) {
        String organizationId = org();
        String actorId = TenantContext.userId();
        if (actorId == null) {
            throw ApiException.badRequest("No user in tenant context");
        }
        BigDecimal counted = dto.closingCounted();
        if (counted == null || counted.signum() < 0) {
            throw ApiException.badRequest("Counted cash cannot be negative");
        }
        assertDenominationTotal(dto.closingDenomination(), counted, "closing count");
        if (force) {
            if (dto.sessionId() == null) {
                throw ApiException.badRequest("Choose the shift to force-close");
            }
            if (dto.notes() == null || dto.notes().trim().isEmpty()) {
                throw ApiException.badRequest("A reason is required to force-close a shift");
            }
        }
        drainStockPostings(dto.sessionId() != null ? dto.sessionId()
                : jdbc.sql("SELECT id FROM \"CashSession\" WHERE \"organizationId\" = ? AND \"userId\" = ? AND status = 'open'"
                        + " ORDER BY \"openedAt\" LIMIT 1")
                        .params(organizationId, actorId).query(String.class).optional().orElse(null));
        return inTx(() -> {
            Map<String, Object> found = dto.sessionId() != null ? session(dto.sessionId()) : requireOpenSession();
            if (found == null) {
                throw ApiException.notFound("No open cash session");
            }
            if (force && actorId.equals(found.get("userId"))) {
                throw ApiException.forbidden("Close your own shift normally; force-close is for another cashier's shift");
            }
            boolean onBehalf = !force && !actorId.equals(found.get("userId"));
            Map<String, Object> s = lockOpenSession((String) found.get("id"));
            assertNoUnresolvedSyncMoney(s, dto, actorId);
            // Pending (not yet pushed) operations are not failures: they only warn. Rejected ones block (above).
            double pending = dto.pendingSyncCount() == null ? 0 : dto.pendingSyncCount().doubleValue();
            if (pending > 0) {
                log.warn("Closing shift {} with {} client-reported pending sync(s)", s.get("id"), pending);
                assertPendingSyncOverride(s, (long) Math.ceil(pending), dto, actorId);
            }
            Closing closing = validateClosing(s, counted, dto.closingAccounts(), dto.uncountedAccounts(),
                    dto.varianceReason(), Boolean.TRUE.equals(dto.autoAdjustCash()),
                    force ? new Approval(actorId, null, null, null)
                            : new Approval(null, dto.approvedById(), dto.approverEmail(), dto.managerPin()), false,
                    dto.closingCurrencies());
            if (closing.autoDirection() != null) {
                applyClosingCashAdjustment(s, closing.autoDirection(), closing.autoAmount());
                BigDecimal expected = computeExpected(s);
                closing = closing.withRecomputed(recon.reconcileSession(organizationId, s), expected, counted.subtract(expected));
            }
            Instant occurred = OccurredAt.resolveRecorded(dto.occurredAt(), "cash_session.close");
            Instant closedAt = occurred != null ? occurred : Instant.now();
            String closedForNote = onBehalf ? closedOnBehalfNote(actorId, (String) s.get("userId")) : null;
            String notes;
            if (force) {
                notes = (s.get("notes") != null ? s.get("notes") + " | " : "") + "Force-closed by manager: " + dto.notes().trim();
            } else {
                List<String> parts = new ArrayList<>();
                String base = dto.notes() != null ? dto.notes() : (String) s.get("notes");
                if (base != null && !base.isEmpty()) {
                    parts.add(base);
                }
                if (closedForNote != null) {
                    parts.add(closedForNote);
                }
                notes = parts.isEmpty() ? null : String.join(" | ", parts);
            }
            finishClosing(s, closing, counted, closedAt, notes, dto.closingDenomination(),
                    body("kind", force ? "force_close" : "close", "actorId", actorId));
            Closing done = closing;
            String sid = (String) s.get("id");
            AfterCommit.run(() -> events.publish("cash.session.closed", Map.of("organizationId", organizationId,
                    "sessionId", sid, "expected", plain(done.expected()), "counted", plain(counted),
                    "variance", plain(done.difference()))));
            Map<String, Object> result = session(sid);
            // ADR-S106: what each drawer of another currency was counted at, as a handover answers it (absent for a
            // shift without one), so the till states the result of the whole drawer.
            if (!done.currencies().isEmpty()) {
                result.put("currencies", CashSessionCurrencies.views(done.currencies()));
            }
            BusinessOutcome.record(jdbc, result, true);
            return result;
        });
    }

    /** Shift handover: close the outgoing shift and open the incoming one carrying the counted cash forward. */
    public Map<String, Object> handover(HandoverInput dto) {
        String organizationId = org();
        BigDecimal counted = dto.closingCounted();
        if (counted == null || counted.signum() < 0) {
            throw ApiException.badRequest("Counted cash cannot be negative");
        }
        assertDenominationTotal(dto.closingDenomination(), counted, "closing count");
        BigDecimal opening = dto.openingFloat() != null ? dto.openingFloat() : counted;
        if (opening.compareTo(counted) != 0) {
            throw ApiException.badRequest("Handover must carry the counted physical cash; record float changes as a separate movement");
        }
        String approver = dto.approvedById();
        if (approver == null && dto.approval().required()) {
            throw ApiException.badRequest("A manager must approve the handover");
        }
        drainStockPostings(jdbc.sql("SELECT id FROM \"CashSession\" WHERE \"organizationId\" = ? AND \"cashRegisterId\" = ?"
                + " AND status = 'open' LIMIT 1").params(organizationId, dto.cashRegisterId()).query(String.class).optional().orElse(null));
        return inTx(() -> {
            jdbc.sql("SELECT id FROM \"CashRegister\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                    .params(dto.cashRegisterId(), organizationId).query(String.class).list();
            String foundId = jdbc.sql("SELECT id FROM \"CashSession\" WHERE \"organizationId\" = ? AND \"cashRegisterId\" = ?"
                    + " AND status = 'open' LIMIT 1").params(organizationId, dto.cashRegisterId()).query(String.class).optional().orElse(null);
            if (foundId == null) {
                throw ApiException.notFound("No open session on this register");
            }
            Map<String, Object> outgoing = lockOpenSession(foundId);
            if (dto.incomingUserId().equals(outgoing.get("userId"))) {
                throw ApiException.badRequest("The incoming cashier must be a different person");
            }
            boolean ownShift = approver != null && approver.equals(outgoing.get("userId"));
            if (approver != null && (ownShift || approver.equals(dto.incomingUserId()))
                    && !dto.approval().cashierMayApprove()) {
                throw ApiException.forbidden("The approving manager must be neither the outgoing nor the incoming cashier");
            }
            long incomingUser = jdbc.sql("SELECT count(*) FROM \"User\" WHERE id = ? AND \"organizationId\" = ? AND \"isActive\" = true"
                    + " AND \"deletedAt\" IS NULL").params(dto.incomingUserId(), organizationId).query(Long.class).single();
            if (incomingUser == 0) {
                throw ApiException.badRequest("Incoming cashier not found");
            }
            // Whoever hands over their own shift approves the handover, never what is missing in it: a difference is then
            // treated as at a normal close (listed for review, and from the company's limit on another manager).
            Closing closing = validateClosing(outgoing, counted, dto.closingAccounts(), dto.uncountedAccounts(),
                    dto.varianceReason(), false, new Approval(ownShift ? null : approver, null, null, null), true,
                    dto.closingCurrencies());
            finishClosing(outgoing, closing, counted, Instant.now(), (String) outgoing.get("notes"), dto.closingDenomination(),
                    body("kind", "handover_out", "actorId", TenantContext.userId(), "incomingUserId", dto.incomingUserId()));
            Map<String, Object> openingAccounts = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, Object>> e : closing.closingAccounts().entrySet()) {
                Map<String, Object> row = e.getValue();
                if (Boolean.TRUE.equals(row.get("notCounted"))) {
                    continue;
                }
                openingAccounts.put(e.getKey(), body("accountId", e.getKey(), "code", row.get("code"), "name", row.get("name"),
                        "accountType", row.get("accountType"), "observed", row.get("observed"), "ledger", row.get("ledger"),
                        "carriedFromSessionId", outgoing.get("id")));
            }
            String incomingId = UUID.randomUUID().toString();
            // The new shift belongs to the evening it continues, or to today when the old one was left open since an
            // earlier day: it kept the old date, and a whole day's cash was booked on the day before.
            java.time.LocalDate businessDate = (java.time.LocalDate) outgoing.get("businessDate");
            java.time.LocalDate today = OrgDates.tradingDate(Instant.now(), OrgDates.orgTimezone(jdbc, organizationId))
                    .atZone(java.time.ZoneOffset.UTC).toLocalDate();
            if (businessDate != null && businessDate.isBefore(today)) {
                businessDate = today;
            }
            jdbc.sql("INSERT INTO \"CashSession\" (id, \"organizationId\", \"cashRegisterId\", \"drawerAccountId\","
                            + " \"registerLocationId\", \"branchId\", \"businessDate\", \"userId\", status, \"openingFloat\","
                            + " \"openingAccounts\", \"openingDenomination\", notes, \"openedAt\", \"updatedAt\")"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'open', ?, ?::jsonb, ?::jsonb, ?, now(), now())")
                    .params(incomingId, organizationId, outgoing.get("cashRegisterId"), outgoing.get("drawerAccountId"),
                            outgoing.get("registerLocationId"), outgoing.get("branchId"),
                            businessDate == null ? null : java.sql.Date.valueOf(businessDate),
                            dto.incomingUserId(), opening, EntityJson.toJson(openingAccounts),
                            sanitizeDenomination(dto.closingDenomination()),
                            dto.notes() != null ? dto.notes() : "Opened by handover from session " + outgoing.get("id"))
                    .update();
            // ADR-S106: the drawers of other currencies go to the incoming cashier with what was counted in them
            sessionCurrencies.carry(incomingId, closing.currencies());
            // Post-parity (owner-approved 2026-11-10): open tabs of the outgoing shift move to the incoming one, so a
            // handover works in the middle of service (Nest refused it while any table was open in the organization).
            int carried = jdbc.sql("UPDATE \"Order\" SET \"cashSessionId\" = ?, \"updatedAt\" = now()"
                            + " WHERE \"organizationId\" = ? AND \"cashSessionId\" = ? AND \"invoiceId\" IS NULL"
                            + " AND status::text IN ('draft', 'confirmed', 'in_progress')")
                    .params(incomingId, organizationId, outgoing.get("id")).update();
            jdbc.sql("UPDATE \"PosHold\" SET \"cashSessionId\" = ?, \"updatedAt\" = now()"
                            + " WHERE \"organizationId\" = ? AND \"cashSessionId\" = ? AND status::text = 'open'")
                    .params(incomingId, organizationId, outgoing.get("id")).update();
            audit.recordInTx(AuditInput.of("CashSession", incomingId, "create", null, body("kind", "handover_in",
                    "handoverFromSessionId", outgoing.get("id"), "userId", dto.incomingUserId(), "openingFloat", plain(opening),
                    "approvedById", approver, "carriedOpenOrders", carried)));
            Map<String, Object> result = body("outgoingSessionId", outgoing.get("id"), "incomingSessionId", incomingId,
                    "expected", plain(closing.expected()), "counted", plain(counted), "variance", plain(closing.difference()));
            if (!closing.currencies().isEmpty()) {
                result.put("currencies", CashSessionCurrencies.views(closing.currencies()));
            }
            AfterCommit.run(() -> events.publish("cash.session.handover", body("organizationId", organizationId,
                    "outgoingSessionId", outgoing.get("id"), "incomingSessionId", incomingId,
                    "cashRegisterId", outgoing.get("cashRegisterId"), "incomingUserId", dto.incomingUserId(),
                    "variance", plain(closing.difference()))));
            BusinessOutcome.record(jdbc, result, true);
            return result;
        });
    }

    private String closedOnBehalfNote(String actorId, String cashierId) {
        return "Closed by " + userName(actorId) + " on behalf of " + userName(cashierId);
    }

    private String userName(String id) {
        if (id == null) {
            return "unknown";
        }
        Map<String, Object> u = SqlRows.one(jdbc.sql("SELECT \"firstName\", \"lastName\", email FROM \"User\" WHERE id = ?"
                + " AND \"organizationId\" = ?").params(id, org()));
        if (u == null) {
            return "unknown";
        }
        String name = (String.valueOf(u.get("firstName") == null ? "" : u.get("firstName")) + " "
                + (u.get("lastName") == null ? "" : u.get("lastName"))).trim();
        return name.isEmpty() ? (String) u.get("email") : name;
    }

    /** The reconciliation a refused close answers with: without the drawer's cash when the caller closes blind. */
    private Map<String, Object> refusalView(Map<String, Object> session, Map<String, Object> reconciliation) {
        return blindFor(session) ? blind(reconciliation, session) : reconciliation;
    }

    /** The reason a shift closed offline carries when its till saw no difference and so asked for none. */
    static final String UNSEEN_AT_THE_TILL = "Not seen at the till: its own figures matched the count when it closed offline";
    /** Follows the cashier's reason when the difference they explained is not the one in the books. */
    static final String NOT_ALL_SEEN = " (the books expected another amount than the till)";

    /** What the till of a replayed close expected by its own records ({@link OfflineReplay#TILL_EXPECTED}). */
    private record TillExpected(Map<?, ?> said) {

        static TillExpected stated() {
            return new TillExpected(OfflineReplay.stated(OfflineReplay.TILL_EXPECTED) instanceof Map<?, ?> m ? m : Map.of());
        }

        boolean otherCash(BigDecimal books) {
            return other(said.get("cash"), books);
        }

        /** The same for one of its {@code currencies} or {@code accounts}. */
        boolean other(String part, String key, BigDecimal books) {
            return said.get(part) instanceof Map<?, ?> m && other(m.get(key), books);
        }

        /** Whether the till expected something else than the {@code books}; no when it did not say. */
        private static boolean other(Object till, BigDecimal books) {
            return till instanceof Number n && new BigDecimal(n.toString()).subtract(books).abs()
                    .compareTo(new BigDecimal("0.005")) > 0;
        }
    }

    /** The single closing rule set (close, force-close, handover). */
    @SuppressWarnings("unchecked")
    private Closing validateClosing(Map<String, Object> session, BigDecimal counted, Map<String, Object> observedInput,
            Map<String, Object> uncountedInput, String varianceReason, boolean autoAdjustCash, Approval approval,
            boolean carryOpenOrders, List<Map<String, Object>> closingCurrencies) {
        String organizationId = org();
        // One floor per branch (see SessionReconciliation#SAME_BRANCH): closes of different branches no longer queue.
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext(?))::text")
                .param("pos-floor-close:" + organizationId + ":" + session.get("branchId"))
                .query(String.class).single();
        Map<String, Object> reconciliation = recon.reconcileSession(organizationId, session);
        long openOrderCount = ((Number) reconciliation.get("openOrderCount")).longValue();
        if (openOrderCount > 0 && !carryOpenOrders) {
            throw bad(body("code", "OPEN_ORDERS", "message", openOrderCount + " open order(s) must be settled or voided before"
                    + " closing — resolve unsettled orders first", "openOrderCount", openOrderCount,
                    "openOrders", reconciliation.get("openOrders"), "reconciliation", refusalView(session, reconciliation)));
        }
        if (((Number) reconciliation.get("pendingPayments")).longValue() > 0
                || !((List<String>) reconciliation.get("issues")).isEmpty()) {
            throw bad(body("code", "RECONCILIATION_ISSUES", "message",
                    "Resolve unsettled orders, payments and posting differences before closing", "reconciliation",
                    refusalView(session, reconciliation)));
        }
        // ADR-S106 rule 12: a close from a till's own queue was counted and left hours ago. For every difference the till
        // saw it asked a reason and a manager. What it could not see (a price the office had changed, a payment method it
        // did not know yet) comes without them; there is nobody left to ask, and sent again it would say the same. The
        // shift is closed and listed for review: refused, it stayed open and stopped every later sale of that till. So
        // is one with both: who approved 30,000 short at the till has not approved the 70,000 over in the books.
        boolean offline = OfflineReplay.active();
        TillExpected till = TillExpected.stated();
        boolean otherFigures = false;
        boolean[] review = {false};
        Map<String, Object>[] manager = new Map[1];
        java.util.function.Function<String, Map<String, Object>> approve = actionLabel -> {
            if (manager[0] != null) {
                return manager[0];
            }
            if (offline && blank(approval.approverId()) && blank(approval.approverEmail())) {
                review[0] = true;
                return Map.of();
            }
            if (approval.verifiedManagerId() != null) {
                Map<String, Object> m = SqlRows.one(jdbc.sql("SELECT id FROM \"User\" WHERE id = ? AND \"organizationId\" = ?"
                        + " AND \"isActive\" = true AND \"deletedAt\" IS NULL").params(approval.verifiedManagerId(), organizationId));
                if (m == null) {
                    throw ApiException.notFound("Approving manager not found");
                }
                if (m.get("id").equals(session.get("userId"))) {
                    throw ApiException.forbidden("The session cashier cannot approve " + actionLabel);
                }
                if (!permissionsOf((String) m.get("id")).contains("cash_session:approve_variance")) {
                    throw ApiException.forbidden("Approver does not hold cash_session:approve_variance");
                }
                manager[0] = m;
            } else {
                manager[0] = assertManagerApproval(approval.approverId(), approval.approverEmail(), approval.managerPin(),
                        (String) session.get("userId"), "cash_session:approve_variance", actionLabel);
            }
            return manager[0];
        };
        if (approval.verifiedManagerId() != null) {
            approve.apply("this shift close");
        }
        String reason = varianceReason == null || varianceReason.trim().isEmpty() ? null : varianceReason.trim();
        List<Map<String, Object>> tracked = SqlRows.list(jdbc.sql("SELECT \"accountId\", label FROM \"PosPaymentMethod\""
                + " WHERE \"organizationId\" = ? AND \"isActive\" = true AND \"deletedAt\" IS NULL AND \"trackInShift\" = true"
                + " AND \"accountId\" IS NOT NULL").param(organizationId));
        Map<String, Object> observed = observedInput == null ? Map.of() : observedInput;
        Map<String, Object> uncounted = uncountedInput == null ? new LinkedHashMap<>()
                : new LinkedHashMap<>(uncountedInput);
        Set<String> trackedIds = new HashSet<>(recon.trackedTenderAccountIds());
        if (offline) {
            uncounted.keySet().retainAll(trackedIds); // the till still knew an account that is not counted any more
        }
        for (String id : uncounted.keySet()) {
            if (!trackedIds.contains(id)) {
                throw bad(body("code", "TENDER_NOT_COUNTED", "message", "Only tracked tender accounts can be marked as not counted"));
            }
            if (observed.containsKey(id)) {
                throw bad(body("code", "TENDER_NOT_COUNTED", "message", "An account cannot be both counted and not counted"));
            }
            Object why = uncounted.get(id);
            if (why == null || String.valueOf(why).trim().isEmpty()) {
                throw bad(body("code", "TENDER_NOT_COUNTED", "message", "Give a reason for every tender account that was not counted"));
            }
        }
        List<String> missing = new ArrayList<>();
        boolean unseen = false;
        for (Map<String, Object> m : tracked) {
            if (!trackedIds.contains(m.get("accountId"))) {
                continue; // ADR-S106: an account held in another currency is not counted at the close of a shift
            }
            if (!observed.containsKey(m.get("accountId")) && !uncounted.containsKey(m.get("accountId"))) {
                if (offline) {
                    uncounted.put((String) m.get("accountId"), "The till did not know this account when it was closed");
                    unseen = true;
                } else {
                    missing.add((String) m.get("label"));
                }
            }
        }
        if (!missing.isEmpty()) {
            throw bad(body("code", "TENDER_NOT_COUNTED", "message", "Enter closing balances for: " + String.join(", ", missing)
                    + " (or mark them not counted with a reason)"));
        }
        Map<String, Map<String, Object>> closingAccounts = recon.accountObservations(organizationId, observed);
        Map<String, Map<String, Object>> expectations = recon.sessionProviderExpectations(organizationId, session,
                closingAccounts.keySet());
        for (Map.Entry<String, Map<String, Object>> e : closingAccounts.entrySet()) {
            Map<String, Object> x = expectations.get(e.getKey());
            Map<String, Object> row = e.getValue();
            row.putAll(x);
            BigDecimal books = new BigDecimal((String) x.get("expected"));
            BigDecimal off = new BigDecimal((String) row.get("observed")).subtract(books);
            row.put("difference", plain(off));
            otherFigures |= off.signum() != 0 && till.other("accounts", e.getKey(), books);
        }
        if (!uncounted.isEmpty()) {
            Map<String, Object> m = approve.apply("uncounted tender balances");
            for (Map.Entry<String, Object> e : uncounted.entrySet()) {
                Map<String, Object> account = SqlRows.one(jdbc.sql("SELECT code, name FROM \"Account\" WHERE id = ? AND \"organizationId\" = ?")
                        .params(e.getKey(), organizationId));
                closingAccounts.put(e.getKey(), body("accountId", e.getKey(), "code", account == null ? null : account.get("code"),
                        "name", account == null ? null : account.get("name"), "notCounted", true,
                        "reason", String.valueOf(e.getValue()).trim(), "approvedById", m.get("id")));
            }
        }
        List<Map<String, Object>> providerDifferences = closingAccounts.values().stream()
                .filter(r -> !Boolean.TRUE.equals(r.get("notCounted")) && new BigDecimal((String) r.get("difference")).signum() != 0)
                .toList();
        if (!providerDifferences.isEmpty()) {
            if (reason == null && offline) {
                unseen = true;
            } else if (reason == null) {
                // a cashier who closes blind learns which account is off, not what it should hold
                boolean blind = blindFor(session);
                throw bad(body("code", "PROVIDER_BALANCE_VARIANCE", "message",
                        "Explain card, bank or mobile-money balance differences before closing", "requiresReason", true,
                        "requiresManagerApproval", true, "accounts", providerDifferences.stream().map(r -> body(
                                "accountId", r.get("accountId"), "name", r.get("name"),
                                "expected", blind ? null : r.get("expected"), "observed", r.get("observed"),
                                "difference", blind ? null : r.get("difference"))).toList()));
            } else {
                approve.apply("electronic tender balance differences");
            }
        }
        BigDecimal expected = computeExpected(session);
        BigDecimal difference = counted.subtract(expected);
        String varianceStatus = null;
        String approvedById = manager[0] == null ? null : (String) manager[0].get("id");
        String autoDirection = null;
        BigDecimal autoAmount = null;
        // Post-parity hardening (owner-approved 2026-11-10): an auto-adjusted close (offline/legacy callers only — the
        // HTTP route never forwards autoAdjustCash) still needs the reason and the threshold approval; the shortage is
        // booked as a pay-out AND the variance status is kept, so it cannot vanish from review.
        // ADR-S106 rule 11: each drawer of another currency is counted too. A difference in any currency needs the
        // reason, and the approval threshold looks at all the differences together, each at its carrying value
        // (an over in one currency does not hide a short in another).
        List<CashSessionCurrencies.Close> currencies = sessionCurrencies.planClosing(session, closingCurrencies);
        BigDecimal otherDifferences = currencies.stream().map(c -> c.differenceBase().abs())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        boolean otherDifference = currencies.stream().anyMatch(c -> c.difference().signum() != 0);
        if (difference.signum() != 0 || otherDifference) {
            if (reason == null && !offline) {
                throw bad(body("code", "CASH_VARIANCE_REASON_REQUIRED", "message",
                        "A variance reason is required when counted cash differs from expected"));
            }
            unseen |= reason == null;
            otherFigures |= difference.signum() != 0 && till.otherCash(expected) || currencies.stream().anyMatch(
                    c -> c.difference().signum() != 0 && till.other("currencies", c.currency(), c.expected()));
            boolean managerPresent = approval.verifiedManagerId() != null;
            if (managerPresent || difference.abs().add(otherDifferences)
                    .compareTo(varianceApprovalThreshold(organizationId)) >= 0) {
                approvedById = (String) approve.apply(managerPresent ? "the shift variance" : "a large cash variance").get("id");
                varianceStatus = "approved";
            } else {
                varianceStatus = "pending_review";
            }
            if (autoAdjustCash && difference.signum() != 0) {
                autoDirection = difference.signum() > 0 ? "pay_in" : "pay_out";
                autoAmount = difference.abs();
            }
        }
        if (unseen || otherFigures || review[0]) {
            varianceStatus = "pending_review";
            reason = reason == null ? UNSEEN_AT_THE_TILL : otherFigures ? reason + NOT_ALL_SEEN : reason;
        }
        return new Closing(reconciliation, closingAccounts, expected, difference, reason, varianceStatus, approvedById,
                autoDirection, autoAmount, currencies);
    }

    /** Freeze the count, the Z snapshot and the over/short journal. */
    @SuppressWarnings("unchecked")
    private void finishClosing(Map<String, Object> session, Closing closing, BigDecimal counted, Instant closedAt,
            String notes, Map<String, Object> closingDenomination, Map<String, Object> auditKind) {
        String organizationId = org();
        String sid = (String) session.get("id");
        Map<String, String> byMethod = computeByMethod(sid);
        int updated = jdbc.sql("UPDATE \"CashSession\" SET status = 'closed', \"closedAt\" = ?, \"closingCounted\" = ?,"
                        + " \"closingExpected\" = ?, \"closingDifference\" = ?, \"closingDenomination\" = ?::jsonb,"
                        + " \"closingByMethod\" = ?::jsonb, \"closingAccounts\" = ?::jsonb, \"varianceReason\" = ?,"
                        + " \"varianceStatus\" = ?, \"approvedById\" = ?, notes = ?, \"updatedAt\" = now()"
                        + " WHERE id = ? AND status = 'open'")
                .params(FiscalPeriodControl.ts(closedAt), counted, closing.expected(), closing.difference(),
                        sanitizeDenomination(closingDenomination), EntityJson.toJson(byMethod),
                        EntityJson.toJson(closing.closingAccounts()), closing.reason(), closing.varianceStatus(),
                        closing.approvedById(), notes, sid)
                .update();
        if (updated == 0) {
            throw ApiException.badRequest("The register session is no longer open");
        }
        Map<String, Object> report = new LinkedHashMap<>((Map<String, Object>) closing.reconciliation().get("report"));
        report.put("accounts", closing.reconciliation().get("accounts"));
        report.put("openingAccounts", session.get("openingAccounts"));
        report.put("closingAccounts", closing.closingAccounts());
        report.put("closingDenomination", closingDenomination);
        report.put("closingCounted", plain(counted));
        report.put("closingExpected", plain(closing.expected()));
        report.put("closingDifference", plain(closing.difference()));
        report.put("varianceReason", closing.reason());
        report.put("varianceStatus", closing.varianceStatus());
        report.put("approvedById", closing.approvedById());
        report.put("closeKind", auditKind.get("kind"));
        // ADR-S106: the over or short of each other currency is posted and its count frozen before the Z snapshot, so
        // the snapshot shows each drawer as the ledger holds it after the close
        sessionCurrencies.finish(session, closing.currencies(), shiftPostingDate(session));
        if (!closing.currencies().isEmpty()) {
            report.put("currencies", sessionCurrencies.block(organizationId, sid));
        }
        jdbc.sql("INSERT INTO \"PosReportSnapshot\" (id, \"organizationId\", \"cashSessionId\", \"reportData\", kind)"
                        + " VALUES (?, ?, ?, ?::jsonb, 'z')")
                .params(UUID.randomUUID().toString(), organizationId, sid, EntityJson.toJson(report))
                .update();
        if (closing.difference().signum() != 0) {
            postVarianceGl(session, closing.difference());
        }
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("status", "closed");
        values.putAll(auditKind);
        values.put("counted", plain(counted));
        values.put("expected", plain(closing.expected()));
        values.put("closingDifference", plain(closing.difference()));
        values.put("varianceReason", closing.reason());
        values.put("varianceStatus", closing.varianceStatus());
        values.put("approvedById", closing.approvedById());
        if (!closing.currencies().isEmpty()) {
            values.put("currencies", CashSessionCurrencies.views(closing.currencies()));
        }
        audit.recordInTx(AuditInput.of("CashSession", sid, "update", Map.of("status", "open"), values));
    }

    // ------------------------------------------------------------------ movements

    /** Record a manual movement (pay-in, pay-out, adjustment) on the caller's own open session. */
    public Map<String, Object> recordMovement(String sessionId, MovementInput dto) {
        String organizationId = org();
        BigDecimal amount = dto.amount();
        if (dto.movementType() == null || !List.of("pay_in", "pay_out", "adjustment").contains(dto.movementType())) {
            throw ApiException.badRequest("Movement type must be pay_in, pay_out or adjustment");
        }
        if (amount == null || amount.signum() == 0) {
            throw ApiException.badRequest("Amount cannot be zero or non-finite");
        }
        if (("pay_in".equals(dto.movementType()) || "pay_out".equals(dto.movementType())) && amount.signum() < 0) {
            throw ApiException.badRequest(dto.movementType() + " amount must be positive");
        }
        if (dto.reason() == null || dto.reason().trim().isEmpty()) {
            throw ApiException.badRequest("A reason is required for a cash movement");
        }
        if (dto.counterpartAccountId() == null || dto.counterpartAccountId().isEmpty()) {
            throw ApiException.badRequest("Select the expense, safe or transfer account for this movement");
        }
        if (dto.correctionOfSessionId() != null && !"adjustment".equals(dto.movementType())) {
            throw ApiException.badRequest("Corrections to a closed shift are recorded as adjustments");
        }
        return inTx(() -> {
            Map<String, Object> s = sessionId != null ? session(sessionId) : requireOpenSession();
            if (s == null) {
                throw ApiException.notFound("No open cash session");
            }
            lockOpenSession((String) s.get("id"));
            if (!"open".equals(s.get("status"))) {
                throw ApiException.badRequest("Session is not open");
            }
            if (!Objects.equals(s.get("userId"), TenantContext.userId())) {
                throw ApiException.forbidden("This cash session belongs to a different cashier");
            }
            boolean otherCurrency = dto.currency() != null && !dto.currency().isBlank()
                    && !dto.currency().trim().equalsIgnoreCase(posting.baseCurrency());
            if (otherCurrency && dto.correctionOfSessionId() != null) {
                throw ApiException.badRequest("A correction to a closed shift is recorded in the company's currency");
            }
            if (!otherCurrency && ("pay_out".equals(dto.movementType()) || amount.signum() < 0)
                    && amount.abs().compareTo(computeExpected(s)) > 0) {
                throw ApiException.badRequest("The drawer does not contain enough cash for this movement");
            }
            assertMovementCounterpart(s, dto.movementType(), dto.counterpartAccountId());
            if (dto.correctionOfSessionId() != null) {
                Map<String, Object> corrected = session(dto.correctionOfSessionId());
                if (corrected == null || "open".equals(corrected.get("status"))) {
                    throw ApiException.badRequest("Corrections must reference a closed shift");
                }
                if (corrected.get("id").equals(s.get("id"))) {
                    throw ApiException.badRequest("A shift cannot correct itself");
                }
                if (!TenantContext.has("cash_session:correct")) {
                    throw ApiException.forbidden("Posting a correction to a closed shift requires cash_session:correct");
                }
            }
            if ("pay_out".equals(dto.movementType()) || "adjustment".equals(dto.movementType())) {
                assertManagerApproval(dto.approvedById(), dto.approverEmail(), dto.managerPin(), (String) s.get("userId"),
                        "cash_session:cash_out", "adjustment".equals(dto.movementType()) ? "a cash adjustment" : "a cash pay-out");
            }
            Instant occurredAt = OccurredAt.resolveRecorded(dto.occurredAt(), "cash_session.movement");
            if (otherCurrency) {
                // ADR-S106 rule 11: a pay-in, pay-out or adjustment of a drawer of another currency
                Map<String, Object> moved = sessionCurrencies.movement(s, dto.movementType(), dto.currency(), amount,
                        dto.reason(), dto.counterpartAccountId(), shiftPostingDate(s));
                audit.recordInTx(AuditInput.of("CashCurrencyMovement", (String) moved.get("id"), "create", null,
                        body("cashSessionId", s.get("id"), "movementType", dto.movementType(), "currency",
                                moved.get("currencyCode"), "amount", plain(amount), "approvedById", dto.approvedById())));
                AfterCommit.run(() -> events.publish("cash.movement.recorded", body("organizationId", organizationId,
                        "sessionId", s.get("id"), "movementId", moved.get("id"), "movementType", dto.movementType(),
                        "amount", plain(amount), "currency", moved.get("currencyCode"))));
                BusinessOutcome.record(jdbc, moved, true);
                return moved;
            }
            String movementId = UUID.randomUUID().toString();
            jdbc.sql("INSERT INTO \"CashMovement\" (id, \"organizationId\", \"cashSessionId\", \"movementType\", amount, reason,"
                            + " \"counterpartAccountId\", \"correctionOfSessionId\", \"performedBy\", \"createdAt\")"
                            + " VALUES (?, ?, ?, ?::\"CashMovementType\", ?, ?, ?, ?, ?, ?)")
                    .params(movementId, organizationId, s.get("id"), dto.movementType(), amount, dto.reason(),
                            dto.counterpartAccountId(), dto.correctionOfSessionId(), TenantContext.userId(),
                            FiscalPeriodControl.ts(occurredAt != null ? occurredAt : Instant.now()))
                    .update();
            postMovementGl(s, dto.movementType(), amount, movementId, dto.reason(), dto.counterpartAccountId());
            audit.recordInTx(AuditInput.of("CashMovement", movementId, "create", null, body("cashSessionId", s.get("id"),
                    "movementType", dto.movementType(), "amount", plain(amount), "approvedById", dto.approvedById(),
                    "correctionOfSessionId", dto.correctionOfSessionId())));
            AfterCommit.run(() -> events.publish("cash.movement.recorded", body("organizationId", organizationId,
                    "sessionId", s.get("id"), "movementId", movementId, "movementType", dto.movementType(),
                    "amount", plain(amount))));
            Map<String, Object> movement = movement(movementId);
            BusinessOutcome.record(jdbc, movement, true);
            return movement;
        });
    }

    private Map<String, Object> movement(String id) {
        return SqlRows.one(jdbc.sql("SELECT * FROM \"CashMovement\" WHERE id = ?").param(id));
    }

    /** Record a sale or refund against an open session (called by payments, inside their transaction). */
    public Map<String, Object> recordSaleOrRefund(String sessionId, String paymentId, String movementType, BigDecimal amount) {
        lockOpenSession(sessionId);
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"CashMovement\" (id, \"organizationId\", \"cashSessionId\", \"movementType\", amount, \"paymentId\","
                        + " \"performedBy\") VALUES (?, ?, ?, ?::\"CashMovementType\", ?, ?, ?)")
                .params(id, org(), sessionId, movementType, amount, paymentId, TenantContext.userId()).update();
        return movement(id);
    }

    /** Drawer pay-out settling an external document whose own journal owns the GL leg. */
    public Map<String, Object> recordExternalPayOut(String sessionId, BigDecimal amount, String reason, String journalEntryId) {
        Map<String, Object> s = lockOpenSession(sessionId);
        if (amount.compareTo(computeExpected(s)) > 0) {
            throw ApiException.badRequest("The drawer has insufficient cash for this payout");
        }
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"CashMovement\" (id, \"organizationId\", \"cashSessionId\", \"movementType\", amount, reason,"
                        + " \"journalEntryId\", \"performedBy\") VALUES (?, ?, ?, 'pay_out', ?, ?, ?, ?)")
                .params(id, org(), sessionId, amount, reason, journalEntryId, TenantContext.userId()).update();
        return movement(id);
    }

    /**
     * ADR-S106 section 21: cash of another currency that is to leave an open shift's drawer for an external document
     * whose own journal owns the GL legs. Locks the shift, then the drawer; writes nothing. The caller posts, then
     * records it with {@link #recordExternalPayOut(String, CashSessionCurrencies.PayOut, BigDecimal, String, String)}.
     */
    public CashSessionCurrencies.PayOut planExternalPayOut(String sessionId, String currency, BigDecimal amount) {
        return sessionCurrencies.planPayOut(lockOpenSession(sessionId), currency, amount);
    }

    /** The rate of a planned pay-out that settles {@code value}: {@link CashSessionCurrencies#payOutRate}. */
    public CurrencyService.Resolution payOutRate(CashSessionCurrencies.PayOut out, BigDecimal value, Instant at) {
        return sessionCurrencies.payOutRate(out, value, at);
    }

    /**
     * The drawer movements of a planned pay-out: the other currency out and, when there was change ({@code change}),
     * the company's own cash that came back into the same shift's drawer. One journal entry owns both.
     */
    public void recordExternalPayOut(String sessionId, CashSessionCurrencies.PayOut out, BigDecimal change,
            String reason, String journalEntryId) {
        sessionCurrencies.recordPayOut(sessionId, out, reason, journalEntryId);
        if (change.signum() > 0) {
            jdbc.sql("INSERT INTO \"CashMovement\" (id, \"organizationId\", \"cashSessionId\", \"movementType\","
                            + " amount, reason, \"journalEntryId\", \"performedBy\")"
                            + " VALUES (?, ?, ?, 'pay_in', ?, ?, ?, ?)")
                    .params(UUID.randomUUID().toString(), org(), sessionId, change, "Change · " + reason,
                            journalEntryId, TenantContext.userId()).update();
        }
    }

    /**
     * ADR-S106 section 21: the currencies cash can be paid out in from the open shift of a register (without one: the
     * caller's own shift). {@code baseCurrency} is the company's; {@code currencies} are those the shift keeps a drawer
     * in, with the rate the shop gives them out at ({@code rate}, null without one), and is empty without an open
     * shift. {@code holds} is what the drawer should hold; null for a caller who may not see shifts or closes them
     * blind.
     */
    public Map<String, Object> payOutCurrencies(String cashRegisterId) {
        return inTx(() -> {
            Map<String, Object> s = findOpen(cashRegisterId);
            String sessionId = s == null ? null : (String) s.get("id");
            Map<String, String> holds = sessionId == null || !TenantContext.has(Permissions.CASH_SESSION__READ) ? null
                    : visibleDrawerHoldings(sessionId);
            List<Map<String, Object>> currencies = new ArrayList<>();
            for (Map<String, Object> c : sessionId == null ? List.<Map<String, Object>>of()
                    : sessionCurrencies.shiftCurrencies(sessionId)) {
                String code = (String) c.get("currency");
                currencies.add(body("currencyCode", code, "decimals", c.get("decimals"), "rate",
                        TillRateService.num(sessionCurrencies.givingRate(code)), "holds", holds == null ? null
                                : holds.getOrDefault(code, "0")));
            }
            String base = posting.baseCurrency();
            return body("cashSessionId", sessionId, "baseCurrency", body("currencyCode", base, "decimals",
                    sessionCurrencies.scale(base), "holds", holds == null ? null : holds.get(base)), "currencies",
                    currencies);
        });
    }

    /**
     * A drawer movement another module records inside its own transaction, with its GL (pay-in Dr drawer / Cr
     * counterpart; pay-out Dr counterpart / Cr drawer). ADR-S100 tips: a cash tip is a pay-in against Tips Payable, a
     * tip pay-out a pay-out from it. The caller owns permission and ownership checks; the session must be open and a
     * pay-out cannot exceed the drawer's expected cash.
     */
    public Map<String, Object> recordSystemMovement(String sessionId, String movementType, BigDecimal amount,
            String reason, String counterpartAccountId) {
        if (!List.of("pay_in", "pay_out").contains(movementType) || amount == null || amount.signum() <= 0) {
            throw ApiException.badRequest("A system movement is a positive pay_in or pay_out");
        }
        Map<String, Object> s = lockOpenSession(sessionId);
        if ("pay_out".equals(movementType) && amount.compareTo(computeExpected(s)) > 0) {
            throw ApiException.badRequest("The drawer does not contain enough cash for this movement");
        }
        assertMovementCounterpart(s, movementType, counterpartAccountId);
        String id = UUID.randomUUID().toString();
        // Wave C: the entry is posted first so the (append-only) movement row carries its journal link; the gift-card
        // and tip records read it from here.
        String entryId = postMovementGl(s, movementType, amount, id, reason, counterpartAccountId);
        jdbc.sql("INSERT INTO \"CashMovement\" (id, \"organizationId\", \"cashSessionId\", \"movementType\", amount, reason,"
                        + " \"counterpartAccountId\", \"performedBy\", \"journalEntryId\")"
                        + " VALUES (?, ?, ?, ?::\"CashMovementType\", ?, ?, ?, ?, ?)")
                .params(id, org(), sessionId, movementType, amount, reason, counterpartAccountId, TenantContext.userId(),
                        entryId)
                .update();
        return movement(id);
    }

    /**
     * Wave C: the posting date of a non-cash leg taken on a shift (a card tip, a gift card paid by card, a no-receipt
     * return): the shift's business date, as its cash legs use, so both halves of one shift land on the same day.
     */
    public Instant businessPostingDate(String sessionId) {
        return shiftPostingDate(sessionId == null ? null : session(sessionId));
    }

    // ------------------------------------------------------------------ reads

    /** The open session on a register (or the caller's own), with register and movements; {@code null} when none. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> findOpen(String cashRegisterId) {
        return inTx(() -> {
            Map<String, Object> s = cashRegisterId != null
                    ? SqlRows.one(jdbc.sql("SELECT * FROM \"CashSession\" WHERE \"organizationId\" = ? AND status = 'open'"
                            + " AND \"cashRegisterId\" = ? LIMIT 1").params(org(), cashRegisterId))
                    : SqlRows.one(jdbc.sql("SELECT * FROM \"CashSession\" WHERE \"organizationId\" = ? AND status = 'open'"
                            + " AND \"userId\" = ? LIMIT 1").params(org(), TenantContext.userId()));
            if (s == null) {
                return null;
            }
            s.put("cashRegister", SqlRows.one(jdbc.sql("SELECT * FROM \"CashRegister\" WHERE id = ?").param(s.get("cashRegisterId"))));
            s.put("movements", SqlRows.list(jdbc.sql("SELECT * FROM \"CashMovement\" WHERE \"cashSessionId\" = ?"
                    + " ORDER BY \"createdAt\" ASC").param(s.get("id"))));
            if (blindFor(s)) {
                CashSessionCurrencies.blindMovements((List<Map<String, Object>>) s.get("movements"));
            }
            return s;
        });
    }

    /**
     * POS readiness W4: the open shift as a till shows it to staff who do not hold {@code cash_session:read} (a waiter
     * who signs in by PIN on a till whose shift a cashier opened). The shift on the named register, else the caller's
     * own. Identity only: no float, no counted or expected amounts, no movements.
     */
    public Map<String, Object> findOpenForTill(String cashRegisterId) {
        return inTx(() -> {
            String select = "SELECT s.id, s.\"cashRegisterId\", s.\"userId\", s.status, s.\"openedAt\", r.code, r.name,"
                    + " r.\"branchId\", r.\"locationId\" FROM \"CashSession\" s JOIN \"CashRegister\" r"
                    + " ON r.id = s.\"cashRegisterId\" WHERE s.\"organizationId\" = ? AND s.status = 'open'";
            Map<String, Object> s = cashRegisterId != null
                    ? SqlRows.one(jdbc.sql(select + " AND s.\"cashRegisterId\" = ? LIMIT 1").params(org(), cashRegisterId))
                    : SqlRows.one(jdbc.sql(select + " AND s.\"userId\" = ? LIMIT 1").params(org(), TenantContext.userId()));
            if (s == null) {
                return null;
            }
            Map<String, Object> register = new LinkedHashMap<>();
            register.put("id", s.get("cashRegisterId"));
            for (String key : List.of("code", "name", "branchId", "locationId")) {
                register.put(key, s.remove(key));
            }
            s.put("cashRegister", register);
            return s;
        });
    }

    /**
     * POS readiness W5: the shifts that are open now, for a device that knows no register yet (a waiter's own tablet,
     * on which no cashier has signed in). The device joins one of them and remembers its register. Identity only, as
     * {@link #findOpenForTill}: the register, its branch, who opened the shift and when; no amounts.
     */
    public List<Map<String, Object>> openTills() {
        return inTx(() -> {
            List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT s.id, s.\"cashRegisterId\", s.\"userId\","
                    + " s.status, s.\"openedAt\", r.code, r.name, r.\"branchId\", r.\"locationId\","
                    + " b.name AS \"branchName\","
                    + " NULLIF(TRIM(CONCAT(u.\"firstName\", ' ', u.\"lastName\")), '') AS \"cashierName\""
                    + " FROM \"CashSession\" s JOIN \"CashRegister\" r ON r.id = s.\"cashRegisterId\""
                    + " LEFT JOIN \"Branch\" b ON b.id = r.\"branchId\" LEFT JOIN \"User\" u ON u.id = s.\"userId\""
                    + " WHERE s.\"organizationId\" = ? AND s.status = 'open' ORDER BY r.code, s.\"openedAt\"")
                    .param(org()));
            for (Map<String, Object> s : rows) {
                Map<String, Object> register = new LinkedHashMap<>();
                register.put("id", s.get("cashRegisterId"));
                for (String key : List.of("code", "name", "branchId", "locationId", "branchName")) {
                    register.put(key, s.remove(key));
                }
                s.put("cashRegister", register);
            }
            return rows;
        });
    }

    /** Read-only expected cash. */
    public BigDecimal expectedCash(String sessionId) {
        return inTx(() -> {
            Map<String, Object> s = SqlRows.one(jdbc.sql("SELECT * FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(sessionId, org()));
            if (s == null) {
                throw ApiException.notFound("Cash session not found");
            }
            return computeExpected(s);
        });
    }

    /** Movements with running total (audit trail). */
    public Map<String, Object> getMovements(String sessionId) {
        return inTx(() -> {
            Map<String, Object> s = session(sessionId);
            if (s == null) {
                throw ApiException.notFound("Cash session not found");
            }
            BigDecimal rt = SqlRows.dec(s, "openingFloat");
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, Object> m : SqlRows.list(jdbc.sql("SELECT m.*, p.\"paymentMethod\" AS p_method, p.reference AS p_ref"
                    + " FROM \"CashMovement\" m LEFT JOIN \"Payment\" p ON p.id = m.\"paymentId\""
                    + " WHERE m.\"cashSessionId\" = ? ORDER BY m.\"createdAt\" ASC").param(sessionId))) {
                BigDecimal amt = SqlRows.dec(m, "amount");
                String type = (String) m.get("movementType");
                rt = List.of("sale", "pay_in", "adjustment").contains(type) ? rt.add(amt) : rt.subtract(amt);
                rows.add(body("id", m.get("id"), "movementType", type, "amount", plain(amt), "reason", m.get("reason"),
                        "paymentMethod", m.get("p_method"), "paymentReference", m.get("p_ref"),
                        "performedBy", m.get("performedBy"), "createdAt", m.get("createdAt"), "runningTotal", plain(rt)));
            }
            Map<String, Object> view = body("id", s.get("id"), "cashRegister", registerBrief(s.get("cashRegisterId")),
                    "status", s.get("status"), "openedAt", s.get("openedAt"), "closedAt", s.get("closedAt"),
                    "openingFloat", plain(SqlRows.dec(s, "openingFloat")),
                    "closingCounted", decOrNull(s, "closingCounted"), "closingExpected", decOrNull(s, "closingExpected"),
                    "closingDifference", decOrNull(s, "closingDifference"), "notes", s.get("notes"),
                    "bankedAmount", decOrNull(s, "bankedAmount"), "bankName", s.get("bankName"),
                    "varianceReason", s.get("varianceReason"), "varianceStatus", s.get("varianceStatus"),
                    "approvedById", s.get("approvedById"));
            Map<String, Object> out = body("session", view, "movements", rows);
            // ADR-S106: the movements of the drawers of other currencies (absent for a shift without such a drawer)
            List<Map<String, Object>> other = sessionCurrencies.movements(org(), sessionId);
            if (!other.isEmpty()) {
                out.put("currencyMovements", other);
            }
            boolean blind = blindFor(s);
            if (blind) {
                CashSessionCurrencies.blindMovements(rows);
                CashSessionCurrencies.blindMovements(other);
            }
            // ADR-S106 section 20: every transaction with what came in and went out per currency (absent as above)
            out.putAll(cashBook.shift(org(), sessionId, blind));
            return out;
        });
    }

    private Map<String, Object> registerBrief(Object registerId) {
        return SqlRows.one(jdbc.sql("SELECT id, code, name FROM \"CashRegister\" WHERE id = ?").param(registerId));
    }

    private static List<String> ids(List<Map<String, Object>> rows) {
        return rows.stream().map(r -> (String) r.get("id")).toList();
    }

    private static String plainOrNull(BigDecimal v) {
        return v == null ? null : plain(v);
    }

    /** decimal or null; Nest: {@code x ? dec(x).toString() : null} (a zero decimal object is truthy). */
    private static String decOrNull(Map<String, Object> s, String key) {
        return s.get(key) == null ? null : plain(SqlRows.dec(s, key));
    }

    /** Paginated session history (newest first). */
    public Map<String, Object> history(int page, int perPage, String registerId) {
        return inTx(() -> {
            String where = " WHERE s.\"organizationId\" = :org" + (registerId != null ? " AND s.\"cashRegisterId\" = :reg" : "");
            var q = jdbc.sql("SELECT s.*, (SELECT count(*) FROM \"CashMovement\" m WHERE m.\"cashSessionId\" = s.id) AS mcount"
                    + " FROM \"CashSession\" s" + where + " ORDER BY s.\"openedAt\" DESC LIMIT :lim OFFSET :off")
                    .param("org", org()).param("lim", perPage).param("off", (page - 1) * perPage);
            var c = jdbc.sql("SELECT count(*) FROM \"CashSession\" s" + where).param("org", org());
            if (registerId != null) {
                q = q.param("reg", registerId);
                c = c.param("reg", registerId);
            }
            long total = c.query(Long.class).single();
            List<Map<String, Object>> data = new ArrayList<>();
            List<Map<String, Object>> shifts = SqlRows.list(q);
            Map<String, List<CashSessionCurrencies.Figures>> other = sessionCurrencies.figures(org(), ids(shifts));
            for (Map<String, Object> s : shifts) {
                data.add(body("id", s.get("id"), "cashRegister", registerBrief(s.get("cashRegisterId")),
                        "cashierName", cashierName(s), "status", s.get("status"),
                        "openedAt", s.get("openedAt"), "closedAt", s.get("closedAt"),
                        "openingFloat", plain(SqlRows.dec(s, "openingFloat")), "closingCounted", decOrNull(s, "closingCounted"),
                        "closingExpected", decOrNull(s, "closingExpected"), "closingDifference", decOrNull(s, "closingDifference"),
                        "bankedAmount", decOrNull(s, "bankedAmount"), "movementCount", ((Number) s.get("mcount")).longValue(),
                        "varianceReason", s.get("varianceReason"), "varianceStatus", s.get("varianceStatus"), "notes", s.get("notes")));
                if (other.containsKey((String) s.get("id"))) {
                    // ADR-S106: the drawers of other currencies (absent for a shift without one)
                    data.getLast().put("currencies", other.get((String) s.get("id")).stream().map(f -> body("currency",
                            f.currency(), "decimals", f.decimals(), "openingFloat", plain(f.opening()),
                            "closingExpected", plainOrNull(f.closingExpected()), "closingCounted",
                            plainOrNull(f.counted()), "closingDifference", plainOrNull(f.difference()))).toList());
                }
            }
            return body("data", data, "total", total, "page", page, "perPage", perPage,
                    "totalPages", (long) Math.ceil(total / (double) perPage));
        });
    }

    /** Session by id with its register brief and movement count; decimals as strings. */
    public Map<String, Object> findById(String id) {
        return inTx(() -> {
            Map<String, Object> s = session(id);
            if (s == null) {
                throw ApiException.notFound("Cash session not found");
            }
            s.put("cashRegister", registerBrief(s.get("cashRegisterId")));
            s.put("_count", Map.of("movements", jdbc.sql("SELECT count(*) FROM \"CashMovement\" WHERE \"cashSessionId\" = ?")
                    .param(id).query(Long.class).single()));
            s.put("openingFloat", plain(SqlRows.dec(s, "openingFloat")));
            s.put("closingCounted", decOrNull(s, "closingCounted"));
            s.put("closingExpected", decOrNull(s, "closingExpected"));
            s.put("closingDifference", decOrNull(s, "closingDifference"));
            // ADR-S106: the shift's drawers of other currencies (absent for a shift without one)
            List<Map<String, Object>> other = sessionCurrencies.block(org(), id);
            if (!other.isEmpty()) {
                if (blindFor(s)) {
                    other.forEach(CashSessionCurrencies::blind);
                }
                s.put("currencies", other);
            }
            return s;
        });
    }

    /**
     * POS readiness W3: the other side of the cash movements of an open shift. {@code safes} are the cash and petty-cash
     * accounts that are no register's drawer (a safe drop is a pay-out to one of them); {@code banks} are the bank
     * accounts (a deposit through {@link #recordBankDeposit}) and {@code wallets} the mobile-money ones;
     * {@code expenses} are what a cash-out may be spent on, cost of goods left out (goods are bought through
     * purchasing). Whoever may read accounts also gets the {@code owner}'s and the loans and other money {@code owed}.
     * The cashier holds no {@code account:read}, so the till cannot list accounts itself. No balance is returned.
     */
    public Map<String, Object> dropTargets(String sessionId) {
        String organizationId = org();
        Map<String, Object> s = session(sessionId);
        if (s == null) {
            throw ApiException.notFound("Cash session not found");
        }
        if (!Objects.equals(s.get("userId"), TenantContext.userId()) && !TenantContext.has("cash_session:reconcile")) {
            throw ApiException.forbidden("This cash session belongs to a different cashier");
        }
        String drawer = registerCashAccount(s);
        String functional = jdbc.sql("SELECT \"currencyCode\" FROM \"Organization\" WHERE id = ?").param(organizationId)
                .query(String.class).optional().orElse(null);
        List<Map<String, Object>> safes = new ArrayList<>();
        List<Map<String, Object>> banks = new ArrayList<>();
        List<Map<String, Object>> wallets = new ArrayList<>();
        for (Map<String, Object> a : SqlRows.list(jdbc.sql("SELECT a.id, a.code, a.name, a.\"bankName\", a.\"currencyId\","
                + " c.key AS cat_key FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\""
                + " WHERE a.\"organizationId\" = ? AND c.\"isCashEquivalent\" = true AND a.\"isActive\" = true"
                + " AND a.\"isPostable\" = true AND a.\"deletedAt\" IS NULL AND a.id <> ?"
                + " AND NOT EXISTS (SELECT 1 FROM \"CashRegister\" r WHERE r.\"organizationId\" = a.\"organizationId\""
                + " AND r.\"defaultAccountId\" = a.id AND r.\"deletedAt\" IS NULL)"
                + " AND NOT EXISTS (SELECT 1 FROM \"CashRegisterCurrencyAccount\" m WHERE m.\"organizationId\" ="
                + " a.\"organizationId\" AND m.\"accountId\" = a.id)"
                + " AND NOT EXISTS (SELECT 1 FROM \"CashSession\" o WHERE o.\"organizationId\" = a.\"organizationId\""
                + " AND o.status = 'open' AND o.\"drawerAccountId\" = a.id)"
                + " ORDER BY a.\"sortOrder\" ASC, a.code ASC").params(organizationId, drawer == null ? "" : drawer))) {
            Map<String, Object> row = body("id", a.get("id"), "code", a.get("code"), "name", a.get("name"));
            if (!List.of("cash", "petty_cash").contains(String.valueOf(a.get("cat_key")))) {
                row.put("bankName", a.get("bankName"));
                row.put("currencyId", a.get("currencyId"));
                ("bank".equals(a.get("cat_key")) ? banks : wallets).add(row);
            } else {
                // ADR-S106: a safe held in another currency says so; a safe in the company's own answers as before.
                Object held = a.get("currencyId");
                if (held != null && !String.valueOf(held).equalsIgnoreCase(functional)) {
                    row.put("currencyId", held);
                }
                safes.add(row);
            }
        }
        // a company whose tills' cash never goes to a bank is offered none (its deposits are not refused)
        CashSessionHooks h = hooks.getIfAvailable();
        Map<String, Object> out = body("sessionId", s.get("id"), "status", s.get("status"), "safes", safes, "banks",
                h == null || h.tillBanking() ? banks : List.of(), "wallets", wallets, "expenses",
                movementAccounts(organizationId, "expense"));
        if (TenantContext.has("account:read")) {
            out.put("owner", movementAccounts(organizationId, "equity"));
            out.put("owed", movementAccounts(organizationId, "liability"));
        }
        List<Map<String, Object>> currencies = sessionCurrencies.shiftCurrencies(sessionId);
        if (!currencies.isEmpty()) {
            out.put("currencies", currencies);
        }
        return out;
    }

    /**
     * The accounts of a kind that a person may name for drawer cash. Those the books post to by themselves (they are
     * mapped: exchange loss, price variance, cash over and short, goods received not invoiced) are left out, except the
     * general expense and the wages; so are the cost of goods and the customer and supplier control accounts.
     */
    private List<Map<String, Object>> movementAccounts(String organizationId, String classification) {
        String mapped = " (SELECT 1 FROM \"AccountMapping\" m WHERE m.\"organizationId\" = a.\"organizationId\""
                + " AND m.\"accountId\" = a.id AND m.\"deletedAt\" IS NULL";
        return SqlRows.list(jdbc.sql("SELECT a.id, a.code, a.name FROM \"Account\" a"
                + " JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\" WHERE a.\"organizationId\" = ?"
                + " AND c.classification::text = ? AND c.key <> 'cost_of_goods_sold' AND a.\"isActive\" = true"
                + " AND a.\"isPostable\" = true AND a.\"deletedAt\" IS NULL AND a.\"deprecatedAt\" IS NULL"
                + " AND COALESCE(a.\"controlAccountType\"::text, '') NOT IN ('ar', 'ap')"
                + " AND (NOT EXISTS" + mapped + ")"
                + " OR EXISTS" + mapped + " AND m.key IN ('default_expense', 'salary_expense')))"
                + " ORDER BY a.\"sortOrder\" ASC, a.code ASC").params(organizationId, classification));
    }

    // ------------------------------------------------------------------ banking / variance / reconcile

    /** Bank the drawer's cash from an open shift (movement) or after close (journal from the drawer). */
    public Map<String, Object> recordBankDeposit(String sessionId, BankDepositInput dto) {
        String organizationId = org();
        String userId = TenantContext.userId();
        BigDecimal amt = dto.amount();
        if (amt == null || amt.signum() <= 0) {
            throw ApiException.badRequest("Deposit amount must be positive");
        }
        if (dto.destinationAccountId() == null || dto.destinationAccountId().isEmpty()) {
            throw ApiException.badRequest("Select the destination bank account");
        }
        return inTx(() -> {
            jdbc.sql("SELECT id FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(sessionId, organizationId)
                    .query(String.class).list();
            Map<String, Object> s = session(sessionId);
            if (s == null) {
                throw ApiException.notFound("Cash session not found");
            }
            String status = (String) s.get("status");
            if ("reconciled".equals(status)) {
                throw ApiException.badRequest("This session is reconciled; bank its cash from the register once no shift is open");
            }
            if ("open".equals(status) && !Objects.equals(s.get("userId"), userId)) {
                throw ApiException.forbidden("Only the session cashier can bank from an open shift");
            }
            if ("closed".equals(status) && !TenantContext.has("cash_session:reconcile")) {
                throw ApiException.forbidden("Banking a closed shift requires cash_session:reconcile");
            }
            String drawer = registerCashAccount(s);
            TreasuryGuards.lockAccounts(jdbc, organizationId, List.of(drawer, dto.destinationAccountId()));
            TreasuryGuards.AccountRow destination = TreasuryGuards.requireAccount(jdbc, organizationId,
                    dto.destinationAccountId(), "Destination account");
            if (!"bank".equals(destination.categoryKey())) {
                throw ApiException.badRequest("Select a bank account for the deposit");
            }
            // FX-4: a bank held in a foreign currency is allowed: the cash buys its currency at the bank rate
            String reason = "Bank deposit: " + dto.bankName() + (dto.reference() != null && !dto.reference().isEmpty()
                    ? " ref:" + dto.reference() : "") + (dto.notes() != null && !dto.notes().isEmpty() ? " - " + dto.notes() : "");
            if (dto.currency() != null && !dto.currency().isBlank()
                    && !dto.currency().trim().equalsIgnoreCase(posting.baseCurrency())) {
                // ADR-S106 rule 11: banking a drawer of another currency (a move within the currency, or an exchange)
                boolean open = "open".equals(status);
                if (!open && jdbc.sql("SELECT count(*) FROM \"CashSession\" WHERE \"organizationId\" = ? AND"
                                + " \"cashRegisterId\" = ? AND status = 'open'")
                        .params(organizationId, s.get("cashRegisterId")).query(Long.class).single() > 0) {
                    throw ApiException.badRequest("A shift is open on this register; bank the cash from that shift");
                }
                Map<String, Object> outcome = sessionCurrencies.bank(s, open, blindFor(s), dto.currency(), amt, destination.id(),
                        dto.receivedAmount(), reason, shiftPostingDate(s));
                audit.recordInTx(AuditInput.of("CashSession", (String) s.get("id"), "update", null, body("kind",
                        open ? "banking" : "banking_after_close", "currency", outcome.get("currency"), "amount",
                        plain(amt), "journalEntryId", outcome.get("journalEntryId"), "destinationAccountId",
                        destination.id())));
                AfterCommit.run(() -> events.publish("cash.banking.recorded", body("organizationId", organizationId,
                        "sessionId", s.get("id"), "amount", plain(amt), "bankName", dto.bankName(), "currency",
                        outcome.get("currency"))));
                BusinessOutcome.record(jdbc, outcome, true);
                return outcome;
            }
            if ("open".equals(status)) {
                BigDecimal onHand = computeExpected(s);
                if (amt.compareTo(onHand) > 0) {
                    throw ApiException.badRequest("Deposit " + plain(amt) + " exceeds cash on hand"
                            + (blindFor(s) ? "" : " " + plain(onHand)));
                }
                String movementId = UUID.randomUUID().toString();
                jdbc.sql("INSERT INTO \"CashMovement\" (id, \"organizationId\", \"cashSessionId\", \"movementType\", amount, reason,"
                                + " \"counterpartAccountId\", \"performedBy\") VALUES (?, ?, ?, 'pay_out', ?, ?, ?, ?)")
                        .params(movementId, organizationId, s.get("id"), amt, reason, destination.id(), userId).update();
                postBankDepositGl(s, amt, movementId, dto.bankName(), destination.id(), dto.exchangeRate());
                jdbc.sql("UPDATE \"CashSession\" SET \"bankedAmount\" = coalesce(\"bankedAmount\", 0) + ?, \"bankName\" = ?,"
                        + " \"updatedAt\" = now() WHERE id = ?").params(amt, dto.bankName(), s.get("id")).update();
                audit.recordInTx(AuditInput.of("CashMovement", movementId, "create", null, body("cashSessionId", s.get("id"),
                        "movementType", "pay_out", "amount", plain(amt), "reason", "bank_deposit")));
                AfterCommit.run(() -> events.publish("cash.banking.recorded", body("organizationId", organizationId,
                        "sessionId", s.get("id"), "amount", plain(amt), "bankName", dto.bankName())));
                Map<String, Object> outcome = body("movement", movement(movementId), "sessionId", s.get("id"));
                BusinessOutcome.record(jdbc, outcome, true);
                return outcome;
            }
            long openShift = jdbc.sql("SELECT count(*) FROM \"CashSession\" WHERE \"organizationId\" = ? AND \"cashRegisterId\" = ?"
                    + " AND status = 'open'").params(organizationId, s.get("cashRegisterId")).query(Long.class).single();
            if (openShift > 0) {
                throw ApiException.badRequest("A shift is open on this register; bank the cash from that shift");
            }
            BigDecimal drawerBalance = SessionReconciliation.accountLedgerBalance(jdbc, organizationId, drawer);
            if (amt.compareTo(drawerBalance) > 0) {
                throw ApiException.badRequest("Deposit " + plain(amt) + " exceeds the drawer balance " + plain(drawerBalance));
            }
            String id = TreasuryGuards.operationId();
            Map.Entry<PostingRequest.Line, CurrencyService.Resolution> bank = bankLine(destination.id(), amt,
                    dto.exchangeRate());
            PostingRequest bankingReq = new PostingRequest("BANK", Instant.now(),
                    reason + " (after close of shift " + s.get("id") + ")", null, null, "cash_session_banking",
                    (String) s.get("id"), null, "cash_session_banking:" + id, (String) s.get("branchId"), null, null,
                    List.of(bank.getKey(), PostingRequest.Line.credit(drawer, plain(amt), null)));
            Map<String, Object> entry = bank.getValue() == null ? posting.post(bankingReq)
                    : posting.post(bankingReq, List.of(bank.getValue()));
            audit.recordInTx(AuditInput.of("CashSession", (String) s.get("id"), "update", null, body("kind", "banking_after_close",
                    "amount", plain(amt), "journalEntryId", entry.get("id"), "destinationAccountId", destination.id(),
                    "reason", reason)));
            AfterCommit.run(() -> events.publish("cash.banking.recorded", body("organizationId", organizationId,
                    "sessionId", s.get("id"), "amount", plain(amt), "bankName", dto.bankName())));
            Map<String, Object> outcome = body("journalEntryId", entry.get("id"), "sessionId", s.get("id"));
            BusinessOutcome.record(jdbc, outcome, true);
            return outcome;
        });
    }

    /**
     * A difference nobody has approved yet. One in another currency or on a wallet alone (ADR-S106) leaves the count of
     * the shillings right, but was listed for review just the same.
     */
    private static boolean unresolvedVariance(Map<String, Object> s) {
        return !"approved".equals(s.get("varianceStatus"))
                && (SqlRows.dec(s, "closingDifference").signum() != 0 || s.get("varianceStatus") != null);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    /** Manager review of a closed shift's variance (never the session cashier). */
    public Map<String, Object> updateVariance(String sessionId, String reasonInput, String status) {
        String organizationId = org();
        return inTx(() -> {
            jdbc.sql("SELECT id FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(sessionId, organizationId)
                    .query(String.class).list();
            Map<String, Object> s = session(sessionId);
            if (s == null) {
                throw ApiException.notFound("Cash session not found");
            }
            if (!"closed".equals(s.get("status"))) {
                throw ApiException.badRequest("Only a closed, unreconciled session may have its variance reviewed");
            }
            if (reasonInput == null || reasonInput.trim().isEmpty()) {
                throw ApiException.badRequest("A variance review reason is required");
            }
            if (SqlRows.dec(s, "closingDifference").signum() == 0 && s.get("varianceStatus") == null) {
                throw ApiException.badRequest("This shift has no variance to review");
            }
            Map<String, Object> manager = assertManagerApproval(TenantContext.userId(), null, null, (String) s.get("userId"),
                    "cash_session:approve_variance", "a cash variance review");
            String previous = (String) s.get("varianceReason");
            String varianceReason = (previous == null ? "" : previous) + (previous != null && !previous.isEmpty() ? " | " : "")
                    + "Review (" + FiscalPeriodControl.day(Instant.now()) + "): " + reasonInput.trim();
            Map<String, Object> updateData = body("varianceReason", varianceReason, "approvedById", manager.get("id"));
            if (status != null) {
                updateData.put("varianceStatus", status);
            }
            jdbc.sql("UPDATE \"CashSession\" SET \"varianceReason\" = ?, \"approvedById\" = ?, \"varianceStatus\" = coalesce(?, \"varianceStatus\"),"
                            + " \"updatedAt\" = now() WHERE id = ?")
                    .params(varianceReason, manager.get("id"), status, sessionId).update();
            audit.recordInTx(AuditInput.of("CashSession", sessionId, "update",
                    body("varianceReason", s.get("varianceReason"), "varianceStatus", s.get("varianceStatus")), updateData));
            Map<String, Object> result = session(sessionId);
            BusinessOutcome.record(jdbc, result, true);
            return result;
        });
    }

    /**
     * The notes of a shift after its reconciliation. The notes of a closed shift may only be appended to (database
     * guard {@code guard_cash_session}). Like Nest, a text that starts with the stored notes replaces them. Any other
     * text is added on a new line (Wave D9: Nest replaced it, which the guard refused as a server error).
     */
    static String reconcileNotes(String stored, String given) {
        if (given == null) {
            return stored;
        }
        if (stored == null || stored.isEmpty() || given.startsWith(stored)) {
            return given;
        }
        return given.isBlank() ? stored : stored + "\n" + given;
    }

    /**
     * {@code closed → reconciled} (variance approved, Z-report present, not the session cashier).
     *
     * <p>Accounting Wave D13 (owner decision 2026-12-18): "not the session cashier" is the separation-of-duties pair
     * {@code cash_session_reconcile}, on in every company until it is switched off. A company with one user switches it
     * off to make its shifts final (and close its periods); the cashier's own reconcile is then allowed and its audit
     * entry says {@code selfReconciled}. A refusal is audited like every other pair's.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> reconcile(String sessionId, BigDecimal depositAmount, String notes) {
        String organizationId = org();
        String userId = TenantContext.userId();
        return inTx(() -> {
            jdbc.sql("SELECT id FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(sessionId, organizationId)
                    .query(String.class).list();
            Map<String, Object> s = session(sessionId);
            if (s == null) {
                throw ApiException.notFound("Cash session not found");
            }
            if (!"closed".equals(s.get("status"))) {
                throw ApiException.badRequest("Cannot reconcile session with status \"" + s.get("status") + "\" — must be closed first");
            }
            boolean ownShift = userId != null && userId.equals(s.get("userId"));
            if (ownShift && sod.enforced(SegregationOfDutiesService.CASH_SESSION_RECONCILE)) {
                sod.recordBlocked(SegregationOfDutiesService.CASH_SESSION_RECONCILE, "CashSession", sessionId, userId,
                        List.of(userId));
                throw ApiException.forbidden("The session cashier cannot reconcile their own session");
            }
            if (unresolvedVariance(s)) {
                throw ApiException.badRequest("Session has an unresolved variance. Approve or explain the variance before reconciling.");
            }
            long snapshot = jdbc.sql("SELECT count(*) FROM \"PosReportSnapshot\" WHERE \"cashSessionId\" = ? AND kind = 'z'")
                    .param(sessionId).query(Long.class).single();
            if (snapshot == 0) {
                throw ApiException.badRequest("Z-report has not been generated for this session. Generate a Z-report before reconciling.");
            }
            if (depositAmount != null && depositAmount.signum() > 0) {
                throw ApiException.badRequest("The drawer is closed. Record its deposit in a new shift or treasury transfer;"
                        + " the frozen Z-report cannot be changed.");
            }
            Map<String, Object> check = recon.reconcileSession(organizationId, s);
            if (((Number) check.get("pendingPayments")).longValue() > 0 || ((Number) check.get("unsettledOrders")).longValue() > 0
                    || ((Number) check.get("pendingPostings")).longValue() > 0 || !((List<String>) check.get("issues")).isEmpty()) {
                throw bad(body("message", "Resolve reconciliation differences first", "reconciliation", check));
            }
            jdbc.sql("UPDATE \"CashSession\" SET status = 'reconciled', notes = ?, \"updatedAt\" = now() WHERE id = ?")
                    .params(reconcileNotes((String) s.get("notes"), notes), sessionId).update();
            audit.recordInTx(AuditInput.of("CashSession", sessionId, "reconcile", Map.of("status", "closed"),
                    body("status", "reconciled", "depositRecorded",
                            depositAmount != null && depositAmount.signum() != 0, "selfReconciled", ownShift)));
            AfterCommit.run(() -> events.publish("cash.session.reconciled", body("organizationId", organizationId,
                    "sessionId", sessionId, "cashRegisterId", s.get("cashRegisterId"))));
            Map<String, Object> result = session(sessionId);
            BusinessOutcome.record(jdbc, result, true);
            return result;
        });
    }

    /** Reconcile every closed session of a business date (open sessions block; unresolved ones are skipped). */
    public Map<String, Object> dailyReset(String dateStr) {
        String organizationId = org();
        java.sql.Date day = shiftDay(dateStr);
        List<Map<String, Object>> sessions = inTx(() -> SqlRows.list(jdbc.sql("SELECT s.*, r.name AS register_name FROM \"CashSession\" s"
                + " JOIN \"CashRegister\" r ON r.id = s.\"cashRegisterId\" WHERE s.\"organizationId\" = ? AND "
                + SHIFT_DAY + " = ? ORDER BY s.\"openedAt\" ASC").params(organizationId, day)));
        List<Map<String, Object>> open = sessions.stream().filter(s -> "open".equals(s.get("status"))).toList();
        if (!open.isEmpty()) {
            throw bad(body("code", "OPEN_SESSIONS_BLOCK_RESET", "message",
                    "Cannot reset: one or more sessions are still open. Close all sessions first.",
                    "openSessions", open.stream().map(s -> body("id", s.get("id"), "cashRegister",
                            s.get("register_name") != null ? s.get("register_name") : s.get("cashRegisterId"),
                            "openedAt", s.get("openedAt"))).toList()));
        }
        List<String> reconciled = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();
        CashSessionHooks h = hooks.getIfAvailable();
        for (Map<String, Object> s : sessions) {
            if ("reconciled".equals(s.get("status"))) {
                continue;
            }
            String sid = (String) s.get("id");
            long snapshot = jdbc.sql("SELECT count(*) FROM \"PosReportSnapshot\" WHERE \"cashSessionId\" = ? AND kind = 'z'")
                    .param(sid).query(Long.class).single();
            if (snapshot == 0) {
                if (h == null) {
                    skipped.add(body("sessionId", sid, "reason", "No Z-report snapshot and POS reports service unavailable"));
                    continue;
                }
                try {
                    if (!h.generateZReport(sid)) {
                        skipped.add(body("sessionId", sid, "reason", "No Z-report snapshot and POS reports service unavailable"));
                        continue;
                    }
                } catch (RuntimeException e) {
                    skipped.add(body("sessionId", sid, "reason", "Failed to generate Z-report snapshot"));
                    continue;
                }
            }
            if (unresolvedVariance(s)) {
                skipped.add(body("sessionId", sid, "reason", "Unresolved variance — must be approved before daily reset"));
                continue;
            }
            try {
                reconcile(sid, null, null);
            } catch (RuntimeException e) {
                skipped.add(body("sessionId", sid, "reason", e.getMessage() == null || e.getMessage().isEmpty()
                        ? "Reconciliation failed" : e.getMessage()));
                continue;
            }
            reconciled.add(sid);
        }
        return body("date", dateStr.trim().substring(0, Math.min(10, dateStr.trim().length())), "totalSessions", sessions.size(),
                "reconciledCount", reconciled.size(), "reconciled", reconciled, "skippedCount", skipped.size(),
                "skipped", skipped);
    }

    /** Daily reconciliation report for a business date. */
    public Map<String, Object> dailyReconciliation(String dateStr) {
        String organizationId = org();
        java.sql.Date day = shiftDay(dateStr);
        return inTx(() -> {
            List<Map<String, Object>> sessions = SqlRows.list(jdbc.sql("SELECT s.*, r.name AS register_name FROM \"CashSession\" s"
                    + " JOIN \"CashRegister\" r ON r.id = s.\"cashRegisterId\" WHERE s.\"organizationId\" = ? AND "
                    + SHIFT_DAY + " = ? ORDER BY s.\"openedAt\" ASC").params(organizationId, day));
            List<Map<String, Object>> rows = new ArrayList<>();
            Map<String, List<CashSessionCurrencies.Figures>> other = sessionCurrencies.figures(organizationId,
                    ids(sessions));
            BigDecimal gOpening = BigDecimal.ZERO;
            BigDecimal gSales = BigDecimal.ZERO;
            BigDecimal gPayIns = BigDecimal.ZERO;
            BigDecimal gPayOuts = BigDecimal.ZERO;
            BigDecimal gRefunds = BigDecimal.ZERO;
            BigDecimal gBanked = BigDecimal.ZERO;
            BigDecimal gAdjust = BigDecimal.ZERO;
            boolean anyBlind = false;
            for (Map<String, Object> s : sessions) {
                boolean blind = blindFor(s);
                anyBlind |= blind;
                BigDecimal sales = BigDecimal.ZERO;
                BigDecimal payIns = BigDecimal.ZERO;
                BigDecimal payOuts = BigDecimal.ZERO;
                BigDecimal refunds = BigDecimal.ZERO;
                BigDecimal banked = BigDecimal.ZERO;
                BigDecimal adjustments = BigDecimal.ZERO;
                for (Map<String, Object> m : SqlRows.list(jdbc.sql("SELECT * FROM \"CashMovement\" WHERE \"cashSessionId\" = ?")
                        .param(s.get("id")))) {
                    BigDecimal amt = SqlRows.dec(m, "amount");
                    switch (String.valueOf(m.get("movementType"))) {
                        case "sale" -> sales = sales.add(amt);
                        case "pay_in" -> payIns = payIns.add(amt);
                        case "pay_out" -> {
                            if (String.valueOf(m.get("reason") == null ? "" : m.get("reason")).startsWith("Bank deposit:")) {
                                banked = banked.add(amt);
                            } else {
                                payOuts = payOuts.add(amt);
                            }
                        }
                        case "refund" -> refunds = refunds.add(amt);
                        case "supplier_payment" -> payOuts = payOuts.add(amt);
                        case "adjustment" -> adjustments = adjustments.add(amt);
                        // ADR-S106: change given from this drawer for a tender in another currency is cash that was
                        // taken in and went out again: it comes off the cash sales of the day
                        case "change" -> sales = sales.subtract(amt);
                        default -> { }
                    }
                }
                BigDecimal opening = SqlRows.dec(s, "openingFloat");
                // A "Bank deposit:" movement is made while the shift is open, before the count, so it is out of the
                // drawer (a deposit after the close is a journal without a movement). It was left out, and the report
                // showed every deposit as missing cash.
                BigDecimal expected = opening.add(sales).add(payIns).add(adjustments).subtract(payOuts)
                        .subtract(refunds).subtract(banked);
                BigDecimal actual = s.get("closingCounted") == null ? null : SqlRows.dec(s, "closingCounted");
                BigDecimal variance = actual == null ? null : actual.subtract(expected);
                gOpening = gOpening.add(opening);
                gSales = gSales.add(sales);
                gPayIns = gPayIns.add(payIns);
                gPayOuts = gPayOuts.add(payOuts);
                gRefunds = gRefunds.add(refunds);
                gBanked = gBanked.add(banked);
                gAdjust = gAdjust.add(adjustments);
                String cashier = cashierName(s);
                rows.add(body("sessionId", s.get("id"), "cashRegisterId", s.get("cashRegisterId"),
                        "cashRegisterName", s.get("register_name"),
                        "cashierName", cashier == null ? "(unknown)" : cashier, "openedAt", s.get("openedAt"),
                        "closedAt", s.get("closedAt"), "openingFloat", plain(opening),
                        "salesTotal", blind ? null : plain(sales),
                        "payInsTotal", plain(payIns), "payOutsTotal", plain(payOuts), "refundsTotal", blind ? null : plain(refunds),
                        "expectedCash", blind ? null : plain(expected), "actualCash", actual == null ? null : plain(actual),
                        "variance", variance == null ? null : plain(variance), "varianceReason", s.get("varianceReason"),
                        "bankedAmount", plain(banked)));
                if (other.containsKey((String) s.get("id"))) {
                    // ADR-S106: the same figures of the drawers of other currencies (absent for a shift without one)
                    rows.getLast().put("currencies", other.get((String) s.get("id")).stream().map(f -> body("currency",
                            f.currency(), "decimals", f.decimals(), "openingFloat", plain(f.opening()), "salesTotal",
                            blind ? null : plain(f.sales()), "payInsTotal", plain(f.payIns()), "payOutsTotal",
                            plain(f.payOuts()), "refundsTotal", blind ? null : plain(f.refunds()), "expectedCash",
                            blind ? null : plain(f.expected()), "actualCash", plainOrNull(f.counted()), "variance",
                            f.counted() == null ? null : plain(f.counted().subtract(f.expected())), "bankedAmount",
                            plain(f.banked()))).toList());
                }
            }
            BigDecimal gExpected = gOpening.add(gSales).add(gPayIns).add(gAdjust).subtract(gPayOuts).subtract(gRefunds)
                    .subtract(gBanked);
            return body("date", dateStr.trim().substring(0, Math.min(10, dateStr.trim().length())), "sessionCount", sessions.size(),
                    "sessions", rows, "totals", body("openingFloat", plain(gOpening),
                            "salesTotal", anyBlind ? null : plain(gSales), "payInsTotal", plain(gPayIns), "payOutsTotal",
                            plain(gPayOuts), "refundsTotal", anyBlind ? null : plain(gRefunds), "bankedAmount",
                            plain(gBanked), "adjustmentsTotal", plain(gAdjust), "expectedCash",
                            anyBlind ? null : plain(gExpected)));
        });
    }

    /** The name of the cashier a shift belongs to; {@code null} for a shift of nobody. */
    private String cashierName(Map<String, Object> session) {
        return session.get("userId") == null ? null : jdbc.sql("SELECT \"firstName\" || coalesce(' ' ||"
                        + " nullif(\"lastName\", ''), '') FROM \"User\" WHERE id = ?").param(session.get("userId"))
                .query(String.class).optional().orElse(null);
    }

    /** Live reconciliation for the close dialog. */
    public Map<String, Object> reconciliation(String sessionId) {
        drainStockPostings(sessionId);
        return inTx(() -> {
            Map<String, Object> s = session(sessionId);
            if (s == null) {
                throw ApiException.notFound("Session not found");
            }
            Map<String, Object> evidence = recon.reconcileSession(org(), s);
            return blindFor(s) ? blind(evidence, s) : evidence;
        });
    }

    /**
     * POS readiness W2 (2026-12-14): whether the caller must not be told the cash an open drawer should hold — the
     * organisation's tills close blind and the caller cannot approve a variance (a supervisor can). A closed shift is
     * never blind: its count is done.
     */
    public boolean blindFor(Map<String, Object> session) {
        if (session == null || !"open".equals(String.valueOf(session.get("status")))) {
            return false;
        }
        if (TenantContext.permissions().contains(Permissions.CASH_SESSION__APPROVE_VARIANCE)) {
            return false;
        }
        CashSessionHooks h = hooks.getIfAvailable();
        return h != null && h.blindClose();
    }

    /** The evidence of an open shift as a caller who closes blind ({@link #blindFor}) may see it. */
    public Map<String, Object> blind(Map<String, Object> evidence, Map<String, Object> session) {
        CashSessionHooks h = hooks.getIfAvailable();
        return SessionReconciliation.blind(evidence, session.get("drawerAccountId"), h == null || h.blindSales());
    }

    /** Whether the register has an open shift whose cash the caller must not be told ({@link #blindFor}). */
    public boolean blindOnRegister(String registerId) {
        return inTx(() -> blindFor(SqlRows.one(jdbc.sql("SELECT * FROM \"CashSession\" WHERE \"organizationId\" = ?"
                + " AND \"cashRegisterId\" = ? AND status = 'open' LIMIT 1").params(org(), registerId))));
    }

    /**
     * The registers with an open shift whose cash the caller must not be told ({@link #blindFor}), each with the day of
     * its shift; for a report that covers several of them. Empty for a caller who may see it.
     */
    public Map<String, LocalDate> blindRegisters() {
        return inTx(() -> {
            Map<String, LocalDate> out = new HashMap<>();
            if (blindFor(Map.of("status", "open"))) {
                jdbc.sql("SELECT \"cashRegisterId\", min(coalesce(\"businessDate\", company_day(\"openedAt\"))) FROM"
                                + " \"CashSession\" WHERE \"organizationId\" = ? AND status = 'open' GROUP BY 1").param(org())
                        .query((rs, n) -> out.put(rs.getString(1), rs.getObject(2, LocalDate.class))).list();
            }
            return out;
        });
    }

    /**
     * The drawers of open shifts whose cash the money pages must not tell the caller: someone who closes a till, and
     * closes it blind ({@link #blindFor}). Who never closes a till (an accountant) reads the money pages as before.
     */
    private Set<String> blindDrawers() {
        if (!TenantContext.permissions().contains(Permissions.CASH_SESSION__CLOSE)) {
            return Set.of();
        }
        return inTx(() -> !blindFor(Map.of("status", "open")) ? Set.of() : new HashSet<>(jdbc.sql("""
                        SELECT "drawerAccountId" FROM "CashSession"
                        WHERE "organizationId" = :org AND status = 'open' AND "drawerAccountId" IS NOT NULL
                        UNION
                        SELECT c."accountId" FROM "CashSessionCurrency" c JOIN "CashSession" s ON s.id = c."cashSessionId"
                        WHERE s."organizationId" = :org AND s.status = 'open'""").param("org", org())
                .query(String.class).list()));
    }

    /** The money accounts as the caller may see them: a drawer that the caller counts blind shows no balance. */
    public List<Map<String, Object>> visibleMoneyAccounts(List<Map<String, Object>> accounts) {
        Set<String> hidden = blindDrawers();
        for (Map<String, Object> a : accounts) {
            if (hidden.contains(a.get("id"))) {
                for (String figure : List.of("balance", "foreignBalance", "todayIn", "todayOut")) {
                    a.replace(figure, null);
                }
            }
        }
        return accounts;
    }

    /** Refuses what adds up the money of the drawers while one is open that the caller has to count blind. */
    public void requireDrawersVisible() {
        if (!blindDrawers().isEmpty()) {
            throw ApiException.forbidden("This page shows what the open tills hold. You count your till without knowing"
                    + " that, so the page opens for you when all tills are closed.");
        }
    }

    /** {@link #expectedCash} for the caller: {@code null} when the caller closes blind ({@link #blindFor}). */
    public BigDecimal visibleExpectedCash(String sessionId) {
        return inTx(() -> {
            Map<String, Object> s = SqlRows.one(jdbc.sql("SELECT * FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(sessionId, org()));
            if (s == null) {
                throw ApiException.notFound("Cash session not found");
            }
            return blindFor(s) ? null : computeExpected(s);
        });
    }

    /**
     * ADR-S106: what each drawer of a shift should hold now, by currency code (the company's currency included), for
     * the till's change suggestions. {@code null} when the caller closes blind ({@link #blindFor}): the till then
     * suggests without knowing, and the server names the currency that is short.
     */
    public Map<String, String> visibleDrawerHoldings(String sessionId) {
        return inTx(() -> {
            Map<String, Object> s = SqlRows.one(jdbc.sql("SELECT * FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(sessionId, org()));
            if (s == null) {
                throw ApiException.notFound("Cash session not found");
            }
            if (blindFor(s)) {
                return null;
            }
            Map<String, String> out = new LinkedHashMap<>();
            out.put(posting.baseCurrency(), plain(computeExpected(s)));
            for (Map<String, Object> d : sessionCurrencies.block(org(), sessionId)) {
                out.put((String) d.get("currency"), (String) d.get("expectedCash"));
            }
            return out;
        });
    }

    /** ADR-S106: {@link #visibleDrawerHoldings} without the company's own currency. */
    public Map<String, String> visibleCurrencyExpected(String sessionId) {
        return inTx(() -> {
            Map<String, String> all = visibleDrawerHoldings(sessionId);
            if (all != null) {
                all.remove(posting.baseCurrency());
            }
            return all;
        });
    }

    /** Provider settlement (idempotent on the provider reference). */
    public Map<String, Object> settleTender(Map<String, Object> input) {
        return inTx(() -> recon.settleTender(input));
    }

    // ------------------------------------------------------------------ helpers

    /**
     * The caller's open session when no {@code sessionId} was sent. Post-parity: a cashier with shifts open on two
     * registers got an arbitrary one ({@code LIMIT 1} without order); the request must now name the shift.
     */
    private Map<String, Object> requireOpenSession() {
        List<Map<String, Object>> open = SqlRows.list(jdbc.sql("SELECT * FROM \"CashSession\" WHERE \"organizationId\" = ?"
                + " AND \"userId\" = ? AND status = 'open' ORDER BY \"openedAt\" LIMIT 2").params(org(), TenantContext.userId()));
        if (open.isEmpty()) {
            throw ApiException.notFound("No open cash session");
        }
        if (open.size() > 1) {
            throw ApiException.badRequest("You have shifts open on more than one register; choose the shift");
        }
        return open.getFirst();
    }

    /** expected = opening + sales + pay-ins − pay-outs − refunds − supplier payouts − change ± adjustments. */
    BigDecimal computeExpected(Map<String, Object> session) {
        BigDecimal total = SqlRows.dec(session, "openingFloat");
        for (Map<String, Object> m : SqlRows.list(jdbc.sql("SELECT \"movementType\", amount FROM \"CashMovement\""
                + " WHERE \"cashSessionId\" = ?").param(session.get("id")))) {
            BigDecimal amt = SqlRows.dec(m, "amount");
            switch (String.valueOf(m.get("movementType"))) {
                case "sale", "pay_in", "adjustment" -> total = total.add(amt);
                // change (ADR-S106): given from this drawer for a tender taken in another currency
                case "refund", "supplier_payment", "pay_out", "change" -> total = total.subtract(amt);
                default -> { }
            }
        }
        return total;
    }

    private Map<String, String> computeByMethod(String sessionId) {
        Map<String, String> totals = new LinkedHashMap<>();
        for (Map<String, Object> p : SqlRows.list(jdbc.sql("SELECT \"paymentMethod\", direction, amount FROM \"Payment\""
                + " WHERE \"organizationId\" = ? AND \"cashSessionId\" = ? AND status::text <> 'cancelled'").params(org(), sessionId))) {
            String method = (String) p.get("paymentMethod");
            BigDecimal signed = SqlRows.dec(p, "amount").multiply("inbound".equals(p.get("direction")) ? BigDecimal.ONE
                    : BigDecimal.ONE.negate());
            totals.put(method, plain(new BigDecimal(totals.getOrDefault(method, "0")).add(signed)));
        }
        return totals;
    }

    private Map<String, Object> lockOpenSession(String sessionId) {
        jdbc.sql("SELECT id FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(sessionId, org())
                .query(String.class).list();
        Map<String, Object> s = session(sessionId);
        if (s == null || !"open".equals(s.get("status"))) {
            throw ApiException.badRequest("The register session is no longer open");
        }
        return s;
    }

    /**
     * The day a shift {@code s} belongs to: its business date, which starts at 06:00 ({@link OrgDates#tradingDate}), so
     * a shift handed over after midnight counts on the evening it continues; for an old shift without one the day it
     * was opened on.
     */
    private static final String SHIFT_DAY = "COALESCE(s.\"businessDate\", company_day(s.\"openedAt\"))";

    private java.sql.Date shiftDay(String dateStr) {
        String d = dateStr == null ? "" : dateStr.trim();
        if (!d.matches("^(\\d{4})-(\\d{2})-(\\d{2})$")) {
            throw ApiException.badRequest("Invalid date — expected YYYY-MM-DD");
        }
        return java.sql.Date.valueOf(java.time.LocalDate.parse(d));
    }

    /** Denomination map → JSON (null when empty). */
    private static String sanitizeDenomination(Map<String, Object> input) {
        if (input == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : input.entrySet()) {
            double f = com.inventoryerp.kernel.common.JsNumbers.number(e.getKey());
            double c = e.getValue() instanceof Number n ? n.doubleValue()
                    : com.inventoryerp.kernel.common.JsNumbers.number(String.valueOf(e.getValue()));
            if (Double.isNaN(f) || Double.isInfinite(f) || f <= 0 || Double.isNaN(c) || Double.isInfinite(c) || c < 0
                    || c != Math.rint(c)) {
                throw ApiException.badRequest("Denominations require positive face values and whole, non-negative counts");
            }
            out.put(com.inventoryerp.kernel.common.JsNumbers.toJsString(f), (long) c);
        }
        return out.isEmpty() ? null : EntityJson.toJson(out);
    }

    private static void assertDenominationTotal(Map<String, Object> input, BigDecimal total, String label) {
        if (input == null) {
            return;
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (Map.Entry<String, Object> e : input.entrySet()) {
            double f = com.inventoryerp.kernel.common.JsNumbers.number(e.getKey());
            double c = e.getValue() instanceof Number n ? n.doubleValue()
                    : com.inventoryerp.kernel.common.JsNumbers.number(String.valueOf(e.getValue()));
            if (Double.isNaN(f) || Double.isInfinite(f) || f <= 0 || Double.isNaN(c) || Double.isInfinite(c) || c < 0
                    || c != Math.rint(c)) {
                throw ApiException.badRequest("Denominations require positive face values and whole, non-negative counts");
            }
            sum = sum.add(BigDecimal.valueOf(f).multiply(BigDecimal.valueOf((long) c)));
        }
        if (sum.compareTo(total) != 0) {
            throw ApiException.badRequest("Denomination total must equal the " + label);
        }
    }

    private Set<String> permissionsOf(String userId) {
        Set<String> perms = new LinkedHashSet<>();
        jdbc.sql("SELECT r.permissions FROM \"_UserRoles\" ur JOIN \"Role\" r ON r.id = ur.\"A\" WHERE ur.\"B\" = ?")
                .param(userId)
                .query((rs, n) -> {
                    java.sql.Array a = rs.getArray(1);
                    if (a != null) {
                        perms.addAll(List.of((String[]) a.getArray()));
                    }
                    return null;
                }).list();
        return perms;
    }

    /** Verify a manager approving a privileged cash action (permission, segregation of duties, PIN). */
    private Map<String, Object> assertManagerApproval(String approverId, String approverEmail, String managerPin,
            String cashierUserId, String permission, String actionLabel) {
        String orgId = org();
        Map<String, Object> manager = approverId != null
                ? SqlRows.one(jdbc.sql("SELECT id, \"pinHash\" FROM \"User\" WHERE id = ? AND \"organizationId\" = ?"
                        + " AND \"isActive\" = true AND \"deletedAt\" IS NULL").params(approverId, orgId))
                : approverEmail != null
                        ? SqlRows.one(jdbc.sql("SELECT id, \"pinHash\" FROM \"User\" WHERE lower(email) = ? AND"
                                + " \"organizationId\" = ? AND \"isActive\" = true AND \"deletedAt\" IS NULL")
                                .params(approverEmail.toLowerCase(), orgId))
                        : null;
        if (approverId == null && approverEmail == null) {
            throw bad(body("code", "MANAGER_APPROVAL_REQUIRED", "message", actionLabel + " requires manager approval"));
        }
        if (manager == null) {
            throw ApiException.notFound("Approving manager not found");
        }
        String managerId = (String) manager.get("id");
        if (managerId.equals(cashierUserId)) {
            throw ApiException.forbidden("The session cashier cannot approve " + actionLabel);
        }
        if ((managerPin == null || managerPin.isEmpty()) && !managerId.equals(TenantContext.userId())) {
            throw bad(body("code", "MANAGER_APPROVAL_REQUIRED", "message", "Manager PIN is required"));
        }
        // Post-parity hardening (owner-approved 2026-11-10): the permission is checked before the PIN (Nest compared
        // the PIN first, so the two error messages told a caller whether a non-manager's PIN was right), and PIN
        // attempts count on the shared manager-PIN lockout, atomically and outside this transaction.
        if (!permissionsOf(managerId).contains(permission)) {
            throw ApiException.unauthorized("Approver does not hold " + permission);
        }
        if (managerPin != null && !managerPin.isEmpty()) {
            String pinHash = (String) manager.get("pinHash");
            if (pinHash == null) {
                throw ApiException.badRequest("Manager has not set a PIN");
            }
            CredentialGuard.Attempt attempt = credentialGuard.lockedFor(orgId, CredentialGuard.MANAGER_PIN, managerId)
                    .map(left -> new CredentialGuard.Attempt(true, left))
                    .orElseGet(() -> credentialGuard.attempt(orgId, CredentialGuard.MANAGER_PIN, managerId));
            if (attempt.locked()) {
                throw ApiException.unauthorized("Manager approvals are temporarily locked after repeated failed attempts."
                        + " Try again in " + CredentialGuard.minutes(attempt.remaining()) + " min");
            }
            if (!password.compare(managerPin, pinHash)) {
                throw ApiException.unauthorized("Invalid manager PIN");
            }
            credentialGuard.succeeded(orgId, CredentialGuard.MANAGER_PIN, managerId);
        }
        return manager;
    }

    private void assertMovementCounterpart(Map<String, Object> session, String movementType, String counterpartAccountId) {
        String organizationId = org();
        String drawer = registerCashAccount(session);
        if (counterpartAccountId.equals(drawer)) {
            throw ApiException.badRequest("The counterpart must differ from the drawer account");
        }
        TreasuryGuards.AccountRow account = TreasuryGuards.requireAccount(jdbc, organizationId, counterpartAccountId,
                "Counterpart account");
        TreasuryGuards.assertNotDrawerAccount(jdbc, organizationId, account.id(), "A drawer movement");
        // Control-account policy (V518): customer / supplier money goes through payments, never a drawer movement
        // straight on the AR / AP control account.
        posting.assertNotReceivablePayableControl(List.of(account.id()));
        if ("adjustment".equals(movementType)) {
            return;
        }
        String classification = jdbc.sql("SELECT c.classification::text FROM \"Account\" a LEFT JOIN \"AccountCategory\" c"
                        + " ON c.id = a.\"categoryId\" WHERE a.id = ?").param(account.id()).query(String.class)
                .optional().orElse(null);
        boolean allowed = "pay_in".equals(movementType)
                ? account.isCashEquivalent() || List.of("equity", "liability").contains(String.valueOf(classification))
                : account.isCashEquivalent() || List.of("expense", "liability", "equity").contains(String.valueOf(classification));
        if (!allowed) {
            throw ApiException.badRequest("pay_in".equals(movementType)
                    ? "A pay-in must come from a safe/bank account, owner equity or a liability - sales are recorded only"
                            + " through payments"
                    : "A pay-out must go to an expense, a safe/bank account, owner equity or a liability");
        }
    }

    private String registerCashAccount(Map<String, Object> session) {
        if (session.get("drawerAccountId") != null) {
            return (String) session.get("drawerAccountId");
        }
        String def = jdbc.sql("SELECT \"defaultAccountId\" FROM \"CashRegister\" WHERE id = ?").param(session.get("cashRegisterId"))
                .query(String.class).optional().orElse(null);
        return def != null ? def : determination.mapped("default_cash");
    }

    private String categoryOf(String accountId) {
        return jdbc.sql("SELECT c.key FROM \"Account\" a LEFT JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\""
                        + " WHERE a.id = ? AND a.\"organizationId\" = ? AND a.\"isActive\" = true AND a.\"deletedAt\" IS NULL")
                .params(accountId, org()).query(String.class).optional().orElse(null);
    }

    private void lockAccount(String accountId) {
        jdbc.sql("SELECT id FROM \"Account\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(accountId, org())
                .query(String.class).list();
    }

    private String drawerAdjustmentClearing(String drawerAccountId) {
        String clearing;
        try {
            clearing = determination.mapped("cash_clearing");
        } catch (ApiException e) {
            throw ApiException.badRequest("Configure the cash clearing account to allow automatic drawer adjustments");
        }
        if (clearing.equals(drawerAccountId)) {
            throw ApiException.badRequest("Configure a cash clearing account different from the drawer");
        }
        return clearing;
    }

    private void applyClosingCashAdjustment(Map<String, Object> session, String direction, BigDecimal amount) {
        String clearing = drawerAdjustmentClearing(registerCashAccount(session));
        String reason = "pay_in".equals(direction)
                ? "Closing adjustment: cash added to the drawer to match the counted amount"
                : "Closing adjustment: cash withdrawn from the drawer to match the counted amount";
        String movementId = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"CashMovement\" (id, \"organizationId\", \"cashSessionId\", \"movementType\", amount, reason,"
                        + " \"counterpartAccountId\", \"performedBy\") VALUES (?, ?, ?, ?::\"CashMovementType\", ?, ?, ?, ?)")
                .params(movementId, org(), session.get("id"), direction, amount, reason, clearing, TenantContext.userId())
                .update();
        postMovementGl(session, direction, amount, movementId, reason, clearing);
        audit.recordInTx(AuditInput.of("CashMovement", movementId, "create", null, body("cashSessionId", session.get("id"),
                "movementType", direction, "amount", plain(amount), "autoAdjustment", true)));
    }

    private String postMovementGl(Map<String, Object> session, String movementType, BigDecimal amount, String movementId,
            String reason, String counterpartAccountId) {
        String cash = registerCashAccount(session);
        String branchId = (String) session.get("branchId");
        String amt = plain(amount);
        List<PostingRequest.Line> lines;
        String description;
        if ("pay_in".equals(movementType) || "pay_out".equals(movementType)) {
            String clearing = counterpartAccountId != null ? counterpartAccountId : determination.mapped("cash_clearing");
            long active = jdbc.sql("SELECT count(*) FROM \"Account\" WHERE id = ? AND \"organizationId\" = ? AND \"isActive\" = true"
                    + " AND \"deletedAt\" IS NULL").params(clearing, org()).query(Long.class).single();
            if (active == 0 || clearing.equals(cash)) {
                throw ApiException.badRequest("Invalid cash movement counterpart account");
            }
            if ("pay_in".equals(movementType)) {
                description = reason != null ? reason : "Cash pay-in";
                lines = List.of(PostingRequest.Line.debit(cash, amt, null), PostingRequest.Line.credit(clearing, amt, null));
            } else {
                description = reason != null ? reason : "Cash pay-out";
                lines = List.of(PostingRequest.Line.debit(clearing, amt, null), PostingRequest.Line.credit(cash, amt, null));
            }
        } else {
            String shortOver = determination.mapped("cash_short_over");
            if (!shortOver.equals(counterpartAccountId)) {
                throw ApiException.badRequest("Cash adjustments must use the configured cash short/over account");
            }
            String abs = plain(amount.abs());
            description = reason != null ? reason : "Cash adjustment";
            lines = amount.signum() > 0
                    ? List.of(PostingRequest.Line.debit(cash, abs, null), PostingRequest.Line.credit(shortOver, abs, null))
                    : List.of(PostingRequest.Line.debit(shortOver, abs, null), PostingRequest.Line.credit(cash, abs, null));
        }
        return (String) posting.post(new PostingRequest("CASH", shiftPostingDate(session), description, null, null,
                "cash_movement", movementId, null,
                "cash_movement:" + movementId, branchId, null, null, lines)).get("id");
    }

    private void postBankDepositGl(Map<String, Object> session, BigDecimal amount, String movementId, String bankName,
            String destinationAccountId) {
        postBankDepositGl(session, amount, movementId, bankName, destinationAccountId, null);
    }

    private void postBankDepositGl(Map<String, Object> session, BigDecimal amount, String movementId, String bankName,
            String destinationAccountId, BigDecimal exchangeRate) {
        String cash = registerCashAccount(session);
        String bank = destinationAccountId != null ? destinationAccountId : determination.mapped("default_bank");
        String category = categoryOf(bank);
        if (!"bank".equals(category)) {
            throw ApiException.badRequest("Select a bank account for the deposit");
        }
        String amt = plain(amount);
        Map.Entry<PostingRequest.Line, CurrencyService.Resolution> line = bankLine(bank, amount, exchangeRate);
        PostingRequest req = new PostingRequest("BANK", shiftPostingDate(session), "Bank deposit: " + bankName, null, null,
                "cash_movement", movementId, null, "cash_movement:" + movementId, (String) session.get("branchId"), null,
                null, List.of(line.getKey(), PostingRequest.Line.credit(cash, amt, null)));
        if (line.getValue() == null) {
            posting.post(req);
        } else {
            posting.post(req, List.of(line.getValue()));
        }
    }

    /**
     * The posting date of a shift's cash movement, deposit or variance (finance readiness audit B5): now while the
     * shift's business date is today; for an earlier business date (a shift closed after midnight), the last moment of
     * that day, or now when that day no longer accepts postings (closed period, books locked). Was always now, so a
     * late close moved the shift's cash into the next day, or the next period.
     */
    Instant shiftPostingDate(Map<String, Object> session) {
        Instant now = Instant.now();
        Object bd = session == null ? null : session.get("businessDate");
        if (bd == null) {
            return now;
        }
        java.time.LocalDate day = bd instanceof java.time.LocalDate l ? l
                : bd instanceof java.sql.Date d ? d.toLocalDate()
                : BusinessZone.date(bd.toString());
        java.time.ZoneId zone = AccountingDay.zone(jdbc);
        if (!day.isBefore(AccountingDay.of(now, zone))) {
            return now;
        }
        return posting.openDateOrToday(AccountingDay.endInclusive(day, zone));
    }

    /** difference = counted − expected: short (&lt;0) → Dr short/over Cr cash; over → Dr cash Cr short/over. */
    private void postVarianceGl(Map<String, Object> session, BigDecimal difference) {
        String cash = registerCashAccount(session);
        String shortOver = determination.mapped("cash_short_over");
        String abs = plain(difference.abs());
        List<PostingRequest.Line> lines = difference.signum() < 0
                ? List.of(PostingRequest.Line.debit(shortOver, abs, null), PostingRequest.Line.credit(cash, abs, null))
                : List.of(PostingRequest.Line.debit(cash, abs, null), PostingRequest.Line.credit(shortOver, abs, null));
        String sid = (String) session.get("id");
        posting.post(new PostingRequest("CASH", shiftPostingDate(session), "Cash over/short — session " + sid, null, null,
                "cash_session_variance", sid, null, "cash_session_variance:" + sid, (String) session.get("branchId"), null,
                null, lines));
    }
}
