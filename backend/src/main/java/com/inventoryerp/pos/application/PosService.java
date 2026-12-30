package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.NOW;
import static com.inventoryerp.pos.application.PosSql.num;
import static com.inventoryerp.pos.application.PosSql.org;
import static com.inventoryerp.pos.application.PosSql.user;

import com.inventoryerp.credit.application.CreditService;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.DetachedWrites;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.common.OccurredAt;
import com.inventoryerp.kernel.common.ReadMemo;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.idempotency.BusinessOutcome;
import com.inventoryerp.pos.domain.Order;
import com.inventoryerp.pos.domain.PosTableOrder;
import com.inventoryerp.shared.events.DomainEvents;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Counter checkout and open-tab dine-in (port of {@code pos.service.ts}): every sale runs Order → Invoice → Receipt;
 * checkout / tab settle / order settle share one recoverable settle tail.
 */
@Service
public class PosService {

    private static final Logger log = LoggerFactory.getLogger(PosService.class);

    private final PosDb db;
    private final JdbcClient jdbc;
    private final EventBus events;
    private final PosOrdersService orders;
    private final PosInvoiceService billing;
    private final PosTablesService tables;
    private final PosLoyaltyService loyalty;
    private final PosReceiptsService receipts;
    private final PosSettingsService settings;
    private final PricingPolicy pricing;
    /** Only waits for the lock of the order or table a sale is about, so its commit is no sign of a booking. */
    private final TransactionTemplate lock;
    private final DetachedWrites detached;
    private final AuditService audit;

    public PosService(PosDb db, EventBus events, PosOrdersService orders, PosInvoiceService billing,
            PosTablesService tables, PosLoyaltyService loyalty, PosReceiptsService receipts, PosSettingsService settings,
            PricingPolicy pricing, PlatformTransactionManager txm, DetachedWrites detached, AuditService audit) {
        this.audit = audit;
        this.db = db;
        this.jdbc = db.jdbc();
        this.events = events;
        this.orders = orders;
        this.billing = billing;
        this.tables = tables;
        this.loyalty = loyalty;
        this.receipts = receipts;
        this.settings = settings;
        this.pricing = pricing;
        this.lock = new TransactionTemplate(txm);
        this.lock.setName(BusinessOutcome.RETRY_SAFE_TX);
        this.detached = detached;
    }

    /**
     * A copy of the request that the sale works on. Keys with a leading underscore are notes this service makes on it
     * (who approved what, what an offline sale lacked): none is taken from a request, also not from a till's.
     */
    private static Map<String, Object> request(Map<String, Object> in) {
        Map<String, Object> input = new LinkedHashMap<>(in);
        input.keySet().removeIf(k -> k.startsWith("_"));
        return input;
    }

    private static String recoveryOrderId() {
        BusinessOutcome.Operation op = BusinessOutcome.current();
        if (op == null || op.recovery() == null) {
            return null;
        }
        JsonNode r = op.recovery().get("orderId");
        return r == null || r.isNull() ? null : r.asString();
    }

    /**
     * One sale request: configuration reads are memoized for its duration ({@link ReadMemo}) and its fire-and-forget
     * outbox / audit writes go out in one detached transaction when it ends ({@link DetachedWrites#batch}).
     */
    private <T> T saleScope(Supplier<T> body) {
        return ReadMemo.run(() -> detached.batch(body));
    }

    /** Counter sale: Order → kitchen → Invoice (GL + stock job) → payment (Receipt, close). */
    public Map<String, Object> checkout(Map<String, Object> inputIn) {
        return saleScope(() -> checkoutInScope(inputIn));
    }

    private Map<String, Object> checkoutInScope(Map<String, Object> inputIn) {
        Map<String, Object> input = request(inputIn);
        BusinessOutcome.Operation op = BusinessOutcome.current();
        String recovery = recoveryOrderId();
        Map<String, Object> previous = null;
        if (recovery != null) {
            previous = orders.getOrder(recovery);
        } else if (op != null) {
            previous = db.first(Order.class, "\"organizationId\" = ? AND \"clientOperationKey\" = ?", org(), op.key());
        }
        if (previous != null) {
            // The checkout that created this order may have stopped before its invoice: fire the kitchen once billed.
            return settleResolvedOrder(previous, input, true);
        }
        List<Map<String, Object>> lines = PosOrdersService.maps(input.get("lines"));
        if (lines.isEmpty()) {
            throw ApiException.badRequest("Cart is empty");
        }
        String orgId = org();
        assertNotSoldAlready(input.get("replacesOrderId"), orgId);
        OccurredAt.resolveRecorded((String) input.get("occurredAt"), "pos.sale");
        String cashSessionId = requireCashSession(input);
        input.put("cashSessionId", cashSessionId);
        billing.preflightTill(input); // ADR-S106: before anything is written, so that a refusal can simply be sent again
        boolean isCredit = "credit".equals(input.get("settleMode"));
        preflightTip(input, isCredit);
        if (isCredit) {
            assertCreditCustomer((String) input.get("partnerId"), (String) input.get("branchId"), null);
        }
        PosOrdersService.Quote quote = orders.quoteRaw(input);
        // ADR-S086 §6, owner decision 2026-11-25: the PLM pos rule applies to counter checkouts, online and replayed
        // from an offline till alike (an offline till is no way around product release).
        orders.requireSellableAtTill(quote.baseLines(), null);
        billing.assertTillCapture(quote.baseLines(), cashSessionId);
        // ADR-S113: the list as the quote left it; an approval kept with the order this sale replaces still stands
        PosSaleApprovals.Sale sale = approvals.sale((String) input.get("pricelistId"), (String) input.get("partnerId"),
                quote.baseLines(), input, Map.of());
        approvals.attach(input, sale, PosSql.str(input, "replacesOrderId"));
        double effectiveDiscount = pricing.assertAuthority(PosOrdersService.pricingLines(quote.baseLines()), input,
                sale);
        belowCost.check(PosBelowCost.cart(quote.baseLines()), quote.prepared(), PosBelowCost.Bill.of(input), input);
        // Phase I6 (owner decision 1): an offline sale already happened; a total the device saw differently is kept
        // and flagged, never refused. Online checkout still refuses below.
        input.remove("allowPartial");
        Map<String, Object> offlineVariance = null;
        if (com.inventoryerp.kernel.common.OfflineReplay.active()) {
            offlineVariance = isCredit ? offlineCreditVariance(input, quote) : reconcileOfflineTenders(input, quote.total());
        }
        if (offlineVariance != null) {
            String note = "Offline price difference: device charged " + PosSql.jsString(offlineVariance.get("deviceTotal"))
                    + ", catalog price " + PosSql.jsString(offlineVariance.get("serverTotal"));
            input.put("notes", PosSql.truthy(input.get("notes")) ? input.get("notes") + " | " + note : note);
        }
        if (input.get("expectedTotal") != null && !quote.matches(num(input.get("expectedTotal")))) {
            throw ApiException.badRequest("The price changed. Refresh the quote before payment.");
        }
        billing.preflightPayment(quote.total(), input, (String) input.get("partnerId"));
        Map<String, Object> createDto = new LinkedHashMap<>();
        createDto.put("orderType", input.get("orderType") != null ? input.get("orderType")
                : input.get("tableId") != null ? "dine_in" : "takeaway");
        createDto.put("tableId", input.get("tableId"));
        createDto.put("partnerId", input.get("partnerId"));
        createDto.put("pricelistId", input.get("pricelistId"));
        createDto.put("branchId", input.get("branchId"));
        createDto.put("cashSessionId", input.get("cashSessionId"));
        createDto.put("guestCount", input.get("guestCount"));
        createDto.put("notes", input.get("notes"));
        createDto.put("lines", toOrderLines(lines));
        Map<String, Object> order = orders.createOrder(createDto);
        String orderId = (String) order.get("id");
        Map<String, Object> genDto = invoiceDto(input);
        genDto.put("branchId", input.get("branchId"));
        if (!isCredit) {
            List<Object> tenders = PosSql.list(input.get("tenders"));
            genDto.put("paymentMode", !tenders.isEmpty() ? resolvePaymentMode(tenders)
                    : "bank".equals(input.get("paymentMethod")) ? "card"
                    : input.get("paymentMethod") != null ? input.get("paymentMethod") : "cash");
            if (offlineVariance != null && offlineVariance.get("shortfall") != null) {
                // The part the device did not collect stays on the customer's account (like a credit sale), visible
                // in receivables, instead of an unsettled cash sale that would block the shift close.
                genDto.put("paymentMode", "credit");
            }
        }
        Map<String, Object> invoice = billing.generatePosInvoice(orderId, genDto, false);
        // Phase I2 N7 (deviation from Nest, ADR-S072): the kitchen is fired once the sale is invoiced, not before. A
        // checkout refused at invoicing (e.g. strict availability) leaves an unfired order, so cancelling it records no
        // kitchen waste for food that was never made. A1: a replayed sale whose till already printed the kitchen
        // ticket is not fired again (a second ticket, long after the food was served).
        if (!com.inventoryerp.kernel.common.OfflineReplay.hint(com.inventoryerp.kernel.common.OfflineReplay.KITCHEN_FIRED)) {
            fireKitchenQuietly(orderId);
        }
        // Test-only, disarmed in production (see FaultPoints): a stepped sale failing between invoice and payment.
        com.inventoryerp.kernel.common.FaultPoints.reached(
                com.inventoryerp.kernel.common.FaultPoints.Point.POS_CHECKOUT_AFTER_INVOICE,
                op == null ? null : op.key());
        Map<String, Object> pay = isCredit ? billing.settleCredit((String) invoice.get("id"), Obj.of("partnerId",
                input.get("partnerId"))) : billing.receivePayment((String) invoice.get("id"), paymentDto(input));
        Map<String, Object> result = afterSettle(orgId, invoice, input, pay, isCredit);
        replaceOrder(input.get("replacesOrderId"), orderId, invoice);
        if (input.get(PricingPolicy.OFFLINE_DISCOUNT_FLAG) != null) {
            try {
                audit.record(AuditInput.of("Invoice", (String) invoice.get("id"), "update", null, Obj.of("kind",
                        "offline_discount_unapproved", "problem", input.get(PricingPolicy.OFFLINE_DISCOUNT_FLAG),
                        "discountPercent", PosSql.js(effectiveDiscount), "invoiceNumber", invoice.get("invoiceNumber"))));
            } catch (RuntimeException e) {
                log.warn("offline discount audit failed for {}: {}", invoice.get("invoiceNumber"), e.toString());
            }
        }
        Map<String, Object> out = Obj.of("invoiceId", invoice.get("id"), "invoiceNumber", invoice.get("invoiceNumber"),
                "orderId", orderId, "orderNumber", order.get("orderNumber"));
        out.putAll(result);
        Map<String, Object> fiscalView = billing.fiscalView((String) invoice.get("id"));
        if (fiscalView != null) {
            out.put("fiscal", fiscalView); // R-series: only when the organisation has a fiscal provider
        }
        Map<String, Object> ordered = new LinkedHashMap<>();
        for (String k : List.of("invoiceId", "invoiceNumber", "orderId", "orderNumber", "paymentIds", "total", "change",
                "settleMode", "amountDue")) {
            ordered.put(k, out.get(k));
        }
        ordered.put("discountPercent", PosSql.js(effectiveDiscount));
        if (out.get("changeLines") != null) {
            ordered.put("changeLines", out.get("changeLines")); // ADR-S106: the change per currency
        }
        if (pay != null && pay.get("tip") != null) {
            ordered.put("tip", pay.get("tip"));
        }
        putReceipt(ordered, out);
        if (out.get("fiscal") != null) {
            ordered.put("fiscal", out.get("fiscal")); // R-series: only with a fiscal provider
        }
        if (offlineVariance != null) {
            offlineVariance.put("invoiceId", invoice.get("id"));
            offlineVariance.put("invoiceNumber", invoice.get("invoiceNumber"));
            try {
                audit.record(AuditInput.of("Invoice", (String) invoice.get("id"), "update", null,
                        Obj.of("kind", "offline_price_variance", "variance", offlineVariance)));
            } catch (RuntimeException e) {
                log.warn("offline price variance audit failed for {}: {}", invoice.get("invoiceNumber"), e.toString());
            }
            ordered.put("priceVariance", offlineVariance);
        }
        if (input.get(PosInvoiceService.OFFLINE_CREDIT_FLAG) != null) {
            ordered.put("creditProblem", input.get(PosInvoiceService.OFFLINE_CREDIT_FLAG));
        }
        Map<String, Object> approvalProblem = PosSaleApprovals.problem(genDto);
        if (approvalProblem != null) {
            ordered.put("approvalProblem", approvalProblem); // ADR-S113: only of a sale from an offline till
        }
        return ordered;
    }

    /**
     * A sale on account from an offline till whose total differs from the server's: nothing was collected, so the
     * customer owes the server's total, and the difference is noted and reviewed. Null when both agree.
     */
    private static Map<String, Object> offlineCreditVariance(Map<String, Object> input, PosOrdersService.Quote quote) {
        Object expected = input.get("expectedTotal");
        if (expected == null || quote.matches(num(expected))) {
            return null;
        }
        input.remove("expectedTotal");
        return Obj.of("deviceTotal", PosSql.js(PosSql.dec(expected)), "serverTotal",
                PosSql.js(PosSql.decOf(quote.total())));
    }

    /**
     * The order this checkout replaces may have been paid after all: the answer to that payment was lost and the till
     * sold the same cart again, or another till took the order over. Selling it here too would book one sale twice, so
     * the checkout is refused before anything is written; from an offline till it lands with the sales somebody has to
     * look at. Waits for a payment that is booking the order at this moment.
     */
    private void assertNotSoldAlready(Object replacesOrderId, String orgId) {
        if (!(replacesOrderId instanceof String id) || id.isBlank()) {
            return;
        }
        lock.executeWithoutResult(st -> jdbc.sql("SELECT id FROM \"Order\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                .params(id, orgId).query().listOfRows());
        jdbc.sql("SELECT i.\"invoiceNumber\" FROM \"Order\" o JOIN \"Invoice\" i ON i.id = o.\"invoiceId\""
                + " AND i.\"organizationId\" = o.\"organizationId\" WHERE o.id = ? AND o.\"organizationId\" = ?")
                .params(id, orgId).query(String.class).optional().ifPresent(invoice -> {
                    throw ApiException.badRequest("This order is already billed as " + invoice
                            + ". Check that sale before you take the payment again.");
                });
    }

    /**
     * R-series (audit P0-4): a retail cart lives on an open server order; when the network dropped at payment the till
     * sold the same cart through the (offline-capable) checkout instead. That checkout names the order it replaces,
     * which is cancelled here so it neither stays open (blocking the shift close) nor gets billed a second time. An
     * order already billed or closed is left alone; a failure is logged and audited, never undoes the sale.
     */
    private void replaceOrder(Object replacesOrderId, String newOrderId, Map<String, Object> invoice) {
        if (!(replacesOrderId instanceof String id) || id.isBlank() || id.equals(newOrderId)) {
            return;
        }
        try {
            orders.cancelOrder(id, "Sold as " + invoice.get("invoiceNumber"), null, null, null);
        } catch (RuntimeException e) {
            log.warn("replaced order {} not cancelled after sale {}: {}", id, invoice.get("invoiceNumber"), e.toString());
            try {
                audit.record(AuditInput.of("Order", id, "update", null, Obj.of("kind", "replaced_order_not_cancelled",
                        "invoiceId", invoice.get("id"), "invoiceNumber", invoice.get("invoiceNumber"), "error",
                        e.getMessage())));
            } catch (RuntimeException ignored) {
                // the sale stands; the open order shows on the shift-close check
            }
        }
    }

    private static void putReceipt(Map<String, Object> target, Map<String, Object> src) {
        if (src.get("receiptId") != null) {
            target.put("receiptId", src.get("receiptId"));
        }
        if (src.get("receiptText") != null) {
            target.put("receiptText", src.get("receiptText"));
        }
        if (src.get("receiptHtml") != null) {
            target.put("receiptHtml", src.get("receiptHtml"));
        }
    }

    private Map<String, Object> invoiceDto(Map<String, Object> input) {
        Map<String, Object> d = new LinkedHashMap<>();
        // R-series: the invoice takes the total rounded for what of it is paid in cash.
        d.put("paid", billing.paidBy(input));
        for (String k : List.of("cashSessionId", "transactionDiscountPercent", "transactionDiscountType",
                "transactionDiscountAmount", "discountReason", "overrideById", "overridePin", "belowCostReason",
                "expectedTotal", "expectedVersion", "occurredAt", PosSaleApprovals.KEPT, PosSaleApprovals.REPORTED,
                PosPriceLists.OFFLINE_LIST_FLAG)) {
            if (input.get(k) != null) {
                d.put(k, input.get(k));
            }
        }
        return d;
    }

    /**
     * Phase I6 (owner decision 1, ADR-S072 addendum): a {@code sale.checkout} replayed from an offline device whose
     * total ({@code expectedTotal}, else its tender sum) differs from the server's catalog total is kept at the
     * server price. The money the device collected is recorded as collected: an overpay is taken off the cash legs
     * (then the others, last first) and shows as drawer cash over at the shift close; a shortfall leaves the invoice
     * open for that amount (partial payment). Returns {@code null} when the device and the server agree.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> reconcileOfflineTenders(Map<String, Object> input, double serverTotal) {
        List<Object> raw = PosSql.list(input.get("tenders"));
        if (raw.isEmpty()) {
            return null;
        }
        BigDecimal eps = new BigDecimal("0.000001");
        BigDecimal due = PosSql.decOf(serverTotal);
        BigDecimal paid = BigDecimal.ZERO;
        List<Map<String, Object>> tenders = new ArrayList<>();
        for (Object o : raw) {
            Map<String, Object> t = new LinkedHashMap<>((Map<String, Object>) o);
            tenders.add(t);
            paid = paid.add(PosSql.dec(t.get("amount")));
        }
        Object expectedRaw = input.get("expectedTotal");
        BigDecimal expected = expectedRaw == null ? null : PosSql.dec(expectedRaw);
        boolean priceMoved = expected != null && expected.subtract(due).abs().compareTo(eps) > 0;
        boolean tendersOff = paid.subtract(due).abs().compareTo(eps) > 0;
        if (!priceMoved && !tendersOff) {
            return null;
        }
        input.remove("expectedTotal");
        Map<String, Object> variance = new LinkedHashMap<>();
        variance.put("deviceTotal", PosSql.js(expected != null ? expected : paid));
        variance.put("serverTotal", PosSql.js(due));
        variance.put("tendered", PosSql.js(paid));
        BigDecimal over = paid.subtract(due);
        if (over.compareTo(eps) > 0) {
            // Cash legs first (change is cash), then any other leg, last first.
            for (boolean cashPass : new boolean[] {true, false}) {
                for (int i = tenders.size() - 1; i >= 0 && over.signum() > 0; i--) {
                    Map<String, Object> t = tenders.get(i);
                    if ("cash".equals(t.get("method")) != cashPass) {
                        continue;
                    }
                    BigDecimal amount = PosSql.dec(t.get("amount"));
                    BigDecimal cut = amount.min(over);
                    t.put("amount", PosSql.js(amount.subtract(cut)));
                    over = over.subtract(cut);
                }
            }
            tenders.removeIf(t -> PosSql.dec(t.get("amount")).compareTo(eps) <= 0);
            boolean anyCash = tenders.stream().anyMatch(t -> "cash".equals(t.get("method")));
            if (!anyCash) {
                input.remove("amountTendered");
            } else if (input.get("amountTendered") == null) {
                input.put("amountTendered", PosSql.js(paid));
            }
            variance.put("overpaid", PosSql.js(paid.subtract(due)));
            variance.put("collected", PosSql.js(due));
        } else if (over.signum() < 0 && over.negate().compareTo(eps) > 0) {
            input.put("allowPartial", true);
            input.remove("amountTendered");
            variance.put("shortfall", PosSql.js(due.subtract(paid)));
            variance.put("collected", PosSql.js(paid));
        } else {
            variance.put("collected", PosSql.js(paid));
        }
        input.put("tenders", tenders);
        return variance;
    }

    private static Map<String, Object> paymentDto(Map<String, Object> input) {
        Map<String, Object> d = new LinkedHashMap<>();
        for (String k : List.of("tenders", "paymentMethod", "amountTendered", "cashSessionId", "occurredAt",
                "allowPartial", "tip", "change")) {
            if (input.get(k) != null) {
                d.put(k, input.get(k));
            }
        }
        return d;
    }

    /** Loyalty, sale event, receipt render and the shared response fields. */
    private Map<String, Object> afterSettle(String orgId, Map<String, Object> invoice, Map<String, Object> input,
            Map<String, Object> pay, boolean isCredit) {
        double total = num(invoice.get("totalAmount"));
        try {
            Object partnerId = invoice.get("partnerId");
            if (partnerId != null) {
                String code = jdbc.sql("SELECT code FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL")
                        .params(partnerId, orgId).query(String.class).optional().orElse(null);
                boolean exists = jdbc.sql("SELECT count(*) FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ?"
                        + " AND \"deletedAt\" IS NULL").params(partnerId, orgId).query(Long.class).single() > 0;
                if (exists && !"WALKIN".equals(code)) {
                    loyalty.earnPoints((String) partnerId, (String) invoice.get("id"), total, "sale");
                }
            }
        } catch (RuntimeException e) {
            log.error("loyalty earnPoints failed: {}", e.getMessage());
        }
        events.publishOnCommit(DomainEvents.POS_SALE_COMPLETED, Obj.of("organizationId", orgId, "invoiceId", invoice.get("id"),
                "invoiceNumber", invoice.get("invoiceNumber"), "cashSessionId", input.get("cashSessionId"),
                "total", PosSql.jsString(invoice.get("totalAmount"))));
        String receiptText = null;
        String receiptHtml = null;
        try {
            Map<String, Object> resolved = receipts.resolveInvoice((String) invoice.get("id"));
            receiptText = receipts.buildTextReceipt(resolved, false, null);
            receiptHtml = receipts.buildHtmlReceipt(resolved, false, null);
        } catch (RuntimeException ignored) {
            // non-fatal
        }
        Object change = isCredit ? 0 : pay != null && pay.get("change") != null ? pay.get("change")
                : PosSql.js(PosSql.dec(input.get("amountTendered") != null ? input.get("amountTendered") : PosSql.decOf(total))
                        .subtract(PosSql.decOf(total)).max(java.math.BigDecimal.ZERO));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paymentIds", pay != null && pay.get("paymentIds") != null ? pay.get("paymentIds") : List.of());
        out.put("total", PosSql.js(total));
        out.put("change", change);
        if (pay != null && pay.get("changeLines") != null) {
            out.put("changeLines", pay.get("changeLines")); // ADR-S106: the change per currency
        }
        out.put("settleMode", isCredit ? "credit" : "tender");
        out.put("amountDue", isCredit ? PosSql.js(total) : 0);
        out.put("receiptId", pay == null ? null : pay.get("receiptId"));
        out.put("receiptText", receiptText);
        out.put("receiptHtml", receiptHtml);
        return out;
    }

    /** Map a POS cart line to the Order line (raw — server-side folding / pricing). */
    private static List<Map<String, Object>> toOrderLines(List<Map<String, Object>> lines) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> l : lines) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (String k : List.of("productId", "menuItemId", "sku", "description", "quantity", "unitPrice", "taxId",
                    "discountPercent", "discountType", "discountAmount", "discountReason", "note", "modifiers", "variantId",
                    "accompanimentOptionIds", "comboId", "taxInclusive", "course")) {
                m.put(k, l.get(k));
            }
            // R-series (V766): what the till captured on the line
            for (String k : List.of("serialNumbers", "lotId", "overridePrice", "priceOverrideReason")) {
                if (l.get(k) != null) {
                    m.put(k, l.get(k));
                }
            }
            out.add(m);
        }
        return out;
    }

    // ─── tabs ───

    public Map<String, Object> getTab(String tableId) {
        Map<String, Object> order = orders.getOpenOrderForTable(tableId);
        return order == null ? null : toTabView(order);
    }

    public Map<String, Object> resumeOrder(String orderId) {
        return toTabView(orders.getOrder(orderId));
    }

    /** The terminal's tab view of an open order. */
    private Map<String, Object> toTabView(Map<String, Object> o) {
        String orgId = org();
        Map<String, Object> customer = o.get("partnerId") == null ? null : SqlRows.one(jdbc.sql("SELECT id, code, name FROM"
                + " \"Partner\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(o.get("partnerId"), orgId));
        List<Map<String, Object>> items = PosOrdersService.maps(o.get("items"));
        Set<String> variantIds = new LinkedHashSet<>();
        Set<String> optionIds = new LinkedHashSet<>();
        for (Map<String, Object> it : items) {
            if (it.get("variantId") != null) {
                variantIds.add((String) it.get("variantId"));
            }
            optionIds.addAll(PosSql.strings(it.get("accompanimentOptionIds")));
        }
        Map<String, Object> variantPrice = new HashMap<>();
        for (String v : variantIds) {
            Object p = jdbc.sql("SELECT price FROM \"MenuItemVariant\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL")
                    .params(v, orgId).query(PosSql.SCALAR).optional().orElse(null);
            if (p != null) {
                variantPrice.put(v, PosSql.js(p));
            }
        }
        Map<String, Double> optionImpact = new HashMap<>();
        for (String id : optionIds) {
            Object p = jdbc.sql("SELECT \"priceImpact\" FROM \"AccompanimentOption\" WHERE id = ? AND \"organizationId\" = ?"
                    + " AND \"deletedAt\" IS NULL").params(id, orgId).query(PosSql.SCALAR).optional().orElse(null);
            if (p != null) {
                optionImpact.put(id, num(p));
            }
        }
        Set<String> staffIds = new LinkedHashSet<>();
        if (o.get("waiterId") != null) {
            staffIds.add((String) o.get("waiterId"));
        }
        for (Map<String, Object> it : items) {
            if (it.get("punchedById") != null && it.get("punchedByName") == null) {
                staffIds.add((String) it.get("punchedById"));
            }
        }
        Map<String, String> staffName = new HashMap<>();
        for (String id : staffIds) {
            Map<String, Object> u = SqlRows.one(jdbc.sql("SELECT \"firstName\", \"lastName\" FROM \"User\" WHERE id = ?"
                    + " AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(id, orgId));
            if (u != null) {
                staffName.put(id, (u.get("firstName") + (PosSql.truthy(u.get("lastName")) ? " " + u.get("lastName") : "")).trim());
            }
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", o.get("id"));
        view.put("orderNumber", o.get("orderNumber"));
        view.put("status", o.get("status"));
        view.put("legacyStatus", OrderStatusUtil.toLegacy((String) o.get("status")));
        view.put("version", o.get("version") == null ? 0 : o.get("version"));
        view.put("subtotal", PosSql.jsString(o.get("subtotal") == null ? 0 : o.get("subtotal")));
        view.put("discountTotal", PosSql.jsString(o.get("discountTotal") == null ? 0 : o.get("discountTotal")));
        view.put("taxAmount", PosSql.jsString(o.get("taxAmount") == null ? 0 : o.get("taxAmount")));
        view.put("totalAmount", PosSql.jsString(o.get("totalAmount") == null ? 0 : o.get("totalAmount")));
        view.put("guestCount", o.get("guestCount"));
        view.put("partnerId", o.get("partnerId"));
        view.put("customer", customer);
        view.put("pricelistId", o.get("pricelistId")); // ADR-S113: the price list chosen for the sale, null = none
        view.put("pricelistName", tillLists.name((String) o.get("pricelistId")));
        if (o.get("pricelistId") != null) {
            view.put("saleApproval", approvals.view(o, items)); // who approved it as it is saved now, null = nobody
        }
        view.put("tableId", o.get("tableId"));
        view.put("orderType", o.get("orderType"));
        view.put("waiterId", o.get("waiterId"));
        view.put("waiterName", o.get("waiterId") == null ? null : staffName.get((String) o.get("waiterId")));
        view.put("transactionDiscountPercent", PosSql.js(o.get("transactionDiscountPercent")));
        view.put("transactionDiscountType", o.get("transactionDiscountType"));
        view.put("transactionDiscountAmount", PosSql.js(o.get("transactionDiscountAmount")));
        view.put("discountReason", o.get("discountReason"));
        view.put("cashSessionId", o.get("cashSessionId"));
        view.put("billPrintCount", PosSql.js(o.get("billPrintCount")));
        view.put("kotPrintCount", PosSql.js(o.get("kotPrintCount")));
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Map<String, Object> it : items) {
            double qty = num(it.get("quantity"));
            double unit = num(it.get("unitPrice"));
            double disc = num(it.get("discountPercent"));
            double total = qty * unit - ("fixed_amount".equals(it.get("discountType")) ? num(it.get("discountAmount"))
                    : qty * unit * disc / 100);
            List<String> accIds = PosSql.strings(it.get("accompanimentOptionIds"));
            List<String> parts = new ArrayList<>();
            for (String part : (it.get("note") == null ? "" : it.get("note").toString()).split(" \\| ", -1)) {
                if (!part.isEmpty() && !part.startsWith("+ ")) {
                    parts.add(part);
                }
            }
            String userNote = String.join(" | ", parts);
            double impact = 0;
            for (String id : accIds) {
                impact += optionImpact.getOrDefault(id, 0.0);
            }
            Object punchedById = it.get("punchedById") != null ? it.get("punchedById") : o.get("waiterId");
            Object punchedByName = it.get("punchedByName") != null ? it.get("punchedByName")
                    : it.get("punchedById") != null && staffName.get((String) it.get("punchedById")) != null
                            ? staffName.get((String) it.get("punchedById"))
                            : o.get("waiterId") != null ? staffName.get((String) o.get("waiterId")) : null;
            List<Map<String, Object>> mods = new ArrayList<>();
            for (Object m : PosSql.list(it.get("modifiers"))) {
                Map<String, Object> mm = PosSql.map(m);
                mods.add(Obj.of("modifierId", mm.get("modifierId"), "name", mm.get("name"),
                        "priceDelta", PosSql.jsString(mm.get("priceDelta"))));
            }
            Map<String, Object> l = new LinkedHashMap<>();
            l.put("id", it.get("id"));
            l.put("productId", it.get("productId"));
            l.put("menuItemId", it.get("menuItemId"));
            l.put("description", it.get("description"));
            l.put("quantity", PosSql.jsString(it.get("quantity")));
            l.put("unitPrice", PosSql.jsString(it.get("unitPrice")));
            l.put("total", JsFormat.str(total));
            l.put("taxId", it.get("taxId"));
            l.put("taxInclusive", it.get("taxInclusive") == null ? false : it.get("taxInclusive"));
            l.put("discountPercent", PosSql.jsString(it.get("discountPercent") == null ? 0 : it.get("discountPercent")));
            l.put("discountType", it.get("discountType"));
            l.put("discountAmount", PosSql.jsString(it.get("discountAmount") == null ? 0 : it.get("discountAmount")));
            l.put("discountReason", it.get("discountReason"));
            l.put("course", it.get("course"));
            l.put("kitchenPrintedQty", PosSql.js(it.get("kitchenPrintedQty")));
            l.put("kotPrintedQty", PosSql.js(it.get("kotPrintedQty")));
            l.put("billPrintedQty", PosSql.js(it.get("billPrintedQty")));
            l.put("kitchenStatus", it.get("kitchenStatus") == null ? "pending" : it.get("kitchenStatus"));
            l.put("punchedById", punchedById);
            l.put("punchedByName", punchedByName);
            l.put("note", userNote.isEmpty() ? null : userNote);
            l.put("variantId", it.get("variantId"));
            l.put("variantName", it.get("variantName"));
            l.put("variantPrice", it.get("variantId") != null ? variantPrice.get((String) it.get("variantId")) : null);
            l.put("accompanimentOptionIds", accIds);
            l.put("accompanimentNames", PosSql.strings(it.get("accompanimentNames")));
            l.put("accompanimentPriceImpact", PosSql.js(impact));
            l.put("modifiers", mods);
            // R-series (V766): what the till captured on the line comes back with it; a recalled sale lost it before.
            // The reason alone is a typed price that is the list's own one: it stays typed (ADR-S113).
            if (it.get("originalUnitPrice") != null || it.get("priceOverrideReason") != null) {
                l.put("overridePrice", PosSql.jsString(orders.typedPrice(it)));
                l.put("priceOverrideReason", it.get("priceOverrideReason"));
            }
            if (!PosSql.strings(it.get("serialNumbers")).isEmpty()) {
                l.put("serialNumbers", PosSql.strings(it.get("serialNumbers")));
            }
            if (it.get("lotId") != null) {
                l.put("lotId", it.get("lotId"));
            }
            lines.add(l);
        }
        view.put("lines", lines);
        return view;
    }

    private void linkTableOrder(String tableId, String orderId, Object guestCount) {
        db.insert(PosTableOrder.class, Obj.of("organizationId", org(), "tableId", tableId, "orderId", orderId,
                "guestCount", guestCount == null ? null : (int) num(guestCount), "openedAt", PosDb.raw(NOW)));
    }

    private void closeTableLink(String tableId, String orderId) {
        db.updateMany(PosTableOrder.class, Obj.of("closedAt", PosDb.raw(NOW)), "\"tableId\" = ? AND \"orderId\" = ?"
                + " AND \"closedAt\" IS NULL AND \"organizationId\" = ?", tableId, orderId, org());
    }

    /** Add a round to a table's tab (opens the order on the first round). */
    public Map<String, Object> addToTab(String tableId, Map<String, Object> input) {
        List<Map<String, Object>> rawLines = PosOrdersService.maps(input.get("lines"));
        if (rawLines.isEmpty()) {
            throw ApiException.badRequest("No items to add");
        }
        Map<String, Object> authority = new LinkedHashMap<>();
        authority.put("lines", rawLines);
        for (String k : List.of("transactionDiscountPercent", "overrideById", "overridePin", "expectedTotal",
                "expectedVersion")) {
            authority.put(k, input.get(k));
        }
        PosOrdersService.Quote q = orders.quoteRaw(authority);
        pricing.assertAuthority(PosOrdersService.pricingLines(q.baseLines()), authority);
        List<Map<String, Object>> lines = toOrderLines(rawLines);
        Map<String, Object> existing = orders.getOpenOrderForTable(tableId);
        Map<String, Object> order;
        if (existing != null) {
            Map<String, Object> dto = new LinkedHashMap<>();
            dto.put("lines", lines);
            dto.put("sendToKitchen", input.get("sendToKitchen"));
            dto.put("guestCount", input.get("guestCount"));
            dto.put("overrideById", input.get("overrideById"));
            if (input.containsKey("transactionDiscountPercent")) {
                dto.put("transactionDiscountPercent", input.get("transactionDiscountPercent"));
            }
            order = orders.addItems((String) existing.get("id"), dto);
        } else {
            Map<String, Object> dto = new LinkedHashMap<>();
            dto.put("orderType", "dine_in");
            dto.put("tableId", tableId);
            dto.put("cashSessionId", input.get("cashSessionId"));
            dto.put("partnerId", input.get("partnerId"));
            dto.put("guestCount", input.get("guestCount"));
            dto.put("overrideById", input.get("overrideById"));
            dto.put("lines", lines);
            order = orders.createOrder(dto);
            linkTableOrder(tableId, (String) order.get("id"), input.get("guestCount"));
            if (Boolean.TRUE.equals(input.get("sendToKitchen"))) {
                try {
                    orders.fireKitchen((String) order.get("id"));
                } catch (RuntimeException e) {
                    log.warn("fireKitchen failed: {}", e.getMessage());
                }
            } else {
                orders.autoSendRoutedLines((String) order.get("id"));
            }
        }
        return toTabView(order);
    }

    /** Auto-save: replace the table's open order with exactly these lines (empty = cancel + free the table). */
    public Map<String, Object> saveTabItems(String tableId, Map<String, Object> input) {
        Map<String, Object> existing = orders.getOpenOrderForTable(tableId);
        if (existing != null && splitInProgress((String) existing.get("id"))) {
            throw ApiException.badRequest("Split in progress — settle or cancel the split before changing this order.");
        }
        List<Map<String, Object>> lines = toOrderLines(PosOrdersService.maps(input.get("lines")));
        if (lines.isEmpty()) {
            if (existing != null) {
                if (input.get("expectedVersion") == null) {
                    throw ApiException.badRequest("An order version is required before clearing saved items");
                }
                String reason = input.get("cancelReason") != null ? (String) input.get("cancelReason") : "Order emptied";
                orders.cancelOrder((String) existing.get("id"), reason, input.get("expectedVersion"),
                        (String) input.get("overrideById"), (String) input.get("overridePin"));
                closeTableLink(tableId, (String) existing.get("id"));
            }
            return null;
        }
        Map<String, Object> order;
        if (existing != null) {
            Map<String, Object> dto = new LinkedHashMap<>(input);
            dto.put("lines", lines);
            order = orders.saveItems((String) existing.get("id"), dto);
        } else {
            if (!Boolean.TRUE.equals(input.get("newRound"))) {
                throw ApiException.conflict("This table has no open order to save into — it may have been settled or"
                        + " cancelled on another terminal. Reload the table before selling.");
            }
            Map<String, Object> dto = new LinkedHashMap<>();
            dto.put("orderType", "dine_in");
            dto.putAll(input);
            dto.put("tableId", tableId);
            dto.put("lines", lines);
            order = orders.createOrder(dto);
            linkTableOrder(tableId, (String) order.get("id"), input.get("guestCount"));
            orders.autoSendRoutedLines((String) order.get("id"));
        }
        return toTabView(order);
    }

    private boolean splitInProgress(String orderId) {
        return jdbc.sql("SELECT count(*) FROM \"SplitBill\" WHERE \"sourceOrderId\" = ? AND \"organizationId\" = ?"
                + " AND status::text <> 'void'").params(orderId, org()).query(Long.class).single() > 0;
    }

    public Map<String, Object> fireTabToKitchen(String tableId) {
        Map<String, Object> order = orders.getOpenOrderForTable(tableId);
        if (order == null) {
            throw ApiException.badRequest("No open order to send to the kitchen");
        }
        return orders.fireKitchen((String) order.get("id"));
    }

    /** Settle a table's open tab. */
    public Map<String, Object> settleTab(String tableId, Map<String, Object> inputIn) {
        return saleScope(() -> settleTabInScope(tableId, inputIn));
    }

    private Map<String, Object> settleTabInScope(String tableId, Map<String, Object> inputIn) {
        Map<String, Object> input = request(inputIn);
        String orgId = org();
        OccurredAt.resolveRecorded((String) input.get("occurredAt"), "pos.sale");
        input.put("cashSessionId", requireCashSession(input));
        billing.preflightTill(input); // ADR-S106: before the first lock, so that a refusal can simply be sent again
        lock.executeWithoutResult(st -> jdbc.sql("SELECT id FROM \"PosTable\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                .params(tableId, orgId).query().listOfRows());
        String recovery = recoveryOrderId();
        Map<String, Object> order = recovery != null ? orders.getOrder(recovery) : orders.getOpenOrderForTable(tableId);
        if (order == null) {
            throw ApiException.badRequest("No open tab to settle on this table");
        }
        if (PosSql.list(order.get("items")).isEmpty()) {
            throw ApiException.badRequest("The tab is empty");
        }
        return settleResolvedOrder(order, input);
    }

    /** Settle any open order by id. */
    public Map<String, Object> settleOrder(String orderId, Map<String, Object> inputIn) {
        return saleScope(() -> settleOrderInScope(orderId, inputIn));
    }

    private Map<String, Object> settleOrderInScope(String orderId, Map<String, Object> inputIn) {
        Map<String, Object> input = request(inputIn);
        String orgId = org();
        OccurredAt.resolveRecorded((String) input.get("occurredAt"), "pos.sale");
        input.put("cashSessionId", requireCashSession(input));
        billing.preflightTill(input); // ADR-S106: before the first lock, so that a refusal can simply be sent again
        lock.executeWithoutResult(st -> jdbc.sql("SELECT id FROM \"Order\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                .params(orderId, orgId).query().listOfRows());
        Map<String, Object> order = orders.getOrder(orderId);
        if (order.get("invoiceId") != null && !orderId.equals(recoveryOrderId())) {
            throw ApiException.badRequest("This order is already billed; collect against its existing invoice");
        }
        if ("cancelled".equals(order.get("status")) || "closed".equals(order.get("status"))) {
            throw ApiException.badRequest("Order is " + order.get("status"));
        }
        if (PosSql.list(order.get("items")).isEmpty()) {
            throw ApiException.badRequest("The order is empty");
        }
        return settleResolvedOrder(order, input);
    }

    /** Shared settle tail for an already-resolved open order. */
    private void fireKitchenQuietly(String orderId) {
        try {
            orders.fireKitchen(orderId);
        } catch (RuntimeException e) {
            log.warn("fireKitchen failed: {}", e.getMessage());
        }
    }

    private Map<String, Object> settleResolvedOrder(Map<String, Object> orderIn, Map<String, Object> input) {
        return settleResolvedOrder(orderIn, input, false);
    }

    private Map<String, Object> settleResolvedOrder(Map<String, Object> orderIn, Map<String, Object> input,
            boolean fireAfterInvoice) {
        String orgId = org();
        Map<String, Object> order = new LinkedHashMap<>(orderIn);
        String orderId = (String) order.get("id");
        if (splitInProgress(orderId)) {
            throw ApiException.badRequest("This order has a split in progress — settle each split bill instead.");
        }
        if (order.get("cashSessionId") != null && input.get("cashSessionId") != null
                && !order.get("cashSessionId").equals(input.get("cashSessionId"))) {
            throw ApiException.badRequest("This order belongs to a different register session");
        }
        if (order.get("invoiceId") == null && input.get("expectedVersion") != null
                && PosSql.intOf(order.get("version")) != num(input.get("expectedVersion"))) {
            throw ApiException.badRequest("The saved order changed. Review it before paying.");
        }
        if (order.get("invoiceId") == null) {
            List<Map<String, Object>> priced = order.get("items") != null ? PosOrdersService.maps(order.get("items"))
                    : PosOrdersService.maps(orders.getOrder(orderId).get("items"));
            List<Map<String, Object>> lines = new ArrayList<>();
            for (Map<String, Object> i : priced) {
                Map<String, Object> l = new LinkedHashMap<>(i);
                l.put("quantity", num(i.get("quantity")));
                l.put("unitPrice", num(i.get("unitPrice")));
                l.put("discountType", i.get("discountType") == null ? null : i.get("discountType").toString());
                lines.add(l);
            }
            // ADR-S113: prices and approvals are judged for the customer on the bill, who may be named only now. A
            // checkout that goes on after a break priced its lines itself, and an offline sale is never refused.
            String customer = PosSql.truthy(input.get("partnerId")) ? (String) input.get("partnerId")
                    : (String) order.get("partnerId");
            if (!fireAfterInvoice && !com.inventoryerp.kernel.common.OfflineReplay.active()) {
                orders.assertPricesStand(order, priced, customer, input.get("cashSessionId"));
            }
            PosSaleApprovals.Sale sale = approvals.sale(order, customer, priced, input);
            approvals.attach(input, sale, orderId, fireAfterInvoice ? PosSql.str(input, "replacesOrderId") : null);
            pricing.assertAuthority(lines, input, sale);
            billing.preflightBelowCost(order, priced, input);
        }
        pricing.verifyNamedApprover(input);
        Map<String, Object> bill = invoiceDto(input);
        Object partnerId = input.get("partnerId");
        boolean otherCustomer = PosSql.truthy(partnerId) && !partnerId.equals(order.get("partnerId"));
        if (otherCustomer) {
            // Post-parity: the customer attached at settle must belong to this organization (Nest wrote any id).
            if (jdbc.sql("SELECT count(*) FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL")
                    .params(partnerId, orgId).query(Long.class).single() == 0) {
                throw ApiException.badRequest("Customer not found");
            }
            // ADR-S113: the prices stay those of the list the sale was saved with, whatever list this customer has
            bill.put(PosInvoiceService.PRICED_ON, tillLists.inForce((String) order.get("pricelistId"),
                    (String) order.get("partnerId")));
            order.put("partnerId", partnerId);
        }
        boolean isCredit = "credit".equals(input.get("settleMode"));
        preflightTip(input, isCredit);
        if (isCredit) {
            assertCreditCustomer((String) order.get("partnerId"), (String) order.get("branchId"), orderId);
        }
        if (order.get("invoiceId") == null) {
            billing.preflightOrderPayment(order, input);
        }
        // Written once the payment is good, on the order whose prices were judged for this customer: one that somebody
        // saved again in the meantime has lines nobody judged.
        if (otherCustomer && db.updateMany(Order.class, Obj.of("partnerId", partnerId),
                "id = ? AND \"organizationId\" = ? AND version = ?", orderId, orgId,
                PosSql.intOf(order.get("version"))) == 0) {
            throw ApiException.badRequest("The saved order changed. Review it before paying.");
        }
        bill.put(PosInvoiceService.NOT_BILLED_YET, order.get("invoiceId") == null);
        Map<String, Object> invoice;
        try {
            invoice = billing.generatePosInvoice(orderId, bill, false);
        } catch (RuntimeException e) {
            log.error("[settle] invoice generation failed for order {}: {}", orderId, e.getMessage());
            throw e;
        }
        if (fireAfterInvoice) {
            fireKitchenQuietly(orderId);
        }
        Map<String, Object> pay;
        try {
            pay = isCredit ? billing.settleCredit((String) invoice.get("id"), Obj.of("partnerId", order.get("partnerId")))
                    : billing.receivePayment((String) invoice.get("id"), paymentDto(input));
        } catch (RuntimeException e) {
            log.error("[settle] payment failed for invoice {} ({}): {}", invoice.get("invoiceNumber"), invoice.get("id"),
                    e.getMessage());
            throw e;
        }
        Object tableStatus = null;
        if (order.get("tableId") != null) {
            try {
                tableStatus = tables.closeTableOrder((String) order.get("tableId"), orderId).get("tableStatus");
            } catch (RuntimeException e) {
                log.warn("Close table failed: {}", e.getMessage());
            }
        }
        Map<String, Object> res = afterSettle(orgId, invoice, input, pay, isCredit);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("invoiceId", invoice.get("id"));
        out.put("invoiceNumber", invoice.get("invoiceNumber"));
        out.put("orderId", orderId);
        out.put("orderNumber", order.get("orderNumber"));
        for (String k : List.of("paymentIds", "total", "change", "settleMode", "amountDue")) {
            out.put(k, res.get(k));
        }
        if (res.get("changeLines") != null) {
            out.put("changeLines", res.get("changeLines")); // ADR-S106: the change per currency
        }
        if (tableStatus != null) {
            out.put("tableStatus", tableStatus);
        }
        if (pay != null && pay.get("tip") != null) {
            out.put("tip", pay.get("tip"));
        }
        if (input.get(PosInvoiceService.OFFLINE_CREDIT_FLAG) != null) {
            out.put("creditProblem", input.get(PosInvoiceService.OFFLINE_CREDIT_FLAG));
        }
        Map<String, Object> approvalProblem = PosSaleApprovals.problem(bill);
        if (approvalProblem != null) {
            out.put("approvalProblem", approvalProblem); // ADR-S113: only of a sale from an offline till
        }
        putReceipt(out, res);
        return out;
    }

    private PosBelowCost belowCost;

    /** R-series: selling below cost (setter: keeps this service's constructor unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setBelowCost(PosBelowCost belowCost) {
        this.belowCost = belowCost;
    }

    private PosPriceLists tillLists;

    /** ADR-S113: the price list chosen for a sale (setter, as above). */
    @org.springframework.beans.factory.annotation.Autowired
    void setTillLists(PosPriceLists tillLists) {
        this.tillLists = tillLists;
    }

    private PosSaleApprovals approvals;

    /** ADR-S113: approvals kept with a sale (setter, as above). */
    @org.springframework.beans.factory.annotation.Autowired
    void setApprovals(PosSaleApprovals approvals) {
        this.approvals = approvals;
    }

    /**
     * {@code POST /pos/orders/:id/approval} (ADR-S113): a manager approves a saved sale with a chosen price list as it
     * stands, by their PIN or as the one signed in at the till. Kept with the order: a parked sale is paid later, also
     * by somebody else, without a second PIN as long as nothing on it changed.
     */
    public Map<String, Object> approveSale(String orderId, Map<String, Object> input) {
        List<String> kinds = PosSql.strings(input.get("kinds")).stream().filter(PosSql::truthy).distinct().sorted()
                .toList();
        String reason = input.get("reason") == null || input.get("reason").toString().isBlank() ? null
                : input.get("reason").toString().trim();
        if (kinds.isEmpty()) {
            throw ApiException.badRequest("Say what is approved on this sale");
        }
        if (kinds.contains(PosBelowCost.APPROVAL) && reason == null) {
            throw ApiException.badRequest("A reason for selling below cost or below the smallest margin is required");
        }
        String managerId = approvals.approver(input, kinds);
        return lock.execute(st -> {
            Map<String, Object> order = orders.lockOrder(orderId);
            PosOrdersService.assertEditable(order);
            PosOrdersService.assertVersion(order, input.get("expectedVersion"));
            List<Map<String, Object>> items = PosOrdersService.maps(orders.getOrder(orderId).get("items"));
            if (items.isEmpty()) {
                throw ApiException.badRequest("The order is empty");
            }
            return approvals.keep(order, items, managerId, kinds, reason);
        });
    }

    /** {@code POST /pos/orders/:id/invoice}: bill a saved order; its payment is taken on the invoice. */
    public Map<String, Object> billOrder(String orderId, Map<String, Object> input) {
        Map<String, Object> order = orders.getOrder(orderId);
        if (order.get("pricelistId") != null && order.get("invoiceId") == null) {
            orders.assertPricesStand(order, PosOrdersService.maps(order.get("items")), (String) order.get("partnerId"),
                    input.get("cashSessionId"));
        }
        return billing.generatePosInvoice(orderId, input, false);
    }

    private PosTipsService tips;

    /** ADR-S100 (setter: keeps this service's constructor unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setTips(PosTipsService tips) {
        this.tips = tips;
    }

    /** ADR-S100: refuse a tip that cannot be booked before the sale is invoiced. */
    private void preflightTip(Map<String, Object> input, boolean isCredit) {
        PosTipsService.Tip tip = PosTipsService.parse(input.get("tip"));
        if (tip == null) {
            return;
        }
        if (isCredit) {
            throw ApiException.badRequest("A tip is taken with a payment, not on credit");
        }
        tips.preflight(tip, input.get("cashSessionId"));
    }

    private CreditService credit;

    /** ADR-S022 (setter, as above). */
    @org.springframework.beans.factory.annotation.Autowired
    void setCredit(CreditService credit) {
        this.credit = credit;
    }

    /** Credit needs a real, named customer within their limit; {@code saleOrderId} is the order about to be charged. */
    private void assertCreditCustomer(String partnerId, String branchId, String saleOrderId) {
        // Post-parity (owner-approved 2026-11-10): an on-account sale needs pos:credit on every route. Nest checked it
        // only on POST /pos/invoices/:id/credit, so settleMode=credit on checkout / settle needed just pos:checkout.
        if (!pricing.currentPermissions(PosSql.user()).contains("pos:credit")) {
            throw ApiException.forbidden("Missing required permission(s): pos:credit");
        }
        if (partnerId == null || partnerId.isEmpty()) {
            throw ApiException.badRequest("Select a customer to charge on account");
        }
        String orgId = org();
        Map<String, Object> partner = SqlRows.one(jdbc.sql("SELECT code FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ?"
                + " AND \"deletedAt\" IS NULL").params(partnerId, orgId));
        if (partner == null) {
            throw ApiException.badRequest("Customer not found");
        }
        if ("WALKIN".equals(partner.get("code"))) {
            throw ApiException.badRequest("The walk-in customer cannot buy on account — select a named customer");
        }
        if (com.inventoryerp.kernel.common.OfflineReplay.active()) {
            return; // the sale was made without a connection: the preflight flags what the rules below would refuse
        }
        CreditStatus status = CreditStatus.resolve(jdbc, credit, orgId, partnerId, branchId, saleOrderId, false);
        if (status.creditHold()) {
            throw ApiException.badRequest("This customer is on credit hold — new credit sales are blocked");
        }
        if (status.used()) {
            throw ApiException.badRequest("Credit limit reached: outstanding " + PosSql.jsString(status.outstanding())
                    + " of limit " + PosSql.jsString(status.creditLimit()));
        }
    }

    private RegisteredTills tills;

    /** Setter: keeps the constructor unchanged. */
    @org.springframework.beans.factory.annotation.Autowired
    void setTills(RegisteredTills tills) {
        this.tills = tills;
    }

    /** H1 / F17: an explicitly selected open register, owned by the caller unless the drawer is shared. */
    private String requireCashSession(Map<String, Object> input) {
        String orgId = org();
        String userId = user();
        Object id = input.get("cashSessionId");
        if (settings.retail().registeredTillsOnly()) {
            tills.assertThisOne();
        }
        if (PosSql.truthy(id)) {
            Map<String, Object> session = SqlRows.one(jdbc.sql("SELECT cs.id, cs.status::text AS status, cs.\"userId\","
                    + " cr.\"isActive\", cr.\"deletedAt\", cr.id AS \"registerId\" FROM \"CashSession\" cs LEFT JOIN"
                    + " \"CashRegister\" cr ON cr.id = cs.\"cashRegisterId\" WHERE cs.id = ? AND cs.\"organizationId\" = ?")
                    .params(id, orgId));
            if (session == null || !"open".equals(session.get("status"))) {
                throw ApiException.badRequest("The original register session is not open. Resolve the pending sale"
                        + " before selecting another session.");
            }
            if (session.get("registerId") == null || !Boolean.TRUE.equals(session.get("isActive"))
                    || session.get("deletedAt") != null) {
                throw ApiException.badRequest("This register is no longer active. Close its session and select another register.");
            }
            if (userId == null || !userId.equals(session.get("userId"))) {
                if (!settings.sharedDrawer() && !id.equals(com.inventoryerp.kernel.common.OfflineReplay.stated(
                        com.inventoryerp.kernel.common.OfflineReplay.SUPERVISED_SHIFT))) {
                    throw ApiException.badRequest("This register is open under another cashier. Complete a shift handover"
                            + " before selling on it, or enable the shared-drawer setting.");
                }
            }
            return (String) session.get("id");
        }
        throw ApiException.badRequest("Select an open register before completing any POS sale");
    }

    private static String resolvePaymentMode(List<Object> tenders) {
        Set<Object> methods = new LinkedHashSet<>();
        for (Object t : tenders) {
            methods.add(PosSql.map(t).get("method"));
        }
        if (methods.size() == 1) {
            Object m = methods.iterator().next();
            if ("cash".equals(m)) {
                return "cash";
            }
            if ("card".equals(m) || "bank".equals(m)) {
                return "card";
            }
            if ("mobile_money".equals(m)) {
                return "mobile_money";
            }
        }
        return "mixed";
    }
}
