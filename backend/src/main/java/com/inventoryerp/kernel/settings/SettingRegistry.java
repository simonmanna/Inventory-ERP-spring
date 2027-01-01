package com.inventoryerp.kernel.settings;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Setting registry: the single source of truth for configurable settings (port of
 * {@code setting-registry.ts}). Scope precedence (most specific first): product → category →
 * warehouse → organization → registry default.
 */
public final class SettingRegistry {

    public static final List<String> SCOPE_PRECEDENCE = List.of("product", "category", "warehouse", "organization");
    public static final List<String> SCOPE_TYPES = List.of("organization", "warehouse", "category", "product");

    private static final List<String> ALL_LEVELS = List.of("organization", "warehouse", "category", "product");
    private static final List<String> ORG_ONLY = List.of("organization");

    /**
     * One registered setting. {@code unavailableEnumValues}: values that can neither be set nor read (a stored one
     * reads as the default). {@code deprecatedEnumValues} (hardening R4): values that can no longer be set, but a value
     * already stored keeps working; the reason is the warning shown with the effective setting.
     */
    public record Definition(String key, String group, String type, String label, String description, Object defaultValue,
            List<String> enumValues, Map<String, String> unavailableEnumValues, boolean cascades, List<String> scopeLevels,
            boolean deprecated, Map<String, String> deprecatedEnumValues) {}

    private static final Map<String, Definition> DEFINITIONS = new LinkedHashMap<>();

    private SettingRegistry() {}

    private static void def(String key, String group, String type, String label, String description, Object dflt,
            List<String> enumValues, boolean cascades, List<String> levels) {
        DEFINITIONS.put(key, new Definition(key, group, type, label, description, dflt, enumValues, Map.of(), cascades,
                levels, false, Map.of()));
    }

    private static void deprecated(String key, String label, String description) {
        DEFINITIONS.put(key, new Definition(key, "accounting", "string", label, description, "", null, Map.of(), false,
                ORG_ONLY, true, Map.of()));
    }

    static {
        // ---- Inventory ----
        def("inventory.allowNegativeStock", "inventory", "bool", "Allow Negative Stock",
                "When off, stock-out enforcement follows the item stock policy. Default keeps sales unblocked.",
                true, null, true, ALL_LEVELS);
        def("inventory.stockInApprovalNeeded", "inventory", "bool", "Stock In Approval Needed",
                "When on, a direct stock-in needs a named approver who may approve stock documents. When off, it posts with attribution to the responsible staff only.",
                true, null, false, ORG_ONLY);
        def("inventory.stockOutApprovalNeeded", "inventory", "bool", "Stock Out Approval Needed",
                "When on, a direct stock-out needs a named approver who may approve stock documents. When off, it posts with attribution to the responsible staff only.",
                true, null, false, ORG_ONLY);
        def("inventory.atpMode", "inventory", "enum", "Available-to-Promise Mode",
                "post_commit = sale proceeds, reservation is best-effort (default). "
                        + "pre_invoice = check ATP before invoice, warn if insufficient. "
                        + "strict = check ATP before invoice and refuse the sale if insufficient. "
                        + "This is an advisory pre-check, not a reservation: two terminals selling the "
                        + "last unit at the same instant can both pass. For a hard stock ceiling also set "
                        + "Allow Negative Stock off with the item stock policy \"block\".",
                "post_commit", List.of("post_commit", "pre_invoice", "strict"), true, ALL_LEVELS);
        def("inventory.serialPolicy", "inventory", "enum", "Serial Number Policy",
                "capture_optional = serials are recorded when supplied; quantity-only movements are allowed (default). "
                        + "required = every receipt, adjustment gain and issue of a serial-tracked item must name one serial per unit.",
                "capture_optional", List.of("capture_optional", "required"), true, ALL_LEVELS);
        def("inventory.expiredStockPolicy", "inventory", "enum", "Expired Stock Policy",
                "allow = expired batches remain pickable (default). "
                        + "skip_expired = FEFO/FIFO picking never consumes a batch past its expiry date; write it off via Waste instead.",
                "allow", List.of("allow", "skip_expired"), true, ALL_LEVELS);
        def("inventory.defaultPickingStrategy", "inventory", "enum", "Removal Strategy",
                "Overrides the product removal strategy for the chosen scope at issue time. Product column is the fallback.",
                "FEFO", List.of("FEFO", "FIFO", "MANUAL", "SERIAL"), true, ALL_LEVELS);
        def("inventory.defaultCostingMethod", "inventory", "enum", "Default Costing Method (new products)", null,
                "AVCO", List.of("AVCO", "FIFO", "STANDARD", "SPECIFIC"), false, ORG_ONLY);
        // ---- Costing & valuation (Cost Management CM-2, ADR-S032) ----
        def("costing.landedCost.enabled", "costing", "bool", "Landed Costs",
                "Add additional costs (transport, customs, insurance, handling…) to the value of the goods they brought"
                        + " in. When off, no new landed cost voucher can be created.",
                true, null, false, ORG_ONLY);
        def("costing.landedCost.defaultAllocationMethod", "costing", "enum", "Landed Cost Default Allocation",
                "Basis used by a landed cost charge when neither the charge nor its cost component names one.",
                "value", List.of("value", "quantity", "equal", "weight", "volume", "manual"), false, ORG_ONLY);
        // ---- Review 2026-11-17 (ACR-19): production consumes only stock that is there ----
        def("costing.production.requireMaterialsOnHand", "costing", "bool", "Production Needs Materials On Hand",
                "When on, a production order cannot consume more of a material than is on hand at its location: it never"
                        + " issues stock at a stale cost that a later receipt then corrects through cost of sales."
                        + " When off (default), the inventory settings and the item's stock policy decide.",
                false, null, false, ORG_ONLY);
        // ---- Landed cost LC-0 (ADR-S053) ----
        def("costing.landedCost.taxRecoverableDefault", "costing", "enum", "Landed Cost Tax Recoverability",
                "Whether tax on a landed cost charge is recoverable input tax when neither the charge's tax nor its"
                        + " cost component's tax says so. unset = the charge must state it.",
                "unset", List.of("unset", "recoverable", "non_recoverable"), false, ORG_ONLY);
        // ---- Landed cost LC-1 (ADR-S053, owner decision D2) ----
        def("costing.landedCost.returnPolicy", "costing", "enum", "Landed Cost on Returned Goods",
                "Where the landed share of goods returned to the supplier goes. expense = landed cost on returned goods"
                        + " (default); recover_from_supplier = parked in 1396 awaiting the supplier's credit;"
                        + " defect_claim = expensed, a claim receivable only once the claim is accepted.",
                "expense", List.of("expense", "recover_from_supplier", "defect_claim"), false, ORG_ONLY);
        // ---- Landed cost LC-2 (ADR-S053) ----
        def("costing.landedCost.allowDirectApproval", "costing", "bool", "Landed Cost Direct Approval",
                "Allow approving a draft landed cost voucher without submitting it first. Off: draft → submitted →"
                        + " approved.", false, null, false, ORG_ONLY);
        def("costing.landedCost.reapprovalTolerancePct", "costing", "number", "Landed Cost Re-approval Tolerance (%)",
                "A target (stock per product and location, WIP per order, COGS, return, parked) whose posted amount"
                        + " differs from the approved one by more than this percentage needs re-approval.",
                5, null, false, ORG_ONLY);
        def("costing.landedCost.reapprovalToleranceAmount", "costing", "number",
                "Landed Cost Re-approval Tolerance (amount)", "… or by more than this amount in the base currency."
                        + " Either threshold triggers re-approval; 0 = any change.", 1000, null, false, ORG_ONLY);
        // Purchase readiness H7 (owner-approved 2026-11-27): supplier bank-account dual control gates payments.
        def("procurement.supplierBankVerification", "purchasing", "enum", "Supplier Bank Account Verification",
                "block = a bank-transfer supplier payment (supplier payments and PO payments) must name one of the"
                        + " supplier's verified bank accounts (default); off = naming an account is optional (a named"
                        + " account must still be verified and belong to the supplier).",
                "block", List.of("off", "block"), false, ORG_ONLY);
        def("procurement.invoiceRef.normalization", "purchasing", "enum", "Supplier Invoice Number Matching",
                "strict = upper case, trimmed, separators (space - _ / .) ignored, so AB-12 and AB12 are the same"
                        + " invoice (and so are AB-12 and A-B12); exact = upper case and trimmed only.",
                "strict", List.of("strict", "exact"), false, ORG_ONLY);
        // Review 2026-11-17 (ACR-4): three-way match. Purchase readiness H1 (owner-approved 2026-11-27): block is the
        // default; auto_receive (the Nest behaviour) is opt-in, and a later goods receipt absorbs what a bill received.
        def("procurement.billWithoutReceipt", "purchasing", "enum", "Supplier Bill Without Goods Receipt",
                "block = a bill for stock items is refused until a goods receipt covers it (three-way match, default);"
                        + " auto_receive = such a bill receives the goods into stock itself, and a goods receipt of the"
                        + " same supplier and product posted later is matched to that bill instead of adding the stock"
                        + " again.",
                "block", List.of("auto_receive", "block"), false, ORG_ONLY);
        def("costing.dimensionEnforcement", "costing", "enum", "Costing Branch Dimension",
                "off = not checked; warn = costing postings without a branch are listed in the dimension compliance"
                        + " report (default); enforce = a costing posting without a branch is refused.",
                "warn", List.of("off", "warn", "enforce"), false, ORG_ONLY);
        // ---- Inventory ↔ GL tie-out monitor (phase/inv-hardening) ----
        def("inventory.glTieOut.enabled", "inventory", "bool", "Daily Inventory–GL Tie-out Check",
                "Every day the stock valuation is compared with the inventory control account(s) (as the inventory GL"
                        + " tie-out report does); a variance above the tolerance raises an inventory exception in the"
                        + " Posting Monitor and an in-app alert.",
                true, null, false, ORG_ONLY);
        // IPR GL-10 (owner sign-off item): the period close re-runs the inventory value checks live.
        def("inventory.closeGate.liveValueChecks", "inventory", "bool", "Period Close Re-runs Inventory Value Checks",
                "When on, closing a fiscal period re-runs the inventory checks on stock value (valuation vs stock"
                        + " ledger, and vs the GL while the daily tie-out is on) and refuses the close while one fails,"
                        + " whenever the finding was raised.",
                true, null, false, ORG_ONLY);
        def("inventory.glTieOut.tolerance", "inventory", "number", "Inventory–GL Tie-out Tolerance",
                "Largest absolute difference (base currency) between stock valuation and the inventory GL balance that"
                        + " the daily check accepts.",
                1, null, false, ORG_ONLY);
        // IPR S13: goods in transit kept in their own GL account (opt-in; needs the stock_in_transit mapping).
        def("inventory.transitGlSeparation", "inventory", "bool", "Separate Goods In Transit In The GL",
                "When on, stock at transit locations is valued in the Stock In Transit account: a transfer through"
                        + " transit moves its value there on dispatch and back on receipt, and transit losses credit it."
                        + " Turn on only while no stock is in transit.",
                false, null, false, ORG_ONLY);
        // IPR S3: a transit receipt that writes off more than this needs a reason and an approval.
        def("inventory.transitLossApprovalThreshold", "inventory", "number", "Transit Loss Approval Threshold",
                "Largest value (base currency, at the transit location's cost) of damaged and short goods that a"
                        + " transfer receipt may write off without a reason and an approval. 0 = every loss with a value"
                        + " needs them.",
                0, null, true, ALL_LEVELS);
        // ---- IPR Phase 1b (ADR-S088): stock movement time limits (owner decision P15-6 defaults) ----
        def("inventory.maxFutureEffectiveMinutes", "inventory", "number", "Furthest Movement Time Ahead (Minutes)",
                "A movement or offline op stamped more than this many minutes after the server time is stored at the"
                        + " server receive time and flagged clockSkew for review. It is never refused.",
                5, null, false, ORG_ONLY);
        def("inventory.maxBackdateDays", "inventory", "number", "Furthest Back-office Backdating (Days)",
                "A back-office goods receipt dated more than this many days in the past is refused. Times sent by a"
                        + " till or device (offline sync ops, POS sales and payments, cash sessions, cash drawer) are"
                        + " exempt: an older one is accepted and flagged lateSync for review, never refused.",
                7, null, false, ORG_ONLY);
        // IIP E2: lead days of the expiring-lot alert (the alert rule's own threshold, when set, wins).
        def("inventory.expiryAlertDays", "inventory", "number", "Expiry Alert Lead Days",
                "Lots with stock that expire within this many days (or have expired) raise the daily Expiring lots"
                        + " alert. An Expiring lots alert rule with its own threshold overrides this.",
                30, null, false, ORG_ONLY);
        // IIP E8: opt-in ABC automation (both off by default).
        def("inventory.abcAutoRefresh", "inventory", "bool", "Refresh ABC Classes Nightly",
                "Every night, recompute the ABC classes of each location that already has them (same as Classify on"
                        + " the warehouse ABC screen).", false, null, false, ORG_ONLY);
        def("inventory.cycleCountDueAlerts", "inventory", "bool", "Cycle Count Due Alerts",
                "Raise the daily Cycle counts due alert for locations whose ABC-classified products are due for a"
                        + " count and not yet in an open cycle count.", false, null, false, ORG_ONLY);
        def("inventory.defaultBatchTracking", "inventory", "bool", "Default Batch Tracking (new products)", null,
                false, null, false, ORG_ONLY);
        def("inventory.defaultExpiryTracking", "inventory", "bool", "Default Expiry Tracking (new products)", null,
                false, null, false, ORG_ONLY);
        def("inventory.defaultSerialTracking", "inventory", "bool", "Default Serial Tracking (new products)", null,
                false, null, false, ORG_ONLY);
        def("inventory.reservationMode", "inventory", "enum", "Stock Reservation",
                "Reserve stock (available-to-promise) when a sales order or invoice is raised. Released on cancel/void.",
                "none", List.of("none", "order", "invoice"), false, ORG_ONLY);
        // Hardening R4 (owner-approved 2026-11-23): the order-level timings issue stock before the sale is billed, and
        // an order can still change or be cancelled after that. They can no longer be chosen; organizations already on
        // one keep it (an order cancel returns what it issued, a voided line is not issued twice) and see the warning.
        String orderTimed = "deprecated: stock deducted before the bill is final drifts when the order changes"
                + " (lines added after the deduction are not deducted; merged or split orders keep the original"
                + " deduction). Cancels and voids are reversed. Switch to at invoice or at payment.";
        DEFINITIONS.put("inventory.stockPostingTiming", new Definition("inventory.stockPostingTiming", "inventory", "enum",
                "Stock Deduction Timing",
                "When stock is deducted for a sale: at invoice (default), at payment, or manually. \"At confirmation\""
                        + " and \"at fulfillment complete\" are deprecated (organizations already using them keep"
                        + " working, with a warning); \"at fulfillment start\" is not available.",
                "at_invoice",
                List.of("at_confirmation", "at_fulfillment_start", "at_fulfillment_complete", "at_invoice", "at_payment", "manual"),
                Map.of("at_fulfillment_start",
                        "deducting at fulfillment start has no reversal path for an order cancelled before it is invoiced; enable once cancel-before-invoice stock reversal exists"),
                false, ORG_ONLY, false,
                Map.of("at_confirmation", "At confirmation is " + orderTimed,
                        "at_fulfillment_complete", "At fulfillment complete is " + orderTimed)));
        def("inventory.batchAutoNumber", "inventory", "bool", "Auto-generate Batch Numbers",
                "When a batch-tracked receipt omits a batch number, generate one from the format below.",
                false, null, false, ORG_ONLY);
        def("inventory.batchNumberFormat", "inventory", "string", "Batch Number Format",
                "Tokens: YYYY MM DD and #### (sequence). Example: YYYYMMDD-####", "YYYYMMDD-####", null, false, ORG_ONLY);

        // ---- Accounting ----
        def("accounting.fiscalYearStartMonth", "accounting", "number", "Fiscal Year Start Month",
                "1 = January … 12 = December. Used when generating fiscal periods.", 1, null, false, ORG_ONLY);
        deprecated("accounting.incomeAccountId", "Default Income Account",
                "DEPRECATED — the posting engine never read this key. Account determination uses the AccountMapping key `sales_revenue`.");
        deprecated("accounting.expenseAccountId", "Default Expense Account",
                "DEPRECATED — the posting engine never read this key. Account determination uses the AccountMapping key `default_expense`.");
        def("accounting.defaultSalesTaxId", "accounting", "string", "Default Sales Tax",
                "Default tax applied to sales transactions.", "", null, false, ORG_ONLY);
        def("accounting.exchangeDifferenceJournalId", "accounting", "string", "Exchange Difference Journal",
                "Journal used for recording exchange rate differences.", "", null, false, ORG_ONLY);
        def("accounting.defaultSalesJournalId", "accounting", "string", "Default Sales Journal",
                "Journal used by default for customer invoice / sales journal entries when the invoice does not pick a specific journal.",
                "", null, false, ORG_ONLY);
        deprecated("accounting.exchangeGainAccountId", "Exchange Gain Account",
                "DEPRECATED — the posting engine never read this key. FX posting uses the AccountMapping key `fx_gain`.");
        deprecated("accounting.exchangeLossAccountId", "Exchange Loss Account",
                "DEPRECATED — the posting engine never read this key. FX posting uses the AccountMapping key `fx_loss`.");
        deprecated("accounting.productIncomeAccountId", "Product Income Account",
                "DEPRECATED — the posting engine never read this key. Account determination uses the product category incomeAccountId, then the AccountMapping key `sales_revenue`.");
        deprecated("accounting.productExpenseAccountId", "Product Expense Account",
                "DEPRECATED — the posting engine never read this key. Account determination uses the product category expenseAccountId, then the AccountMapping key `default_expense`.");
        def("accounting.allCurrencyCodes", "accounting", "json", "Enabled Currencies",
                "List of currency codes enabled for this organization.", List.of(), null, false, ORG_ONLY);
        // ADR-S106 section 25: whether the rate of the tills is also the exchange rate of everything else.
        def("accounting.tillRateForBooks", "accounting", "enum", "Till Rate as the Company's Exchange Rate",
                "off = the tills and the rest of the system have separate exchange rates (default); apply = a till rate"
                        + " that takes effect is also stored as the official exchange rate of its day.",
                "off", List.of("off", "apply"), false, ORG_ONLY);
        // ADR-S094 §8.3 (OD-3): customer invoices from a Sale or a module source only, per organization.
        def("invoicing.manualCustomerInvoices", "accounting", "enum", "Manual Customer Invoices",
                "allowed = invoices can be created by hand (New invoice) and credit notes without naming an invoice"
                        + " (default); blocked = customer invoices come only from a sale or a module (projects,"
                        + " fleet, dunning, recurring, opening balances) and every credit note names the invoice it"
                        + " credits.",
                "allowed", List.of("allowed", "blocked"), false, ORG_ONLY);
        // Finance readiness audit A6 (P2-12): a posting key replayed with other lines.
        def("accounting.postingKeyReuse", "accounting", "enum", "Posting Key Reused With Other Lines",
                "warn = the posted entry of the key is returned as before, the difference is logged and listed by the"
                        + " ledger integrity check; refuse = the posting is refused with 409 (set for organisations"
                        + " created from Wave C on, and for DEMO).",
                "warn", List.of("warn", "refuse"), false, ORG_ONLY);
        // Finance readiness audit B1 (P2-2): period coverage, set on the fiscal periods page (/fiscal-periods/controls).
        def("accounting.autoCreatePeriods", "accounting", "bool", "Create Next Year's Periods Automatically",
                "60 days before the last fiscal period ends, a nightly job creates the next fiscal year and its periods"
                        + " with the same periodicity. Off = an in-app alert is raised instead, at most once a week.",
                true, null, false, ORG_ONLY);
        def("accounting.futurePostingLimitDays", "accounting", "number", "Furthest Posting Date Ahead (Days)",
                "A posting dated more than this many days after today is refused, to catch a mistyped year. 0 = no"
                        + " limit. Raise it for a business that posts further than a year ahead.",
                366, null, false, ORG_ONLY);
        def("pos.stockLocationId", "inventory", "string", "POS Stock Location",
                "Location the POS sells stock from. Blank = first active warehouse.", "", null, false, ORG_ONLY);
        def("pos.storeCreditIssueLimit", "accounting", "number", "Store Credit Issue Limit",
                "Maximum amount for a single manual store-credit issue. 0 disables manual issuance entirely.", 0, null,
                false, ORG_ONLY);
        def("cash.varianceApprovalThreshold", "accounting", "number", "Cash Difference That Needs a Manager",
                "When the counted cash of a shift differs from the expected cash by this amount or more, in the"
                        + " company's own currency, another person must approve the end of the shift. The differences of"
                        + " all currencies in the drawer are added together. Also on the POS Settings page.",
                20000, null, false, ORG_ONLY);

        // ---- Manufacturing / PLM (Integrity fix 2026-11-24 (ML-4), owner decision: default refuse) ----
        def("plm.allowSelfApproval", "manufacturing", "bool", "PLM: Allow Approving Own Changes",
                "When off (default), the person who raised or owns an engineering change cannot approve it (stage"
                        + " approval or fast-track), and the requester of a change request cannot review it.",
                false, null, false, ORG_ONLY);

        // ---- Rental ----
        def("rental.autoHoldMinutes", "rental", "number", "Reservation Hold (minutes)",
                "How long a reservation hold stays valid before the cron worker expires it.", 60, null, false, ORG_ONLY);
        def("rental.cleaningTurnaroundDays", "rental", "number", "Cleaning Turnaround (days)",
                "Default buffer between a return and the unit being available again.", 1, null, false, ORG_ONLY);
        def("rental.lateFeePerDay", "rental", "number", "Late Fee per Day (IDR)",
                "Default daily late fee charged at settlement. Per-product rentalLateFeePerPeriod overrides.", 0, null,
                false, ORG_ONLY);
        def("rental.dispositionPolicy", "rental", "json", "Disposition Policy",
                "JSON array of DispositionRule: inspection outcome → next unit state.", List.of(), null, false, ORG_ONLY);
        Map<String, Object> deposit = new LinkedHashMap<>();
        deposit.put("mode", "percent");
        deposit.put("percent", 10);
        def("rental.depositPolicy", "rental", "json", "Deposit Policy",
                "JSON: { mode: fixed|percent|replacement, percent, fixedAmount }. Fallback: 10% of replacement cost.",
                deposit, null, false, ORG_ONLY);

        // ---- Fleet & logistics (ADR-S009) ----
        def("fleet.complianceReminderDays", "fleet", "number", "Compliance Reminder Lead (days)",
                "Default number of days before a vehicle's registration, insurance, licence, inspection or permit "
                        + "expires that it is reported as expiring soon. Each document can override it.", 30, null,
                false, ORG_ONLY);
        def("fleet.maintenanceLabourAbsorption", "fleet", "bool", "Post Workshop Labour to Maintenance Cost",
                "When on, labour booked on fleet work orders is posted Dr fleet maintenance (vehicle cost centre) / "
                        + "Cr workshop labour absorbed. Off: labour is a memo cost (payroll already expenses wages).",
                false, null, false, ORG_ONLY);
        // Fleet 1.9 — costing, freight bills, reminders.
        def("fleet.tripCostBasis", "fleet", "enum", "Own-fleet Trip Cost Basis",
                "How a unit's cost of the period is allocated to its trips in delivery profitability and transport "
                        + "cost reports: km = cost per km x trip distance (default), tonne = cost per tonne x tonnes "
                        + "delivered, trip = cost per trip. Falls back km, tonne, trip when a figure is missing.",
                "km", List.of("km", "tonne", "trip"), false, ORG_ONLY);
        def("fleet.freightMatchTolerancePct", "fleet", "number", "Freight Bill Match Tolerance (%)",
                "A transporter invoice within this % of the trips' freight (or the absolute tolerance, whichever is "
                        + "larger) is matched at once; above it the freight bill is disputed until a manager accepts.",
                1, null, false, ORG_ONLY);
        def("fleet.freightMatchToleranceAmount", "fleet", "number", "Freight Bill Match Tolerance (amount)",
                "Absolute amount a transporter invoice may differ from the trips' freight and still match.", 0, null,
                false, ORG_ONLY);
        def("fleet.tareReminderDays", "fleet", "number", "Stored Tare Reminder Lead (days)",
                "Days before a stored weighbridge tare expires that the daily reminder job warns about it.", 3, null,
                false, ORG_ONLY);

        // ---- Purchasing ----
        def("purchasing.editProductPriceFromPurchaseScreen", "purchasing", "bool",
                "Enable editing product price from purchase screen",
                "Allow the unit cost / price to be edited directly on the purchase (receive) screen.", false, null, false, ORG_ONLY);
        def("purchasing.enablePurchaseStatus", "purchasing", "bool", "Enable Purchase Status",
                "Track lifecycle status (draft / ordered / received / billed) on purchases.", false, null, false, ORG_ONLY);
        def("purchasing.enableLotBatchOnPurchase", "purchasing", "bool", "Enable lot / batch number on purchases",
                "Require or allow a lot / batch number when receiving purchased stock.", false, null, false, ORG_ONLY);
        def("purchasing.enablePurchaseOrder", "purchasing", "bool", "Enable Purchase Order",
                "Allow creating purchase orders that are received into stock.", false, null, false, ORG_ONLY);
        def("purchasing.enablePurchaseRequisition", "purchasing", "bool", "Enable Purchase Requisition",
                "Allow raising internal purchase requisitions before a purchase order.", false, null, false, ORG_ONLY);
        def("purchasing.enableReceiptReminder", "purchasing", "bool", "Receipt Reminder",
                "Enable reminders for expected receipt dates on purchases.", false, null, false, ORG_ONLY);
        def("purchasing.autoRemindReceiptToVendors", "purchasing", "bool",
                "Automatically remind the receipt date to your vendors",
                "Send automatic receipt-date reminders to vendors when enabled.", false, null, false, ORG_ONLY);
    }

    public static Definition get(String key) {
        return DEFINITIONS.get(key);
    }

    public static List<Definition> forGroup(String group) {
        List<Definition> out = new ArrayList<>();
        for (Definition d : DEFINITIONS.values()) {
            if (d.group().equals(group)) {
                out.add(d);
            }
        }
        return out;
    }

    /** Validate + normalise a raw value; throws {@link IllegalArgumentException} with the Nest message. */
    public static Object coerce(Definition def, Object raw) {
        return coerce(def, raw, false);
    }

    /**
     * Read a stored value: as {@link #coerce(Definition, Object)}, except that a deprecated enum value already stored
     * keeps its meaning (hardening R4).
     */
    public static Object coerceStored(Definition def, Object raw) {
        return coerce(def, raw, true);
    }

    /** The deprecation warning of an effective value, or null. */
    public static String deprecationWarning(Definition def, Object value) {
        return value instanceof String s ? def.deprecatedEnumValues().get(s) : null;
    }

    private static Object coerce(Definition def, Object raw, boolean stored) {
        switch (def.type()) {
            case "bool" -> {
                if (raw instanceof Boolean b) {
                    return b;
                }
                if ("true".equals(raw)) {
                    return true;
                }
                if ("false".equals(raw)) {
                    return false;
                }
                throw new IllegalArgumentException("Setting '" + def.key() + "' expects a boolean.");
            }
            case "number" -> {
                Object n = toNumber(raw);
                if (n == null) {
                    throw new IllegalArgumentException("Setting '" + def.key() + "' expects a number.");
                }
                return n;
            }
            case "enum" -> {
                String s = jsString(raw);
                if (def.enumValues() == null || !def.enumValues().contains(s)) {
                    throw new IllegalArgumentException("Setting '" + def.key() + "' must be one of: "
                            + String.join(", ", def.enumValues() == null ? List.of() : def.enumValues()) + ".");
                }
                String unavailable = def.unavailableEnumValues().get(s);
                if (unavailable != null) {
                    throw new IllegalArgumentException("Setting '" + def.key() + "' value '" + s
                            + "' is not available yet: " + unavailable);
                }
                String deprecatedValue = def.deprecatedEnumValues().get(s);
                if (deprecatedValue != null && !stored) {
                    throw new IllegalArgumentException("Setting '" + def.key() + "' value '" + s
                            + "' can no longer be selected: " + deprecatedValue);
                }
                return s;
            }
            case "string" -> {
                return jsString(raw);
            }
            default -> {
                return raw;
            }
        }
    }

    /** Assert a scope level is permitted for a key. */
    public static void assertScopeAllowed(Definition def, String scopeType) {
        if ("organization".equals(scopeType)) {
            return;
        }
        if (!def.cascades() || !def.scopeLevels().contains(scopeType)) {
            throw new IllegalArgumentException("Setting '" + def.key() + "' cannot be set at " + scopeType + " level.");
        }
    }

    /** JS {@code Number(raw)}, finite only; integral results stay integers. */
    private static Object toNumber(Object raw) {
        double d;
        if (raw instanceof Number n) {
            d = n.doubleValue();
        } else if (raw instanceof Boolean b) {
            d = b ? 1 : 0;
        } else if (raw == null) {
            d = 0;
        } else if (raw instanceof String s) {
            d = com.inventoryerp.kernel.common.JsNumbers.number(s);
        } else {
            return null;
        }
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            return null;
        }
        if (d == Math.rint(d) && Math.abs(d) < 9.007199254740992E15) {
            return (long) d;
        }
        return BigDecimal.valueOf(d).doubleValue();
    }

    /** JS {@code String(raw)}. */
    static String jsString(Object raw) {
        if (raw == null) {
            return "null";
        }
        if (raw instanceof Double d && d == Math.rint(d) && !d.isInfinite()) {
            return String.valueOf(d.longValue());
        }
        if (raw instanceof List<?> l) {
            List<String> parts = new ArrayList<>();
            for (Object o : l) {
                parts.add(o == null ? "" : jsString(o));
            }
            return String.join(",", parts);
        }
        if (raw instanceof Map<?, ?>) {
            return "[object Object]";
        }
        return String.valueOf(raw);
    }
}
