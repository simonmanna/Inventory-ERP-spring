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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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

    public DirectSaleService(SalesDb db, SalesOrderService orders, SalesSettingsService settings,
            SalesBillingService billing, SalesDeliveryService deliveries, InvoiceService invoices,
            PaymentService payments, AuditService audit) {
        this.db = db;
        this.orders = orders;
        this.settings = settings;
        this.billing = billing;
        this.deliveries = deliveries;
        this.invoices = invoices;
        this.payments = payments;
        this.audit = audit;
    }

    /** One tender of a cash (or part-paid credit) sale: a payment mode of {@code GET /sales/orders/payment-modes}. */
    record Tender(String paymentModeId, String kind, String accountId, String label, BigDecimal amount,
            String reference) {}

    /**
     * Register a direct sale: the order body of {@code POST /sales/orders} (customer, lines, paymentMode, payment terms,
     * warehouse …) plus {@code deliverLater} and {@code tenders: [{paymentModeId, amount, reference}]}. Returns the sale
     * with {@code directSale: {stage, invoiceId, receipts, change}}.
     */
    @Transactional
    public Map<String, Object> register(Map<String, Object> in) {
        Map<String, Object> rules = settings.settings();
        Map<String, Object> body = new LinkedHashMap<>(in);
        Object rawTenders = body.remove("tenders");
        boolean later = Boolean.TRUE.equals(body.get("deliverLater"));
        if (later && Boolean.FALSE.equals(rules.get("directSaleDeliverLater"))) {
            throw ApiException.badRequest("Deliver later is switched off for direct sales");
        }
        body.put("saleType", SalesOrderService.DIRECT);
        body.putIfAbsent("paymentMode", str(rules.get("directSaleDefaultMode")) == null ? "cash"
                : str(rules.get("directSaleDefaultMode")));
        List<Tender> tenders = tenders(rawTenders);
        Map<String, Object> sale = orders.create(body);
        String id = str(sale.get("id"));
        // the tenders are checked against the saved total before anything else happens
        checkTenders(sale, tenders);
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

    /**
     * Complete an approved direct sale (cash: with its tenders; credit: optional part payment): the steps after the
     * confirm. Refused once the sale has an invoice.
     */
    @Transactional
    public Map<String, Object> complete(String id, Map<String, Object> in) {
        Map<String, Object> o = orders.lock(id);
        if (!SalesOrderService.isDirect(o)) {
            throw ApiException.badRequest("Only a direct sale can be completed");
        }
        if (!"confirmed".equals(o.get("status"))) {
            throw ApiException.badRequest("Direct sale " + o.get("number") + " is " + stage(o) + " and cannot be completed");
        }
        if (invoiceOf(id) != null) {
            throw ApiException.badRequest("Direct sale " + o.get("number") + " is already completed");
        }
        List<Tender> tenders = tenders(in == null ? null : in.get("tenders"));
        checkTenders(orders.get(id), tenders);
        return finish(id, tenders);
    }

    /**
     * Called when a direct sale was confirmed after an approval: a credit sale finishes at once (no tenders); a cash
     * sale waits for {@link #complete}. A refusal of the steps after the confirm leaves the sale confirmed (savepoint)
     * and is returned as {@code completeError}.
     */
    Map<String, Object> finishAfterApproval(String id, Map<String, Object> confirmed) {
        if (!"credit".equals(confirmed.get("paymentMode"))) {
            return result(id, null, List.of(), BigDecimal.ZERO);
        }
        Map<String, Object>[] out = new Map[1];
        try {
            Savepoints.run(db.jdbc(), () -> out[0] = finish(id, List.of()));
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
        audit.recordWithCommand(AuditInput.of("SalesOrder", id, "update", null, Obj.of("directSale", "completed",
                "invoiceId", invoiceId, "receipts", receipts.size(), "change", JsNumbers.js(change))));
        Map<String, Object> r = result(id, posted, receipts, change);
        return r;
    }

    /**
     * The customer takes the goods: one delivery of everything open (customer collects), issued and received in full.
     * The counter hand-over is not a planned delivery, so the delivery posting approval does not apply to it.
     */
    private void deliverNow(String id, Map<String, Object> o) {
        boolean goods = db.row("SELECT 1 AS x FROM \"SalesOrderLine\" l JOIN \"Product\" p ON p.id = l.\"productId\""
                + " WHERE l.\"orderId\" = ? AND p.\"trackInventory\" LIMIT 1", id) != null;
        if (!goods) {
            return; // services only: nothing leaves stock
        }
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("deliveryMethod", "customer_collect");
        if (!blank(str(o.get("locationId")))) {
            in.put("locationId", str(o.get("locationId")));
        }
        Map<String, Object> load = deliveries.create(id, in);
        String loadId = str(load.get("id"));
        db.update("UPDATE \"FleetLoad\" SET \"approvalRequired\" = false WHERE id = ? AND \"organizationId\" = ?", loadId,
                org());
        deliveries.issue(loadId);
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Map<String, Object> l : db.rows("SELECT id, \"dispatchedQty\" FROM \"FleetLoadLine\" WHERE \"loadId\" = ? AND"
                + " \"organizationId\" = ?", loadId, org())) {
            lines.add(Obj.of("loadLineId", l.get("id"), "deliveredQty", l.get("dispatchedQty")));
        }
        Map<String, Object> partner = db.row("SELECT name FROM \"Partner\" WHERE id = ?", str(o.get("partnerId")));
        deliveries.confirm(loadId, Obj.of("receiverName", partner == null ? "Customer" : str(partner.get("name")),
                "lines", lines));
    }

    // ------------------------------------------------------------------ tenders

    @SuppressWarnings("unchecked")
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
