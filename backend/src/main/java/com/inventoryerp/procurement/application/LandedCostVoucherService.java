package com.inventoryerp.procurement.application;

import static com.inventoryerp.procurement.application.ProcurementSql.NOW;
import static com.inventoryerp.procurement.application.ProcurementSql.org;
import static com.inventoryerp.procurement.application.ProcurementSql.user;

import com.inventoryerp.accounting.application.AccountDeterminationService;
import com.inventoryerp.accounting.application.AccountingPolicyService;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.settings.SettingResolverService;
import com.inventoryerp.kernel.settings.SettingResolverService.SettingContext;
import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.CostingReversals;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.inventory.application.CostLineageService;
import com.inventoryerp.inventory.application.StockPostingService;
import com.inventoryerp.invoicing.application.DocumentBuilderService;
import com.inventoryerp.invoicing.application.VendorBillService;
import com.inventoryerp.inventory.application.StockPostingService.LandedLine;
import com.inventoryerp.kernel.approvals.ApprovalLimitService;
import com.inventoryerp.kernel.approvals.SegregationOfDutiesService;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Money;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.sequence.SequenceService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.costing.AllocationCalculator;
import com.inventoryerp.procurement.application.LandedCostLayers.Applied;
import com.inventoryerp.procurement.application.LandedCostLayers.Group;
import com.inventoryerp.procurement.domain.LandedCost;
import com.inventoryerp.procurement.domain.LandedCostAllocation;
import com.inventoryerp.procurement.domain.LandedCostCharge;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.EntityJson;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Landed cost voucher (ADR-S007 §2–3). One voucher covers one or more posted goods receipts — typically the partial
 * deliveries of an import {@code Shipment} — and any number of charge lines, each with its own cost component,
 * supplier and invoice reference, currency, recoverable tax, IAS 2 treatment, allocation basis
 * ({@code value | quantity | equal | weight | volume | manual}) and optional subset of receipt lines.
 *
 * <p>Workflow draft → submitted → approved → posted → reversed (or cancelled before posting); prepare, approve, post and
 * reverse are separate permissions. Posting, in one transaction: per capitalised charge the allocation over the
 * eligible receipt movements (exact, remainder on the last), the on-hand share raising the cost layer under the
 * product's costing method (AVCO average, FIFO / lot, serials) and the consumed share going to COGS; expensed charges to
 * their expense account with the cost centre; recoverable tax to input tax; each charge credited to its credit account
 * — by default the landed-cost clearing account, which the freight / customs vendor bill later clears, so nothing is
 * expensed twice. Reversal takes the capitalisation back out of whatever is still on hand and reverses the entry; the
 * part sold since moves from stock back to COGS.
 */
@Service
public class LandedCostVoucherService {

    /** One charge line. Amount and tax are in the charge currency; base = × exchangeRate. */
    public record ChargeInput(String costComponentId, String kind, String description, String supplierId,
            String supplierInvoiceRef, String invoiceDate, String currencyCode, BigDecimal exchangeRate,
            BigDecimal amount, BigDecimal taxAmount, String treatment, String allocationMethod, String expenseAccountId,
            String creditAccountId, String costCenterId, List<String> appliesToLineIds,
            Map<String, BigDecimal> manualAllocations, String billMode, String vendorBillId, String dueDate,
            String taxId, Boolean taxRecoverable, String duplicateOverrideId) {

        /** Without the duplicate override (LC-2). */
        public ChargeInput(String costComponentId, String kind, String description, String supplierId,
                String supplierInvoiceRef, String invoiceDate, String currencyCode, BigDecimal exchangeRate,
                BigDecimal amount, BigDecimal taxAmount, String treatment, String allocationMethod,
                String expenseAccountId, String creditAccountId, String costCenterId, List<String> appliesToLineIds,
                Map<String, BigDecimal> manualAllocations, String billMode, String vendorBillId, String dueDate,
                String taxId, Boolean taxRecoverable) {
            this(costComponentId, kind, description, supplierId, supplierInvoiceRef, invoiceDate, currencyCode,
                    exchangeRate, amount, taxAmount, treatment, allocationMethod, expenseAccountId, creditAccountId,
                    costCenterId, appliesToLineIds, manualAllocations, billMode, vendorBillId, dueDate, taxId,
                    taxRecoverable, null);
        }

        /** Without the tax recoverability fields (resolved from the tax, component or organisation default). */
        public ChargeInput(String costComponentId, String kind, String description, String supplierId,
                String supplierInvoiceRef, String invoiceDate, String currencyCode, BigDecimal exchangeRate,
                BigDecimal amount, BigDecimal taxAmount, String treatment, String allocationMethod,
                String expenseAccountId, String creditAccountId, String costCenterId, List<String> appliesToLineIds,
                Map<String, BigDecimal> manualAllocations, String billMode, String vendorBillId, String dueDate) {
            this(costComponentId, kind, description, supplierId, supplierInvoiceRef, invoiceDate, currencyCode,
                    exchangeRate, amount, taxAmount, treatment, allocationMethod, expenseAccountId, creditAccountId,
                    costCenterId, appliesToLineIds, manualAllocations, billMode, vendorBillId, dueDate, null, null,
                    null);
        }

        /** Without the supplier-bill fields (bill mode resolved from supplier / credit account). */
        public ChargeInput(String costComponentId, String kind, String description, String supplierId,
                String supplierInvoiceRef, String invoiceDate, String currencyCode, BigDecimal exchangeRate,
                BigDecimal amount, BigDecimal taxAmount, String treatment, String allocationMethod,
                String expenseAccountId, String creditAccountId, String costCenterId, List<String> appliesToLineIds,
                Map<String, BigDecimal> manualAllocations) {
            this(costComponentId, kind, description, supplierId, supplierInvoiceRef, invoiceDate, currencyCode,
                    exchangeRate, amount, taxAmount, treatment, allocationMethod, expenseAccountId, creditAccountId,
                    costCenterId, appliesToLineIds, manualAllocations, null, null, null);
        }
    }

    /** Voucher body; receipts default to the shipment's. */
    public record VoucherInput(String shipmentId, List<String> goodsReceiptIds, String date, String notes,
            String costCenterId, List<ChargeInput> charges) {}

    /** A receipt movement with its receipt line and basis drivers. */
    private record Unit(String grnId, String receiptNumber, String grnLineId, Group group, BigDecimal weight,
            BigDecimal volume, String uomId) {}

    /** One computed allocation row. */
    private record Alloc(String chargeId, Unit unit, String method, BigDecimal basis, BigDecimal share,
            BigDecimal allocated, BigDecimal rounding, Applied applied) {}

    private record Computation(List<Alloc> allocs, List<LandedLine> landed, List<Line> other, BigDecimal total,
            BigDecimal capitalized, BigDecimal expensed, BigDecimal tax) {}

    private static final int SIX = 6;

    private final JdbcClient jdbc;
    private final SequenceService seq;
    private final AuditService audit;
    private final StockPostingService stockPosting;
    private final PostingService posting;
    private final CostingReversals reversals;
    private final AccountDeterminationService determination;
    private final AccountResolverService accounts;
    private final LandedCostLayers layers;
    private final CostComponentService components;
    private final ShipmentService shipments;
    private final VendorBillService bills;
    private final TransactionTemplate tx;
    private final CostLineageService lineage;
    private final AccountingPolicyService policies;
    private final SettingResolverService settings;
    private final ApprovalLimitService limits;
    private final LandedCostCustomsService customs;
    private final LandedCostBillGuard billGuard;
    private final SegregationOfDutiesService sod;
    private final com.inventoryerp.accounting.application.CurrencyService currency;

    public LandedCostVoucherService(JdbcClient jdbc, SequenceService seq, AuditService audit,
            StockPostingService stockPosting, PostingService posting, AccountDeterminationService determination,
            AccountResolverService accounts, LandedCostLayers layers, CostComponentService components,
            ShipmentService shipments, VendorBillService bills, PlatformTransactionManager txm,
            CostLineageService lineage, AccountingPolicyService policies, SettingResolverService settings,
            ApprovalLimitService limits, LandedCostCustomsService customs, CostingReversals reversals,
            LandedCostBillGuard billGuard, SegregationOfDutiesService sod,
            com.inventoryerp.accounting.application.CurrencyService currency) {
        this.currency = currency;
        this.billGuard = billGuard;
        this.sod = sod;
        this.jdbc = jdbc;
        this.seq = seq;
        this.audit = audit;
        this.stockPosting = stockPosting;
        this.posting = posting;
        this.reversals = reversals;
        this.determination = determination;
        this.accounts = accounts;
        this.layers = layers;
        this.components = components;
        this.shipments = shipments;
        this.bills = bills;
        this.tx = new TransactionTemplate(txm);
        this.lineage = lineage;
        this.policies = policies;
        this.settings = settings;
        this.limits = limits;
        this.customs = customs;
    }

    private static BigDecimal dp6(BigDecimal v) {
        return v.setScale(SIX, RoundingMode.HALF_UP);
    }

    // ------------------------------------------------------------------ queries

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(String status, String shipmentId) {
        List<Object> params = new ArrayList<>(List.of(org()));
        StringBuilder where = new StringBuilder(" WHERE l.\"organizationId\" = ? AND l.\"voucherType\" IN ('voucher', 'credit')");
        if (status != null && !status.isEmpty()) {
            where.append(" AND l.status = ?");
            params.add(status);
        }
        if (shipmentId != null && !shipmentId.isEmpty()) {
            where.append(" AND l.\"shipmentId\" = ?");
            params.add(shipmentId);
        }
        return SqlRows.list(jdbc.sql("SELECT l.id, l.code, l.status, l.date, l.\"shipmentId\", s.code AS \"shipmentCode\","
                + " l.\"totalAmount\", l.\"capitalizedAmount\", l.\"expensedAmount\", l.\"taxAmount\", l.notes,"
                + " l.\"voucherType\", l.\"originalVoucherId\","
                + " l.\"createdAt\", (SELECT count(*) FROM \"LandedCostReceipt\" r WHERE r.\"landedCostId\" = l.id)"
                + " AS \"receiptCount\", (SELECT count(*) FROM \"LandedCostCharge\" c WHERE c.\"landedCostId\" = l.id)"
                + " AS \"chargeCount\" FROM \"LandedCost\" l LEFT JOIN \"Shipment\" s ON s.id = l.\"shipmentId\""
                + where + " ORDER BY l.\"createdAt\" DESC LIMIT 500").params(params));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(String id) {
        Map<String, Object> lc = SqlRows.one(LandedCost.class, jdbc.sql("SELECT * FROM \"LandedCost\" WHERE id = ?"
                + " AND \"organizationId\" = ? AND \"voucherType\" IN ('voucher', 'credit')").params(id, org()));
        if (lc == null) {
            throw ApiException.notFound("Landed cost voucher not found");
        }
        Map<String, Object> out = new LinkedHashMap<>(lc);
        if (lc.get("shipmentId") != null) {
            out.put("shipment", SqlRows.one(jdbc.sql("SELECT id, code, reference, status FROM \"Shipment\" WHERE id = ?")
                    .param(lc.get("shipmentId"))));
        }
        out.put("receipts", SqlRows.list(jdbc.sql("SELECT g.id, g.\"receiptNumber\", g.status::text AS status,"
                + " g.\"receivedAt\", p.name AS \"partnerName\" FROM \"LandedCostReceipt\" r"
                + " JOIN \"GoodsReceiptNote\" g ON g.id = r.\"goodsReceiptId\" LEFT JOIN \"Partner\" p ON p.id = g.\"partnerId\""
                + " WHERE r.\"landedCostId\" = ? ORDER BY g.\"receiptNumber\"").param(id)));
        List<Map<String, Object>> charges = SqlRows.list(LandedCostCharge.class, jdbc.sql("SELECT * FROM"
                + " \"LandedCostCharge\" WHERE \"landedCostId\" = ? ORDER BY \"lineNumber\", id").param(id));
        Map<String, String> names = new HashMap<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT c.id, cc.code AS component, p.name AS supplier FROM"
                + " \"LandedCostCharge\" c LEFT JOIN \"CostComponent\" cc ON cc.id = c.\"costComponentId\""
                + " LEFT JOIN \"Partner\" p ON p.id = c.\"supplierId\" WHERE c.\"landedCostId\" = ?").param(id))) {
            names.put(r.get("id") + ":c", (String) r.get("component"));
            names.put(r.get("id") + ":s", (String) r.get("supplier"));
        }
        Map<String, Map<String, Object>> billsById = new HashMap<>();
        for (Map<String, Object> b : SqlRows.list(jdbc.sql("SELECT DISTINCT d.id, d.\"documentNumber\","
                + " d.status::text AS status, d.\"totalAmount\", d.\"amountPaid\", d.\"amountResidual\","
                + " d.\"paymentStatus\"::text AS \"paymentStatus\", d.\"dueDate\" FROM \"LandedCostCharge\" c"
                + " JOIN \"Document\" d ON d.id = c.\"vendorBillId\" WHERE c.\"landedCostId\" = ?").param(id))) {
            billsById.put((String) b.get("id"), b);
        }
        Map<String, Map<String, Object>> suppliers = new LinkedHashMap<>();
        for (Map<String, Object> c : charges) {
            c.put("costComponentCode", names.get(c.get("id") + ":c"));
            c.put("supplierName", names.get(c.get("id") + ":s"));
            Map<String, Object> bill = billsById.get(c.get("vendorBillId"));
            c.put("vendorBill", bill);
            String key = c.get("supplierId") == null ? "" : (String) c.get("supplierId");
            Map<String, Object> sup = suppliers.computeIfAbsent(key, k -> Obj.of("supplierId", c.get("supplierId"),
                    "supplierName", c.get("supplierName"), "chargeCount", 0, "baseAmount", Money.ZERO, "taxAmount",
                    Money.ZERO, "invoices", new ArrayList<Map<String, Object>>()));
            BigDecimal rate = c.get("exchangeRate") == null ? BigDecimal.ONE : Money.dec(c.get("exchangeRate"));
            sup.put("chargeCount", (Integer) sup.get("chargeCount") + 1);
            sup.put("baseAmount", ((BigDecimal) sup.get("baseAmount")).add(Money.dec(c.get("baseAmount"))));
            sup.put("taxAmount", ((BigDecimal) sup.get("taxAmount")).add(dp6(Money.dec(c.get("taxAmount")).multiply(rate))));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> invoices = (List<Map<String, Object>>) sup.get("invoices");
            Object ref = c.get("supplierInvoiceRef");
            if (ref != null && invoices.stream().noneMatch(i -> ref.equals(i.get("supplierInvoiceRef")))) {
                Map<String, Object> inv = new LinkedHashMap<>();
                inv.put("supplierInvoiceRef", ref);
                inv.put("billMode", c.get("billMode"));
                inv.put("vendorBill", bill);
                invoices.add(inv);
            }
        }
        suppliers.values().forEach(sup -> {
            sup.put("baseAmount", JsNumbers.dec((BigDecimal) sup.get("baseAmount")));
            sup.put("taxAmount", JsNumbers.dec((BigDecimal) sup.get("taxAmount")));
        });
        out.put("charges", charges);
        out.put("suppliers", new ArrayList<>(suppliers.values()));
        List<Map<String, Object>> allocs = SqlRows.list(LandedCostAllocation.class, jdbc.sql("SELECT * FROM"
                + " \"LandedCostAllocation\" WHERE \"landedCostId\" = ? ORDER BY \"chargeId\", id").param(id));
        Map<String, String> productNames = new HashMap<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT DISTINCT p.id, p.name FROM \"LandedCostAllocation\" a"
                + " JOIN \"Product\" p ON p.id = a.\"productId\" WHERE a.\"landedCostId\" = ?").param(id))) {
            productNames.put((String) r.get("id"), (String) r.get("name"));
        }
        allocs.forEach(a -> a.put("productName", productNames.get(a.get("productId"))));
        addReceiptValues(id, allocs);
        out.put("allocations", allocs);
        return out;
    }

    /**
     * Stored allocation rows keep no goods value, so a posted voucher's "landed cost per product" had nothing to add
     * the charges to. Read it back the way the preview computes it ({@link #units}): the receipt's stock-ledger value
     * for the row's product, location, lot and (when the receipt line has one) variant. Rows with no receipt keep
     * {@code null}, as before.
     */
    private void addReceiptValues(String voucherId, List<Map<String, Object>> allocs) {
        Map<String, BigDecimal> values = new HashMap<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT a.id, SUM(l.\"totalValue\") AS value"
                + " FROM \"LandedCostAllocation\" a"
                + " LEFT JOIN \"GoodsReceiptLine\" gl ON gl.id = a.\"goodsReceiptLineId\""
                + " JOIN \"InventoryLedger\" l ON l.\"organizationId\" = a.\"organizationId\""
                + " AND l.\"referenceType\" = 'goods_receipt' AND l.\"referenceId\" = a.\"goodsReceiptId\""
                + " AND l.\"quantityChange\" > 0 AND l.\"productId\" = a.\"productId\""
                + " AND l.\"locationId\" = a.\"locationId\" AND l.\"batchId\" IS NOT DISTINCT FROM a.\"batchId\""
                + " AND (gl.\"variantId\" IS NULL OR l.\"variantId\" = gl.\"variantId\")"
                + " WHERE a.\"landedCostId\" = ? AND a.\"organizationId\" = ? GROUP BY a.id").params(voucherId, org()))) {
            values.put((String) r.get("id"), Money.dec(r.get("value")));
        }
        for (Map<String, Object> a : allocs) {
            BigDecimal value = values.get(a.get("id"));
            if (value == null) {
                continue;
            }
            BigDecimal qty = a.get("receivedQty") == null ? Money.ZERO : Money.dec(a.get("receivedQty"));
            a.put("originalValue", JsNumbers.dec(value));
            a.put("originalUnitCost", JsNumbers.dec(dp6(qty.signum() == 0 ? Money.ZERO : Money.div(value, qty))));
        }
    }

    /**
     * Allocation as posting would compute it now, without writing anything. LC-5: also the journal it would post, the
     * disposition per target, a {@code previewHash} (inputs + disposition; the page marks a preview stale when it
     * changes) with {@code computedAt}, and warnings (parked lineage shares, inventory moved since approval).
     */
    @Transactional
    public Map<String, Object> preview(String id) {
        Map<String, Object> lc = get(id);
        Computation c = compute(lc, false, true);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Alloc a : c.allocs()) {
            Unit u = a.unit();
            BigDecimal qty = u.group().qty()[0];
            BigDecimal unitCost = qty.signum() == 0 ? Money.ZERO : Money.div(u.group().value()[0], qty);
            rows.add(Obj.of("chargeId", a.chargeId(), "goodsReceiptId", u.grnId(), "receiptNumber", u.receiptNumber(),
                    "goodsReceiptLineId", u.grnLineId(), "productId", u.group().productId(), "productName",
                    u.group().product().get("name"), "locationId", u.group().locationId(), "batchId",
                    u.group().batchId(), "receivedQty", JsNumbers.dec(qty), "originalValue",
                    JsNumbers.dec(u.group().value()[0]), "originalUnitCost", JsNumbers.dec(dp6(unitCost)),
                    "basisMethod", a.method(), "basisValue", JsNumbers.dec(a.basis()), "sharePct",
                    JsNumbers.dec(a.share().multiply(BigDecimal.valueOf(100)).setScale(4, RoundingMode.HALF_UP)),
                    "allocatedAmount", JsNumbers.dec(a.allocated()), "roundingAmount", JsNumbers.dec(a.rounding()),
                    "onHandQty", JsNumbers.dec(a.applied().onHand()), "capitalizedAmount",
                    JsNumbers.dec(a.applied().capitalized()), "expensedAmount",
                    JsNumbers.dec(a.allocated().subtract(a.applied().capitalized())), "landedUnitCost",
                    JsNumbers.dec(dp6(qty.signum() == 0 ? Money.ZERO
                            : Money.div(u.group().value()[0].add(a.allocated()), qty))),
                    "unitCostBefore", JsNumbers.dec(a.applied().unitBefore()), "unitCostAfter",
                    JsNumbers.dec(a.applied().unitAfter())));
        }
        Map<String, BigDecimal> disposition = disposition(c);
        List<Map<String, Object>> journal = new ArrayList<>();
        Map<String, Map<String, Object>> accountRows = new HashMap<>();
        for (Line l : stockPosting.landedVoucherLines(c.landed(), (String) lc.get("costCenterId"), c.other(),
                "Landed cost " + lc.get("code"))) {
            Map<String, Object> acc = accountRows.computeIfAbsent(l.accountId(), k -> SqlRows.one(jdbc.sql(
                    "SELECT code, name FROM \"Account\" WHERE id = ?").param(k)));
            journal.add(Obj.of("accountId", l.accountId(), "accountCode", acc == null ? null : acc.get("code"),
                    "accountName", acc == null ? null : acc.get("name"), "debit", l.debit(), "credit", l.credit(),
                    "description", l.description()));
        }
        List<String> warnings = new ArrayList<>();
        BigDecimal parked = disposition.entrySet().stream().filter(e -> e.getKey().startsWith("parked:"))
                .map(Map.Entry::getValue).reduce(Money.ZERO, BigDecimal::add);
        if (parked.signum() != 0) {
            warnings.add("Part of the charge (" + JsNumbers.dec(parked) + ") cannot follow its goods (transfer still in"
                    + " transit, unpaired, or a lineage defect) and will be parked in 1396");
        }
        @SuppressWarnings("unchecked")
        List<String> receiptIds = ((List<Map<String, Object>>) lc.get("receipts")).stream()
                .map(r -> (String) r.get("id")).toList();
        warnings.addAll(customs.incotermWarnings(receiptIds, chargesOf(lc)));
        Map<String, BigDecimal> approved = approvedDisposition(id);
        if (approved != null && !approved.equals(disposition)) {
            warnings.add("Inventory moved since approval: " + difference(approved, disposition).keySet().size()
                    + " target(s) changed");
        }
        String driver = driverHash(lc);
        String previewHash;
        try {
            previewHash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest((driver + EntityJson.toJson(disposition)).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        return Obj.of("voucher", lc, "allocations", rows, "totalAmount", JsNumbers.dec(c.total()),
                "capitalizedAmount", JsNumbers.dec(c.capitalized()), "expensedAmount", JsNumbers.dec(c.expensed()),
                "taxAmount", JsNumbers.dec(c.tax()), "journal", journal, "disposition", disposition, "previewHash",
                previewHash, "inputsHash", driver, "computedAt", Instant.now().toString(), "warnings", warnings);
    }

    // ------------------------------------------------------------------ commands

    /** Create a draft voucher. */
    public Map<String, Object> create(VoucherInput in) {
        if (!settings.resolveBool("costing.landedCost.enabled", SettingContext.EMPTY)) {
            throw ApiException.badRequest("Landed costs are switched off in Costing & Valuation settings");
        }
        String id = UUID.randomUUID().toString();
        tx.executeWithoutResult(st -> {
            List<String> receipts = receipts(in);
            String code = seq.next("landed_cost", "LC-", 5);
            jdbc.sql("INSERT INTO \"LandedCost\" (id, \"organizationId\", code, \"goodsReceiptId\", \"voucherType\","
                            + " \"shipmentId\", \"costCenterId\", date, notes, \"createdBy\", \"createdAt\", \"updatedAt\")"
                            + " VALUES (?, ?, ?, ?, 'voucher', ?, ?, " + (in.date() != null ? "?" : NOW) + ", ?, ?, "
                            + NOW + ", " + NOW + ")")
                    .params(params(id, org(), code, receipts.getFirst(), blank(in.shipmentId()), blank(in.costCenterId()),
                            in.date() != null ? SqlRows.ts(ProcurementSql.date(in.date())) : SKIP, in.notes(), user()))
                    .update();
            writeReceipts(id, receipts);
            writeCharges(id, in.charges(), receipts);
        });
        return get(id);
    }

    /** Replace a draft's header, receipts and charges. */
    public Map<String, Object> update(String id, VoucherInput in) {
        tx.executeWithoutResult(st -> {
            Map<String, Object> lc = lock(id);
            if (!"draft".equals(lc.get("status"))) {
                throw ApiException.badRequest("Only a draft landed cost voucher can be edited");
            }
            if ("credit".equals(lc.get("voucherType"))) {
                throw ApiException.badRequest("A credit voucher cannot be edited; cancel it and credit the voucher again");
            }
            List<String> receipts = receipts(in);
            jdbc.sql("UPDATE \"LandedCost\" SET \"goodsReceiptId\" = ?, \"shipmentId\" = ?, \"costCenterId\" = ?,"
                            + " date = COALESCE(?, date), notes = ?, \"updatedBy\" = ?, \"updatedAt\" = " + NOW
                            + " WHERE id = ?")
                    .params(receipts.getFirst(), blank(in.shipmentId()), blank(in.costCenterId()),
                            in.date() != null ? SqlRows.ts(ProcurementSql.date(in.date())) : null, in.notes(), user(), id)
                    .update();
            jdbc.sql("DELETE FROM \"LandedCostReceipt\" WHERE \"landedCostId\" = ?").param(id).update();
            releaseInvoiceRefs(id);
            // h-05 F14: customs calculations follow their charge across the rewrite (or are unlinked), audited.
            List<Map<String, Object>> customsLinks = customs.linksOf(id);
            jdbc.sql("DELETE FROM \"LandedCostCharge\" WHERE \"landedCostId\" = ?").param(id).update();
            writeReceipts(id, receipts);
            writeCharges(id, in.charges(), receipts);
            customs.relink(id, (String) lc.get("code"), customsLinks);
        });
        return get(id);
    }

    public Map<String, Object> submit(String id) {
        return tx.execute(st -> {
            assertOriginalPosted(id, "submitted");
            return transition(id, List.of("draft"), "submitted", "\"submittedAt\" = " + NOW + ", \"submittedBy\" = ?",
                    "Only a draft landed cost voucher can be submitted");
        });
    }

    /**
     * Readiness gap h-05 F5: a credit voucher moves on only while its original voucher is posted. The original is locked
     * (shared) before the credit, the order its reversal locks them in (the reversal cancels draft credits and refuses
     * the rest), so the two cannot both go through. Nothing to check for an ordinary voucher.
     */
    private void assertOriginalPosted(String id, String verb) {
        Map<String, Object> credit = SqlRows.one(jdbc.sql("SELECT code, \"originalVoucherId\" FROM \"LandedCost\" WHERE"
                + " id = ? AND \"organizationId\" = ? AND \"voucherType\" = 'credit'").params(id, org()));
        if (credit == null || credit.get("originalVoucherId") == null) {
            return;
        }
        Map<String, Object> original = SqlRows.one(jdbc.sql("SELECT code, status FROM \"LandedCost\" WHERE id = ? AND"
                + " \"organizationId\" = ? FOR SHARE").params(credit.get("originalVoucherId"), org()));
        if (original == null || !"posted".equals(original.get("status"))) {
            throw ApiException.badRequest("Credit voucher " + credit.get("code") + " cannot be " + verb + " while its"
                    + " original voucher " + (original == null ? "is missing" : original.get("code") + " is "
                    + original.get("status")) + "; cancel the credit voucher");
        }
    }

    /**
     * Readiness gap h-05 F4 (pair {@code landed_cost_approval}, enforced once switched on): whoever created, last edited
     * or submitted the voucher cannot approve it. A {@code generate} charge's supplier bill is posted without an
     * approval of its own, so the voucher's approval is that bill's approval: the {@code supplier_bill_approval} pair
     * applies to it too.
     */
    private void assertSeparated(String id) {
        Map<String, Object> v = SqlRows.one(jdbc.sql("SELECT \"createdBy\", \"updatedBy\", \"submittedBy\" FROM"
                + " \"LandedCost\" WHERE id = ? AND \"organizationId\" = ?").params(id, org()));
        List<String> makers = java.util.Arrays.asList((String) v.get("createdBy"), (String) v.get("updatedBy"),
                (String) v.get("submittedBy"));
        sod.assertSeparated(SegregationOfDutiesService.LANDED_COST_APPROVAL, "LandedCost", id, makers);
        if (jdbc.sql("SELECT count(*) FROM \"LandedCostCharge\" WHERE \"landedCostId\" = ? AND \"billMode\" = 'generate'")
                .param(id).query(Long.class).single() > 0) {
            sod.assertSeparated(SegregationOfDutiesService.SUPPLIER_BILL_APPROVAL, "LandedCost", id, makers);
        }
    }

    /**
     * Approve (LC-2, ADR-S053): only a submitted voucher unless {@code costing.landedCost.allowDirectApproval}; the
     * approver's limit for {@code landed_cost_voucher} applies to the voucher total; the hash of every money driver
     * and the disposition per target are frozen for the check at posting.
     */
    public Map<String, Object> approve(String id) {
        tx.executeWithoutResult(st -> {
            assertOriginalPosted(id, "approved");
            Map<String, Object> locked = lock(id);
            boolean direct = settings.resolveBool("costing.landedCost.allowDirectApproval", SettingContext.EMPTY);
            List<String> from = direct ? List.of("draft", "submitted") : List.of("submitted");
            if (!from.contains((String) locked.get("status"))) {
                throw ApiException.badRequest(direct ? "Only a draft or submitted landed cost voucher can be approved"
                        : "Only a submitted landed cost voucher can be approved; submit it first");
            }
            assertSeparated(id);
            Map<String, Object> lc = get(id);
            Computation c = compute(lc, false);
            limits.assertWithin("landed_cost_voucher", c.total().abs().doubleValue(), null, null, user(),
                    TenantContext.permissions());
            Map<String, BigDecimal> disposition = disposition(c);
            jdbc.sql("UPDATE \"LandedCost\" SET status = 'approved', \"approvedAt\" = " + NOW + ", \"approvedBy\" = ?,"
                            + " \"approvedHash\" = ?, \"approvedDisposition\" = ?::jsonb, \"updatedAt\" = " + NOW
                            + " WHERE id = ?")
                    .params(user(), driverHash(lc), EntityJson.toJson(disposition), id).update();
            audit.recordInTx(AuditInput.of("LandedCost", id, "update", null, Obj.of("kind",
                    "landed_cost_voucher_approved", "total", JsNumbers.dec(c.total()), "disposition", disposition)));
        });
        return get(id);
    }

    /** Back to draft (LC-2): an approved or submitted voucher is reopened and its approval cleared. */
    public Map<String, Object> reopen(String id) {
        Map<String, Object> out = transition(id, List.of("submitted", "approved"), "draft", "\"approvedAt\" = NULL,"
                + " \"approvedBy\" = NULL, \"approvedHash\" = NULL, \"approvedDisposition\" = NULL, \"submittedAt\" = NULL,"
                + " \"submittedBy\" = NULL, \"updatedBy\" = ?", "Only a submitted or approved landed cost voucher can be"
                + " reopened");
        return out;
    }

    public Map<String, Object> cancel(String id) {
        Map<String, Object> out = transition(id, List.of("draft", "submitted", "approved"), "cancelled",
                "\"updatedBy\" = ?", "Only an unposted landed cost voucher can be cancelled");
        markDead(id);
        return out;
    }

    /** A cancelled or reversed voucher no longer holds its supplier invoices (LC-2 duplicate registry). */
    private void markDead(String id) {
        jdbc.sql("UPDATE \"LandedCostInvoiceRef\" SET live = FALSE WHERE \"landedCostId\" = ?").param(id).update();
        jdbc.sql("UPDATE \"LandedCostCharge\" SET live = FALSE WHERE \"landedCostId\" = ?").param(id).update();
    }

    private Map<String, Object> transition(String id, List<String> from, String to, String set, String error) {
        int n = jdbc.sql("UPDATE \"LandedCost\" SET status = ?, " + set + ", \"updatedAt\" = " + NOW + " WHERE id = ?"
                        + " AND \"organizationId\" = ? AND \"voucherType\" IN ('voucher', 'credit') AND status = ANY(?::text[])")
                .params(to, user(), id, org(), from.toArray(String[]::new)).update();
        if (n == 0) {
            get(id);
            throw ApiException.badRequest(error);
        }
        audit.record(AuditInput.of("LandedCost", id, "update", null, Obj.of("kind", "landed_cost_voucher_" + to)));
        return get(id);
    }

    /**
     * Allocate and post an approved voucher (one transaction). Readiness gaps h-05: a credit voucher's original is
     * locked first and must still be posted (F5); the receipts are locked (shared) before the voucher is claimed, the
     * order a receipt reversal takes them in, so a reversal and a post cannot both commit (F6); linked bills are
     * re-checked (F3); every pool the posting re-costs is locked once, in the engine's order, before the split is
     * computed (F13).
     */
    public Map<String, Object> post(String id) {
        tx.executeWithoutResult(st -> {
            assertOriginalPosted(id, "posted");
            lockReceipts(id);
            int claim = jdbc.sql("UPDATE \"LandedCost\" SET status = 'posted', \"postedAt\" = " + NOW + ","
                    + " \"postedById\" = ?, \"updatedAt\" = " + NOW + " WHERE id = ? AND \"organizationId\" = ?"
                    + " AND \"voucherType\" IN ('voucher', 'credit') AND status = 'approved'").params(user(), id, org()).update();
            if (claim == 0) {
                Map<String, Object> lc = get(id);
                throw "posted".equals(lc.get("status"))
                        ? ApiException.conflict("Landed cost voucher is already posted")
                        : ApiException.badRequest("Only an approved landed cost voucher can be posted (status "
                                + lc.get("status") + ")");
            }
            Map<String, Object> lc = get(id);
            for (Map<String, Object> ch : chargesOf(lc)) {
                if (Money.dec(ch.get("taxAmount")).signum() > 0 && ch.get("taxRecoverable") == null) {
                    throw ApiException.badRequest("Charge " + label(ch) + ": tax recoverability is unreviewed");
                }
            }
            assertLinkedBills(id, true);
            Map<String, BigDecimal> approved = approvedDisposition(id);
            String approvedHash = jdbc.sql("SELECT \"approvedHash\" FROM \"LandedCost\" WHERE id = ?").param(id)
                    .query(String.class).optional().orElse(null);
            if (approvedHash != null && !approvedHash.equals(driverHash(lc))) {
                throw ApiException.badRequest("Voucher changed since approval; reopen and re-approve");
            }
            layers.lockPools(pools(lc));
            Map<String, BigDecimal> now = approvedHash == null ? null : disposition(compute(lc, false));
            if (approved != null && now != null) {
                assertWithinTolerance(approved, now);
            }
            Computation c = compute(lc, true);
            for (Alloc a : c.allocs()) {
                Unit u = a.unit();
                jdbc.sql("INSERT INTO \"LandedCostAllocation\" (id, \"organizationId\", \"landedCostId\","
                                + " \"goodsReceiptLineId\", \"productId\", \"locationId\", \"batchId\", \"receivedQty\","
                                + " \"onHandQty\", \"basisValue\", \"allocatedAmount\", \"capitalizedAmount\","
                                + " \"expensedAmount\", \"unitCostBefore\", \"unitCostAfter\", \"chargeId\", \"goodsReceiptId\","
                                + " \"basisMethod\", \"sharePct\", \"roundingAmount\", disposition, \"weightUsed\","
                                + " \"volumeUsed\", \"uomId\") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
                                + " ?, ?::jsonb, ?, ?, ?)")
                        .params(UUID.randomUUID().toString(), org(), id, u.grnLineId() == null ? "" : u.grnLineId(),
                                u.group().productId(), u.group().locationId(), u.group().batchId(), u.group().qty()[0],
                                a.applied().onHand(), a.basis(), a.allocated(), a.applied().capitalized(),
                                a.allocated().subtract(a.applied().capitalized()), a.applied().unitBefore(),
                                a.applied().unitAfter(), a.chargeId(), u.grnId(), a.method(),
                                a.share().setScale(10, RoundingMode.HALF_UP), a.rounding(),
                                EntityJson.toJson(a.applied().disposition()), u.weight(), u.volume(), u.uomId())
                        .update();
            }
            Instant date = (Instant) lc.get("date");
            String description = "Landed cost " + lc.get("code") + (lc.get("shipment") instanceof Map<?, ?> s
                    ? " · shipment " + s.get("code") : "");
            Map<String, Object> je = stockPosting.postLandedVoucher(c.landed(), (String) lc.get("costCenterId"),
                    c.other(), date, (String) lc.get("code"), description);
            Map<String, BigDecimal> posted = disposition(c);
            jdbc.sql("UPDATE \"LandedCost\" SET \"totalAmount\" = ?, \"capitalizedAmount\" = ?, \"expensedAmount\" = ?,"
                            + " \"taxAmount\" = ?, \"journalEntryId\" = ?, \"postedDisposition\" = ?::jsonb, \"updatedAt\" = "
                            + NOW + " WHERE id = ?")
                    .params(c.total(), c.capitalized(), c.expensed(), c.tax(), je == null ? null : je.get("id"),
                            EntityJson.toJson(posted), id)
                    .update();
            if (approved != null) {
                audit.recordInTx(AuditInput.of("LandedCost", id, "update", null, Obj.of("kind",
                        "landed_cost_voucher_disposition", "approved", approved, "posted", posted, "difference",
                        difference(approved, posted))));
            }
            raiseSupplierBills(lc, date);
            audit.recordInTx(AuditInput.of("LandedCost", id, "update", null, Obj.of("kind", "landed_cost_voucher_posted",
                    "code", lc.get("code"), "total", JsNumbers.dec(c.total()), "capitalized",
                    JsNumbers.dec(c.capitalized()), "expensed", JsNumbers.dec(c.expensed()), "tax",
                    JsNumbers.dec(c.tax()))));
        });
        return get(id);
    }

    /** Reverse a posted voucher: take the capitalisation back out of stock, reverse the entry, reclass the rest. */
    public Map<String, Object> reverse(String id) {
        tx.executeWithoutResult(st -> {
            Map<String, Object> lc = lock(id);
            if (!"posted".equals(lc.get("status"))) {
                throw ApiException.badRequest("Only a posted landed cost voucher can be reversed");
            }
            String credit = jdbc.sql("SELECT code FROM \"LandedCost\" WHERE \"originalVoucherId\" = ? AND status IN"
                    + " ('submitted', 'approved', 'posted') LIMIT 1").param(id).query(String.class).optional().orElse(null);
            if (credit != null) {
                throw ApiException.badRequest("Credit voucher " + credit + " references this voucher; reverse or cancel"
                        + " it first");
            }
            cancelDraftCredits(lc);
            reverseLocked(lc, "landed_cost_voucher");
        });
        return get(id);
    }

    /**
     * h-05 F5: draft credit vouchers of a voucher being reversed are cancelled with it (audited) — there is nothing left
     * for them to credit. The caller holds the original's row lock, which every credit transition takes first.
     */
    private void cancelDraftCredits(Map<String, Object> original) {
        for (Map<String, Object> d : SqlRows.list(jdbc.sql("SELECT id, code FROM \"LandedCost\" WHERE"
                + " \"originalVoucherId\" = ? AND \"organizationId\" = ? AND status = 'draft' ORDER BY id FOR UPDATE")
                .params(original.get("id"), org()))) {
            String creditId = (String) d.get("id");
            jdbc.sql("UPDATE \"LandedCost\" SET status = 'cancelled', \"updatedBy\" = ?, \"updatedAt\" = " + NOW
                    + " WHERE id = ?").params(user(), creditId).update();
            markDead(creditId);
            audit.recordInTx(AuditInput.of("LandedCost", creditId, "update", null, Obj.of("kind",
                    "landed_cost_voucher_cancelled", "reason", "original voucher " + original.get("code") + " reversed")));
        }
    }

    /**
     * Reverse a posted legacy (per-receipt) landed cost through the same engine as a voucher (Cost Management CM-6,
     * ADR-S036): capitalisation taken back out of stock, entry reversed, the share sold since reclassed to COGS.
     */
    public void reverseReceipt(String id) {
        reverseReceipt(id, null);
    }

    /**
     * As {@link #reverseReceipt(String)}, with the reason the user gave (readiness gap h-06 F13: the GRN screen reverses
     * a posted landed cost); the reason is kept in the audit trail.
     */
    public void reverseReceipt(String id, String reason) {
        tx.executeWithoutResult(st -> {
            Map<String, Object> lc = SqlRows.one(jdbc.sql("SELECT id, code, status, \"journalEntryId\","
                    + " \"costCenterId\", \"goodsReceiptId\" FROM \"LandedCost\" WHERE id = ? AND \"organizationId\" = ?"
                    + " AND coalesce(\"voucherType\", 'receipt') = 'receipt' FOR UPDATE").params(id, org()));
            if (lc == null) {
                throw ApiException.notFound("Landed cost not found");
            }
            if (!"posted".equals(lc.get("status"))) {
                throw ApiException.badRequest("Only a posted landed cost can be reversed");
            }
            reverseLocked(lc, "landed_cost");
            if (reason != null && !reason.isBlank()) {
                audit.recordInTx(AuditInput.of("LandedCost", id, "update", null, Obj.of("kind",
                        "landed_cost_reversal_reason", "code", lc.get("code"), "reason", reason.trim())));
            }
        });
    }

    private void reverseLocked(Map<String, Object> lc, String sourceType) {
            String id = (String) lc.get("id");
            List<Map<String, Object>> generated = SqlRows.list(jdbc.sql("SELECT DISTINCT d.id, d.\"documentNumber\","
                    + " d.status::text AS status, d.\"amountPaid\" FROM \"LandedCostCharge\" c JOIN \"Document\" d"
                    + " ON d.id = c.\"vendorBillId\" WHERE c.\"landedCostId\" = ? AND c.\"billMode\" = 'generate'")
                    .param(id));
            for (Map<String, Object> b : generated) {
                // Any non-cancelled bill with money against it (a fully paid bill is no longer 'posted').
                if (!"cancelled".equals(b.get("status")) && Money.dec(b.get("amountPaid")).signum() > 0) {
                    throw ApiException.badRequest("Supplier bill " + b.get("documentNumber") + " has payments; reverse"
                            + " them before reversing landed cost " + lc.get("code"));
                }
            }
            for (Map<String, Object> b : generated) {
                if ("posted".equals(b.get("status"))) {
                    bills.cancel((String) b.get("id"));
                }
            }
            List<Map<String, Object>> allocations = SqlRows.list(jdbc.sql("SELECT * FROM \"LandedCostAllocation\""
                    + " WHERE \"landedCostId\" = ? ORDER BY id").param(id));
            if (allocations.stream().anyMatch(a -> a.get("disposition") != null)) {
                reverseLineage(lc, sourceType, allocations);
                return;
            }
            // h-05 F13: every quant this reversal touches, locked once in the engine's global order.
            layers.lockAllocations(allocations, (String) lc.get("goodsReceiptId"));
            Map<String, BigDecimal> unabsorbed = new LinkedHashMap<>();
            List<Object[]> valueRows = new ArrayList<>();
            for (Map<String, Object> a : allocations) {
                Map<String, Object> product = SqlRows.one(jdbc.sql("SELECT id, \"costingMethod\"::text AS"
                        + " \"costingMethod\", \"serialTracking\" FROM \"Product\" WHERE id = ?").param(a.get("productId")));
                BigDecimal cap = Money.dec(a.get("capitalizedAmount"));
                String grnId = a.get("goodsReceiptId") != null ? (String) a.get("goodsReceiptId")
                        : (String) lc.get("goodsReceiptId");
                BigDecimal removed = layers.remove(a, product, grnId,
                        new LandedCostLayers.Source(sourceType, (String) lc.get("code")));
                jdbc.sql("UPDATE \"LandedCostAllocation\" SET \"reversedAmount\" = ? WHERE id = ?")
                        .params(removed, a.get("id")).update();
                if (cap.subtract(removed).signum() > 0) {
                    unabsorbed.merge((String) a.get("productId"), cap.subtract(removed), BigDecimal::add);
                }
                valueRows.add(new Object[] {a, product, cap, removed});
            }
            Instant now = Instant.now();
            String reversalId = null;
            if (lc.get("journalEntryId") != null) {
                Map<String, Object> rev = reversals.reverseAt((String) lc.get("journalEntryId"), now,
                        "Reversal of landed cost " + lc.get("code"));
                reversalId = (String) rev.get("id");
            }
            // CM-1: the stock ledger follows the GL — the reversal takes the capitalisation out (source "reversal"),
            // the reclass puts back the part sold since (it stays in cost of sales).
            for (Object[] v : valueRows) {
                @SuppressWarnings("unchecked")
                Map<String, Object> a = (Map<String, Object>) v[0];
                @SuppressWarnings("unchecked")
                Map<String, Object> product = (Map<String, Object>) v[1];
                BigDecimal cap = (BigDecimal) v[2];
                BigDecimal removed = (BigDecimal) v[3];
                String component = "STANDARD".equals(product.get("costingMethod")) ? "price_difference" : null;
                if (reversalId != null) {
                    lineage.recordValueOnly((String) a.get("productId"), (String) a.get("variantId"),
                            (String) a.get("locationId"), (String) a.get("batchId"), cap.negate(), "reversal",
                            (String) lc.get("journalEntryId"), component, "Landed cost " + lc.get("code") + " reversed");
                }
                lineage.recordValueOnly((String) a.get("productId"), (String) a.get("variantId"),
                        (String) a.get("locationId"), (String) a.get("batchId"), cap.subtract(removed),
                        "landed_cost_voucher_reversal", (String) lc.get("code"), component,
                        "Landed cost " + lc.get("code") + " reversed · share sold since back to COGS");
            }
            stockPosting.postLandedReclass(unabsorbed, (String) lc.get("costCenterId"), now, (String) lc.get("code"),
                    "Landed cost " + lc.get("code") + " reversed · share sold since back to COGS");
            jdbc.sql("UPDATE \"LandedCost\" SET status = 'reversed', \"reversedAt\" = " + NOW + ", \"reversedBy\" = ?,"
                    + " \"reversalJournalEntryId\" = ?, \"updatedAt\" = " + NOW + " WHERE id = ?")
                    .params(user(), reversalId, id).update();
            audit.recordInTx(AuditInput.of("LandedCost", id, "update", null, Obj.of("kind",
                    sourceType + "_reversed", "code", lc.get("code"))));
            markDead(id);
    }

    /**
     * LC-1 reversal (ADR-S053): the journal is reversed exactly, the stock side unwinds what is still on hand in each
     * pool the goods reached (followed through later transfers), and the part consumed since is reclassed from stock
     * (or the adjunct) to where the consumption put it — COGS, WIP or the returns account.
     */
    private void reverseLineage(Map<String, Object> lc, String sourceType, List<Map<String, Object>> allocations) {
        String id = (String) lc.get("id");
        String code = (String) lc.get("code");
        Instant now = Instant.now();
        String original = (String) lc.get("journalEntryId");
        Map<String, Map<String, BigDecimal>> unwound = layers.reverseLineage(sourceType, code, original, allocations);
        String reversalId = null;
        if (original != null) {
            reversalId = (String) reversals.reverseAt(original, now, "Reversal of landed cost " + code).get("id");
        }
        List<Line> reclass = new ArrayList<>();
        String cc = (String) lc.get("costCenterId");
        String text = "Landed cost " + code + " reversed · consumed since stays consumed";
        unwound.forEach((product, targets) -> targets.forEach((target, amount) -> {
            if (amount.signum() == 0) {
                return;
            }
            String account = stockPosting.landedAccount(product, amount.abs());
            String other;
            boolean wip;
            if (target.startsWith(LandedCostLayers.ACCOUNT)) {
                // h-05 F7: a released adjunct names where its release went (target and account: WIP, scrap, COGS).
                String[] released = target.substring(LandedCostLayers.ACCOUNT.length()).split(":", 2);
                wip = "wip".equals(released[0]);
                other = released[1];
            } else {
                wip = "wip".equals(target);
                other = switch (target) {
                    case "wip" -> determination.mapped("wip");
                    case "return" -> returnsAccount();
                    default -> determination.mapped("cogs");
                };
            }
            reclass.add(StockPostingService.stampLine(signedLine(account, amount, text, null), product, null));
            reclass.add(signedLine(other, amount.negate(), text, wip ? null : cc));
        }));
        if (!reclass.isEmpty()) {
            posting.post(PostingRequest.of("INV", now, text, "landed_cost_voucher_reversal", code,
                    "inventory:landed_cost_reclass:" + org() + ":" + code, reclass));
        }
        for (Map<String, Object> a : allocations) {
            if (a.get("reversedAmount") == null || Money.dec(a.get("reversedAmount")).signum() == 0) {
                jdbc.sql("UPDATE \"LandedCostAllocation\" SET \"reversedAmount\" = \"capitalizedAmount\" WHERE id = ?"
                        + " AND \"reversedAmount\" IS NULL").param(a.get("id")).update();
            }
        }
        jdbc.sql("UPDATE \"LandedCost\" SET status = 'reversed', \"reversedAt\" = " + NOW + ", \"reversedBy\" = ?,"
                + " \"reversalJournalEntryId\" = ?, \"updatedAt\" = " + NOW + " WHERE id = ?")
                .params(user(), reversalId, id).update();
        markDead(id);
        audit.recordInTx(AuditInput.of("LandedCost", id, "update", null, Obj.of("kind", sourceType + "_reversed",
                "code", code, "lineage", true)));
    }

    private static Line signedLine(String account, BigDecimal amount, String text, String cc) {
        return amount.signum() > 0 ? new Line(account, JsNumbers.dec(amount), null, null, text, null, cc, null)
                : new Line(account, null, JsNumbers.dec(amount.negate()), null, text, null, cc, null);
    }

    /** Credit vouchers (LC-1) produce negative amounts: a negative debit is a credit and vice versa. */
    private static List<Line> signed(List<Line> lines) {
        List<Line> out = new ArrayList<>();
        for (Line l : lines) {
            BigDecimal d = l.debit() == null ? null : Money.dec(l.debit());
            BigDecimal c = l.credit() == null ? null : Money.dec(l.credit());
            if ((d != null && d.signum() < 0) || (c != null && c.signum() < 0)) {
                out.add(new Line(l.accountId(), c == null ? null : JsNumbers.dec(c.negate()),
                        d == null ? null : JsNumbers.dec(d.negate()), l.partnerId(), l.description(), l.branchId(),
                        l.costCenterId(), l.dimensions()));
            } else {
                out.add(l);
            }
        }
        return out;
    }

    /**
     * LC-1 (ADR-S053): a draft credit voucher against a posted voucher — the supplier credited part of a charge. It
     * copies the original's receipts and, per credited charge, the charge with a negative amount (no tax, no bill:
     * the supplier's credit note is entered in payables against clearing). It runs through the same allocation and
     * lineage engine, so each target gets back its share of the credit.
     */
    public Map<String, Object> createCredit(String originalId, String date, String notes, List<CreditLine> lines) {
        String id = UUID.randomUUID().toString();
        tx.executeWithoutResult(st -> {
            Map<String, Object> original = lock(originalId);
            if (!"voucher".equals(original.get("voucherType")) || !"posted".equals(original.get("status"))) {
                throw ApiException.badRequest("Only a posted landed cost voucher can be credited");
            }
            if (lines == null || lines.isEmpty()) {
                throw ApiException.badRequest("charges must contain at least 1 elements");
            }
            String code = seq.next("landed_cost", "LC-", 5);
            jdbc.sql("INSERT INTO \"LandedCost\" (id, \"organizationId\", code, \"goodsReceiptId\", \"voucherType\","
                            + " \"originalVoucherId\", \"shipmentId\", \"costCenterId\", date, notes, \"createdBy\","
                            + " \"createdAt\", \"updatedAt\") SELECT ?, \"organizationId\", ?, \"goodsReceiptId\", 'credit',"
                            + " id, \"shipmentId\", \"costCenterId\", " + (date != null ? "?" : NOW) + ", ?, ?, " + NOW
                            + ", " + NOW + " FROM \"LandedCost\" WHERE id = ?")
                    .params(params(id, code, date != null ? SqlRows.ts(ProcurementSql.date(date)) : SKIP,
                            notes != null ? notes : "Credit of " + original.get("code"), user(), originalId))
                    .update();
            jdbc.sql("INSERT INTO \"LandedCostReceipt\" (id, \"organizationId\", \"landedCostId\", \"goodsReceiptId\")"
                    + " SELECT gen_random_uuid()::text, \"organizationId\", ?, \"goodsReceiptId\" FROM"
                    + " \"LandedCostReceipt\" WHERE \"landedCostId\" = ?").params(id, originalId).update();
            List<String> cols = jdbc.sql("SELECT column_name FROM information_schema.columns WHERE table_schema ="
                    + " current_schema() AND table_name = 'LandedCostCharge' ORDER BY ordinal_position")
                    .query(String.class).list();
            int line = 0;
            for (CreditLine cl : lines) {
                Map<String, Object> ch = SqlRows.one(jdbc.sql("SELECT * FROM \"LandedCostCharge\" WHERE id = ? AND"
                        + " \"landedCostId\" = ?").params(cl.chargeId(), originalId));
                if (ch == null) {
                    throw ApiException.badRequest("Charge " + cl.chargeId() + " is not on landed cost "
                            + original.get("code"));
                }
                if (cl.amount() == null || cl.amount().signum() <= 0) {
                    throw ApiException.badRequest("amount must be a positive number");
                }
                BigDecimal credited = jdbc.sql("SELECT coalesce(sum(-c.amount), 0) FROM \"LandedCostCharge\" c JOIN"
                        + " \"LandedCost\" l ON l.id = c.\"landedCostId\" WHERE l.\"originalVoucherId\" = ? AND"
                        + " l.status NOT IN ('cancelled', 'reversed') AND c.\"creditOfChargeId\" = ?")
                        .params(originalId, cl.chargeId()).query(BigDecimal.class).single();
                BigDecimal open = Money.dec(ch.get("amount")).subtract(credited);
                if (cl.amount().compareTo(open) > 0) {
                    throw ApiException.badRequest("Charge " + label(ch) + ": credit " + JsNumbers.dec(cl.amount())
                            + " exceeds the uncredited amount " + JsNumbers.dec(open));
                }
                BigDecimal rate = ch.get("exchangeRate") == null ? BigDecimal.ONE : Money.dec(ch.get("exchangeRate"));
                List<String> exprs = new ArrayList<>();
                for (String c : cols) {
                    exprs.add(switch (c) {
                        case "id" -> "gen_random_uuid()::text";
                        case "landedCostId" -> "'" + id + "'";
                        case "amount" -> "-" + cl.amount().toPlainString();
                        case "baseAmount" -> "-" + dp6(cl.amount().multiply(rate)).toPlainString();
                        case "taxAmount" -> "0";
                        case "taxRecoverable" -> "true";
                        case "billMode" -> "'none'";
                        case "vendorBillId" -> "NULL";
                        case "creditOfChargeId" -> "id";
                        case "lineNumber" -> String.valueOf(++line);
                        case "supplierInvoiceRef" -> cl.supplierInvoiceRef() == null ? "\"supplierInvoiceRef\""
                                : "'" + cl.supplierInvoiceRef().replace("'", "''") + "'";
                        case "createdAt", "updatedAt" -> NOW;
                        default -> "\"" + c + "\"";
                    });
                }
                jdbc.sql("INSERT INTO \"LandedCostCharge\" (" + String.join(", ", cols.stream().map(c -> "\"" + c
                        + "\"").toList()) + ") SELECT " + String.join(", ", exprs) + " FROM \"LandedCostCharge\" WHERE id = ?")
                        .param(cl.chargeId()).update();
            }
            audit.recordInTx(AuditInput.of("LandedCost", id, "create", null, Obj.of("kind",
                    "landed_cost_credit_voucher", "code", code, "original", original.get("code"))));
        });
        return get(id);
    }

    /** One credited charge: the original charge and the amount (charge currency) the supplier credited. */
    public record CreditLine(String chargeId, BigDecimal amount, String supplierInvoiceRef) {}

    /** P&amp;L account for the landed share of goods returned to the supplier (LC-1 return policy). */
    private String returnsAccount() {
        return accounts.ensureByCode("5976", "Landed Cost on Returned Goods", "cost_of_goods_sold",
                "landed_cost_returns");
    }

    // ------------------------------------------------------------------ computation

    @SuppressWarnings("unchecked")
    private Computation compute(Map<String, Object> lc, boolean write) {
        return compute(lc, write, write);
    }

    /** {@code journal} builds the non-stock journal lines without writing anything (LC-5 preview). */
    private Computation compute(Map<String, Object> lc, boolean write, boolean journal) {
        List<Map<String, Object>> receipts = (List<Map<String, Object>>) lc.get("receipts");
        List<Unit> units = new ArrayList<>();
        for (Map<String, Object> r : receipts) {
            Map<String, Object> grn = SqlRows.one(jdbc.sql("SELECT id, \"receiptNumber\", status::text AS status,"
                    + " \"reversedAt\" FROM \"GoodsReceiptNote\" WHERE id = ? AND \"organizationId\" = ?"
                    + " AND \"deletedAt\" IS NULL").params(r.get("id"), org()));
            if (grn == null || !"posted".equals(grn.get("status")) || grn.get("reversedAt") != null) {
                throw ApiException.badRequest("Goods receipt " + r.get("receiptNumber")
                        + " is no longer posted; landed cost cannot be applied");
            }
            units.addAll(units(grn));
        }
        List<Map<String, Object>> charges = chargesOf(lc);
        List<Alloc> allocs = new ArrayList<>();
        List<LandedLine> landed = new ArrayList<>();
        List<Line> other = new ArrayList<>();
        BigDecimal total = Money.ZERO;
        BigDecimal capitalized = Money.ZERO;
        BigDecimal expensed = Money.ZERO;
        BigDecimal tax = Money.ZERO;
        String voucherCc = (String) lc.get("costCenterId");
        String description = "Landed cost " + lc.get("code");
        // Same receipt movement re-costed by several charges: later charges see the earlier ones' effect.
        for (Map<String, Object> ch : charges) {
            BigDecimal rate = ch.get("exchangeRate") == null ? BigDecimal.ONE : Money.dec(ch.get("exchangeRate"));
            BigDecimal base = dp6(Money.dec(ch.get("amount")).multiply(rate));
            BigDecimal baseTax = dp6(Money.dec(ch.get("taxAmount")).multiply(rate));
            Object recoverable = ch.get("taxRecoverable");
            if (write && baseTax.signum() > 0 && recoverable == null) {
                throw ApiException.badRequest("Charge " + label(ch) + ": tax recoverability is unreviewed");
            }
            // ADR-S053: non-recoverable tax is part of the charge (capitalised or expensed with it), never input tax.
            boolean taxToCost = baseTax.signum() > 0 && Boolean.FALSE.equals(recoverable);
            BigDecimal cost = taxToCost ? base.add(baseTax) : base;
            String treatment = String.valueOf(ch.get("treatment"));
            String cc = ch.get("costCenterId") != null ? (String) ch.get("costCenterId") : voucherCc;
            String lineDesc = description + " · " + (ch.get("description") != null ? ch.get("description") : ch.get("kind"))
                    + (ch.get("supplierInvoiceRef") != null ? " · inv " + ch.get("supplierInvoiceRef") : "");
            total = total.add(cost);
            if (journal) {
                String credit = ch.get("creditAccountId") != null ? (String) ch.get("creditAccountId") : clearingAccount();
                other.add(new Line(credit, null, JsNumbers.dec(base.add(baseTax)), (String) ch.get("supplierId"),
                        lineDesc, null, null, null));
                if (baseTax.signum() > 0 && !taxToCost) {
                    other.add(Line.debit(determination.mapped("tax_receivable"), JsNumbers.dec(baseTax),
                            lineDesc + " · input tax"));
                }
            }
            if (!taxToCost) {
                tax = tax.add(baseTax);
            }
            switch (treatment) {
                case "recoverable_tax" -> {
                    tax = tax.add(base);
                    if (journal) {
                        other.add(Line.debit(determination.mapped("tax_receivable"), JsNumbers.dec(base), lineDesc));
                    }
                }
                case "expense" -> {
                    expensed = expensed.add(cost);
                    if (journal) {
                        String account = ch.get("expenseAccountId") != null ? (String) ch.get("expenseAccountId")
                                : determination.mapped("default_expense");
                        other.add(new Line(account, JsNumbers.dec(cost), null, null, lineDesc, null, cc, null));
                    }
                }
                default -> {
                    ch.put("_voucherCode", lc.get("code"));
                    List<Alloc> parts = allocate(ch, cost, units, write);
                    for (Alloc a : parts) {
                        allocs.add(a);
                        Applied ap = a.applied();
                        BigDecimal wip = ap.wip();
                        // LC-1: parked lineage shares and recoveries sit in 1396; returned goods on the returns account.
                        BigDecimal parked = ap.part("parked").add(ap.part("returnParked"));
                        BigDecimal returned = ap.part("returned");
                        BigDecimal exp = a.allocated().subtract(ap.capitalized()).subtract(wip).subtract(parked)
                                .subtract(returned);
                        capitalized = capitalized.add(ap.capitalized()).add(wip).add(parked);
                        expensed = expensed.add(exp).add(returned);
                        landed.add(new LandedLine(a.unit().group().productId(), ap.capitalized(), exp, wip));
                        if (journal && parked.signum() != 0) {
                            other.add(Line.debit(lineage.priceDifferenceAccount(), JsNumbers.dec(parked), lineDesc
                                    + " · parked (lineage / awaiting recovery)"));
                        }
                        if (journal && returned.signum() != 0) {
                            other.add(new Line(returnsAccount(), JsNumbers.dec(returned), null, null, lineDesc
                                    + " · returned goods", null, cc, null));
                        }
                    }
                }
            }
        }
        return new Computation(allocs, landed, signed(other), total, capitalized, expensed, tax);
    }

    /** Split one capitalised charge over its eligible units by its basis; last unit absorbs rounding. */
    @SuppressWarnings("unchecked")
    private List<Alloc> allocate(Map<String, Object> ch, BigDecimal base, List<Unit> all, boolean write) {
        String method = String.valueOf(ch.get("allocationMethod"));
        List<String> only = (List<String>) ch.get("appliesToLineIds");
        List<Unit> units = new ArrayList<>();
        for (Unit u : all) {
            if (only == null || only.isEmpty() || only.contains(u.grnLineId())) {
                units.add(u);
            }
        }
        if (units.isEmpty()) {
            throw ApiException.badRequest("Charge " + label(ch) + " applies to no goods of the voucher's receipts");
        }
        Map<String, BigDecimal> manual = new HashMap<>();
        if ("manual".equals(method)) {
            Object raw = ch.get("manualAllocations");
            if (raw instanceof tools.jackson.databind.JsonNode node) {
                for (Map.Entry<String, tools.jackson.databind.JsonNode> e : node.properties()) {
                    manual.put(e.getKey(), new BigDecimal(e.getValue().asString()));
                }
            } else if (raw instanceof Map<?, ?> mm) {
                mm.forEach((k, v) -> manual.put(String.valueOf(k), Money.dec(v)));
            }
        }
        Map<String, BigDecimal> lineQty = new HashMap<>();
        for (Unit u : units) {
            lineQty.merge(String.valueOf(u.grnLineId()), u.group().qty()[0], BigDecimal::add);
        }
        // LC-2 allocation validation: every unit has a quantity; weight / volume bases name the products missing it.
        // Quantities are the receipt's stock-ledger quantities, i.e. already in the product's base unit.
        Set<String> missing = new java.util.TreeSet<>();
        for (Unit u : units) {
            if (u.group().qty()[0].signum() <= 0) {
                throw ApiException.badRequest("Charge " + label(ch) + ": " + u.group().product().get("name")
                        + " has no received quantity to allocate to");
            }
            if (("weight".equals(method) && u.weight().signum() <= 0)
                    || ("volume".equals(method) && u.volume().signum() <= 0)) {
                missing.add(String.valueOf(u.group().product().get("name")));
            }
        }
        if (!missing.isEmpty()) {
            throw ApiException.badRequest("Charge " + label(ch) + " is allocated by " + method + "; set the " + method
                    + " of " + String.join(", ", missing));
        }
        BigDecimal[] basis = new BigDecimal[units.size()];
        BigDecimal basisTotal = Money.ZERO;
        for (int i = 0; i < units.size(); i++) {
            Unit u = units.get(i);
            BigDecimal qty = u.group().qty()[0];
            basis[i] = switch (method) {
                case "quantity" -> qty;
                case "equal" -> BigDecimal.ONE;
                case "weight" -> qty.multiply(u.weight());
                case "volume" -> qty.multiply(u.volume());
                case "manual" -> {
                    BigDecimal lineAmount = manual.getOrDefault(String.valueOf(u.grnLineId()), Money.ZERO);
                    BigDecimal lq = lineQty.get(String.valueOf(u.grnLineId()));
                    yield lq == null || lq.signum() == 0 ? Money.ZERO : Money.div(lineAmount.multiply(qty), lq);
                }
                default -> u.group().value()[0];
            };
            basisTotal = basisTotal.add(basis[i]);
        }
        if (basisTotal.signum() <= 0) {
            throw ApiException.badRequest("Charge " + label(ch) + " has no " + method + " to allocate by"
                    + ("weight".equals(method) || "volume".equals(method) ? " — set the products' " + method
                    : " — use another allocation method"));
        }
        // LC-2 engine consolidation: the shared calculator, LAST rounding at 6 dp (same figures as before).
        List<AllocationCalculator.Receiver> receivers = new ArrayList<>();
        for (int i = 0; i < units.size(); i++) {
            receivers.add(new AllocationCalculator.Receiver(String.valueOf(i), basis[i]));
        }
        List<AllocationCalculator.Share> split = AllocationCalculator.allocate(base, receivers,
                AllocationCalculator.Rounding.LAST, SIX);
        BigDecimal so = split.stream().map(AllocationCalculator.Share::amount).reduce(Money.ZERO, BigDecimal::add);
        if (so.compareTo(dp6(base)) != 0) {
            throw new IllegalStateException("Landed cost allocation does not add up: " + so + " vs " + base);
        }
        List<Alloc> out = new ArrayList<>();
        for (int i = 0; i < units.size(); i++) {
            Unit u = units.get(i);
            boolean last = i == units.size() - 1;
            BigDecimal exact = Money.div(base.multiply(basis[i]), basisTotal);
            BigDecimal allocated = split.get(i).amount();
            BigDecimal rounding = last ? dp6(allocated.subtract(exact)) : Money.ZERO;
            Applied applied = layers.applyLineage(u.grnId(), u.group(), allocated, write,
                    new LandedCostLayers.Source("landed_cost_voucher", (String) ch.get("_voucherCode")));
            out.add(new Alloc((String) ch.get("id"), u, method, basis[i], Money.div(basis[i], basisTotal), allocated,
                    rounding, applied));
        }
        return out;
    }

    /** What one receipt put into stock, per (product, variant, location, lot), with its receipt line and drivers. */
    private List<Unit> units(Map<String, Object> grn) {
        List<Map<String, Object>> grnLines = SqlRows.list(jdbc.sql("SELECT * FROM \"GoodsReceiptLine\" WHERE"
                + " \"goodsReceiptId\" = ? ORDER BY \"lineNumber\", id").param(grn.get("id")));
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT l.\"productId\", l.\"variantId\","
                        + " l.\"locationId\", l.\"batchId\", l.\"quantityChange\", l.\"totalValue\", p.name AS \"p_name\","
                        + " p.\"costingMethod\"::text AS \"p_costingMethod\", p.\"batchTracking\" AS \"p_batchTracking\","
                        + " p.\"serialTracking\" AS \"p_serialTracking\", COALESCE(p.weight, 0) AS \"p_weight\","
                        + " COALESCE(p.volume, 0) AS \"p_volume\", b.\"batchNumber\" AS \"b_number\", p.\"uomId\" AS \"p_uom\""
                        + " FROM \"InventoryLedger\" l JOIN \"Product\" p ON p.id = l.\"productId\""
                        + " LEFT JOIN \"InventoryBatch\" b ON b.id = l.\"batchId\""
                        + " WHERE l.\"organizationId\" = ? AND l.\"referenceType\" = 'goods_receipt'"
                        + " AND l.\"referenceId\" = ? AND l.\"quantityChange\" > 0 ORDER BY l.\"createdAt\" ASC, l.id")
                .params(org(), grn.get("id")));
        if (rows.isEmpty()) {
            throw ApiException.badRequest(grn.get("receiptNumber") + " put no goods into stock; nothing to allocate to");
        }
        return matchLines(grn, grnLines, rows);
    }

    /**
     * Readiness gap h-05 F10: each stock group of a receipt is matched to its receipt line by product <b>and variant</b>
     * (two variants of one product are two lines), lot number first, then the first line not yet used, then any line of
     * that product and variant; only a receipt line without a variant falls back to the product alone. Rows and lines are
     * read in a fixed order, so the match (and the approval hash built on it) is the same every time.
     */
    private List<Unit> matchLines(Map<String, Object> grn, List<Map<String, Object>> grnLines,
            List<Map<String, Object>> rows) {
        Map<String, Object[]> groups = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            String key = r.get("productId") + ":" + nz(r.get("variantId")) + ":" + r.get("locationId") + ":"
                    + nz(r.get("batchId"));
            Object[] g = groups.computeIfAbsent(key, k -> new Object[] {new Group(Obj.of("id", r.get("productId"), "name",
                    r.get("p_name"), "costingMethod", r.get("p_costingMethod"), "batchTracking", r.get("p_batchTracking"),
                    "serialTracking", r.get("p_serialTracking")), (String) r.get("productId"), (String) r.get("variantId"),
                    (String) r.get("locationId"), (String) r.get("batchId"), new BigDecimal[] {Money.ZERO},
                    new BigDecimal[] {Money.ZERO}), r});
            Group grp = (Group) g[0];
            grp.qty()[0] = grp.qty()[0].add(Money.dec(r.get("quantityChange")));
            grp.value()[0] = grp.value()[0].add(Money.dec(r.get("totalValue")));
        }
        List<Unit> out = new ArrayList<>();
        Set<String> used = new LinkedHashSet<>();
        for (Object[] g : groups.values()) {
            Group grp = (Group) g[0];
            Map<String, Object> r = (Map<String, Object>) g[1];
            String lineId = null;
            // Same variant first (h-05 F10); a line without a variant only matches by product when nothing else does.
            for (boolean sameVariant : new boolean[] {true, false}) {
                List<Map<String, Object>> candidates = new ArrayList<>();
                for (Map<String, Object> l : grnLines) {
                    if (grp.productId().equals(l.get("productId")) && (sameVariant
                            ? Objects.equals(grp.variantId(), l.get("variantId")) : l.get("variantId") == null)) {
                        candidates.add(l);
                    }
                }
                for (Map<String, Object> l : candidates) {
                    if (r.get("b_number") != null && r.get("b_number").equals(l.get("batchNumber"))) {
                        lineId = (String) l.get("id");
                        break;
                    }
                }
                if (lineId == null) {
                    for (Map<String, Object> l : candidates) {
                        if (!used.contains((String) l.get("id"))) {
                            lineId = (String) l.get("id");
                            break;
                        }
                    }
                }
                if (lineId == null && !candidates.isEmpty()) {
                    lineId = (String) candidates.getFirst().get("id");
                }
                if (lineId != null) {
                    break;
                }
            }
            if (lineId == null) {
                for (Map<String, Object> l : grnLines) {
                    if (grp.productId().equals(l.get("productId"))) {
                        lineId = (String) l.get("id");
                        break;
                    }
                }
            }
            used.add(lineId);
            out.add(new Unit((String) grn.get("id"), (String) grn.get("receiptNumber"), lineId, grp,
                    Money.dec(r.get("p_weight")), Money.dec(r.get("p_volume")), (String) r.get("p_uom")));
        }
        return out;
    }

    // ------------------------------------------------------------------ writes / validation

    private static final Object SKIP = new Object();

    /** Positional parameters without the {@link #SKIP} placeholder (a NOW default replaced it). */
    private static List<Object> params(Object... values) {
        List<Object> out = new ArrayList<>();
        for (Object v : values) {
            if (v != SKIP) {
                out.add(v);
            }
        }
        return out;
    }

    private List<String> receipts(VoucherInput in) {
        List<String> ids = new ArrayList<>();
        if (in.goodsReceiptIds() != null) {
            in.goodsReceiptIds().forEach(i -> {
                if (!ids.contains(i)) {
                    ids.add(i);
                }
            });
        }
        if (in.shipmentId() != null && !in.shipmentId().isBlank()) {
            shipments.get(in.shipmentId());
            if (ids.isEmpty()) {
                ids.addAll(shipments.receiptIds(in.shipmentId()));
            }
        }
        if (ids.isEmpty()) {
            throw ApiException.badRequest("A landed cost voucher needs at least one goods receipt");
        }
        for (String grnId : ids) {
            Map<String, Object> grn = SqlRows.one(jdbc.sql("SELECT id, \"receiptNumber\", status::text AS status FROM"
                    + " \"GoodsReceiptNote\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL")
                    .params(grnId, org()));
            if (grn == null) {
                throw ApiException.notFound("Goods receipt not found");
            }
            if (!"posted".equals(grn.get("status"))) {
                throw ApiException.badRequest("Landed cost can only be added to a posted goods receipt ("
                        + grn.get("receiptNumber") + " is " + grn.get("status") + ")");
            }
        }
        return ids;
    }

    private void writeReceipts(String id, List<String> receipts) {
        for (String grnId : receipts) {
            jdbc.sql("INSERT INTO \"LandedCostReceipt\" (id, \"organizationId\", \"landedCostId\", \"goodsReceiptId\")"
                    + " VALUES (?, ?, ?, ?)").params(UUID.randomUUID().toString(), org(), id, grnId).update();
        }
    }

    private void writeCharges(String id, List<ChargeInput> charges, List<String> receipts) {
        if (charges == null || charges.isEmpty()) {
            throw ApiException.badRequest("A landed cost voucher needs at least one charge");
        }
        Set<String> lineIds = new LinkedHashSet<>(jdbc.sql("SELECT id FROM \"GoodsReceiptLine\" WHERE"
                + " \"goodsReceiptId\" = ANY(?::text[])").param(receipts.toArray(String[]::new)).query(String.class).list());
        BigDecimal total = Money.ZERO;
        BigDecimal taxTotal = Money.ZERO;
        int n = 1;
        List<Map<String, Object>> written = new ArrayList<>();
        for (ChargeInput c : charges) {
            Map<String, Object> comp = null;
            if (c.costComponentId() != null) {
                comp = components.find(c.costComponentId());
                if (comp == null) {
                    throw ApiException.badRequest("Cost component not found");
                }
            }
            String kind = c.kind() != null ? c.kind() : comp != null ? (String) comp.get("kind") : "other";
            String treatment = c.treatment() != null ? c.treatment() : comp != null ? (String) comp.get("treatment")
                    : "capitalize";
            String method = c.allocationMethod() != null ? c.allocationMethod() : comp != null
                    ? (String) comp.get("defaultAllocationMethod") : "value";
            String expense = c.expenseAccountId() != null ? c.expenseAccountId() : comp != null
                    ? (String) comp.get("expenseAccountId") : null;
            if (!CostComponentService.TREATMENTS.contains(treatment)) {
                throw ApiException.badRequest("treatment must be one of the following values: capitalize, expense,"
                        + " recoverable_tax");
            }
            if ("capitalize".equals(treatment) && comp != null) {
                policies.assertCapitalisable("cost_component", (String) comp.get("id"), "Cost component "
                        + comp.get("code"), false);
            }
            if (!CostComponentService.METHODS.contains(method)) {
                throw ApiException.badRequest("allocationMethod must be one of the following values: value, quantity,"
                        + " equal, weight, volume, manual");
            }
            if (c.amount() == null || c.amount().signum() <= 0) {
                throw ApiException.badRequest("Charge amounts must be greater than zero");
            }
            BigDecimal rate = c.exchangeRate() == null ? BigDecimal.ONE : c.exchangeRate();
            if (rate.signum() <= 0) {
                throw ApiException.badRequest("exchangeRate must be greater than zero");
            }
            String chargeCurrency = blank(c.currencyCode());
            if (chargeCurrency != null && !chargeCurrency.equalsIgnoreCase(posting.baseCurrency())
                    && rate.compareTo(BigDecimal.ONE) == 0) {
                // FX-1: a foreign charge without a stated rate used to be capitalised at 1 while its generated bill
                // posted at the table rate. Resolve it like a posting does (table rate on the invoice date, else
                // refused) so the voucher and its bill share one rate.
                java.time.Instant on = c.invoiceDate() == null ? java.time.Instant.now()
                        : com.inventoryerp.kernel.crud.EntityPatch.toInstant(c.invoiceDate());
                rate = currency.resolve(chargeCurrency.toUpperCase(), posting.baseCurrency(), null, on, "purchase").rate();
            }
            if (c.supplierId() != null) {
                long s = jdbc.sql("SELECT count(*) FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ?")
                        .params(c.supplierId(), org()).query(Long.class).single();
                if (s == 0) {
                    throw ApiException.badRequest("Supplier not found");
                }
            }
            String supplierId = c.supplierId();
            String supplierRef = blank(c.supplierInvoiceRef());
            String billMode = billMode(c);
            String vendorBillId = null;
            switch (billMode) {
                case "generate" -> {
                    if (supplierId == null || supplierRef == null) {
                        throw ApiException.badRequest("Charge " + label(c, kind) + ": a supplier bill needs a supplier"
                                + " and the supplier invoice number");
                    }
                    if (c.creditAccountId() != null) {
                        throw ApiException.badRequest("Charge " + label(c, kind) + ": a generated supplier bill credits"
                                + " the supplier's payable; leave the credit account empty");
                    }
                    if (c.dueDate() != null && c.invoiceDate() != null && c.dueDate().compareTo(c.invoiceDate()) < 0) {
                        throw ApiException.badRequest("Due date cannot be earlier than issue date");
                    }
                }
                case "link" -> {
                    Map<String, Object> bill = SqlRows.one(jdbc.sql("SELECT id, \"documentNumber\", \"partnerId\","
                            + " status::text AS status, reference FROM \"Document\" WHERE id = ? AND \"organizationId\" = ?"
                            + " AND \"documentType\" = 'vendor_bill'").params(c.vendorBillId(), org()));
                    if (bill == null) {
                        throw ApiException.badRequest("Vendor bill not found");
                    }
                    if ("cancelled".equals(bill.get("status"))) {
                        throw ApiException.badRequest("Vendor bill " + bill.get("documentNumber") + " is cancelled");
                    }
                    if (supplierId != null && !supplierId.equals(bill.get("partnerId"))) {
                        throw ApiException.badRequest("Vendor bill " + bill.get("documentNumber")
                                + " belongs to another supplier than charge " + label(c, kind));
                    }
                    // h-05 F3: the linked bill debits landed cost clearing, so the charge must credit clearing too.
                    if (c.creditAccountId() != null && !c.creditAccountId().equals(clearingAccount())) {
                        throw ApiException.badRequest("Charge " + label(c, kind) + ": a linked supplier bill is"
                                + " cleared through landed cost clearing; leave the credit account empty");
                    }
                    supplierId = (String) bill.get("partnerId");
                    if (supplierRef == null) {
                        supplierRef = bill.get("reference") != null ? (String) bill.get("reference")
                                : (String) bill.get("documentNumber");
                    }
                    vendorBillId = c.vendorBillId();
                }
                default -> { }
            }
            for (String acc : new String[] {c.creditAccountId(), expense}) {
                if (acc != null) {
                    assertPostable(acc);
                }
            }
            if (c.appliesToLineIds() != null) {
                for (String l : c.appliesToLineIds()) {
                    if (!lineIds.contains(l)) {
                        throw ApiException.badRequest("appliesToLineIds must reference lines of the voucher's receipts");
                    }
                }
            }
            if ("manual".equals(method)) {
                if (c.manualAllocations() == null || c.manualAllocations().isEmpty()) {
                    throw ApiException.badRequest("A manual allocation needs manualAllocations per receipt line");
                }
                BigDecimal sum = Money.ZERO;
                for (Map.Entry<String, BigDecimal> e : c.manualAllocations().entrySet()) {
                    if (!lineIds.contains(e.getKey())) {
                        throw ApiException.badRequest("manualAllocations must reference lines of the voucher's receipts");
                    }
                    sum = sum.add(e.getValue());
                }
                if (sum.compareTo(c.amount()) != 0) {
                    throw ApiException.badRequest("Manual allocation of " + label(c, kind) + " totals "
                            + JsNumbers.dec(sum) + ", not the charge amount " + JsNumbers.dec(c.amount()));
                }
            }
            BigDecimal base = dp6(c.amount().multiply(rate));
            BigDecimal tax = c.taxAmount() == null ? Money.ZERO : c.taxAmount();
            if (tax.signum() < 0) {
                throw ApiException.badRequest("taxAmount must not be negative");
            }
            if ("recoverable_tax".equals(treatment) && tax.signum() > 0) {
                throw ApiException.badRequest("Charge " + label(c, kind) + ": a recoverable tax charge cannot carry tax"
                        + " of its own");
            }
            String taxId = blank(c.taxId()) != null ? c.taxId() : comp != null ? (String) comp.get("taxId") : null;
            Boolean recoverable = taxRecoverable(id, c, kind, tax, taxId);
            BigDecimal baseTax = dp6(tax.multiply(rate));
            if (Boolean.TRUE.equals(recoverable)) {
                total = total.add(base);
                taxTotal = taxTotal.add(baseTax);
            } else {
                total = total.add(base).add(baseTax);
            }
            String chargeId = UUID.randomUUID().toString();
            Map<String, BigDecimal> manualBase = null;
            if ("manual".equals(method)) {
                manualBase = new LinkedHashMap<>();
                for (Map.Entry<String, BigDecimal> e : c.manualAllocations().entrySet()) {
                    manualBase.put(e.getKey(), dp6(e.getValue().multiply(rate)));
                }
            }
            jdbc.sql("INSERT INTO \"LandedCostCharge\" (id, \"organizationId\", \"landedCostId\", kind, description, amount,"
                            + " \"lineNumber\", \"costComponentId\", \"supplierId\", \"supplierInvoiceRef\", \"invoiceDate\","
                            + " \"currencyCode\", \"exchangeRate\", \"baseAmount\", \"taxAmount\", treatment, \"allocationMethod\","
                            + " \"expenseAccountId\", \"creditAccountId\", \"costCenterId\", \"appliesToLineIds\","
                            + " \"manualAllocations\", \"billMode\", \"vendorBillId\", \"dueDate\", \"taxId\", \"taxRecoverable\","
                            + " \"supplierInvoiceRefNorm\", \"duplicateOverrideId\") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
                            + " ?::date, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::text[], ?::jsonb, ?, ?, ?::date, ?, ?, ?, ?)")
                    .params(chargeId, org(), id, kind, c.description(), c.amount(), n++, c.costComponentId(),
                            supplierId, supplierRef, blank(c.invoiceDate()), blank(c.currencyCode()), rate,
                            base, tax, treatment, method, expense, c.creditAccountId(), blank(c.costCenterId()),
                            c.appliesToLineIds() == null || c.appliesToLineIds().isEmpty() ? null
                                    : c.appliesToLineIds().toArray(String[]::new),
                            manualBase == null ? null : EntityJson.toJson(manualBase), billMode, vendorBillId,
                            blank(c.dueDate()), taxId, recoverable, normalize(supplierRef),
                            blank(c.duplicateOverrideId()))
                    .update();
            written.add(Obj.of("id", chargeId, "supplierId", supplierId, "supplierInvoiceRef", supplierRef,
                    "billMode", billMode, "currencyCode", blank(c.currencyCode()), "exchangeRate", rate,
                    "vendorBillId", vendorBillId, "duplicateOverrideId", blank(c.duplicateOverrideId())));
        }
        registerInvoices(id, written);
        assertBillGroups(written);
        assertLinkedBills(id, false);
        jdbc.sql("UPDATE \"LandedCost\" SET \"totalAmount\" = ?, \"taxAmount\" = ? WHERE id = ?")
                .params(total, taxTotal, id).update();
    }

    /**
     * The supplier-invoice number as matched (LC-2): {@code procurement.invoiceRef.normalization} strict (default:
     * upper case, trimmed, the separators space - _ / . removed) or exact (upper case, trimmed).
     */
    String normalize(String ref) {
        if (ref == null || ref.isBlank()) {
            return null;
        }
        return LandedCostBillGuard.normalize(ref, billGuard.mode());
    }

    /**
     * A supplier invoice can be landed once across live vouchers (LC-2): one registry row per (voucher, supplier,
     * normalised number) — one invoice may span several charge lines of a voucher. Another live voucher holding the
     * same invoice is a 409 naming the original reference and its voucher, unless the charge names an approved, unused
     * duplicate override for that supplier and number. Serialised per invoice; the partial unique indexes are the
     * backstop (a violation is the same 409). Credit vouchers are exempt.
     *
     * <p>Readiness gaps h-05 F1, F3 and F4: a charge that generates its supplier bill is also refused while an
     * ordinary bill for that invoice is posted (unless an override covers it); a linked charge's invoice is checked
     * against the registry and against other vouchers' links to another bill with that number (several vouchers may
     * link one bill, up to its amount, see {@link #assertLinkedBills}); and whoever approved an override cannot use it
     * while the landed cost approval pair is on.
     */
    private void registerInvoices(String voucherId, List<Map<String, Object>> charges) {
        Map<String, Map<String, Object>> byInvoice = new LinkedHashMap<>();
        Map<String, Map<String, Object>> links = new LinkedHashMap<>();
        for (Map<String, Object> c : charges) {
            String supplier = (String) c.get("supplierId");
            String ref = (String) c.get("supplierInvoiceRef");
            if (supplier == null || ref == null) {
                continue;
            }
            String norm = normalize(ref);
            if ("link".equals(c.get("billMode"))) {
                links.putIfAbsent(supplier + "|" + norm + "|" + c.get("vendorBillId"), c);
                continue;
            }
            Map<String, Object> first = byInvoice.putIfAbsent(supplier + "|" + norm, c);
            if (first != null && c.get("duplicateOverrideId") != null && first.get("duplicateOverrideId") == null) {
                byInvoice.put(supplier + "|" + norm, c);
            }
        }
        for (Map<String, Object> c : byInvoice.values()) {
            String supplier = (String) c.get("supplierId");
            String ref = (String) c.get("supplierInvoiceRef");
            String norm = normalize(ref);
            billGuard.lock(supplier, norm);
            Map<String, Object> other = registered(supplier, norm, voucherId);
            if (other == null) {
                other = linkedElsewhere(supplier, norm, voucherId, null);
            }
            String override = (String) c.get("duplicateOverrideId");
            if (other != null && override == null) {
                throw ApiException.conflict(duplicateMessage(ref, other));
            }
            if ("generate".equals(c.get("billMode")) && override == null) {
                assertNotBilled(ref, supplier, norm);
            }
            String refId = UUID.randomUUID().toString();
            if (override != null) {
                Map<String, Object> o = SqlRows.one(jdbc.sql("SELECT * FROM \"InvoiceDuplicateOverride\" WHERE id = ? AND"
                        + " \"organizationId\" = ? FOR UPDATE").params(override, org()));
                if (o == null || !"approved".equals(o.get("status")) || !supplier.equals(o.get("supplierId"))
                        || !norm.equals(o.get("supplierInvoiceRefNorm"))) {
                    throw ApiException.badRequest("Duplicate override " + override + " does not cover supplier invoice "
                            + ref);
                }
                if (o.get("usedByChargeId") != null) {
                    throw ApiException.badRequest("Duplicate override for supplier invoice " + ref
                            + " has already been used");
                }
                String me = user();
                if (me != null && me.equals(o.get("approvedBy"))
                        && sod.enforced(SegregationOfDutiesService.LANDED_COST_APPROVAL)) {
                    sod.recordBlocked(SegregationOfDutiesService.LANDED_COST_APPROVAL, "InvoiceDuplicateOverride",
                            override, me, List.of(me));
                    throw ApiException.forbidden("Separation of duties: whoever approved the duplicate override for"
                            + " supplier invoice " + ref + " cannot also use it on a charge (Landed cost approval)");
                }
                jdbc.sql("UPDATE \"InvoiceDuplicateOverride\" SET \"usedByChargeId\" = ? WHERE id = ?")
                        .params(refId, override).update();
            }
            try {
                jdbc.sql("INSERT INTO \"LandedCostInvoiceRef\" (id, \"organizationId\", \"landedCostId\", \"supplierId\","
                                + " \"supplierInvoiceRef\", \"supplierInvoiceRefNorm\", \"duplicateOverrideId\") VALUES"
                                + " (?, ?, ?, ?, ?, ?, ?)")
                        .params(refId, org(), voucherId, supplier, ref, norm, override).update();
            } catch (org.springframework.dao.DuplicateKeyException e) {
                Map<String, Object> again = SqlRows.one(jdbc.sql("SELECT r.\"supplierInvoiceRef\", l.code FROM"
                        + " \"LandedCostInvoiceRef\" r JOIN \"LandedCost\" l ON l.id = r.\"landedCostId\" WHERE"
                        + " r.\"organizationId\" = ? AND r.\"supplierId\" = ? AND r.\"supplierInvoiceRefNorm\" = ? AND r.live"
                        + " AND r.\"landedCostId\" <> ? LIMIT 1").params(org(), supplier, norm, voucherId));
                throw ApiException.conflict(again == null ? "Supplier invoice " + ref + " is already landed"
                        : duplicateMessage(ref, again));
            }
        }
        for (Map<String, Object> c : links.values()) {
            String supplier = (String) c.get("supplierId");
            String ref = (String) c.get("supplierInvoiceRef");
            String norm = normalize(ref);
            billGuard.lock(supplier, norm);
            Map<String, Object> other = registered(supplier, norm, voucherId);
            if (other == null) {
                other = linkedElsewhere(supplier, norm, voucherId, (String) c.get("vendorBillId"));
            }
            if (other != null) {
                throw ApiException.conflict(duplicateMessage(ref, other));
            }
        }
    }

    /** The live registration of this supplier invoice by another voucher, or null. */
    private Map<String, Object> registered(String supplier, String norm, String voucherId) {
        return SqlRows.one(jdbc.sql("SELECT r.\"supplierInvoiceRef\", l.code FROM \"LandedCostInvoiceRef\" r JOIN"
                        + " \"LandedCost\" l ON l.id = r.\"landedCostId\" WHERE r.\"organizationId\" = ? AND r.\"supplierId\" = ?"
                        + " AND r.\"supplierInvoiceRefNorm\" = ? AND r.live AND r.\"landedCostId\" <> ? ORDER BY"
                        + " r.\"createdAt\" LIMIT 1")
                .params(org(), supplier, norm, voucherId));
    }

    /**
     * A live charge of another voucher that links a supplier bill for this invoice (h-05 F3) — any bill, or only a bill
     * other than {@code billId} when given (several vouchers may share one bill) — or null.
     */
    private Map<String, Object> linkedElsewhere(String supplier, String norm, String voucherId, String billId) {
        List<Object> params = new ArrayList<>(List.of(org(), supplier, norm, voucherId));
        if (billId != null) {
            params.add(billId);
        }
        return SqlRows.one(jdbc.sql("SELECT c.\"supplierInvoiceRef\", l.code FROM \"LandedCostCharge\" c JOIN"
                + " \"LandedCost\" l ON l.id = c.\"landedCostId\" WHERE c.\"organizationId\" = ? AND c.\"supplierId\" = ?"
                + " AND c.\"supplierInvoiceRefNorm\" = ? AND c.live AND c.\"billMode\" = 'link' AND c.\"landedCostId\" <> ?"
                + (billId != null ? " AND c.\"vendorBillId\" IS DISTINCT FROM ?" : "") + " ORDER BY l.\"createdAt\","
                + " c.id LIMIT 1").params(params));
    }

    /**
     * h-05 F1: a charge that generates its supplier bill cannot duplicate an ordinary bill already posted for the same
     * supplier invoice (the caller holds the invoice's advisory lock).
     */
    private void assertNotBilled(String ref, String supplier, String norm) {
        Map<String, Object> bill = billGuard.ordinaryBill(supplier, norm);
        if (bill != null) {
            throw ApiException.conflict("Supplier invoice " + ref + " is already entered as supplier bill "
                    + bill.get("documentNumber") + "; link that bill to the charge instead of generating another");
        }
    }

    /**
     * h-05 F3: every bill the voucher's charges link must book the charges to landed-cost clearing, in the charges'
     * currency, and cannot carry more linked charges (all live vouchers together, amount + tax in the bill currency)
     * than it debits to clearing. At posting the bill must also be posted. Serialised per bill.
     */
    private void assertLinkedBills(String voucherId, boolean posting) {
        List<String> billIds = jdbc.sql("SELECT DISTINCT \"vendorBillId\" FROM \"LandedCostCharge\" WHERE"
                + " \"landedCostId\" = ? AND \"billMode\" = 'link' AND \"vendorBillId\" IS NOT NULL ORDER BY 1")
                .param(voucherId).query(String.class).list();
        if (billIds.isEmpty()) {
            return;
        }
        String clearing = clearingAccount();
        String base = jdbc.sql("SELECT upper(coalesce(\"currencyCode\", '')) FROM \"Organization\" WHERE id = ?")
                .param(org()).query(String.class).optional().orElse("");
        for (String billId : billIds) {
            jdbc.sql("SELECT pg_advisory_xact_lock(hashtext(?)::bigint)").param("lc-bill:" + org() + ":" + billId)
                    .query().listOfRows();
            Map<String, Object> bill = SqlRows.one(jdbc.sql("SELECT id, \"documentNumber\", status::text AS status,"
                    + " upper(coalesce(nullif(btrim(\"currencyId\"), ''), ?)) AS currency FROM \"Document\" WHERE id = ? AND"
                    + " \"organizationId\" = ? AND \"documentType\" = 'vendor_bill'").params(base, billId, org()));
            if (bill == null) {
                throw ApiException.badRequest("Vendor bill not found");
            }
            String number = (String) bill.get("documentNumber");
            if ("cancelled".equals(bill.get("status"))) {
                throw ApiException.badRequest("Vendor bill " + number + " is cancelled");
            }
            if (posting && !List.of("posted", "paid").contains((String) bill.get("status"))) {
                throw ApiException.badRequest("Vendor bill " + number + " is " + bill.get("status") + "; post it before"
                        + " posting the landed cost voucher that links it");
            }
            for (Map<String, Object> ch : SqlRows.list(jdbc.sql("SELECT \"lineNumber\", kind,"
                    + " upper(coalesce(nullif(btrim(\"currencyCode\"), ''), ?)) AS currency FROM \"LandedCostCharge\" WHERE"
                    + " \"landedCostId\" = ? AND \"vendorBillId\" = ? AND \"billMode\" = 'link' ORDER BY \"lineNumber\"")
                    .params(base, voucherId, billId))) {
                if (!Objects.equals(ch.get("currency"), bill.get("currency"))) {
                    throw ApiException.badRequest("Charge " + label(ch) + " is in " + ch.get("currency") + " but vendor"
                            + " bill " + number + " is in " + bill.get("currency") + "; link a bill in the charge's"
                            + " currency");
                }
            }
            BigDecimal booked = jdbc.sql("SELECT coalesce(sum(subtotal), 0) FROM \"DocumentLine\" WHERE"
                    + " \"documentId\" = ? AND \"accountId\" = ?").params(billId, clearing).query(BigDecimal.class)
                    .single();
            if (booked.signum() <= 0) {
                throw ApiException.badRequest("Vendor bill " + number + " books nothing to landed cost clearing; a"
                        + " linked bill must debit the clearing account with the charge");
            }
            BigDecimal linked = jdbc.sql("SELECT coalesce(sum(amount + coalesce(\"taxAmount\", 0)), 0) FROM"
                    + " \"LandedCostCharge\" WHERE \"organizationId\" = ? AND \"vendorBillId\" = ? AND live AND amount > 0")
                    .params(org(), billId).query(BigDecimal.class).single();
            if (linked.compareTo(booked) > 0) {
                throw ApiException.badRequest("Vendor bill " + number + " books " + JsNumbers.dec(booked)
                        + " to landed cost clearing but its landed cost charges total " + JsNumbers.dec(linked)
                        + "; reduce the charges or link another bill");
            }
        }
    }

    private static String duplicateMessage(String ref, Map<String, Object> other) {
        String original = (String) other.get("supplierInvoiceRef");
        return "Supplier invoice " + ref + " is already on landed cost " + other.get("code")
                + (ref.equals(original) ? "" : " (entered as " + original + ")");
    }

    /** Drop a draft's invoice registrations before its charges are rewritten (their overrides become free again). */
    private void releaseInvoiceRefs(String voucherId) {
        jdbc.sql("UPDATE \"InvoiceDuplicateOverride\" SET \"usedByChargeId\" = NULL WHERE \"usedByChargeId\" IN"
                + " (SELECT id FROM \"LandedCostInvoiceRef\" WHERE \"landedCostId\" = ?)").param(voucherId).update();
        jdbc.sql("DELETE FROM \"LandedCostInvoiceRef\" WHERE \"landedCostId\" = ?").param(voucherId).update();
    }

    // ------------------------------------------------------------------ LC-2 duplicate overrides

    /**
     * Approve one deliberate re-entry of a supplier invoice already landed on a live voucher
     * ({@code landed_cost:override_duplicate}, audited). The override is used once, by the charge that names it.
     */
    @Transactional
    public Map<String, Object> createOverride(String supplierId, String supplierInvoiceRef, String reason) {
        if (supplierId == null || supplierId.isBlank() || supplierInvoiceRef == null || supplierInvoiceRef.isBlank()) {
            throw ApiException.badRequest("supplierId and supplierInvoiceRef should not be empty");
        }
        if (reason == null || reason.isBlank()) {
            throw ApiException.badRequest("reason should not be empty");
        }
        if (jdbc.sql("SELECT count(*) FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ?").params(supplierId, org())
                .query(Long.class).single() == 0) {
            throw ApiException.badRequest("Supplier not found");
        }
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"InvoiceDuplicateOverride\" (id, \"organizationId\", \"supplierId\", \"supplierInvoiceRef\","
                        + " \"supplierInvoiceRefNorm\", reason, \"approvedBy\") VALUES (?, ?, ?, ?, ?, ?, ?)")
                .params(id, org(), supplierId, supplierInvoiceRef.trim(), normalize(supplierInvoiceRef), reason.trim(),
                        user()).update();
        audit.recordInTx(AuditInput.of("InvoiceDuplicateOverride", id, "create", null, Obj.of("supplierId", supplierId,
                "supplierInvoiceRef", supplierInvoiceRef, "reason", reason)));
        return override(id);
    }

    /** Revoke an override that has not been used yet. */
    @Transactional
    public Map<String, Object> revokeOverride(String id) {
        Map<String, Object> o = override(id);
        if (!"approved".equals(o.get("status")) || o.get("usedByChargeId") != null) {
            throw ApiException.badRequest("Only an unused, approved duplicate override can be revoked");
        }
        jdbc.sql("UPDATE \"InvoiceDuplicateOverride\" SET status = 'revoked', \"revokedBy\" = ?, \"revokedAt\" = " + NOW
                + " WHERE id = ?").params(user(), id).update();
        audit.recordInTx(AuditInput.of("InvoiceDuplicateOverride", id, "update", null, Obj.of("status", "revoked")));
        return override(id);
    }

    /** Overrides with the voucher that used each (reports list them). */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> overrides() {
        return SqlRows.list(jdbc.sql("SELECT o.*, p.name AS \"supplierName\", l.code AS \"usedByVoucherCode\" FROM"
                + " \"InvoiceDuplicateOverride\" o LEFT JOIN \"Partner\" p ON p.id = o.\"supplierId\" LEFT JOIN"
                + " \"LandedCostInvoiceRef\" r ON r.id = o.\"usedByChargeId\" LEFT JOIN \"LandedCost\" l ON l.id ="
                + " r.\"landedCostId\" WHERE o.\"organizationId\" = ? ORDER BY o.\"approvedAt\" DESC LIMIT 500").param(org()));
    }

    private Map<String, Object> override(String id) {
        Map<String, Object> o = SqlRows.one(jdbc.sql("SELECT * FROM \"InvoiceDuplicateOverride\" WHERE id = ? AND"
                + " \"organizationId\" = ?").params(id, org()));
        if (o == null) {
            throw ApiException.notFound("Duplicate override not found");
        }
        return o;
    }

    // ------------------------------------------------------------------ LC-2 approval controls

    /**
     * Hash of every money driver (LC-2): shipment, receipts with their stock lines (product, location, lot, quantity,
     * value, weight, volume, unit), and per charge every field that moves money. Canonical JSON (sorted keys), SHA-256.
     */
    @SuppressWarnings("unchecked")
    String driverHash(Map<String, Object> lc) {
        java.util.TreeMap<String, Object> root = new java.util.TreeMap<>();
        root.put("shipmentId", lc.get("shipmentId"));
        root.put("costCenterId", lc.get("costCenterId"));
        List<Object> receipts = new ArrayList<>();
        for (Map<String, Object> r : (List<Map<String, Object>>) lc.get("receipts")) {
            Map<String, Object> grn = SqlRows.one(jdbc.sql("SELECT id, \"receiptNumber\" FROM \"GoodsReceiptNote\""
                    + " WHERE id = ? AND \"organizationId\" = ?").params(r.get("id"), org()));
            List<Object> lines = new ArrayList<>();
            if (grn != null) {
                for (Unit u : units(grn)) {
                    lines.add(new java.util.TreeMap<>(Obj.of("line", String.valueOf(u.grnLineId()), "product",
                            u.group().productId(), "variant", String.valueOf(u.group().variantId()), "location",
                            u.group().locationId(), "batch", String.valueOf(u.group().batchId()), "qty",
                            JsNumbers.dec(u.group().qty()[0]), "value", JsNumbers.dec(u.group().value()[0]), "weight",
                            JsNumbers.dec(u.weight()), "volume", JsNumbers.dec(u.volume()), "uom",
                            String.valueOf(u.uomId()))));
                }
            }
            receipts.add(new java.util.TreeMap<>(Obj.of("id", r.get("id"), "lines", lines)));
        }
        root.put("receipts", receipts);
        List<Object> charges = new ArrayList<>();
        for (Map<String, Object> c : chargesOf(lc)) {
            java.util.TreeMap<String, Object> m = new java.util.TreeMap<>();
            for (String k : List.of("costComponentId", "kind", "treatment", "allocationMethod", "appliesToLineIds",
                    "manualAllocations", "amount", "baseAmount", "taxAmount", "taxRecoverable", "taxId", "currencyCode",
                    "exchangeRate", "supplierId", "supplierInvoiceRef", "billMode", "vendorBillId", "expenseAccountId",
                    "creditAccountId", "costCenterId", "creditOfChargeId", "duplicateOverrideId")) {
                Object v = c.get(k);
                m.put(k, v instanceof BigDecimal b ? JsNumbers.dec(b) : v == null ? null : String.valueOf(v));
            }
            charges.add(m);
        }
        root.put("charges", charges);
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(EntityJson.toJson(root)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Σ per disposition target over the allocations (stock per product and location, WIP per order, …). */
    @SuppressWarnings("unchecked")
    private static Map<String, BigDecimal> disposition(Computation c) {
        Map<String, BigDecimal> out = new java.util.TreeMap<>();
        for (Alloc a : c.allocs()) {
            Map<String, Object> d = a.applied().disposition();
            if (d != null && d.get("targets") instanceof Map<?, ?> targets) {
                ((Map<String, BigDecimal>) targets).forEach((k, v) -> out.merge(k, v, BigDecimal::add));
            } else {
                out.merge("cogs:" + a.unit().group().productId(), a.allocated(), BigDecimal::add);
            }
        }
        out.replaceAll((k, v) -> v.setScale(2, RoundingMode.HALF_UP));
        out.values().removeIf(v -> v.signum() == 0);
        return out;
    }

    private Map<String, BigDecimal> approvedDisposition(String id) {
        String json = jdbc.sql("SELECT \"approvedDisposition\"::text FROM \"LandedCost\" WHERE id = ?").param(id)
                .query(String.class).optional().orElse(null);
        if (json == null) {
            return null;
        }
        Map<String, BigDecimal> out = new java.util.TreeMap<>();
        EntityJson.tree(json).properties().forEach(e -> out.put(e.getKey(), new BigDecimal(e.getValue().asString())));
        return out;
    }

    /**
     * OR rule (owner decision): a target whose posted amount differs from the approved one by more than the percentage
     * <b>or</b> more than the amount needs re-approval. A target new or gone since approval has no percentage: only the
     * amount threshold applies to it.
     */
    private void assertWithinTolerance(Map<String, BigDecimal> approved, Map<String, BigDecimal> now) {
        BigDecimal pct = dec(settings.resolveNumber("costing.landedCost.reapprovalTolerancePct", SettingContext.EMPTY),
                "5");
        BigDecimal amount = dec(settings.resolveNumber("costing.landedCost.reapprovalToleranceAmount",
                SettingContext.EMPTY), "1000");
        java.util.TreeSet<String> keys = new java.util.TreeSet<>(approved.keySet());
        keys.addAll(now.keySet());
        for (String k : keys) {
            BigDecimal a = approved.getOrDefault(k, Money.ZERO);
            BigDecimal b = now.getOrDefault(k, Money.ZERO);
            BigDecimal diff = b.subtract(a).abs();
            if (diff.signum() == 0) {
                continue;
            }
            boolean overAmount = diff.compareTo(amount) > 0 || amount.signum() == 0;
            boolean overPct = a.signum() != 0 && (pct.signum() == 0
                    || diff.multiply(BigDecimal.valueOf(100)).compareTo(pct.multiply(a.abs())) > 0);
            if (overAmount || overPct) {
                throw ApiException.badRequest("Inventory moved since approval (" + k + ": approved " + JsNumbers.dec(a)
                        + ", now " + JsNumbers.dec(b) + "); reopen and re-approve");
            }
        }
    }

    private static BigDecimal dec(Number n, String fallback) {
        return n == null ? new BigDecimal(fallback) : new BigDecimal(n.toString());
    }

    private static Map<String, BigDecimal> difference(Map<String, BigDecimal> approved, Map<String, BigDecimal> posted) {
        Map<String, BigDecimal> out = new java.util.TreeMap<>();
        java.util.TreeSet<String> keys = new java.util.TreeSet<>(approved.keySet());
        keys.addAll(posted.keySet());
        for (String k : keys) {
            BigDecimal d = posted.getOrDefault(k, Money.ZERO).subtract(approved.getOrDefault(k, Money.ZERO));
            if (d.signum() != 0) {
                out.put(k, d);
            }
        }
        return out;
    }

    /**
     * One posted vendor bill per (supplier, invoice no.) of the {@code generate} charges: each line debits the
     * landed-cost clearing account with the charge plus its tax (what the voucher credited there), the bill credits the
     * supplier's own payable. Clearing nets to zero per invoice; every supplier keeps its own document and balance.
     */
    private void raiseSupplierBills(Map<String, Object> lc, Instant voucherDate) {
        Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (Map<String, Object> ch : chargesOf(lc)) {
            if ("generate".equals(ch.get("billMode")) && ch.get("vendorBillId") == null) {
                groups.computeIfAbsent(ch.get("supplierId") + "|" + ch.get("supplierInvoiceRef"), k -> new ArrayList<>())
                        .add(ch);
            }
        }
        String clearing = clearingAccount();
        String fallbackDate = BusinessZone.day(voucherDate).toString();
        for (List<Map<String, Object>> group : groups.values()) {
            Map<String, Object> first = group.getFirst();
            // h-05 F1: re-checked under the invoice's lock — no second bill for an invoice already billed outside
            // landed cost, unless an approved duplicate override covers this voucher's entry of it.
            String supplier = (String) first.get("supplierId");
            String norm = normalize((String) first.get("supplierInvoiceRef"));
            billGuard.lock(supplier, norm);
            if (jdbc.sql("SELECT count(*) FROM \"LandedCostInvoiceRef\" WHERE \"landedCostId\" = ? AND \"supplierId\" = ?"
                    + " AND \"supplierInvoiceRefNorm\" = ? AND \"duplicateOverrideId\" IS NOT NULL")
                    .params(lc.get("id"), supplier, norm).query(Long.class).single() == 0) {
                assertNotBilled((String) first.get("supplierInvoiceRef"), supplier, norm);
            }
            List<DocumentBuilderService.LineInput> billLines = new ArrayList<>();
            String due = null;
            for (Map<String, Object> ch : group) {
                BigDecimal gross = Money.dec(ch.get("amount")).add(Money.dec(ch.get("taxAmount")));
                String desc = (ch.get("description") != null ? ch.get("description") : ch.get("kind")) + " · landed cost "
                        + lc.get("code");
                billLines.add(new DocumentBuilderService.LineInput(null, null, null, null, clearing, (String) desc,
                        BigDecimal.ONE, gross, null, null, null, null, null, null, null, false));
                if (ch.get("dueDate") != null) {
                    due = ch.get("dueDate").toString();
                }
            }
            String issue = first.get("invoiceDate") != null ? first.get("invoiceDate").toString() : fallbackDate;
            Map<String, Object> bill = bills.createPostedForLandedCost((String) first.get("supplierId"), issue,
                    due != null ? due : issue, (String) first.get("currencyCode"), first.get("exchangeRate") == null
                            ? BigDecimal.ONE : Money.dec(first.get("exchangeRate")),
                    (String) first.get("supplierInvoiceRef"), (String) lc.get("code"),
                    "Landed cost " + lc.get("code") + (lc.get("shipment") instanceof Map<?, ?> s
                            ? " · shipment " + s.get("code") : ""), billLines);
            for (Map<String, Object> ch : group) {
                jdbc.sql("UPDATE \"LandedCostCharge\" SET \"vendorBillId\" = ? WHERE id = ?")
                        .params(bill.get("id"), ch.get("id")).update();
            }
        }
    }

    /**
     * Bill mode of a charge: explicit, else {@code link} when it references a bill, {@code generate} when it names a
     * supplier and invoice number and keeps the default (clearing) credit account, otherwise {@code none}.
     */
    private static String billMode(ChargeInput c) {
        if (c.billMode() != null) {
            if ("link".equals(c.billMode()) && blank(c.vendorBillId()) == null) {
                throw ApiException.badRequest("vendorBillId is required when billMode is link");
            }
            return c.billMode();
        }
        if (blank(c.vendorBillId()) != null) {
            return "link";
        }
        return c.supplierId() != null && blank(c.supplierInvoiceRef()) != null && c.creditAccountId() == null
                ? "generate" : "none";
    }

    /**
     * Tax recoverability of a charge (ADR-S053, LC-0): irrelevant without tax; otherwise the charge's tax, else the
     * organisation default. A stated value that contradicts a derived one needs {@code landed_cost:override_tax}; with
     * nothing to derive from, the charge must state it.
     */
    private Boolean taxRecoverable(String voucherId, ChargeInput c, String kind, BigDecimal tax, String taxId) {
        if (tax.signum() == 0) {
            return Boolean.TRUE;
        }
        Boolean derived = null;
        if (taxId != null) {
            List<String> found = jdbc.sql("SELECT coalesce(recoverability, '') FROM \"Tax\" WHERE id = ? AND"
                    + " \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(taxId, org()).query(String.class).list();
            if (found.isEmpty()) {
                throw ApiException.badRequest("Tax not found");
            }
            derived = "full".equals(found.getFirst()) ? Boolean.TRUE : "none".equals(found.getFirst()) ? Boolean.FALSE
                    : null;
        }
        if (derived == null) {
            String def = settings.resolveString("costing.landedCost.taxRecoverableDefault", SettingContext.EMPTY);
            derived = "recoverable".equals(def) ? Boolean.TRUE : "non_recoverable".equals(def) ? Boolean.FALSE : null;
        }
        if (c.taxRecoverable() == null) {
            if (derived == null) {
                throw ApiException.badRequest("Charge " + label(c, kind) + ": state whether its tax is recoverable"
                        + " (no tax or default in Costing & Valuation settings says so)");
            }
            return derived;
        }
        if (derived != null && !derived.equals(c.taxRecoverable())) {
            if (!TenantContext.permissions().contains(Permissions.LANDED_COST__OVERRIDE_TAX)) {
                throw ApiException.forbidden("Charge " + label(c, kind) + ": overriding the tax recoverability needs"
                        + " landed_cost:override_tax");
            }
            audit.recordInTx(AuditInput.of("LandedCost", voucherId, "update", null, Obj.of("kind",
                    "landed_cost_tax_override", "charge", label(c, kind), "derived", derived, "stated",
                    c.taxRecoverable())));
        }
        return c.taxRecoverable();
    }

    /** Charges that become one supplier bill must share its currency and rate. */
    private static void assertBillGroups(List<Map<String, Object>> charges) {
        Map<String, Map<String, Object>> first = new HashMap<>();
        for (Map<String, Object> c : charges) {
            if (!"generate".equals(c.get("billMode"))) {
                continue;
            }
            Map<String, Object> f = first.putIfAbsent(c.get("supplierId") + "|" + c.get("supplierInvoiceRef"), c);
            if (f != null && (!Objects.equals(f.get("currencyCode"), c.get("currencyCode"))
                    || Money.dec(f.get("exchangeRate")).compareTo(Money.dec(c.get("exchangeRate"))) != 0)) {
                throw ApiException.badRequest("Charges on supplier invoice " + c.get("supplierInvoiceRef")
                        + " must share one currency and exchange rate");
            }
        }
    }

    private void assertPostable(String accountId) {
        Map<String, Object> acc = SqlRows.one(jdbc.sql("SELECT id, \"isActive\", \"isPostable\", \"deprecatedAt\", code,"
                + " name FROM \"Account\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL")
                .params(accountId, org()));
        if (acc == null) {
            throw ApiException.badRequest("Account not found");
        }
        if (!Boolean.TRUE.equals(acc.get("isActive")) || !Boolean.TRUE.equals(acc.get("isPostable"))
                || acc.get("deprecatedAt") != null) {
            throw ApiException.badRequest("Account " + acc.get("code") + " " + acc.get("name") + " cannot receive postings");
        }
    }

    /** Landed-cost clearing (2155): the freight / customs vendor bill debits it, the voucher credits it. */
    String clearingAccount() {
        return accounts.ensureByCode("2155", "Landed Cost Clearing", "current_liability", "landed_cost_clearing");
    }

    private List<Map<String, Object>> chargesOf(Map<String, Object> lc) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> charges = (List<Map<String, Object>>) lc.get("charges");
        return charges;
    }

    /**
     * h-05 F6: share-lock the voucher's receipts (id order) before the voucher row is claimed. A receipt reversal locks
     * the receipt FOR UPDATE and then re-checks for approved or posted landed cost, so whichever comes second sees the
     * other's result: the post finds the receipt reversed, or the reversal finds the voucher posted.
     */
    private void lockReceipts(String id) {
        jdbc.sql("SELECT g.id FROM \"GoodsReceiptNote\" g WHERE g.\"organizationId\" = ? AND g.id IN (SELECT"
                + " \"goodsReceiptId\" FROM \"LandedCostReceipt\" WHERE \"landedCostId\" = ? UNION SELECT \"goodsReceiptId\""
                + " FROM \"LandedCost\" WHERE id = ? AND \"organizationId\" = ?) ORDER BY g.id FOR SHARE OF g")
                .params(org(), id, id, org()).query().listOfRows();
    }

    /** h-05 F13: every receipt movement of the voucher, for {@link LandedCostLayers#lockPools}. */
    @SuppressWarnings("unchecked")
    private List<LandedCostLayers.Pool> pools(Map<String, Object> lc) {
        List<LandedCostLayers.Pool> out = new ArrayList<>();
        for (Map<String, Object> r : (List<Map<String, Object>>) lc.get("receipts")) {
            Map<String, Object> grn = SqlRows.one(jdbc.sql("SELECT id, \"receiptNumber\" FROM \"GoodsReceiptNote\" WHERE"
                    + " id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(r.get("id"), org()));
            if (grn == null || jdbc.sql("SELECT count(*) FROM \"InventoryLedger\" WHERE \"organizationId\" = ? AND"
                    + " \"referenceType\" = 'goods_receipt' AND \"referenceId\" = ? AND \"quantityChange\" > 0")
                    .params(org(), grn.get("id")).query(Long.class).single() == 0) {
                continue;
            }
            for (Unit u : units(grn)) {
                out.add(new LandedCostLayers.Pool(u.grnId(), u.group()));
            }
        }
        return out;
    }

    private Map<String, Object> lock(String id) {
        Map<String, Object> lc = SqlRows.one(jdbc.sql("SELECT id, code, status, \"journalEntryId\", \"costCenterId\","
                + " \"voucherType\", \"originalVoucherId\" FROM \"LandedCost\" WHERE id = ? AND \"organizationId\" = ? AND"
                + " \"voucherType\" IN ('voucher', 'credit') FOR UPDATE")
                .params(id, org()));
        if (lc == null) {
            throw ApiException.notFound("Landed cost voucher not found");
        }
        return lc;
    }

    private static String label(Map<String, Object> ch) {
        return ch.get("lineNumber") + " (" + ch.get("kind") + ")";
    }

    private static String label(ChargeInput c, String kind) {
        return c.description() != null ? c.description() : kind;
    }

    private static String nz(Object v) {
        return v == null ? "" : v.toString();
    }

    private static String blank(String v) {
        return v == null || v.isBlank() ? null : v;
    }
}
