package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.NOW;
import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;
import static com.inventoryerp.sales.application.SalesDb.user;

import com.inventoryerp.accounting.application.AccountDeterminationService;
import com.inventoryerp.accounting.application.PosPaymentMethodService;
import com.inventoryerp.accounting.application.TenderAccount;
import com.inventoryerp.core.application.TaxService;
import com.inventoryerp.inventory.application.VirtualLocationService;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Per-organization sales settings (ADR-S011): quotation policy (moved from the CRM settings), enabled flows,
 * reservation trigger and the five fulfilment / recognition policy defaults (stored in S0, executed from S5).
 */
@Service
public class SalesSettingsService {

    static final Set<String> FLOWS = Set.of("wholesale", "direct_order", "advance", "contract", "collect",
            "make_to_order");
    private static final Map<String, Set<String>> CHOICES = Map.ofEntries(
            Map.entry("reservationTrigger", Set.of("none", "confirm")),
            Map.entry("quoteOnlineAcceptAction", Set.of("none", "sales_order", "proforma")),
            Map.entry("physicalMovement", Set.of("direct", "via_transit")),
            Map.entry("ownershipTransfer", Set.of("at_dispatch", "at_delivery", "at_acceptance")),
            Map.entry("cogsRecognition", Set.of("at_ownership_transfer", "at_revenue_recognition")),
            Map.entry("revenueRecognition", Set.of("at_ownership_transfer", "at_invoice")),
            Map.entry("billingPolicy", Set.of("ordered", "delivered")),
            Map.entry("depositApplication", Set.of("manual", "oldest_first")),
            Map.entry("depositTaxPoint", Set.of("delivery", "receipt")),
            // Sales readiness R6 (B2): accountant-decided policies; defaults = shipped behaviour (V683)
            Map.entry("overOrderExcess", Set.of("bill", "absorb")),
            Map.entry("stockCheckPolicy", Set.of("none", "warn", "block")),
            Map.entry("numberingScope", Set.of("organization", "branch")),
            Map.entry("overLimitPolicy", Set.of("flag", "approve", "block")),
            Map.entry("commissionDefaultBasis", Set.of("paid", "invoiced")),
            // Sales Order settings (V833): how the order's Delivery % counts
            Map.entry("orderDeliveryProgressBasis", Set.of("lines", "value")),
            // Direct sales (V852): approval and credit limit on a direct sale, its default payment mode
            Map.entry("directSaleApproval", Set.of("wait", "refuse", "skip")),
            Map.entry("directSaleCreditLimit", Set.of("wait", "refuse", "allow")),
            Map.entry("directSaleDefaultMode", Set.of("cash", "credit")));

    private final SalesDb db;
    private final AuditService audit;
    private final VirtualLocationService locations;
    private final SaleFiscalService fiscal;
    private final PosPaymentMethodService paymentMethods;
    private final AccountDeterminationService determination;
    private final TaxService taxes;

    /** Payment modes a customer can be set to pay by (cash, mobile money, bank, card). */
    static final Set<String> PAYMENT_KINDS = Set.of("cash", "mobile_money", "bank", "card");

    public SalesSettingsService(SalesDb db, AuditService audit, VirtualLocationService locations,
            SaleFiscalService fiscal, PosPaymentMethodService paymentMethods,
            AccountDeterminationService determination, TaxService taxes) {
        this.taxes = taxes;
        this.fiscal = fiscal;
        this.paymentMethods = paymentMethods;
        this.determination = determination;
        this.db = db;
        this.audit = audit;
        this.locations = locations;
    }

    /** The organization's active cash, mobile-money, bank and card payment modes (customer payment-method choices). */
    public List<Map<String, Object>> paymentModes() {
        return paymentMethods.terminalPaymentMethods().stream().filter(m -> PAYMENT_KINDS.contains(m.kind()))
                .filter(m -> m.accountId() == null || tenderAccountUsable(m.kind(), m.accountId()))
                .map(PosPaymentMethodService.View::toMap).toList();
    }

    /**
     * A mode's receiving account can take a receipt: active, postable, a current asset, and accepted by the shared
     * tender resolver for its kind (the check the cash-sale tender list applied before ADR-S095).
     */
    private boolean tenderAccountUsable(String kind, String accountId) {
        Map<String, Object> a = db.row("SELECT a.\"isActive\", a.\"isPostable\", a.\"deletedAt\","
                + " COALESCE(a.\"reportSection\"::text, c.\"reportSection\"::text) AS section FROM \"Account\" a LEFT JOIN"
                + " \"AccountCategory\" c ON c.id = a.\"categoryId\" WHERE a.id = ? AND a.\"organizationId\" = ?", accountId, org());
        if (a == null || a.get("deletedAt") != null || !Boolean.TRUE.equals(a.get("isActive"))
                || Boolean.FALSE.equals(a.get("isPostable")) || !"current_assets".equals(String.valueOf(a.get("section")))) {
            return false;
        }
        try {
            TenderAccount.resolve(db.jdbc(), determination, org(), kind, accountId, null);
            return true;
        } catch (ApiException e) {
            return false;
        }
    }

    /** Settings of the current organization (created with defaults on first read). */
    @Transactional
    public Map<String, Object> settings() {
        db.update("INSERT INTO \"SalesSettings\" (\"organizationId\") VALUES (?) ON CONFLICT DO NOTHING", org());
        Map<String, Object> row = db.row("SELECT * FROM \"SalesSettings\" WHERE \"organizationId\" = ?", org());
        row.put("quoteLayout", QuoteLayout.of(row.get("quoteLayout")).toMap());
        row.put("depositReceiptLayout", DepositReceiptLayout.of(row.get("depositReceiptLayout")).toMap());
        // ADR-S095: the providers fiscalProvider may name (read-only)
        row.put("fiscalProviders", fiscal.providers());
        // Sales Order settings (V833): the per-role discount limits, and the tax a "No tax" line carries
        row.put("roleDiscountLimits", roleDiscountLimits());
        if (Boolean.TRUE.equals(row.get("orderLineNoTaxOption"))) {
            row.put("exemptTaxId", exemptTaxId());
        }
        return row;
    }

    /** D1: the maximum discount per role (replaces the company-wide limit for a holder of the role). */
    List<Map<String, Object>> roleDiscountLimits() {
        return db.rows("SELECT l.\"roleId\", r.name AS \"roleName\", l.\"maxDiscountPercent\" FROM \"SalesRoleDiscountLimit\""
                + " l JOIN \"Role\" r ON r.id = l.\"roleId\" WHERE l.\"organizationId\" = ? AND r.\"deletedAt\" IS NULL ORDER BY"
                + " r.name", org());
    }

    /** The organization's EXEMPT (0 %) tax, or null when none exists yet. */
    private String exemptTaxId() {
        Map<String, Object> t = db.row("SELECT id FROM \"Tax\" WHERE \"organizationId\" = ? AND code = 'EXEMPT' AND"
                + " \"deletedAt\" IS NULL ORDER BY \"createdAt\" LIMIT 1", org());
        return t == null ? null : str(t.get("id"));
    }

    /**
     * D1: replace the per-role discount limits with {@code raw} (a list of {@code {roleId, maxDiscountPercent}}); each
     * role must be one of the organization's, each limit 0–100.
     */
    private void replaceRoleDiscountLimits(Object raw) {
        if (!(raw instanceof List<?> list)) {
            throw ApiException.badRequest("roleDiscountLimits must be an array");
        }
        Map<String, BigDecimal> limits = new java.util.LinkedHashMap<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                throw ApiException.badRequest("roleDiscountLimits must be an array");
            }
            String roleId = str(m.get("roleId"));
            if (roleId == null || roleId.isBlank() || db.row("SELECT id FROM \"Role\" WHERE id = ? AND \"organizationId\" = ?"
                    + " AND \"deletedAt\" IS NULL", roleId, org()) == null) {
                throw ApiException.notFound("Role not found");
            }
            BigDecimal v = m.get("maxDiscountPercent") == null ? null : dec(m.get("maxDiscountPercent"));
            if (v == null || v.signum() < 0 || v.compareTo(BigDecimal.valueOf(100)) > 0) {
                throw ApiException.badRequest("maxDiscountPercent is out of range");
            }
            limits.put(roleId, v);
        }
        db.update("DELETE FROM \"SalesRoleDiscountLimit\" WHERE \"organizationId\" = ?", org());
        limits.forEach((roleId, v) -> db.update("INSERT INTO \"SalesRoleDiscountLimit\" (\"organizationId\", \"roleId\","
                + " \"maxDiscountPercent\", \"updatedAt\", \"updatedById\") VALUES (?, ?, ?, " + NOW + ", ?)", org(), roleId, v,
                user()));
    }

    /**
     * Settings of the current organization as stored, for read-only callers (a GET runs in a read-only transaction, so
     * it cannot create the row); null when the organization has never saved or read its sales settings.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> stored() {
        return db.row("SELECT * FROM \"SalesSettings\" WHERE \"organizationId\" = ?", org());
    }

    /** How customer deposit receipts are headed (defaults filled in); read-only. */
    @Transactional(readOnly = true)
    public DepositReceiptLayout depositReceiptLayout() {
        Map<String, Object> r = db.row("SELECT \"depositReceiptLayout\" FROM \"SalesSettings\" WHERE \"organizationId\" = ?",
                org());
        return DepositReceiptLayout.of(r == null ? null : r.get("depositReceiptLayout"));
    }

    /** How quotations print (defaults filled in); read-only. */
    @Transactional(readOnly = true)
    public QuoteLayout quoteLayout() {
        Map<String, Object> r = db.row("SELECT \"quoteLayout\" FROM \"SalesSettings\" WHERE \"organizationId\" = ?",
                org());
        return QuoteLayout.of(r == null ? null : r.get("quoteLayout"));
    }

    /** Whether quotations offer product images (Image column, printed / PDF thumbnails); read-only, default off. */
    @Transactional(readOnly = true)
    public boolean quoteLineImages() {
        Map<String, Object> r = db.row("SELECT \"quoteLineImages\" FROM \"SalesSettings\" WHERE \"organizationId\" = ?",
                org());
        return r != null && Boolean.TRUE.equals(r.get("quoteLineImages"));
    }

    /** Partial update; unknown keys are ignored, invalid values and policy combinations rejected. */
    @Transactional
    public Map<String, Object> update(Map<String, Object> in) {
        Map<String, Object> before = settings();
        List<String> sets = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        if (in.containsKey("quoteMaxDiscountPercent")) {
            BigDecimal v = dec(in.get("quoteMaxDiscountPercent"));
            if (v.signum() < 0 || v.compareTo(BigDecimal.valueOf(100)) > 0) {
                throw ApiException.badRequest("quoteMaxDiscountPercent is out of range");
            }
            sets.add("\"quoteMaxDiscountPercent\" = ?");
            params.add(v);
        }
        if (in.containsKey("quoteApprovalAmount")) {
            BigDecimal v = dec(in.get("quoteApprovalAmount"));
            if (v.signum() < 0) {
                throw ApiException.badRequest("quoteApprovalAmount is out of range");
            }
            sets.add("\"quoteApprovalAmount\" = ?");
            params.add(v);
        }
        if (in.containsKey("orderMaxDiscountPercent")) {
            BigDecimal v = dec(in.get("orderMaxDiscountPercent"));
            if (v.signum() < 0 || v.compareTo(BigDecimal.valueOf(100)) > 0) {
                throw ApiException.badRequest("orderMaxDiscountPercent is out of range");
            }
            sets.add("\"orderMaxDiscountPercent\" = ?");
            params.add(v);
        }
        if (in.containsKey("orderApprovalAmount")) {
            BigDecimal v = dec(in.get("orderApprovalAmount"));
            if (v.signum() < 0) {
                throw ApiException.badRequest("orderApprovalAmount is out of range");
            }
            sets.add("\"orderApprovalAmount\" = ?");
            params.add(v);
        }
        if (in.containsKey("quoteValidityDays")) {
            int v = in.get("quoteValidityDays") instanceof Number n ? n.intValue() : 0;
            if (v <= 0) {
                throw ApiException.badRequest("quoteValidityDays must be positive");
            }
            sets.add("\"quoteValidityDays\" = ?");
            params.add(v);
        }
        for (String k : List.of("creditCheck", "autoWinOnConversion", "marginCheck", "dunningAutoRun",
                "monthlyStatements", "allowAlternativeWarehouse", "notifyOnHold", "notifyOnShortage",
                "orderApprovalAlways", "deliveryPostingApproval", "requireLineTax", "cashBypassesCredit", "cashPaidBeforeDelivery",
                "quoteLineImages", "deliveryLossPosting", "rejectedToQuarantine", "confirmOnApproval",
                "allowSelfApproval", "orderFleetDeliveryButton", "orderLineNoTaxOption", "orderUnsavedGuard",
                "directSaleDeliverLater")) {
            if (in.containsKey(k)) {
                sets.add("\"" + k + "\" = ?");
                params.add(Boolean.TRUE.equals(in.get(k)));
            }
        }
        if (in.containsKey("quoteExpiryReminderDays")) {
            int v = in.get("quoteExpiryReminderDays") instanceof Number n ? n.intValue() : -1;
            if (v < 0 || v > 90) {
                throw ApiException.badRequest("quoteExpiryReminderDays must be between 0 and 90");
            }
            sets.add("\"quoteExpiryReminderDays\" = ?");
            params.add(v);
        }
        if (in.containsKey("measurementOfflineDays")) {
            // ADR-S111: how long the field app works without reaching the server
            int v = in.get("measurementOfflineDays") instanceof Number n ? n.intValue() : 0;
            if (v < 1 || v > 60) {
                throw ApiException.badRequest("measurementOfflineDays must be between 1 and 60");
            }
            sets.add("\"measurementOfflineDays\" = ?");
            params.add(v);
        }
        for (String k : List.of("quoteEmailSubject", "quoteEmailBody")) {
            if (in.containsKey(k)) {
                String v = str(in.get(k));
                if (v != null && v.length() > ("quoteEmailBody".equals(k) ? 20_000 : 300)) {
                    throw ApiException.badRequest(k + " is too long");
                }
                sets.add("\"" + k + "\" = ?");
                params.add(SalesDb.blank(v) ? null : v);
            }
        }
        for (String k : List.of("proformaBankDetails", "proformaMobileDetails")) {
            if (in.containsKey(k)) {
                sets.add("\"" + k + "\" = ?");
                params.add(str(in.get(k)));
            }
        }
        if (in.containsKey("rejectedQuarantineLocationId")) {
            String v = SalesDb.blank(str(in.get("rejectedQuarantineLocationId"))) ? null
                    : str(in.get("rejectedQuarantineLocationId"));
            if (v != null && !db.exists("InventoryLocation", v)) {
                throw ApiException.badRequest("rejectedQuarantineLocationId is not a location of this organization");
            }
            sets.add("\"rejectedQuarantineLocationId\" = ?");
            params.add(v);
        }
        for (String k : List.of("salesReturnsAccountId", "badDebtAccountId", "deliveryLossAccountId")) {
            if (in.containsKey(k)) {
                String v = SalesDb.blank(str(in.get(k))) ? null : str(in.get(k));
                if (v != null && !db.exists("Account", v)) {
                    throw ApiException.badRequest(k + " is not an account of this organization");
                }
                // Control-account policy (V518, "close now"): returns and write-offs post this account on a credit
                // note's income side, in system context; a designated AR / AP account there bypasses the sub-ledger.
                // (The write-off itself also checks the bad debt account is a postable expense / income account.)
                com.inventoryerp.accounting.application.ControlAccountGuards.assertNotControl(db.jdbc(), org(),
                        "Sales settings " + k, v);
                sets.add("\"" + k + "\" = ?");
                params.add(v);
            }
        }
        if (in.containsKey("rebateTaxId")) {
            // R6 Q6: the output tax a rebate settlement credit note reverses (blank = rebates carry no VAT)
            String v = SalesDb.blank(str(in.get("rebateTaxId"))) ? null : str(in.get("rebateTaxId"));
            if (v != null) {
                Map<String, Object> tax = db.row("SELECT rate, \"isGroup\", \"isActive\" FROM \"Tax\" WHERE id = ? AND"
                        + " \"organizationId\" = ? AND \"deletedAt\" IS NULL", v, org());
                if (tax == null) {
                    throw ApiException.badRequest("rebateTaxId is not a tax of this organization");
                }
                if (Boolean.TRUE.equals(tax.get("isGroup")) || Boolean.FALSE.equals(tax.get("isActive"))
                        || dec(tax.get("rate")).signum() <= 0) {
                    throw ApiException.badRequest("rebateTaxId must be an active single tax with a positive rate");
                }
            }
            sets.add("\"rebateTaxId\" = ?");
            params.add(v);
        }
        if (in.containsKey("requireTaxNumberAbove")) {
            BigDecimal v = dec(in.get("requireTaxNumberAbove"));
            if (v.signum() < 0) {
                throw ApiException.badRequest("requireTaxNumberAbove is out of range");
            }
            sets.add("\"requireTaxNumberAbove\" = ?");
            params.add(v);
        }
        if (in.containsKey("proformaAdvancePercent")) {
            BigDecimal v = dec(in.get("proformaAdvancePercent"));
            if (v.signum() < 0 || v.compareTo(BigDecimal.valueOf(100)) > 0) {
                throw ApiException.badRequest("proformaAdvancePercent is out of range");
            }
            sets.add("\"proformaAdvancePercent\" = ?");
            params.add(v);
        }
        if (in.containsKey("quoteLayout")) {
            QuoteLayout layout = QuoteLayout.validate(in.get("quoteLayout"), QuoteLayout.of(before.get("quoteLayout")));
            sets.add("\"quoteLayout\" = ?");
            params.add(SalesDb.jsonb(layout.toMap()));
        }
        if (in.containsKey("depositReceiptLayout")) {
            DepositReceiptLayout layout = DepositReceiptLayout.validate(in.get("depositReceiptLayout"),
                    DepositReceiptLayout.of(before.get("depositReceiptLayout")));
            sets.add("\"depositReceiptLayout\" = ?");
            params.add(SalesDb.jsonb(layout.toMap()));
        }
        if (in.containsKey("defaultQuoteTerms")) {
            sets.add("\"defaultQuoteTerms\" = ?");
            params.add(str(in.get("defaultQuoteTerms")));
        }
        if (in.containsKey("flows")) {
            List<String> flows = SalesDb.strings(in.get("flows"));
            for (String f : flows) {
                if (!FLOWS.contains(f)) {
                    throw ApiException.badRequest("flows must be any of: " + String.join(", ", FLOWS.stream().sorted()
                            .toList()));
                }
            }
            sets.add("flows = ?");
            params.add(flows.toArray(String[]::new));
        }
        String movement = str(in.getOrDefault("physicalMovement", before.get("physicalMovement")));
        String transfer = str(in.getOrDefault("ownershipTransfer", before.get("ownershipTransfer")));
        // ADR-S095: the fiscal provider of the organization's sale invoices and credit notes
        if (in.containsKey("fiscalProvider")) {
            String v = str(in.get("fiscalProvider"));
            if (v == null || !fiscal.providers().contains(v)) {
                throw ApiException.badRequest("fiscalProvider must be one of: " + String.join(", ", fiscal.providers()
                        .stream().sorted().toList()));
            }
            sets.add("\"fiscalProvider\" = ?");
            params.add(v);
        }
        for (Map.Entry<String, Set<String>> c : CHOICES.entrySet()) {
            if (in.containsKey(c.getKey())) {
                String v = str(in.get(c.getKey()));
                if (v == null || !c.getValue().contains(v)) {
                    throw ApiException.badRequest(c.getKey() + " must be one of: " + String.join(", ", c.getValue()
                            .stream().sorted().toList()));
                }
                sets.add("\"" + c.getKey() + "\" = ?");
                params.add(v);
            }
        }
        // Executable today: goods issued at the gate (direct / at dispatch). Transit-location ownership policies need the
        // accountant-validated postings of sales-postings.md §3 (rows C-E) before they can be switched on.
        if ("via_transit".equals(movement) || !"at_dispatch".equals(transfer)
                || "at_ownership_transfer".equals(in.get("revenueRecognition"))) {
            throw ApiException.badRequest("Only the default policy (goods issued at dispatch, revenue at invoice) is"
                    + " available until the transit postings are approved by the accountant");
        }
        if ("direct".equals(movement) && !"at_dispatch".equals(transfer)) {
            throw ApiException.badRequest("Ownership can only pass after dispatch when goods move via a transit location");
        }
        if (in.containsKey("policyEffectiveFrom")) {
            sets.add("\"policyEffectiveFrom\" = ?");
            params.add(SalesDb.date(str(in.get("policyEffectiveFrom"))));
        }
        boolean limitsChanged = in.containsKey("roleDiscountLimits");
        if (limitsChanged) {
            replaceRoleDiscountLimits(in.get("roleDiscountLimits"));
        }
        if (!sets.isEmpty() || limitsChanged) {
            sets.add("\"updatedById\" = ?");
            params.add(user());
            params.add(org());
            db.jdbc().sql("UPDATE \"SalesSettings\" SET " + String.join(", ", sets) + ", \"updatedAt\" = " + NOW
                    + " WHERE \"organizationId\" = ?").params(params.stream().map(SalesDb::param).toList()).update();
            audit.recordWithCommand(AuditInput.of("SalesSettings", org(), "update", before, in));
        }
        if (Boolean.TRUE.equals(in.get("orderLineNoTaxOption"))) {
            taxes.ensureExemptTax(); // the "No tax" choice names this 0 % tax (an empty tax means the product's)
        }
        Map<String, Object> saved = settings();
        if (!Boolean.FALSE.equals(saved.get("rejectedToQuarantine")) && saved.get("rejectedQuarantineLocationId") == null) {
            // ADR-S094 TA-6: create the default quarantine location now, not inside the first proof of delivery that
            // rejects goods (a second transaction inside a keyed money request).
            locations.ensure(SalesDeliverySource.DEFAULT_QUARANTINE_CODE, SalesDeliverySource.DEFAULT_QUARANTINE_NAME);
        }
        return saved;
    }
}
