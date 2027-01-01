package com.inventoryerp.kernel.approvals;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Separation of duties on the brief's sensitive pairs (CTRL-1): whoever made a document may not also clear it. Each
 * pair key is also the approval entity type of that pair, so {@code ApprovalsService.decide} applies the same rule to
 * inbox decisions and an approved request by someone else clears the pair. A pair is enforced only once a tenant
 * switches it on (see docs/DECISIONS_FOR_OWNER.md), except {@code alwaysOn} ones, which the owning service enforces in
 * code. Every check of an enforced pair lands in the audit log as entity {@value #AUDIT_ENTITY}: a refusal as
 * {@code reject}, a pass as {@code approve}. Refusals are written after the rollback, so they survive it.
 */
@Service
public class SegregationOfDutiesService {

    public static final String WEIGHBRIDGE_EXCEPTION = "weighbridge_exception";
    public static final String STOCK_ADJUSTMENT = "stock_adjustment";
    public static final String PRODUCTION_LOSS_WRITE_OFF = "production_loss_writeoff";
    public static final String CREDIT_OVERRIDE = "credit_override";
    public static final String SUPPLIER_BILL_APPROVAL = "supplier_bill_approval";
    /** EX-2 (ADR-S052): whoever raised, approved or claims an expense cannot also pay it. */
    public static final String EXPENSE_PAYMENT = "expense_payment";
    /**
     * Document reversals (owner decision 2026-11-17): whoever created or posted a sales invoice, supplier bill, credit /
     * debit note or payment cannot also reverse (cancel / void) it.
     */
    public static final String DOCUMENT_REVERSAL = "document_reversal";
    /** Readiness gap h03-F7: whoever raised a supplier claim cannot also accept or settle it. */
    public static final String SUPPLIER_CLAIM_SETTLEMENT = "supplier_claim_settlement";
    /**
     * Gaps h-00 F2: whoever created a stock-out or reported waste cannot also approve and post it. Not an approval
     * entity type, so an approval request does not clear it: the poster must not be a maker.
     */
    public static final String STOCK_WRITE_OFF = "stock_write_off";
    /**
     * Landed cost vouchers (readiness gap h-05 F4): whoever creates, edits or submits a voucher cannot also approve it,
     * and whoever approved a duplicate-invoice override cannot also use it on a charge.
     */
    public static final String LANDED_COST_APPROVAL = "landed_cost_approval";

    public static final String AUDIT_ENTITY = "SodCheck";

    /** One sensitive pair of the catalogue. */
    public record Pair(String key, String name, String maker, String checker, boolean alwaysOn) {}

    private static final Map<String, Pair> PAIRS = new LinkedHashMap<>();

    static {
        for (Pair p : List.of(
                new Pair(WEIGHBRIDGE_EXCEPTION, "Weighbridge exception approval", "Weighs the ticket",
                        "Approves the exception", true),
                new Pair(STOCK_ADJUSTMENT, "Stock adjustment", "Creates the adjustment", "Approves and posts it",
                        false),
                new Pair(PRODUCTION_LOSS_WRITE_OFF, "Production loss write-off", "Runs the production order",
                        "Writes off the loss", false),
                new Pair(CREDIT_OVERRIDE, "Credit override", "Raises the sale", "Overrides the credit hold", false),
                new Pair(SUPPLIER_BILL_APPROVAL, "Supplier bill approval", "Enters the bill", "Approves it", false),
                new Pair(EXPENSE_PAYMENT, "Expense payment", "Raises, approves or claims the expense", "Pays it",
                        false),
                new Pair(DOCUMENT_REVERSAL, "Document reversal", "Creates or posts the invoice, bill, note or payment",
                        "Cancels, voids or reverses it", false),
                new Pair(SUPPLIER_CLAIM_SETTLEMENT, "Supplier claim settlement", "Raises the claim",
                        "Accepts or settles it", false),
                new Pair(STOCK_WRITE_OFF, "Stock write-off", "Creates the stock-out or reports the waste",
                        "Approves and posts it", false),
                new Pair(LANDED_COST_APPROVAL, "Landed cost approval",
                        "Creates, edits or submits the voucher, or enters a charge that uses a duplicate-invoice override",
                        "Approves the voucher or the override", false))) {
            PAIRS.put(p.key(), p);
        }
    }

    /**
     * Readiness gaps h-02 F5: whoever created an inventory revaluation / NRV review, a standard cost or a cost policy, or
     * posted the cost a lineage exception parked, cannot also post, reverse, approve or write it off.
     */
    public static final String INVENTORY_VALUATION = "inventory_valuation";

    /**
     * SF-21: whoever requested a sales return or raised a customer credit does not also approve the return or pay the
     * credit back.
     */
    public static final String SALES_RETURN = "sales_return";

    static {
        PAIRS.put(SALES_RETURN, new Pair(SALES_RETURN, "Sales return and customer credit",
                "Requests the return or raises the credit note", "Approves the return or refunds the credit", false));
    }

    static {
        PAIRS.put(INVENTORY_VALUATION, new Pair(INVENTORY_VALUATION, "Inventory valuation change",
                "Creates the revaluation, standard cost or cost policy", "Approves, posts, reverses or writes it off",
                false));
    }

    /**
     * IPR S9: the approval entity types whose approval, by someone who made none of the document, also clears a pair.
     * The stock documents gate their posting with their own entity type ({@code stock_out}, {@code waste}, the count
     * submit), which is not the pair key, so an approval through the engine never cleared the pair.
     */
    private static final Map<String, List<String>> APPROVAL_ALIASES = Map.of(
            STOCK_WRITE_OFF, List.of("stock_out", "waste", "stock_transfer_loss"),
            STOCK_ADJUSTMENT, List.of("inventory_count_submit"));

    /**
     * IPR S2 (owner decision P15-6): the pairs switched on for every new organisation (property
     * {@code erp.sod.new-org-active-pairs}, comma separated; empty switches none). Existing organisations are not
     * changed.
     */
    public static final String NEW_ORG_DEFAULTS = STOCK_ADJUSTMENT + "," + STOCK_WRITE_OFF + "," + INVENTORY_VALUATION
            // Wave C (C5, owner decision 2026-12-03): the finance pairs start switched on too
            + "," + DOCUMENT_REVERSAL + "," + "journal_reversal" + "," + "vat_settlement" + ","
            + "bank_statement_signoff"
            // EXP-R2 (owner decision D3, 2026-12-04): whoever raises / approves / claims an expense does not pay it
            + "," + EXPENSE_PAYMENT
            // Wave D (D6, owner decision S5, 2026-12-14): the POS write-off pairs start switched on too
            + "," + "pos_write_off" + "," + "stored_value_write_off";

    /** Wave C (C5): whoever created or posted a journal entry does not also reverse it. */
    public static final String JOURNAL_REVERSAL = "journal_reversal";

    /** Wave C (C5): whoever settled a VAT period does not also undo the settlement. */
    public static final String VAT_SETTLEMENT = "vat_settlement";

    /** Wave C (C5): whoever matched or excluded a bank account's statement lines does not also sign off its reconciliation. */
    public static final String BANK_STATEMENT_SIGNOFF = "bank_statement_signoff";

    /** Wave D (D6): whoever rang up a POS sale does not also write off its unpaid balance. */
    public static final String POS_WRITE_OFF = "pos_write_off";

    /** Wave D (D6): whoever sold a gift card, or put store credit on a customer, does not also write its balance off. */
    public static final String STORED_VALUE_WRITE_OFF = "stored_value_write_off";

    /**
     * Accounting Wave D13 (owner decision 2026-12-18): the shift's own cashier does not reconcile it. Nest enforces
     * this in code for every company, so a company with a single user could never make a shift final and could
     * never close a period with a till shift in it. It is now a pair that is on without a switch row (see
     * {@link #ON_WITHOUT_A_RULE}), so every company keeps the rule until it switches it off; while it is off,
     * {@code CashSessionService.reconcile} lets the cashier reconcile and marks the audit entry as self-reconciled.
     */
    public static final String CASH_SESSION_RECONCILE = "cash_session_reconcile";

    /**
     * ADR-S108 (owner decision 2026-12-23): whoever entered or corrected an old balance does not also approve it. Off
     * until the company switches it on: by default one person may do both.
     */
    public static final String OPENING_BALANCE = "opening_balance";

    /** Whoever takes goods back at the till does not approve that refund with their own PIN. Off until switched on. */
    public static final String POS_REFUND_APPROVAL = "pos_refund_approval";

    /** Pairs that are enforced while a company has no switch row for them, unlike the rest of the catalogue. */
    private static final Set<String> ON_WITHOUT_A_RULE = Set.of(CASH_SESSION_RECONCILE);

    static {
        PAIRS.put(POS_WRITE_OFF, new Pair(POS_WRITE_OFF, "POS bill write-off", "Rings up or bills the sale",
                "Writes off its unpaid balance", false));
        PAIRS.put(STORED_VALUE_WRITE_OFF, new Pair(STORED_VALUE_WRITE_OFF, "Gift card and store credit write-off",
                "Sells the gift card or issues the store credit", "Writes off the remaining balance", false));
        PAIRS.put(JOURNAL_REVERSAL, new Pair(JOURNAL_REVERSAL, "Journal entry reversal",
                "Creates or posts the journal entry", "Reverses it", false));
        PAIRS.put(VAT_SETTLEMENT, new Pair(VAT_SETTLEMENT, "VAT settlement reversal", "Settles the VAT period",
                "Reverses the settlement", false));
        PAIRS.put(BANK_STATEMENT_SIGNOFF, new Pair(BANK_STATEMENT_SIGNOFF, "Bank reconciliation sign-off",
                "Matches or excludes the statement lines", "Signs off (locks) the reconciliation", false));
        PAIRS.put(CASH_SESSION_RECONCILE, new Pair(CASH_SESSION_RECONCILE, "Till shift reconciliation",
                "Works the shift (its cashier)", "Reconciles it (makes the shift final)", false));
        PAIRS.put(POS_REFUND_APPROVAL, new Pair(POS_REFUND_APPROVAL, "Refund at the till", "Takes the goods back",
                "Approves the refund with a PIN", false));
        PAIRS.put(OPENING_BALANCE, new Pair(OPENING_BALANCE, "Opening balance", "Enters or corrects the old balance",
                "Approves and posts it", false));
    }

    private static final String NOW = "date_trunc('milliseconds', clock_timestamp())::timestamp(3)";

    private final JdbcClient jdbc;
    private final AuditService audit;

    public SegregationOfDutiesService(JdbcClient jdbc, AuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    /** Whether the pair is enforced in this organization; {@code false} for anything outside the catalogue. */
    public boolean enforced(String pairKey) {
        Pair pair = PAIRS.get(pairKey);
        if (pair == null) {
            return false;
        }
        if (pair.alwaysOn()) {
            return true;
        }
        Boolean active = jdbc.sql("SELECT \"isActive\" FROM \"SodRule\" WHERE \"organizationId\" = ?"
                + " AND \"pairKey\" = ?").params(org(), pairKey).query(Boolean.class).optional().orElse(null);
        return active == null ? ON_WITHOUT_A_RULE.contains(pairKey) : active;
    }

    /**
     * Refuse the current user when they are one of the document's makers, unless someone already approved the
     * document through the engine. Does nothing while the pair is not enforced.
     *
     * @param auditEntity entity name of the document, for the audit trail
     * @param makers user ids of whoever made the document; nulls are ignored
     */
    public void assertSeparated(String pairKey, String auditEntity, String entityId, Collection<String> makers) {
        if (!enforced(pairKey) || approvedByRequest(pairKey, entityId)
                || approvedByAlias(pairKey, entityId, makers)) {
            return;
        }
        assertNotMaker(pairKey, auditEntity, entityId, TenantContext.userId(), makers);
    }

    /** The core check, for callers that know the pair is enforced. */
    void assertNotMaker(String pairKey, String auditEntity, String entityId, String actorId,
            Collection<String> makers) {
        List<String> named = makers.stream().filter(Objects::nonNull).toList();
        if (named.contains(actorId)) {
            recordBlocked(pairKey, auditEntity, entityId, actorId, named);
            throw ApiException.forbidden("Separation of duties: the person who made this document cannot also clear it ("
                    + PAIRS.get(pairKey).name() + ")");
        }
        audit.record(AuditInput.of(AUDIT_ENTITY, entityId, "approve", null, Obj.of("pair", pairKey, "document",
                auditEntity, "actorId", actorId, "makers", named, "outcome", "passed")));
    }

    /** Audit a refusal made by a service that enforces its pair itself. */
    public void recordBlocked(String pairKey, String auditEntity, String entityId, String actorId,
            Collection<String> makers) {
        audit.record(AuditInput.of(AUDIT_ENTITY, entityId, "reject", null, Obj.of("pair", pairKey, "document",
                auditEntity, "actorId", actorId, "makers", new ArrayList<>(makers), "outcome", "blocked")));
    }

    /**
     * IPR S9: an approved request on one of the pair's alias entity types ({@link #APPROVAL_ALIASES}) for this
     * document clears the pair only when at least one person approved it and nobody who approved it is a maker. The
     * engine does not apply the pair to those entity types when they are decided, so the makers are checked here.
     */
    private boolean approvedByAlias(String pairKey, String entityId, Collection<String> makers) {
        List<String> aliases = APPROVAL_ALIASES.getOrDefault(pairKey, List.of());
        if (aliases.isEmpty() || entityId == null) {
            return false;
        }
        List<String> named = makers.stream().filter(Objects::nonNull).toList();
        // IPR review 1 (finding 7): only the latest approved request not yet used up counts — an approval consumed by
        // an earlier action (a previous receipt's transit loss) authorised that action, not this one.
        for (Map<String, Object> r : jdbc.sql("SELECT r.id, string_agg(DISTINCT d.\"approverId\", ',')"
                        + " AS approvers FROM \"ApprovalRequest\" r LEFT JOIN \"ApprovalDecision\" d ON d.\"requestId\" = r.id"
                        + " AND d.status = 'approved' WHERE r.\"organizationId\" = :org AND r.\"entityType\" IN (:types)"
                        + " AND r.\"entityId\" = :id AND r.status = 'approved' AND r.\"consumedAt\" IS NULL"
                        + " GROUP BY r.id, r.\"createdAt\" ORDER BY r.\"createdAt\" DESC, r.id DESC LIMIT 1")
                .param("org", org()).param("types", aliases).param("id", entityId).query().listOfRows()) {
            String joined = (String) r.get("approvers");
            List<String> approvers = joined == null || joined.isEmpty() ? List.of() : List.of(joined.split(","));
            if (!approvers.isEmpty() && approvers.stream().noneMatch(named::contains)) {
                return true;
            }
        }
        return false;
    }

    /**
     * IPR S2 (P15-6): switch on {@code pairKeys} (unknown keys are ignored) for a new organisation, inside its creation
     * transaction. Rows already present are left as they are.
     */
    public void seedNewOrganization(String organizationId, Collection<String> pairKeys) {
        for (String key : pairKeys) {
            if (!PAIRS.containsKey(key) || PAIRS.get(key).alwaysOn()) {
                continue;
            }
            jdbc.sql("INSERT INTO \"SodRule\" (id, \"organizationId\", \"pairKey\", \"isActive\", notes, \"updatedBy\","
                            + " \"createdAt\", \"updatedAt\") VALUES (?, ?, ?, TRUE, ?, NULL, " + NOW + ", " + NOW + ")"
                            + " ON CONFLICT (\"organizationId\", \"pairKey\") DO NOTHING")
                    .params(UUID.randomUUID().toString(), organizationId, key, "Default for new organisations")
                    .update();
        }
    }

    private boolean approvedByRequest(String pairKey, String entityId) {
        return jdbc.sql("SELECT count(*) FROM \"ApprovalRequest\" WHERE \"organizationId\" = ? AND \"entityType\" = ?"
                        + " AND \"entityId\" = ? AND status = 'approved'")
                .params(org(), pairKey, entityId).query(Long.class).single() > 0;
    }

    /** The catalogue with this organization's switches. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT * FROM \"SodRule\" WHERE \"organizationId\" = ?")
                .param(org()))) {
            rows.put((String) r.get("pairKey"), r);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Pair p : PAIRS.values()) {
            Map<String, Object> r = rows.get(p.key());
            out.add(Obj.of("pairKey", p.key(), "name", p.name(), "maker", p.maker(), "checker", p.checker(),
                    "alwaysOn", p.alwaysOn(),
                    "isActive", p.alwaysOn() || (r == null ? ON_WITHOUT_A_RULE.contains(p.key())
                            : Boolean.TRUE.equals(r.get("isActive"))),
                    "notes", r == null ? null : r.get("notes"),
                    "updatedBy", r == null ? null : r.get("updatedBy"),
                    "updatedAt", r == null ? null : r.get("updatedAt")));
        }
        return out;
    }

    /** Refuse a switch on an unknown or code-enforced pair, before anything is held for approval. */
    public void assertSwitchable(String pairKey, boolean isActive) {
        Pair pair = PAIRS.get(pairKey);
        if (pair == null) {
            throw ApiException.notFound("Unknown separation-of-duties pair");
        }
        if (pair.alwaysOn() && !isActive) {
            throw ApiException.badRequest("This pair is enforced in code and cannot be switched off");
        }
    }

    /** Switch a pair on or off. */
    @Transactional
    public List<Map<String, Object>> setRule(String pairKey, boolean isActive, String notes) {
        assertSwitchable(pairKey, isActive);
        jdbc.sql("INSERT INTO \"SodRule\" (id, \"organizationId\", \"pairKey\", \"isActive\", notes, \"updatedBy\","
                        + " \"createdAt\", \"updatedAt\") VALUES (?, ?, ?, ?, ?, ?, " + NOW + ", " + NOW + ")"
                        + " ON CONFLICT (\"organizationId\", \"pairKey\") DO UPDATE SET \"isActive\" ="
                        + " EXCLUDED.\"isActive\", notes = EXCLUDED.notes, \"updatedBy\" = EXCLUDED.\"updatedBy\","
                        + " \"updatedAt\" = EXCLUDED.\"updatedAt\"")
                .params(UUID.randomUUID().toString(), org(), pairKey, isActive, notes, TenantContext.userId())
                .update();
        audit.recordInTx(AuditInput.of("SodRule", pairKey, "update", null, Obj.of("pairKey", pairKey, "isActive",
                isActive, "notes", notes)));
        return list();
    }
}
