package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.blank;
import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;

import com.inventoryerp.invoicing.application.InvoiceService;
import com.inventoryerp.invoicing.application.PaymentService;
import com.inventoryerp.invoicing.application.PaymentService.AllocationInput;
import com.inventoryerp.invoicing.application.PaymentService.PaymentInput;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.common.Savepoints;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * Direct sales (V852, docs/spec/sales-direct.md): a sale registered in one step. A direct sale is a sales order
 * ({@code saleType = 'direct'}) and every step runs the order's own services in the caller's transaction, sales order
 * locked first: create → approval per {@code directSaleApproval} → confirm (credit per {@code directSaleCreditLimit})
 * → invoice the ordered quantities and post it → receipts for the tenders → deliver (customer collects; unless
 * "deliver later"). Nothing is kept when any step refuses.
 */
@Service
public class DirectSaleService {

    private static final BigDecimal CENT = new BigDecimal("0.005");

    private final SalesDb db;
    private final SalesOrderService orders;
    private final SalesSettingsService settings;
    private final SalesBillingService billing;
    private final SalesDeliveryService deliveries;
    private final InvoiceService invoices;
    private final PaymentService payments;
    private final AuditService audit;
    private final SalesHandoverService handovers;

    public DirectSaleService(SalesDb db, SalesOrderService orders, SalesSettingsService settings,
            SalesBillingService billing, SalesDeliveryService deliveries, InvoiceService invoices,
            PaymentService payments, AuditService audit, SalesHandoverService handovers) {
        this.db = db;
        this.orders = orders;
        this.settings = settings;
        this.billing = billing;
        this.deliveries = deliveries;
        this.invoices = invoices;
        this.payments = payments;
        this.audit = audit;
        this.handovers = handovers;
    }

    /** One tender of a cash (or part-paid credit) sale: a payment mode of {@code GET /sales/orders/payment-modes}. */
    record Tender(String paymentModeId, String kind, String accountId, String label, BigDecimal amount,
            String reference) {}

    /**
     * Register a direct sale: the order body of {@code POST /sales/orders} (customer, lines, paymentMode, payment terms,
     * warehouse …) plus {@code deliverLater}, {@code tenders: [{paymentModeId, amount, reference}]} and {@code handover}
     * (the delivery details of {@code PATCH /sales/orders/{id}/handover}). Returns the sale with {@code directSale: {stage, invoiceId, receipts, change}}.
     */
    @Transactional
    public Map<String, Object> register(Map<String, Object> in) {
        Map<String, Object> rules = settings.settings();
        Map<String, Object> body = new LinkedHashMap<>(in);
        Object rawTenders = body.remove("tenders");
        Object handover = body.remove("handover");
        deliverLaterAllowed(body, rules);
        body.put("saleType", SalesOrderService.DIRECT);
        body.putIfAbsent("paymentMode", str(rules.get("directSaleDefaultMode")) == null ? "cash"
                : str(rules.get("directSaleDefaultMode")));
        List<Tender> tenders = tenders(rawTenders);
        Map<String, Object> sale = orders.create(body);
        String id = str(sale.get("id"));
        // the tenders are checked against the saved total before anything else happens
        checkTenders(sale, tenders);
        saveHandover(id, handover);
        keepTenders(id, tenders);
        return confirmAndFinish(id, sale, tenders, rules);
    }

    /**
     * The order preview as a direct sale (nothing kept), plus {@code directSale: {outcome, reasons}}: whether
     * confirming would complete the sale, send it for approval or be refused. {@code orderId} = a saved draft (with
     * {@code lines}: its unsaved edits). Not transactional itself: the preview rolls its own transaction back.
     */
    public Map<String, Object> preview(Map<String, Object> in) {
        Map<String, Object> body = new LinkedHashMap<>(in);
        BigDecimal paid = tendered(body.remove("tenders"));
        body.remove("handover");
        String orderId = str(body.remove("orderId"));
        Map<String, Object> o;
        if (blank(orderId)) {
            body.put("saleType", SalesOrderService.DIRECT);
            o = orders.preview(null, body);
        } else {
            o = body.containsKey("lines") ? orders.preview(orderId, body) : orders.get(orderId);
            if (!SalesOrderService.isDirect(o)) {
                throw ApiException.badRequest("Only a direct sale can be previewed here");
            }
        }
        o.put("directSale", orders.directOutcome(blank(orderId) ? null : orderId, o, paid));
        return o;
    }

    // ------------------------------------------------------------------ the payment of a sale that waits

    /**
     * Keep the tenders with the sale until it is completed: an approval may come between, and the credit check counts
     * only what they leave on credit. {@link #finish} turns them into receipts and clears them.
     */
    private void keepTenders(String id, List<Tender> tenders) {
        Object kept = tenders.isEmpty() ? null : SalesDb.jsonb(Obj.of("tenders", tenders.stream().map(t -> Obj.of(
                "paymentModeId", t.paymentModeId(), "label", t.label(), "amount", t.amount().toPlainString(), "reference",
                t.reference())).toList(), "takenById", SalesDb.user(), "takenAt", Instant.now().toString()));
        db.patch("SalesOrder", id, Obj.of("plannedTenders", kept), false);
    }

    private static List<?> plannedList(Object planned) {
        return planned instanceof JsonNode n ? SalesDb.jsonList(n.get("tenders")) : List.of();
    }

    /** Sum of the tenders kept with a sale ({@code SalesOrder.plannedTenders}). */
    static BigDecimal plannedTotal(Object planned) {
        return tendered(plannedList(planned));
    }

    /** Sum of the tender amounts typed so far; a line that is not complete yet counts as nothing. */
    private static BigDecimal tendered(Object raw) {
        BigDecimal sum = BigDecimal.ZERO;
        if (raw instanceof List<?> list) {
            for (Object t : list) {
                if (t instanceof Map<?, ?> m && m.get("amount") != null) {
                    sum = sum.add(amount(m.get("amount")).max(BigDecimal.ZERO));
                }
            }
        }
        return sum;
    }

    private static BigDecimal amount(Object v) {
        try {
            return dec(v);
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("Every tender needs an amount greater than 0");
        }
    }

    /** The draft, confirmed and finished; or left waiting for its commercial or credit approval. */
    private Map<String, Object> confirmAndFinish(String id, Map<String, Object> sale, List<Tender> tenders,
            Map<String, Object> rules) {
        if ("required".equals(sale.get("approvalStatus"))) {
            if ("refuse".equals(rules.get("directSaleApproval"))) {
                throw ApiException.badRequest("This sale needs approval and cannot be registered: "
                        + String.join("; ", SalesDb.strings(sale.get("approvalReasons"))));
            }
            orders.submitApproval(id, null);
            return result(id, null, List.of(), BigDecimal.ZERO);
        }
        Map<String, Object> confirmed = orders.confirm(id);
        if (!"confirmed".equals(confirmed.get("status"))) {
            return result(id, null, List.of(), BigDecimal.ZERO); // waiting for a credit approval
        }
        return finish(id, tenders);
    }

    private static void deliverLaterAllowed(Map<String, Object> in, Map<String, Object> rules) {
        if (Boolean.TRUE.equals(in.get("deliverLater")) && Boolean.FALSE.equals(rules.get("directSaleDeliverLater"))) {
            throw ApiException.badRequest("Deliver later is switched off for direct sales");
        }
    }

    /** The delivery details given with the sale, kept as its delivery plan; the status follows the deliveries. */
    @SuppressWarnings("unchecked")
    private void saveHandover(String id, Object raw) {
        if (raw == null) {
            return;
        }
        if (!(raw instanceof Map<?, ?> m)) {
            throw ApiException.badRequest("handover must be an object");
        }
        Map<String, Object> h = new LinkedHashMap<>((Map<String, Object>) m);
        h.remove("status");
        handovers.update(SalesHandoverService.SALES_ORDER, id, h);
    }

    /**
     * Complete a direct sale with its payment (cash: tenders for the total; credit: optional part payment) and delivery
     * details ({@code deliverLater}, {@code handover}). A sale confirmed after its approval runs the steps after the
     * confirm; a draft (converted from a quotation) is confirmed first, exactly as at registration. Refused once the
     * sale has an invoice.
     */
    @Transactional
    public Map<String, Object> complete(String id, Map<String, Object> in) {
        Map<String, Object> o = orders.lock(id);
        if (!SalesOrderService.isDirect(o)) {
            throw ApiException.badRequest("Only a direct sale can be completed");
        }
        boolean draft = "draft".equals(o.get("status"));
        if (draft && "pending".equals(o.get("approvalStatus"))) {
            throw ApiException.badRequest("This sale is waiting for approval");
        }
        if (!draft && !"confirmed".equals(o.get("status"))) {
            throw ApiException.badRequest("Direct sale " + o.get("number") + " is " + stage(o) + " and cannot be completed");
        }
        if (invoiceOf(id) != null) {
            throw ApiException.badRequest("Direct sale " + o.get("number") + " is already completed");
        }
        Map<String, Object> body = in == null ? Map.of() : in;
        if ((draft || body.get("deliverLater") != null || body.get("handover") != null)
                && !TenantContext.has(Permissions.SALES__ORDER_WRITE)) {
            throw ApiException.forbidden("Changing a sale needs the sales:order:write permission");
        }
        Map<String, Object> rules = settings.settings();
        deliverLaterAllowed(body, rules);
        // no tenders given: the payment kept when the sale was sent for approval
        List<Tender> tenders = body.containsKey("tenders") ? tenders(body.get("tenders"))
                : resolve(plannedList(o.get("plannedTenders")));
        if (body.get("deliverLater") != null) {
            db.patch("SalesOrder", id, Obj.of("deliverLater", Boolean.TRUE.equals(body.get("deliverLater"))), true);
        }
        saveHandover(id, body.get("handover"));
        if (draft) {
            orders.evaluateApproval(id); // the approval rules may have changed since the draft was saved
        }
        Map<String, Object> sale = orders.get(id);
        checkTenders(sale, tenders);
        BigDecimal paid = tenders.stream().map(Tender::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (!draft && paid.compareTo(plannedTotal(o.get("plannedTenders"))) < 0) {
            // its credit was checked with the payment kept on the sale: less payment asks for more credit
            Map<String, Object> now = orders.directOutcome(id, sale, paid);
            if (!"complete".equals(now.get("outcome"))) {
                throw ApiException.badRequest("This sale exceeds the customer's credit: " + String.join("; ",
                        SalesDb.strings(now.get("reasons"))) + ". Take payment or ask for a credit approval.");
            }
        }
        keepTenders(id, tenders);
        return draft ? confirmAndFinish(id, sale, tenders, rules) : finish(id, tenders);
    }

    /**
     * Called when a direct sale was confirmed after an approval: a credit sale finishes at once with the part payment
     * kept when it was sent for approval; a cash sale waits for {@link #complete}. A refusal of the steps after the confirm leaves the sale confirmed (savepoint)
     * and is returned as {@code completeError}.
     */
    Map<String, Object> finishAfterApproval(String id, Map<String, Object> confirmed) {
        if (!"credit".equals(confirmed.get("paymentMode"))) {
            return result(id, null, List.of(), BigDecimal.ZERO);
        }
        Map<String, Object>[] out = new Map[1];
        try {
            Savepoints.run(db.jdbc(), () -> {
                Map<String, Object> o = orders.lock(id);
                List<Tender> kept = resolve(plannedList(o.get("plannedTenders")));
                checkTenders(o, kept);
                out[0] = finish(id, kept);
            });
            return out[0];
        } catch (ApiException refused) {
            Map<String, Object> r = result(id, null, List.of(), BigDecimal.ZERO);
            r.put("completeError", refused.getMessage());
            audit.recordWithCommand(AuditInput.of("SalesOrder", id, "update", null, Obj.of("directSale",
                    "complete_refused", "reason", refused.getMessage())));
            return r;
        }
    }

    /** Invoice + post, receipts, delivery: the confirmed sale becomes done (or waits for its delivery). */
    private Map<String, Object> finish(String id, List<Tender> tenders) {
        Map<String, Object> o = orders.lock(id);
        Map<String, Object> invoice = billing.createInvoice(id, Map.of("mode", "regular"));
        String invoiceId = str(invoice.get("id"));
        Map<String, Object> posted = invoices.postChecked(invoiceId);
        BigDecimal change = change(o, tenders);
        List<Map<String, Object>> receipts = new ArrayList<>();
        String today = LocalDate.now(BusinessZone.get()).toString();
        BigDecimal toTake = change;
        for (Tender t : tenders) {
            BigDecimal amount = t.amount();
            if (toTake.signum() > 0 && "cash".equals(t.kind())) {
                // the change is given back from the cash tendered
                BigDecimal back = toTake.min(amount);
                amount = amount.subtract(back);
                toTake = toTake.subtract(back);
            }
            if (amount.signum() <= 0) {
                continue;
            }
            Map<String, Object> p = payments.createReceipt(new PaymentInput(str(o.get("partnerId")), today, amount,
                    t.kind(), t.accountId(), blank(t.reference()) ? str(o.get("number")) : t.reference(),
                    str(o.get("branchId")), List.of(new AllocationInput(invoiceId, null, amount)), null, false, null,
                    null), true, false);
            receipts.add(Obj.of("id", p.get("id"), "number", p.get("paymentNumber"), "paymentModeId", t.paymentModeId(),
                    "label", t.label(), "amount", JsNumbers.js(amount)));
        }
        billing.recomputeInvoiced(id);
        if (!Boolean.TRUE.equals(o.get("deliverLater"))) {
            deliverNow(id, o);
        }
        orders.refreshStatus(id);
        // the receipts carry the person who completed the sale; the audit also names who took the payment
        String takenBy = o.get("plannedTenders") instanceof JsonNode n ? n.path("takenById").asString(null) : null;
        db.patch("SalesOrder", id, Obj.of("plannedTenders", null), false);
        audit.recordWithCommand(AuditInput.of("SalesOrder", id, "update", null, Obj.of("directSale", "completed",
                "invoiceId", invoiceId, "receipts", receipts.size(), "change", JsNumbers.js(change), "paymentTakenById",
                takenBy)));
        Map<String, Object> r = result(id, posted, receipts, change);
        return r;
    }

    /**
     * The customer takes the goods: one delivery of everything open (customer collects) per warehouse the goods come
     * from, issued and received in full. A line leaves its own warehouse, else the sale's (a delivery issues every line
     * from one location, so a single delivery took all of them from the sale's warehouse). The counter hand-over is not
     * a planned delivery, so the delivery posting approval does not apply to it.
     */
    private void deliverNow(String id, Map<String, Object> o) {
        String saleLocation = blank(str(o.get("locationId"))) ? null : str(o.get("locationId"));
        // Keyed by location id, so every direct sale takes the warehouses' stock locks in the same order.
        Map<String, List<Map<String, Object>>> byLocation = new TreeMap<>();
        List<Map<String, Object>> services = new ArrayList<>();
        for (Map<String, Object> l : db.rows("SELECT l.id, l.\"sourceLocationId\", l.quantity - l.\"qtyDelivered\" AS open,"
                + " p.\"trackInventory\" AS tracked FROM \"SalesOrderLine\" l JOIN \"Product\" p ON p.id ="
                + " l.\"productId\" WHERE l.\"orderId\" = ? AND l.\"organizationId\" = ? ORDER BY l.\"sortOrder\", l.id",
                id, org())) {
            // A delivery order keeps three decimals: ask for the quantity it holds, or a longer one would exceed it.
            BigDecimal open = dec(l.get("open")).setScale(3, RoundingMode.HALF_UP);
            if (open.signum() <= 0) {
                continue;
            }
            Map<String, Object> line = Obj.of("lineId", l.get("id"), "quantity", open);
            if (!Boolean.TRUE.equals(l.get("tracked"))) {
                services.add(line);
                continue;
            }
            String from = blank(str(l.get("sourceLocationId"))) ? saleLocation : str(l.get("sourceLocationId"));
            byLocation.computeIfAbsent(from == null ? "" : from, k -> new ArrayList<>()).add(line);
        }
        if (byLocation.isEmpty()) {
            return; // services only: nothing leaves stock
        }
        byLocation.values().iterator().next().addAll(services);
        boolean one = byLocation.size() == 1;
        byLocation.forEach((from, lines) -> handOver(id, o, from.isEmpty() ? null : from, one ? null : lines));
    }

    /** One issued and received delivery out of {@code locationId}; {@code lines} null = everything still open. */
    private void handOver(String id, Map<String, Object> o, String locationId, List<Map<String, Object>> lines) {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("deliveryMethod", "customer_collect");
        if (locationId != null) {
            in.put("locationId", locationId);
        }
        if (lines != null) {
            in.put("lines", lines);
        }
        Map<String, Object> load = deliveries.create(id, in);
        String loadId = str(load.get("id"));
        db.update("UPDATE \"FleetLoad\" SET \"approvalRequired\" = false WHERE id = ? AND \"organizationId\" = ?", loadId,
                org());
        deliveries.issue(loadId);
        List<Map<String, Object>> received = new ArrayList<>();
        for (Map<String, Object> l : db.rows("SELECT id, \"dispatchedQty\" FROM \"FleetLoadLine\" WHERE \"loadId\" = ? AND"
                + " \"organizationId\" = ?", loadId, org())) {
            received.add(Obj.of("loadLineId", l.get("id"), "deliveredQty", l.get("dispatchedQty")));
        }
        deliveries.confirm(loadId, Obj.of("receiverName", receiver(id, o), "lines", received));
    }

    /** Who took the goods: the name given with the sale, else the customer. */
    private String receiver(String id, Map<String, Object> o) {
        Map<String, Object> h = db.row("SELECT \"receivedBy\" FROM \"SalesHandover\" WHERE \"sourceType\" = ? AND"
                + " \"sourceId\" = ? AND \"organizationId\" = ?", SalesHandoverService.SALES_ORDER, id, org());
        if (h != null && !blank(str(h.get("receivedBy")))) {
            return str(h.get("receivedBy"));
        }
        Map<String, Object> partner = db.row("SELECT name FROM \"Partner\" WHERE id = ?", str(o.get("partnerId")));
        return partner == null ? "Customer" : str(partner.get("name"));
    }

    // ------------------------------------------------------------------ tenders

    private List<Tender> tenders(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw ApiException.badRequest("tenders must be an array");
        }
        if (!list.isEmpty() && !TenantContext.has(Permissions.PAYMENT__CREATE)) {
            throw ApiException.forbidden("Taking payment for a sale needs the payment:create permission");
        }
        return resolve(list);
    }

    /** The tenders with their payment modes; no permission check (kept tenders were checked when they were given). */
    @SuppressWarnings("unchecked")
    private List<Tender> resolve(List<?> list) {
        if (list.isEmpty()) {
            return List.of();
        }
        Map<String, Map<String, Object>> modes = new LinkedHashMap<>();
        for (Map<String, Object> m : settings.paymentModes()) {
            modes.put(str(m.get("id")), m);
        }
        List<Tender> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> t)) {
                throw ApiException.badRequest("tenders must be an array");
            }
            Map<String, Object> mode = modes.get(str(((Map<String, Object>) t).get("paymentModeId")));
            if (mode == null) {
                throw ApiException.badRequest("Choose a payment mode for every tender");
            }
            BigDecimal amount = t.get("amount") == null ? null : dec(t.get("amount"));
            if (amount == null || amount.signum() <= 0) {
                throw ApiException.badRequest("Every tender needs an amount greater than 0");
            }
            String reference = blank(str(t.get("reference"))) ? null : str(t.get("reference")).trim();
            if (Boolean.TRUE.equals(mode.get("requiresReference")) && reference == null) {
                throw ApiException.badRequest(mode.get("label") + " needs a reference");
            }
            out.add(new Tender(str(mode.get("id")), str(mode.get("kind")), str(mode.get("accountId")),
                    str(mode.get("label")), amount.setScale(2, RoundingMode.HALF_UP), reference));
        }
        return out;
    }

    /** A cash sale is paid in full (change only from cash); a credit sale may be part-paid, never overpaid. */
    private void checkTenders(Map<String, Object> sale, List<Tender> tenders) {
        BigDecimal total = dec(sale.get("total"));
        BigDecimal paid = tenders.stream().map(Tender::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (!tenders.isEmpty() && !orders.orgCurrency().equals(str(sale.get("currencyCode")))) {
            throw ApiException.badRequest("Tenders are taken in " + orders.orgCurrency() + " only; record the payment of a"
                    + " " + sale.get("currencyCode") + " sale on its invoice");
        }
        if ("cash".equals(sale.get("paymentMode"))) {
            if (paid.compareTo(total.subtract(CENT)) < 0) {
                throw ApiException.badRequest("A cash sale is paid in full: " + money(paid) + " of " + money(total)
                        + " tendered");
            }
            BigDecimal cash = tenders.stream().filter(t -> "cash".equals(t.kind())).map(Tender::amount)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            if (paid.subtract(total).compareTo(cash.add(CENT)) > 0) {
                throw ApiException.badRequest("Only cash can be given back as change: the tenders exceed the total by "
                        + money(paid.subtract(total)));
            }
        } else if (paid.compareTo(total.add(CENT)) > 0) {
            throw ApiException.badRequest("A credit sale cannot be paid more than its total (" + money(total) + ")");
        }
    }

    private static BigDecimal change(Map<String, Object> o, List<Tender> tenders) {
        BigDecimal paid = tenders.stream().map(Tender::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        return paid.subtract(dec(o.get("total"))).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
    }

    private static String money(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    // ------------------------------------------------------------------ state

    private Map<String, Object> invoiceOf(String id) {
        return db.row("SELECT d.id, d.\"documentNumber\", d.status::text AS status FROM \"SalesInvoiceLink\" k JOIN \"Document\""
                + " d ON d.id = k.\"documentId\" WHERE k.\"orderId\" = ? AND k.\"organizationId\" = ? AND k.kind = 'regular'"
                + " AND d.status::text NOT IN ('cancelled', 'rejected') ORDER BY d.\"createdAt\" LIMIT 1", id, org());
    }

    /**
     * Where a direct sale stands: {@code awaiting_approval}, {@code approval_rejected}, {@code awaiting_credit_approval},
     * {@code ready_to_complete} (approved cash sale), {@code to_deliver}, {@code done}, {@code cancelled}, {@code draft}.
     */
    String stage(Map<String, Object> o) {
        String status = str(o.get("status"));
        if ("cancelled".equals(status)) {
            return "cancelled";
        }
        if ("draft".equals(status)) {
            if ("pending".equals(o.get("approvalStatus"))) {
                return "awaiting_approval";
            }
            if ("rejected".equals(o.get("approvalStatus"))) {
                return "approval_rejected";
            }
            boolean credit = db.row("SELECT 1 AS x FROM \"SalesCreditRequest\" WHERE \"orderId\" = ? AND \"organizationId\" = ?"
                    + " AND status = 'pending' LIMIT 1", str(o.get("id")), org()) != null;
            return credit ? "awaiting_credit_approval" : "draft";
        }
        if (invoiceOf(str(o.get("id"))) == null) {
            return "ready_to_complete";
        }
        return "done".equals(status) || "full".equals(o.get("deliveryStatus")) ? "done" : "to_deliver";
    }

    private Map<String, Object> result(String id, Map<String, Object> invoice, List<Map<String, Object>> receipts,
            BigDecimal change) {
        Map<String, Object> sale = orders.get(id);
        Map<String, Object> inv = invoice != null ? invoice : invoiceOf(id);
        sale.put("directSale", Obj.of("stage", stage(sale), "invoiceId", inv == null ? null : inv.get("id"),
                "invoiceNumber", inv == null ? null : inv.get("documentNumber"), "receipts", receipts, "change",
                JsNumbers.js(change)));
        return sale;
    }
}
