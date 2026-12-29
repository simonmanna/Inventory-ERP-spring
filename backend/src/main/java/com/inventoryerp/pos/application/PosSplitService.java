package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.NOW;
import static com.inventoryerp.pos.application.PosSql.num;
import static com.inventoryerp.pos.application.PosSql.org;
import static com.inventoryerp.pos.application.PosSql.user;

import com.inventoryerp.invoicing.application.DocumentBuilderService;
import com.inventoryerp.invoicing.application.DocumentBuilderService.Totals;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Money;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.idempotency.BusinessOutcome;
import com.inventoryerp.pos.application.PosLines.Mod;
import com.inventoryerp.pos.application.PosLines.Resolved;
import com.inventoryerp.pos.domain.Order;
import com.inventoryerp.pos.domain.OrderItem;
import com.inventoryerp.pos.domain.OrderItemModifier;
import com.inventoryerp.pos.domain.SplitBill;
import com.inventoryerp.pos.domain.SplitBillItem;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Split bills on an open tab (port of {@code split/pos-split.service.ts}). */
@Service
public class PosSplitService {

    private final PosDb db;
    private final JdbcClient jdbc;
    private final AuditService audit;
    private final PosOrdersService orders;
    private final PosInvoiceService billing;
    private final PosReceiptsService receipts;
    private final DocumentBuilderService builder;
    private final TransactionTemplate tx;

    public PosSplitService(PosDb db, AuditService audit, PosOrdersService orders, PosInvoiceService billing,
            PosReceiptsService receipts, DocumentBuilderService builder, PlatformTransactionManager txm) {
        this.db = db;
        this.jdbc = db.jdbc();
        this.audit = audit;
        this.orders = orders;
        this.billing = billing;
        this.receipts = receipts;
        this.builder = builder;
        this.tx = new TransactionTemplate(txm);
    }

    /** {order, items} of the table's open tab (null order when none). */
    private Object[] loadOpenTab(String tableId) {
        Map<String, Object> link = SqlRows.one(jdbc.sql("SELECT \"orderId\" FROM \"PosTableOrder\" WHERE \"tableId\" = ?"
                + " AND \"closedAt\" IS NULL AND \"organizationId\" = ? ORDER BY \"openedAt\" DESC LIMIT 1").params(tableId, org()));
        Map<String, Object> o = link == null || link.get("orderId") == null ? null
                : db.first(Order.class, "id = ?", link.get("orderId"));
        boolean open = o != null && o.get("invoiceId") == null && TableStatus.isHeld(o.get("status"));
        if (!open) {
            return new Object[] {null, List.of()};
        }
        List<Map<String, Object>> items = db.list(OrderItem.class, "\"orderId\" = ? AND cancelled = false"
                + " ORDER BY \"lineNumber\" ASC", o.get("id"));
        PosModifiers.attach(jdbc, items, OrderItemModifier.class, "OrderItemModifier", "orderItemId");
        o.put("items", items);
        return new Object[] {o, items};
    }

    /**
     * W8: {@link #loadOpenTab} with the tab's Order row locked first. A settle bills the order under that lock and
     * checks for split bills there, so a split must take it too: otherwise a split committed after the settle checked,
     * and both went through (CI, {@code PosResilienceW6IT.splitRacesTabSettle}). Re-read after the lock, so a split
     * that waited for a settle sees the billed order and refuses.
     */
    private Object[] loadOpenTabLocked(String tableId) {
        Map<String, Object> link = SqlRows.one(jdbc.sql("SELECT \"orderId\" FROM \"PosTableOrder\" WHERE \"tableId\" = ?"
                + " AND \"closedAt\" IS NULL AND \"organizationId\" = ? ORDER BY \"openedAt\" DESC LIMIT 1").params(tableId, org()));
        if (link != null && link.get("orderId") != null) {
            jdbc.sql("SELECT id FROM \"Order\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                    .params(link.get("orderId"), org()).query().listOfRows();
        }
        return loadOpenTab(tableId);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> order(Object[] tab) {
        return (Map<String, Object>) tab[0];
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Object[] tab) {
        return (List<Map<String, Object>>) tab[1];
    }

    private List<Map<String, Object>> bills(String sourceOrderId) {
        List<Map<String, Object>> bills = db.list(SplitBill.class, "\"sourceOrderId\" = ? AND \"organizationId\" = ?"
                + " AND status::text <> 'void' ORDER BY " + BILL_ORDER, sourceOrderId, org());
        for (Map<String, Object> b : bills) {
            b.put("items", db.list(SplitBillItem.class, "\"splitBillId\" = ? ORDER BY \"createdAt\", id", b.get("id")));
        }
        return bills;
    }

    private Totals quoteSavedItems(List<Map<String, Object>> items, Map<String, Object> input) {
        return builder.prepareLines(PosLines.lineInputs(PricingPolicy.discountedLines(items, input)));
    }

    /**
     * ADR-S099: a split bill's own lines priced with its own service charge (a split bill is a dine-in bill), so each
     * split carries the charge on its share of the tab; the parts can differ from the whole-tab charge by rounding.
     */
    private Totals billTotals(List<Map<String, Object>> lines) {
        return serviceCharged(lines, Map.of()).withCharge();
    }

    private PosServiceCharge.Priced serviceCharged(List<Map<String, Object>> lines, Map<String, Object> input) {
        List<DocumentBuilderService.LineInput> inputs = PosLines.lineInputs(PricingPolicy.discountedLines(lines, input));
        Totals totals = builder.prepareLines(inputs);
        return new PosServiceCharge.Priced(totals, serviceCharge.preview(inputs, totals, "dine_in"));
    }

    private PosRounding rounding;

    /** ADR-S106: a split bill is rounded like any other bill (setter, as below). */
    @org.springframework.beans.factory.annotation.Autowired
    void setRounding(PosRounding rounding) {
        this.rounding = rounding;
    }

    private PosServiceCharge serviceCharge;

    /** ADR-S099. */
    @org.springframework.beans.factory.annotation.Autowired
    void setServiceCharge(PosServiceCharge serviceCharge) {
        this.serviceCharge = serviceCharge;
    }

    public Map<String, Object> getState(String tableId) {
        Object[] tab = loadOpenTab(tableId);
        if (order(tab) == null) {
            return Obj.of("tableId", tableId, "sourceOrderId", null, "lines", List.of(), "bills", List.of(),
                    "summary", emptySummary(), "splitActive", false);
        }
        return buildState(tableId, order(tab), items(tab), bills((String) order(tab).get("id")));
    }

    private <T> T withTableLock(String tableId, Supplier<T> fn) {
        return tx.execute(st -> {
            if (tableId != null) {
                jdbc.sql("SELECT id FROM \"PosTable\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(tableId, org())
                        .query().listOfRows();
            }
            return fn.get();
        });
    }

    private Map<String, Object> reloadState(String tableId, String sourceOrderId) {
        Object[] tab = loadOpenTab(tableId);
        return buildState(tableId, order(tab), items(tab), bills(sourceOrderId));
    }

    public Map<String, Object> addBills(String tableId, double count) {
        String orgId = org();
        int n = (int) Math.max(1, Math.min(20, Math.floor(count)));
        return withTableLock(tableId, () -> {
            Object[] tab = loadOpenTabLocked(tableId);
            if (order(tab) == null) {
                throw ApiException.badRequest("No open tab on this table to split");
            }
            if (items(tab).isEmpty()) {
                throw ApiException.badRequest("The tab is empty");
            }
            String orderId = (String) order(tab).get("id");
            long existing = db.count(SplitBill.class, "\"sourceOrderId\" = ? AND \"organizationId\" = ? AND status::text <> 'void'",
                    orderId, orgId);
            for (int i = 0; i < n; i++) {
                db.insert(SplitBill.class, Obj.of("organizationId", orgId, "tableId", tableId, "sourceOrderId", orderId,
                        "label", "Bill " + (existing + i + 1), "splitType", "item", "status", "open", "createdBy", user()));
            }
            audit.recordInTx(AuditInput.of("SplitBill", orderId, "create", null, Obj.of("tableId", tableId, "added", n)));
            return reloadState(tableId, orderId);
        });
    }

    /**
     * Atomically create N bills and distribute every source line equally.
     *
     * <p>Post-parity fix: Nest writes {@code splitType: 'equal'}, which is not a {@code SplitType} value
     * (item | even | percent), so Prisma rejects the insert and the route always answers 500. The bills are
     * written as {@code even} instead; everything else follows {@code pos-split.service.ts#splitEqually}.
     */
    public Map<String, Object> splitEqually(String tableId, double count) {
        String orgId = org();
        int n = (int) Math.max(2, Math.min(20, Math.floor(count)));
        return withTableLock(tableId, () -> {
            Object[] tab = loadOpenTabLocked(tableId);
            if (order(tab) == null) {
                throw ApiException.badRequest("No open tab on this table to split");
            }
            if (items(tab).isEmpty()) {
                throw ApiException.badRequest("The tab is empty");
            }
            if (db.count(SplitBill.class, "\"sourceOrderId\" = ? AND \"organizationId\" = ? AND status::text <> 'void'",
                    order(tab).get("id"), orgId) > 0) {
                throw ApiException.conflict("A split is already in progress. Cancel it before splitting equally.");
            }
            String orderId = (String) order(tab).get("id");
            List<String> billIds = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                billIds.add((String) db.insert(SplitBill.class, Obj.of("organizationId", orgId, "tableId", tableId,
                        "sourceOrderId", orderId, "label", "Bill " + (i + 1), "splitType", "even", "status", "open",
                        "createdBy", user())).get("id"));
            }
            for (Map<String, Object> item : items(tab)) {
                double total = num(item.get("quantity"));
                double allocated = 0;
                for (int i = 0; i < n; i++) {
                    double quantity = i == n - 1 ? fixed6(total - allocated) : fixed6(total / n);
                    allocated += quantity;
                    if (quantity > 0) {
                        upsertItem(billIds.get(i), (String) item.get("id"), quantity);
                    }
                }
            }
            for (String billId : billIds) {
                recomputeBill(billId);
            }
            audit.recordInTx(AuditInput.of("SplitBill", orderId, "create", null,
                    Obj.of("tableId", tableId, "count", n, "splitType", "even")));
            return reloadState(tableId, orderId);
        });
    }

    public Map<String, Object> assign(String billId, List<Map<String, Object>> items) {
        return mutateBill(billId, (bill, order, srcItems) -> {
            Map<String, Double> assigned = assignedByItem((String) order.get("id"));
            for (Map<String, Object> it : items) {
                Map<String, Object> src = srcItems.stream().filter(l -> l.get("id").equals(it.get("sourceItemId")))
                        .findFirst().orElse(null);
                if (src == null) {
                    throw ApiException.badRequest("Unknown source item " + it.get("sourceItemId"));
                }
                double qty = num(it.get("quantity"));
                if (!(qty > 0)) {
                    continue;
                }
                double pool = num(src.get("quantity")) - assigned.getOrDefault((String) src.get("id"), 0.0);
                if (qty > pool + 1e-6) {
                    throw ApiException.badRequest("Only " + JsFormat.str(pool) + " of \"" + src.get("description")
                            + "\" left to assign");
                }
                upsertItem((String) bill.get("id"), (String) src.get("id"), qty);
                assigned.merge((String) src.get("id"), qty, Double::sum);
            }
            audit.recordInTx(AuditInput.of("SplitBill", (String) bill.get("id"), "assign", null, Obj.of("items", items)));
        });
    }

    public Map<String, Object> unassign(String billId, List<Map<String, Object>> items) {
        return mutateBill(billId, (bill, order, srcItems) -> {
            for (Map<String, Object> it : items) {
                decrementItem((String) bill.get("id"), (String) it.get("sourceItemId"), num(it.get("quantity")));
            }
            audit.recordInTx(AuditInput.of("SplitBill", (String) bill.get("id"), "unassign", null, Obj.of("items", items)));
        });
    }

    private Map<String, Object> bill(String id) {
        return db.first(SplitBill.class, "id = ? AND \"organizationId\" = ?", id, org());
    }

    public Map<String, Object> move(String fromBillId, String toBillId, List<Map<String, Object>> items) {
        if (fromBillId.equals(toBillId)) {
            throw ApiException.badRequest("Source and target bills are the same");
        }
        Map<String, Object> from = bill(fromBillId);
        Map<String, Object> to = bill(toBillId);
        if (from == null || to == null) {
            throw ApiException.notFound("Bill not found");
        }
        if (!from.get("tableId").equals(to.get("tableId"))) {
            throw ApiException.badRequest("Bills belong to different tables");
        }
        return withTableLock((String) from.get("tableId"), () -> {
            assertOpen(bill(fromBillId));
            assertOpen(bill(toBillId));
            for (Map<String, Object> it : items) {
                double qty = num(it.get("quantity"));
                decrementItem(fromBillId, (String) it.get("sourceItemId"), qty);
                upsertItem(toBillId, (String) it.get("sourceItemId"), qty);
            }
            recomputeBill(fromBillId);
            recomputeBill(toBillId);
            audit.recordInTx(AuditInput.of("SplitBill", toBillId, "assign", null, Obj.of("from", fromBillId, "items", items)));
            return reloadState((String) from.get("tableId"), (String) from.get("sourceOrderId"));
        });
    }

    public Map<String, Object> merge(String targetBillId, String sourceBillId) {
        if (targetBillId.equals(sourceBillId)) {
            throw ApiException.badRequest("Cannot merge a bill into itself");
        }
        Map<String, Object> target = bill(targetBillId);
        Map<String, Object> source = bill(sourceBillId);
        if (target == null || source == null) {
            throw ApiException.notFound("Bill not found");
        }
        if (!target.get("tableId").equals(source.get("tableId"))) {
            throw ApiException.badRequest("Bills belong to different tables");
        }
        return withTableLock((String) target.get("tableId"), () -> {
            assertOpen(bill(targetBillId));
            assertOpen(bill(sourceBillId));
            for (Map<String, Object> it : db.list(SplitBillItem.class, "\"splitBillId\" = ?", sourceBillId)) {
                upsertItem(targetBillId, (String) it.get("sourceItemId"), num(it.get("quantity")));
            }
            jdbc.sql("DELETE FROM \"SplitBill\" WHERE id = ?").param(sourceBillId).update();
            recomputeBill(targetBillId);
            audit.recordInTx(AuditInput.of("SplitBill", targetBillId, "merge", null, Obj.of("sourceBillId", sourceBillId)));
            return reloadState((String) target.get("tableId"), (String) target.get("sourceOrderId"));
        });
    }

    public Map<String, Object> deleteBill(String billId) {
        Map<String, Object> b = bill(billId);
        if (b == null) {
            throw ApiException.notFound("Bill not found");
        }
        return withTableLock((String) b.get("tableId"), () -> {
            assertOpen(bill(billId));
            jdbc.sql("DELETE FROM \"SplitBill\" WHERE id = ?").param(billId).update();
            audit.recordInTx(AuditInput.of("SplitBill", billId, "delete", null, Obj.of("tableId", b.get("tableId"))));
            return reloadState((String) b.get("tableId"), (String) b.get("sourceOrderId"));
        });
    }

    public Map<String, Object> cancelSplit(String tableId) {
        return withTableLock(tableId, () -> {
            Object[] tab = loadOpenTab(tableId);
            if (order(tab) == null) {
                return buildState(tableId, null, List.of(), List.of());
            }
            String orderId = (String) order(tab).get("id");
            jdbc.sql("DELETE FROM \"SplitBill\" WHERE \"sourceOrderId\" = ? AND status = 'open' AND \"organizationId\" = ?")
                    .params(orderId, org()).update();
            audit.recordInTx(AuditInput.of("SplitBill", orderId, "cancel", null, Obj.of("kind", "cancel_split",
                    "tableId", tableId)));
            return reloadState(tableId, orderId);
        });
    }

    /** Settle one bill into its own invoice and take payment (idempotent per bill). */
    public Map<String, Object> settleBill(String billId, Map<String, Object> dto) {
        if (Boolean.TRUE.equals(dto.get("allowPartial"))) {
            throw ApiException.badRequest("Pay each split bill in full");
        }
        Object cashSessionId = dto.get("cashSessionId");
        if (!PosSql.truthy(cashSessionId)) {
            throw ApiException.badRequest("Select an open register before settling a split bill");
        }
        String orgId = org();
        Map<String, Object> result = tx.execute(st -> {
            jdbc.sql("SELECT id FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                    .params(cashSessionId, orgId).query().listOfRows();
            String status = jdbc.sql("SELECT status::text FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(cashSessionId, orgId).query(String.class).optional().orElse(null);
            if (!"open".equals(status)) {
                throw ApiException.badRequest("The selected register is closed");
            }
            Map<String, Object> header = bill(billId);
            if (header == null) {
                throw ApiException.notFound("Bill not found");
            }
            jdbc.sql("SELECT id FROM \"PosTable\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                    .params(header.get("tableId"), orgId).query().listOfRows();
            jdbc.sql("SELECT id FROM \"Order\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                    .params(header.get("sourceOrderId"), orgId).query().listOfRows();
            Map<String, Object> bill = bill(billId);
            bill.put("items", db.list(SplitBillItem.class, "\"splitBillId\" = ? ORDER BY \"createdAt\", id", billId));
            if ("void".equals(bill.get("status"))) {
                throw ApiException.badRequest("Bill was cancelled");
            }
            if (bill.get("invoiceId") != null) {
                Map<String, Object> invoice = SqlRows.one(jdbc.sql("SELECT \"invoiceNumber\", \"settlementStatus\"::text AS s,"
                        + " \"amountTendered\", \"amountPaid\" FROM \"Invoice\" WHERE id = ? AND \"organizationId\" = ?")
                        .params(bill.get("invoiceId"), orgId));
                if (invoice == null || !"settled".equals(invoice.get("s"))) {
                    throw ApiException.conflict("Review this legacy split invoice before collecting more payment");
                }
                BigDecimal paid = PosSql.dec(invoice.get("amountPaid"));
                BigDecimal tendered = invoice.get("amountTendered") != null ? PosSql.dec(invoice.get("amountTendered")) : paid;
                Map<String, Object> receipt = receipts.resolveInvoice((String) bill.get("invoiceId"));
                Object given = receipt.get("changeGiven"); // ADR-S106
                return Obj.of("billId", billId, "invoiceId", bill.get("invoiceId"), "invoiceNumber", invoice.get("invoiceNumber"),
                        "settlementStatus", "settled", "change", given != null ? given
                                : PosSql.js(Money.max(BigDecimal.ZERO, tendered.subtract(paid)
                                        .subtract(PosReceiptsService.cashTip(receipt)))), "tableClosed", false,
                        "alreadySettled", true);
            }
            Object[] tab = loadOpenTab((String) bill.get("tableId"));
            Map<String, Object> order = order(tab);
            List<Map<String, Object>> items = items(tab);
            if (order == null || !order.get("id").equals(bill.get("sourceOrderId"))) {
                throw ApiException.conflict("The tab changed since this split started");
            }
            if (order.get("cashSessionId") != null && !order.get("cashSessionId").equals(cashSessionId)) {
                throw ApiException.conflict("The tab belongs to a different register session");
            }
            Map<String, Double> assigned = assignedByItem((String) order.get("id"));
            for (Map<String, Object> item : items) {
                if (assigned.getOrDefault((String) item.get("id"), 0.0) > num(item.get("quantity")) + 0.000001) {
                    throw ApiException.conflict("Split quantities exceed the current saved order");
                }
            }
            List<Map<String, Object>> lines = resolvedBillLines(bill, items, order);
            if (lines.isEmpty()) {
                throw ApiException.badRequest("This bill has no items");
            }
            BigDecimal due = billTotals(lines).total();
            BigDecimal plain = rounding.target(due, PosRounding.Paid.NO_CASH);
            if (dto.get("expectedTotal") != null && Math.abs(due.doubleValue() - num(dto.get("expectedTotal"))) > 0.000001
                    && Math.abs(plain.doubleValue() - num(dto.get("expectedTotal"))) > 0.000001) {
                throw ApiException.conflict("The split price changed. Refresh the bill before paying");
            }
            List<Resolved> resolved = new ArrayList<>();
            lines.forEach(l -> resolved.add(toResolved(l)));
            Map<String, Object> billOrder = orders.createOrderFromResolved("dine_in", (String) bill.get("tableId"),
                    "pos_split_bill", bill.get("partnerId") != null ? (String) bill.get("partnerId") : (String) order.get("partnerId"),
                    (String) order.get("pricelistId"), (String) cashSessionId, (String) order.get("branchId"), null,
                    resolved);
            Map<String, Object> genDto = new LinkedHashMap<>();
            genDto.put("expectedTotal", plain.doubleValue());
            genDto.put("cashSessionId", cashSessionId);
            genDto.put("paid", billing.paidBy(dto)); // rounded for what of it is paid in cash, like any other bill
            // R-series: a manager's approval of this bill (a discount over the limit, a line below cost)
            for (String k : List.of("occurredAt", "overrideById", "overridePin", "belowCostReason")) {
                if (dto.get(k) != null) {
                    genDto.put(k, dto.get(k));
                }
            }
            Map<String, Object> invoice = billing.generatePosInvoice((String) billOrder.get("id"), genDto, true);
            Map<String, Object> pay = billing.receivePayment((String) invoice.get("id"), dto, true);
            db.update(SplitBill.class, Obj.of("status", "settled", "invoiceId", invoice.get("id"), "settledAt", PosDb.raw(NOW),
                    "subtotal", invoice.get("subtotal"), "totalAmount", invoice.get("totalAmount"),
                    "amountPaid", invoice.get("totalAmount")), "id = ?", billId);
            audit.recordInTx(AuditInput.of("SplitBill", billId, "post", null, Obj.of("invoiceId", invoice.get("id"))));
            long open = db.count(SplitBill.class, "\"sourceOrderId\" = ? AND \"organizationId\" = ? AND status = 'open'",
                    order.get("id"), orgId);
            boolean tableClosed = open == 0 && items.stream().allMatch(item -> Math.abs(num(item.get("quantity"))
                    - assigned.getOrDefault((String) item.get("id"), 0.0)) < 0.000001);
            if (tableClosed) {
                db.update(Order.class, Obj.of("status", "closed", "closedAt", PosDb.raw(NOW), "version", PosDb.raw("version + 1")),
                        "id = ?", order.get("id"));
                db.updateMany(com.inventoryerp.pos.domain.PosTableOrder.class, Obj.of("closedAt", PosDb.raw(NOW)),
                        "\"orderId\" = ? AND \"closedAt\" IS NULL AND \"organizationId\" = ?", order.get("id"), orgId);
                TableStatus.recompute(jdbc, orgId, (String) bill.get("tableId"));
            }
            Map<String, Object> outcome = Obj.of("billId", billId, "invoiceId", invoice.get("id"),
                    "invoiceNumber", invoice.get("invoiceNumber"), "settlementStatus", pay.get("settlementStatus"),
                    "change", pay.get("change"), "tableClosed", tableClosed);
            BusinessOutcome.record(jdbc, outcome, true);
            return outcome;
        });
        billing.afterExternalPaymentCommit((String) result.get("invoiceId"));
        Map<String, Object> out = new LinkedHashMap<>(result);
        try {
            out.put("receiptHtml", receipts.buildHtmlReceipt((String) result.get("invoiceId")));
        } catch (RuntimeException ignored) {
            // committed already
        }
        return out;
    }

    private static Resolved toResolved(Map<String, Object> l) {
        List<Mod> mods = new ArrayList<>();
        for (Object o : PosSql.list(l.get("modifiers"))) {
            Map<String, Object> m = PosSql.map(o);
            mods.add(new Mod((String) m.get("modifierId"), (String) m.get("name"), (String) m.get("kitchenPrintName"),
                    num(m.get("priceDelta"))));
        }
        return new Resolved((String) l.get("productId"), (String) l.get("menuItemId"), (String) l.get("comboId"),
                (String) l.get("description"), num(l.get("quantity")), num(l.get("unitPrice")), (String) l.get("taxId"),
                l.get("discountPercent") == null ? 0 : num(l.get("discountPercent")), (String) l.get("discountType"),
                l.get("discountAmount") == null ? null : num(l.get("discountAmount")), (String) l.get("discountReason"),
                (String) l.get("note"), (Boolean) l.get("taxInclusive"), mods, (String) l.get("variantId"),
                (String) l.get("variantName"), PosSql.strings(l.get("accompanimentNames")),
                PosSql.strings(l.get("accompanimentOptionIds")), l.get("course") == null ? null : num(l.get("course")), false,
                true, new PosLines.Extras(null, null, l.get("originalUnitPrice") == null ? null
                        : num(l.get("originalUnitPrice")), (String) l.get("priceOverrideReason"),
                        (String) l.get("priceOverrideBy"))); // a price somebody typed stays one on the split bill
    }

    private List<Map<String, Object>> resolvedBillLines(Map<String, Object> bill, List<Map<String, Object>> items,
            Map<String, Object> order) {
        List<Map<String, Object>> in = new ArrayList<>();
        for (Map<String, Object> item : items) {
            Map<String, Object> l = new LinkedHashMap<>(item);
            l.put("quantity", num(item.get("quantity")));
            l.put("unitPrice", num(item.get("unitPrice")));
            l.put("discountPercent", num(item.get("discountPercent")));
            l.put("discountAmount", num(item.get("discountAmount")));
            in.add(l);
        }
        List<Map<String, Object>> all = PricingPolicy.discountedLines(in, order);
        Map<String, List<Object[]>> cover = coverage((String) order.get("id"));
        Integer scale = currencyScale();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : PosSql.list(bill.get("items"))) {
            Map<String, Object> a = PosSql.map(o);
            Map<String, Object> src = all.stream().filter(i -> i.get("id").equals(a.get("sourceItemId"))).findFirst().orElse(null);
            double quantity = num(a.get("quantity"));
            if (src == null || !Double.isFinite(quantity) || quantity <= 0 || quantity > num(src.get("quantity"))) {
                throw ApiException.conflict("Invalid split quantity or missing source item");
            }
            Map<String, Object> l = new LinkedHashMap<>(src);
            l.put("quantity", quantity);
            l.put("discountAmount", Money.div(PosSql.dec(src.get("discountAmount")).multiply(PosSql.decOf(quantity)),
                    PosSql.dec(src.get("quantity"))).setScale(6, RoundingMode.HALF_UP).doubleValue());
            l.put("discountReason", src.get("discountReason") != null ? src.get("discountReason") : order.get("discountReason"));
            List<Map<String, Object>> mods = new ArrayList<>();
            for (Object m : PosSql.list(src.get("modifiers"))) {
                Map<String, Object> mm = new LinkedHashMap<>(PosSql.map(m));
                mm.put("priceDelta", num(mm.get("priceDelta")));
                mods.add(mm);
            }
            l.put("modifiers", mods);
            if (scale != null) {
                roundShare(l, src, (String) bill.get("id"), cover.getOrDefault((String) src.get("id"), List.of()), scale);
            }
            out.add(l);
        }
        return out;
    }

    /** Bills in a stable order: created, then "Bill 2" before "Bill 10", then id. The last one takes remainders. */
    private static final String BILL_ORDER = "\"createdAt\" ASC, length(label), label, id";

    /** Per source line, the non-void bills holding a share of it: {billId, quantity}, in {@link #BILL_ORDER}. */
    private Map<String, List<Object[]>> coverage(String sourceOrderId) {
        Map<String, List<Object[]>> out = new LinkedHashMap<>();
        if (sourceOrderId == null) {
            return out;
        }
        jdbc.sql("SELECT i.\"sourceItemId\", b.id AS \"billId\", i.quantity FROM \"SplitBillItem\" i JOIN \"SplitBill\" b"
                + " ON b.id = i.\"splitBillId\" WHERE b.\"sourceOrderId\" = ? AND b.\"organizationId\" = ?"
                + " AND b.status::text <> 'void' ORDER BY b.\"createdAt\" ASC, length(b.label), b.label, b.id")
                .params(sourceOrderId, org()).query().listOfRows()
                .forEach(r -> out.computeIfAbsent((String) r.get("sourceItemId"), k -> new ArrayList<>())
                        .add(new Object[] {r.get("billId"), PosSql.dec(r.get("quantity"))}));
        return out;
    }

    /**
     * POS W8 (owner decision 2026-11-30, pilot drill §2.8): a bill's share of a line is in whole currency units. A share
     * of a line split across bills is its net amount × quantity share, rounded half-up to the currency's decimals; once
     * the whole line is assigned, the last bill takes the remainder, so the bills add up to the tab exactly
     * (35,000 / 3 → 11,667 / 11,667 / 11,666). The share keeps its quantity (stock and assignment stay exact); the amount
     * is carried by a whole unit price and a fixed discount, so quantity × price has at most 6 decimals and
     * {@code quantity × unitPrice − discount} is the rounded share exactly. The price is raised above the menu price
     * only when the share was rounded up (the discount then takes back the fraction). A whole line on one bill is left
     * as it is.
     */
    private static void roundShare(Map<String, Object> l, Map<String, Object> src, String billId, List<Object[]> cover,
            int scale) {
        BigDecimal q = PosSql.decOf(num(l.get("quantity")));
        BigDecimal whole = PosSql.decOf(num(src.get("quantity")));
        if (q.compareTo(whole) >= 0 || whole.signum() <= 0) {
            return;
        }
        BigDecimal price = PosSql.dec(src.get("unitPrice"));
        BigDecimal net = whole.multiply(price).subtract(PosSql.dec(src.get("discountAmount")));
        BigDecimal assigned = BigDecimal.ZERO;
        for (Object[] c : cover) {
            assigned = assigned.add((BigDecimal) c[1]);
        }
        boolean full = assigned.subtract(whole).abs().compareTo(new BigDecimal("0.000001")) <= 0;
        boolean last = !cover.isEmpty() && billId.equals(cover.getLast()[0]);
        BigDecimal target;
        if (full && last) {
            target = net;
            for (Object[] c : cover.subList(0, cover.size() - 1)) {
                target = target.subtract(share(net, (BigDecimal) c[1], whole, scale));
            }
        } else {
            target = share(net, q, whole, scale);
        }
        if (target.signum() < 0) {
            return;
        }
        BigDecimal unit = price;
        if (q.multiply(unit).compareTo(target) < 0) {
            unit = Money.div(target, q);
        }
        if (unit.stripTrailingZeros().scale() > 0) {
            unit = unit.setScale(0, RoundingMode.CEILING);
        }
        BigDecimal discount = q.multiply(unit).subtract(target);
        l.put("unitPrice", unit.doubleValue());
        l.put("discountType", "fixed_amount");
        l.put("discountPercent", 0.0);
        l.put("discountAmount", discount.stripTrailingZeros().doubleValue());
        if (discount.signum() > 0 && (l.get("discountReason") == null || l.get("discountReason").toString().isBlank())) {
            l.put("discountReason", "Split rounding");
        }
    }

    private static BigDecimal share(BigDecimal net, BigDecimal q, BigDecimal whole, int scale) {
        return Money.div(net.multiply(q), whole).setScale(scale, RoundingMode.HALF_UP);
    }

    /** The organisation currency's decimals (as the document engine rounds tax), or null when unknown. */
    private Integer currencyScale() {
        String code = jdbc.sql("SELECT \"currencyCode\" FROM \"Organization\" WHERE id = ?").param(org())
                .query(String.class).optional().orElse(null);
        return code == null ? null : jdbc.sql("SELECT \"decimalPlaces\" FROM \"Currency\" WHERE code = ?").param(code)
                .query(Integer.class).optional().orElse(null);
    }

    interface BillFn {
        void run(Map<String, Object> bill, Map<String, Object> order, List<Map<String, Object>> items);
    }

    private Map<String, Object> mutateBill(String billId, BillFn fn) {
        Map<String, Object> b = bill(billId);
        if (b == null) {
            throw ApiException.notFound("Bill not found");
        }
        return withTableLock((String) b.get("tableId"), () -> {
            Map<String, Object> locked = bill(billId);
            assertOpen(locked);
            Object[] tab = loadOpenTab((String) b.get("tableId"));
            if (order(tab) == null || !order(tab).get("id").equals(b.get("sourceOrderId"))) {
                throw ApiException.conflict("The tab changed — cancel the split and retry");
            }
            fn.run(locked, order(tab), items(tab));
            recomputeBill(billId);
            return reloadState((String) b.get("tableId"), (String) b.get("sourceOrderId"));
        });
    }

    private static void assertOpen(Map<String, Object> bill) {
        if (bill == null) {
            throw ApiException.notFound("Bill not found");
        }
        if ("settled".equals(bill.get("status"))) {
            throw ApiException.conflict("That bill is already paid and cannot be changed");
        }
        if ("void".equals(bill.get("status"))) {
            throw ApiException.conflict("That bill was cancelled");
        }
    }

    /** JS {@code Number(x.toFixed(6))}. */
    private static double fixed6(double x) {
        return BigDecimal.valueOf(x).setScale(6, RoundingMode.HALF_UP).doubleValue();
    }

    private void upsertItem(String billId, String sourceItemId, double qty) {
        if (!(qty > 0)) {
            return;
        }
        Map<String, Object> existing = db.first(SplitBillItem.class, "\"splitBillId\" = ? AND \"sourceItemId\" = ?", billId,
                sourceItemId);
        if (existing != null) {
            jdbc.sql("UPDATE \"SplitBillItem\" SET quantity = ? WHERE id = ?")
                    .params(SqlRows.dec(existing, "quantity").add(PosSql.decOf(qty)), existing.get("id")).update();
        } else {
            db.insert(SplitBillItem.class, Obj.of("organizationId", org(), "splitBillId", billId, "sourceItemId", sourceItemId,
                    "quantity", PosSql.decOf(qty)));
        }
    }

    private void decrementItem(String billId, String sourceItemId, double qty) {
        if (!(qty > 0)) {
            return;
        }
        Map<String, Object> existing = db.first(SplitBillItem.class, "\"splitBillId\" = ? AND \"sourceItemId\" = ?", billId,
                sourceItemId);
        if (existing == null) {
            throw ApiException.badRequest("That item is not on this bill");
        }
        double next = num(existing.get("quantity")) - qty;
        if (next < -1e-6) {
            throw ApiException.badRequest("Bill only has " + JsFormat.str(num(existing.get("quantity"))) + " of that item");
        }
        if (next <= 1e-6) {
            jdbc.sql("DELETE FROM \"SplitBillItem\" WHERE id = ?").param(existing.get("id")).update();
        } else {
            jdbc.sql("UPDATE \"SplitBillItem\" SET quantity = ? WHERE id = ?").params(PosSql.decOf(next), existing.get("id"))
                    .update();
        }
    }

    private void recomputeBill(String billId) {
        Map<String, Object> bill = bill(billId);
        if (bill == null) {
            return;
        }
        bill.put("items", db.list(SplitBillItem.class, "\"splitBillId\" = ? ORDER BY \"createdAt\", id", billId));
        Object[] tab = loadOpenTab((String) bill.get("tableId"));
        Map<String, Object> order = order(tab) == null ? Map.of() : order(tab);
        Totals totals = billTotals(resolvedBillLines(bill, items(tab), order));
        db.update(SplitBill.class, Obj.of("subtotal", totals.subtotal(), "totalAmount", totals.total()), "id = ?", billId);
    }

    private Map<String, Double> assignedByItem(String sourceOrderId) {
        Map<String, Double> map = new HashMap<>();
        for (Map<String, Object> b : bills(sourceOrderId)) {
            for (Object o : PosSql.list(b.get("items"))) {
                Map<String, Object> it = PosSql.map(o);
                map.merge((String) it.get("sourceItemId"), num(it.get("quantity")), Double::sum);
            }
        }
        return map;
    }

    private Map<String, Object> buildState(String tableId, Map<String, Object> order, List<Map<String, Object>> items,
            List<Map<String, Object>> bills) {
        PosServiceCharge.Priced charged = serviceCharged(items, order == null ? Map.of() : order);
        Totals priced = charged.totals();
        Map<String, Double> lineTotals = new HashMap<>();
        for (int i = 0; i < items.size(); i++) {
            lineTotals.put((String) items.get(i).get("id"), priced.prepared().get(i).total().doubleValue());
        }
        Map<String, Double> assigned = new HashMap<>();
        for (Map<String, Object> b : bills) {
            for (Object o : PosSql.list(b.get("items"))) {
                Map<String, Object> it = PosSql.map(o);
                assigned.merge((String) it.get("sourceItemId"), num(it.get("quantity")), Double::sum);
            }
        }
        List<Map<String, Object>> outLines = new ArrayList<>();
        double tableTotal = 0;
        double unassignedTotal = 0;
        boolean fully = !items.isEmpty();
        for (Map<String, Object> l : items) {
            double a = assigned.getOrDefault((String) l.get("id"), 0.0);
            double qty = num(l.get("quantity"));
            double lineTotal = lineTotals.getOrDefault((String) l.get("id"), 0.0);
            double un = Math.max(0, qty - a);
            List<Object> mods = new ArrayList<>();
            PosSql.list(l.get("modifiers")).forEach(m -> mods.add(PosSql.map(m).get("name")));
            outLines.add(Obj.of("id", l.get("id"), "description", l.get("description"), "quantity", PosSql.js(qty),
                    "unitPrice", PosSql.js(l.get("unitPrice")), "discountPercent", PosSql.js(l.get("discountPercent")),
                    "lineTotal", PosSql.js(lineTotal), "assignedQty", PosSql.js(a), "unassignedQty", PosSql.js(un),
                    "modifiers", mods));
            tableTotal += lineTotal;
            unassignedTotal += (un / (qty == 0 ? 1 : qty)) * lineTotal;
            if (!(un < 1e-6)) {
                fully = false;
            }
        }
        List<Map<String, Object>> outBills = new ArrayList<>();
        double assignedTotal = 0;
        double paidTotal = 0;
        List<String> paidInvoices = new ArrayList<>();
        int openBills = 0;
        for (Map<String, Object> b : bills) {
            List<Map<String, Object>> bi = new ArrayList<>();
            for (Object o : PosSql.list(b.get("items"))) {
                Map<String, Object> it = PosSql.map(o);
                Map<String, Object> src = items.stream().filter(l -> l.get("id").equals(it.get("sourceItemId"))).findFirst()
                        .orElse(null);
                double qty = num(it.get("quantity"));
                double srcQty = src == null ? 0 : num(src.get("quantity"));
                double ratio = src != null && srcQty != 0 ? qty / srcQty : 0;
                bi.add(Obj.of("sourceItemId", it.get("sourceItemId"), "description", src == null ? "(removed)"
                        : src.get("description"), "quantity", PosSql.js(qty), "lineTotal",
                        PosSql.js(src == null ? 0 : lineTotals.getOrDefault((String) src.get("id"), 0.0) * ratio)));
            }
            double total = num(b.get("totalAmount"));
            assignedTotal += total;
            if ("settled".equals(b.get("status"))) {
                paidTotal += total;
                paidInvoices.add((String) b.get("invoiceId"));
            }
            if ("open".equals(b.get("status"))) {
                openBills++;
            }
            Map<String, Object> bill = Obj.of("id", b.get("id"), "label", b.get("label"), "status", b.get("status"),
                    "splitType", b.get("splitType"), "partnerId", b.get("partnerId"), "invoiceId", b.get("invoiceId"),
                    "totalAmount", PosSql.js(total), "amountPaid", PosSql.js(b.get("amountPaid")), "items", bi);
            if ("open".equals(b.get("status")) && rounding.active()) {
                bill.put("rounding", rounding.quoteView(PosSql.dec(b.get("totalAmount")))); // as on a quote; additive
            }
            outBills.add(bill);
        }
        return Obj.of("tableId", tableId, "sourceOrderId", order == null ? null : order.get("id"), "lines", outLines,
                "bills", outBills, "summary", summary(tableTotal + serviceChargeTotal(charged), assignedTotal,
                        unassignedTotal, paidTotal, roundingOf(paidInvoices), fully, openBills, charged),
                "splitActive", !bills.isEmpty());
    }

    /** What the settled bills were rounded by: more was paid than their share of the tab, or less. */
    private double roundingOf(List<String> invoiceIds) {
        return invoiceIds.isEmpty() ? 0 : jdbc.sql("SELECT coalesce(sum(total), 0) FROM \"InvoiceItem\" WHERE"
                        + " \"invoiceId\" IN (:ids) AND \"organizationId\" = :org AND \"lineKind\" = :kind")
                .param("ids", invoiceIds).param("org", org()).param("kind", PosRounding.LINE_KIND)
                .query(BigDecimal.class).single().doubleValue();
    }

    /** The tab's whole service charge with its tax (0 when none applies). */
    private static double serviceChargeTotal(PosServiceCharge.Priced charged) {
        return charged.charge() == null ? 0 : charged.charge().line().total().doubleValue();
    }

    private static Map<String, Object> summary(double tableTotal, double assignedTotal, double unassignedTotal,
            double paidTotal, double paidRounding, boolean fully, int openBills, PosServiceCharge.Priced charged) {
        Map<String, Object> out = Obj.of("tableTotal", PosSql.js(tableTotal), "assignedTotal", PosSql.js(assignedTotal),
                        "unassignedTotal", PosSql.js(Math.max(0, unassignedTotal)), "paidTotal", PosSql.js(paidTotal),
                        "outstandingTotal", PosSql.js(Math.max(0, tableTotal - (paidTotal - paidRounding))),
                        "fullyAssigned", fully,
                        "openBills", openBills);
        if (charged.charge() != null) {
            out.put("serviceCharge", charged.charge().toMap()); // ADR-S099: additive
        }
        return out;
    }

    private static Map<String, Object> emptySummary() {
        return Obj.of("tableTotal", 0, "assignedTotal", 0, "unassignedTotal", 0, "paidTotal", 0, "outstandingTotal", 0,
                "fullyAssigned", false, "openBills", 0);
    }

    static BigDecimal zero() {
        return BigDecimal.ZERO;
    }
}
