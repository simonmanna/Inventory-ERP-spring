package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.NOW;
import static com.inventoryerp.pos.application.PosSql.dec;
import static com.inventoryerp.pos.application.PosSql.num;
import static com.inventoryerp.pos.application.PosSql.org;
import static com.inventoryerp.pos.application.PosSql.user;

import com.inventoryerp.core.application.PaymentTermService;
import com.inventoryerp.core.application.PriceSnapshotService;
import com.inventoryerp.core.application.UomConversionService;
import com.inventoryerp.accounting.application.AccountDeterminationService;
import com.inventoryerp.accounting.application.OrgDates;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.accounting.application.TenderAccount;
import com.inventoryerp.core.domain.Product;
import com.inventoryerp.credit.application.CreditService;
import com.inventoryerp.inventory.application.PosStockLocation;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockReservationService;
import com.inventoryerp.inventory.application.StockReversalService;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.invoicing.application.DocumentBuilderService;
import com.inventoryerp.invoicing.application.DocumentBuilderService.Grouped;
import com.inventoryerp.invoicing.application.DocumentBuilderService.PreparedLine;
import com.inventoryerp.invoicing.application.DocumentBuilderService.Totals;
import com.inventoryerp.invoicing.application.PaymentService;
import com.inventoryerp.invoicing.domain.Invoice;
import com.inventoryerp.invoicing.domain.InvoiceItem;
import com.inventoryerp.invoicing.domain.InvoiceItemModifier;
import com.inventoryerp.invoicing.domain.InvoiceItemRecipeIngredient;
import com.inventoryerp.invoicing.domain.Receipt;
import com.inventoryerp.invoicing.domain.ReceiptItem;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.shared.web.EntityJson;
import com.inventoryerp.kernel.common.Money;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.common.Savepoints;
import com.inventoryerp.kernel.common.OccurredAt;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.idempotency.BusinessOutcome;
import com.inventoryerp.kernel.notifications.NotificationsService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.sequence.SequenceService;
import com.inventoryerp.kernel.settings.SettingResolverService;
import com.inventoryerp.kernel.settings.SettingResolverService.SettingContext;
import com.inventoryerp.kernel.web.JsonConfig;
import com.inventoryerp.kernel.workflow.WorkflowService;
import com.inventoryerp.pos.domain.InventoryException;
import com.inventoryerp.pos.domain.Order;
import com.inventoryerp.pos.domain.OrderItem;
import com.inventoryerp.pos.domain.OrderItemModifier;
import com.inventoryerp.pos.domain.PosRefund;
import com.inventoryerp.pos.domain.StockPostingJob;
import com.inventoryerp.shared.events.DomainEvents;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * POS billing on the Invoice table (port of {@code billing/pos-invoice.service.ts} and {@code refund-operation.ts}):
 * the Invoice posts its own GL (Dr AR / Cr Revenue+Tax), payments allocate to it, receipts are generated from it,
 * stock is relieved asynchronously by durable {@code StockPostingJob}s.
 */
@Service
public class PosInvoiceService {

    /** How the reason of a refund starts that takes a whole sale back as never made. */
    public static final String VOID = "VOID: ";

    private static final Logger log = LoggerFactory.getLogger(PosInvoiceService.class);
    private static final Map<String, String> MODE_FROM_METHOD = Map.of("cash", "cash", "bank", "card", "card", "card",
            "mobile_money", "mobile_money", "store_credit", "mixed", "gift_card", "mixed");

    /** Context threaded through stock posting. */
    /**
     * Drain context. {@code stockDate}: the sale's date for the stock moves and their COGS (null = now);
     * {@code stockDateNote}: ledger note when that date had to move out of a closed period.
     */
    /**
     * {@code stockDate}: the posting date of the sale's stock moves (clamped to an open date); {@code saleAt}: when the
     * sale happened, unclamped (ADR-S088 effective time).
     */
    record Ctx(String invoiceId, String invoiceNumber, String orderId, Instant stockDate, String stockDateNote,
            Instant saleAt) {
        Ctx(String invoiceId, String invoiceNumber, String orderId) {
            this(invoiceId, invoiceNumber, orderId, null, null, null);
        }
    }

    private final PosDb db;
    private final JdbcClient jdbc;
    private final AuditService audit;
    private final EventBus events;
    private final DocumentBuilderService builder;
    private final SequenceService sequence;

    private com.inventoryerp.kernel.sequence.GaplessSequenceService gapless;

    @org.springframework.beans.factory.annotation.Autowired
    void setGapless(com.inventoryerp.kernel.sequence.GaplessSequenceService gapless) {
        this.gapless = gapless;
    }
    private final PaymentService payments;
    private final PostingService posting;
    private final AccountDeterminationService determination;
    private final StockService stock;
    private final StockReservationService reservations;
    private final PosReceiptsService receipts;
    private final PosOverridesService overrides;
    private final WorkflowService workflows;
    private final SettingResolverService settings;
    private final NotificationsService notifications;
    private final PricingPolicy pricing;
    private final PosStockLocation locations;
    private final TransactionTemplate tx;
    /** The checks before anything of a payment is written: they lock and read, so their commit is no sign of a booking. */
    private final TransactionTemplate checks;

    private final PriceSnapshotService snapshots;
    private final UomConversionService uom;

    public PosInvoiceService(PosDb db, AuditService audit, EventBus events, DocumentBuilderService builder,
            SequenceService sequence, PaymentService payments, PostingService posting,
            AccountDeterminationService determination, StockService stock, StockReservationService reservations,
            PosReceiptsService receipts, PosOverridesService overrides, WorkflowService workflows,
            SettingResolverService settings, NotificationsService notifications, PricingPolicy pricing,
            PosStockLocation locations, PlatformTransactionManager txm, PriceSnapshotService snapshots,
            UomConversionService uom) {
        this.snapshots = snapshots;
        this.uom = uom;
        this.db = db;
        this.jdbc = db.jdbc();
        this.audit = audit;
        this.events = events;
        this.builder = builder;
        this.sequence = sequence;
        this.payments = payments;
        this.posting = posting;
        this.determination = determination;
        this.stock = stock;
        this.reservations = reservations;
        this.receipts = receipts;
        this.overrides = overrides;
        this.workflows = workflows;
        this.settings = settings;
        this.notifications = notifications;
        this.pricing = pricing;
        this.locations = locations;
        this.tx = new TransactionTemplate(txm);
        this.checks = new TransactionTemplate(txm);
        this.checks.setName(BusinessOutcome.RETRY_SAFE_TX);
    }

    private PosServiceCharge serviceCharge;

    /** ADR-S099 (setter: keeps the constructor of this widely used service unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setServiceCharge(PosServiceCharge serviceCharge) {
        this.serviceCharge = serviceCharge;
    }

    private PosRounding rounding;
    private PosLoyaltyService loyalty;
    private PosSettingsService posSettings;

    private PosKdsService kitchen;

    /** The kitchen screen, for a sale that is voided (setter, as above). */
    @org.springframework.beans.factory.annotation.Autowired
    void setKitchen(PosKdsService kitchen) {
        this.kitchen = kitchen;
    }

    /** R-series: retail settings (return window, refund to store credit). */
    @org.springframework.beans.factory.annotation.Autowired
    void setPosSettings(PosSettingsService posSettings) {
        this.posSettings = posSettings;
    }

    /** R-series: points reversal on refund (setter: keeps the constructor unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setLoyalty(PosLoyaltyService loyalty) {
        this.loyalty = loyalty;
    }

    /** R-series: the bill's rounding line (setter: keeps the constructor unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setRounding(PosRounding rounding) {
        this.rounding = rounding;
    }

    private PosBelowCost belowCost;

    /** R-series: selling below cost (setter: keeps the constructor unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setBelowCost(PosBelowCost belowCost) {
        this.belowCost = belowCost;
    }

    private PosPriceLists tillLists;

    /** ADR-S113: the price list a till sale was priced with (setter, as above). */
    @org.springframework.beans.factory.annotation.Autowired
    void setTillLists(PosPriceLists tillLists) {
        this.tillLists = tillLists;
    }

    private PosSaleApprovals approvals;

    /** ADR-S113: who approved a chosen price list (setter, as above). */
    @org.springframework.beans.factory.annotation.Autowired
    void setApprovals(PosSaleApprovals approvals) {
        this.approvals = approvals;
    }

    private com.inventoryerp.kernel.approvals.SegregationOfDutiesService sod;

    /** Accounting Wave D6 (setter, as above): the {@code pos_write_off} pair. */
    @org.springframework.beans.factory.annotation.Autowired
    void setSod(com.inventoryerp.kernel.approvals.SegregationOfDutiesService sod) {
        this.sod = sod;
    }

    private com.inventoryerp.accounting.application.TillTenderService till;

    /** ADR-S106 (setter, as above): the currency side of a till payment. */
    @org.springframework.beans.factory.annotation.Autowired
    void setTill(com.inventoryerp.accounting.application.TillTenderService till) {
        this.till = till;
    }

    /** How {@code input} pays its bill, as far as the bill's rounding goes ({@code paid} of an invoice request). */
    PosRounding.Paid paidBy(Map<String, Object> input) {
        return rounding.paid(input);
    }

    /** ADR-S106: the steps the company's own cash changes hands in. */
    private com.inventoryerp.accounting.application.TillTenderService.CashSteps cashSteps() {
        return rounding == null ? com.inventoryerp.accounting.application.TillTenderService.CashSteps.NONE : rounding;
    }

    /**
     * ADR-S106: whether a payment request names another currency, a handed amount per tender or change legs. A request
     * that names none of them comes from a till that knows nothing of till currencies and runs the unchanged path.
     */
    static boolean namesTillCurrency(List<Map<String, Object>> tenders, Map<String, Object> dto) {
        if (!PosSql.list(dto.get("change")).isEmpty()) {
            return true;
        }
        for (Map<String, Object> t : tenders) {
            if (t.get("tenderCurrency") != null || t.get("tenderAmount") != null) {
                return true;
            }
        }
        return false;
    }

    /**
     * ADR-S106: check what a sale says of other currencies before anything of it is locked or written: the rate the
     * till showed, the drawers, the legs of the change and what the drawers can give. A refusal here leaves no trace
     * of the attempt (a read-only transaction), so the answer says the request may be sent again and the till does
     * so once the cashier has looked at the amounts. The payment checks all of it again under its locks. A request
     * that names no other currency, a credit sale and an offline replay are not looked at.
     */
    @SuppressWarnings("unchecked")
    public void preflightTill(Map<String, Object> input) {
        if ("credit".equals(input.get("settleMode")) || com.inventoryerp.kernel.common.OfflineReplay.active()) {
            return;
        }
        List<Map<String, Object>> tenders = new ArrayList<>();
        for (Object o : PosSql.list(input.get("tenders"))) {
            if (!(o instanceof Map<?, ?> t) || t.get("method") == null || t.get("amount") == null) {
                return; // the checks of the payment say what is wrong with it
            }
            tenders.add((Map<String, Object>) t);
        }
        if (tenders.isEmpty() || !namesTillCurrency(tenders, input)) {
            return;
        }
        PosTipsService.Tip tip = PosTipsService.parse(input.get("tip"));
        TransactionTemplate read = new TransactionTemplate(tx.getTransactionManager());
        read.setReadOnly(true);
        read.executeWithoutResult(st -> till.plan(tenderInputs(tenders), changeInputs(input.get("change")),
                (String) input.get("cashSessionId"),
                tip != null && "cash".equals(tip.method()) ? tip.amount() : BigDecimal.ZERO, cashSteps(), Instant.now(),
                false));
    }

    private static List<com.inventoryerp.accounting.application.TillTenderService.TenderIn> tenderInputs(
            List<Map<String, Object>> tenders) {
        List<com.inventoryerp.accounting.application.TillTenderService.TenderIn> out = new ArrayList<>();
        for (Map<String, Object> t : tenders) {
            out.add(new com.inventoryerp.accounting.application.TillTenderService.TenderIn((String) t.get("method"),
                    PosSql.dec(t.get("amount")), (String) t.get("accountId"), (String) t.get("tenderCurrency"),
                    t.get("tenderAmount") == null ? null : PosSql.dec(t.get("tenderAmount")), (String) t.get("rateId")));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<com.inventoryerp.accounting.application.TillTenderService.LegIn> changeInputs(Object raw) {
        List<com.inventoryerp.accounting.application.TillTenderService.LegIn> out = new ArrayList<>();
        for (Object o : PosSql.list(raw)) {
            Map<String, Object> l = (Map<String, Object>) o;
            out.add(new com.inventoryerp.accounting.application.TillTenderService.LegIn((String) l.get("currency"),
                    l.get("amount") == null ? null : PosSql.dec(l.get("amount")), (String) l.get("rateId")));
        }
        return out;
    }

    /** The legs of a change or refund pay-out as a till shows them: currency, amount, functional value, rate. */
    private static List<Map<String, Object>> legViews(
            List<com.inventoryerp.accounting.application.TillTenderService.Leg> legs) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (com.inventoryerp.accounting.application.TillTenderService.Leg l : legs) {
            Map<String, Object> m = Obj.of("currency", l.currency(), "amount", PosSql.js(l.amount()),
                    "value", PosSql.js(l.value()));
            if (l.foreign()) {
                m.put("rate", PosSql.js(l.rate()));
                m.put("rateId", l.rateId());
            }
            out.add(m);
        }
        return out;
    }

    private CreditService credit;

    /** ADR-S022 (setter, as above). */
    @org.springframework.beans.factory.annotation.Autowired
    void setCredit(CreditService credit) {
        this.credit = credit;
    }

    private PaymentTermService terms;

    /** The due date of a sale on account (setter, as above). */
    @org.springframework.beans.factory.annotation.Autowired
    void setTerms(PaymentTermService terms) {
        this.terms = terms;
    }

    private PosTipsService tips;

    /** ADR-S100 (setter, as above). */
    @org.springframework.beans.factory.annotation.Autowired
    void setTips(PosTipsService tips) {
        this.tips = tips;
    }

    // ─── preflight ───

    /**
     * Input key set when an offline replay booked a sale on account that the credit rules refuse online (value:
     * {@code reason}, {@code limit}, {@code owed}, {@code amount}).
     */
    public static final String OFFLINE_CREDIT_FLAG = "_offlineCreditProblem";

    /** Reject known tender / configuration problems before creating financial work. */
    public void preflightPayment(double total, Map<String, Object> input, String partnerId) {
        preflightPayment(total, input, partnerId, (String) input.get("branchId"), null);
    }

    /** {@code saleOrderId}: the saved order being paid, which already counts as something the customer has on order. */
    private void preflightPayment(double total, Map<String, Object> input, String partnerId, String branchId,
            String saleOrderId) {
        if ("credit".equals(input.get("settleMode"))) {
            BigDecimal amount = PosSql.decOf(total);
            if (com.inventoryerp.kernel.common.OfflineReplay.active()) {
                // ADR-S083: the goods left the shop while the till had no connection; booked, and shown for review.
                Map<String, Object> problem = checks.execute(st -> offlineCreditProblem(partnerId, amount, branchId, saleOrderId));
                if (problem != null) {
                    input.put(OFFLINE_CREDIT_FLAG, problem);
                }
                return;
            }
            checks.executeWithoutResult(st -> assertCreditAllowed(partnerId, amount, branchId, saleOrderId));
            return;
        }
        // Phase I6 (owner decision 1): only an offline replay whose device collected less than the catalog total pays
        // part of the invoice (PosService.reconcileOfflineTenders); online checkout still needs the full amount.
        boolean offlineShortfall = com.inventoryerp.kernel.common.OfflineReplay.active()
                && Boolean.TRUE.equals(input.get("allowPartial"));
        List<Map<String, Object>> tenders = normalizeTenders(input, total, offlineShortfall);
        // ADR-S106: a request that names a till currency states what was handed over on each tender; the plan below
        // checks it, and the single "cash handed over" figure is not read.
        boolean named = namesTillCurrency(tenders, input);
        Object handedRaw = named ? null : input.get("amountTendered");
        boolean anyCash = tenders.stream().anyMatch(t -> "cash".equals(t.get("method")));
        if (handedRaw != null) {
            double handed = num(handedRaw);
            BigDecimal handedDec = Double.isFinite(handed) ? PosSql.dec(handedRaw) : null;
            BigDecimal totalDec = PosSql.decOf(total);
            if (handedDec == null || handedDec.compareTo(totalDec) < 0 || (!anyCash && handedDec.compareTo(totalDec) > 0)) {
                throw ApiException.badRequest("Cash handed over is invalid for these tenders");
            }
        }
        checks.executeWithoutResult(st -> {
            com.inventoryerp.accounting.application.TillTenderService.Plan plan = null;
            if (named) {
                PosTipsService.Tip tip = PosTipsService.parse(input.get("tip"));
                plan = till.plan(tenderInputs(tenders), changeInputs(input.get("change")),
                        (String) input.get("cashSessionId"),
                        tip != null && "cash".equals(tip.method()) ? tip.amount() : BigDecimal.ZERO, cashSteps(),
                        Instant.now(), false);
            }
            for (int i = 0; i < tenders.size(); i++) {
                Map<String, Object> t = tenders.get(i);
                if (plan != null && plan.foreign() && plan.sides().get(i) != null
                        && plan.sides().get(i).tender() != null) {
                    continue; // its drawer or account was resolved with the plan
                }
                TenderAccount.resolve(jdbc, determination, org(), (String) t.get("method"), (String) t.get("accountId"),
                        (String) input.get("cashSessionId"));
            }
            Map<String, BigDecimal> perCard = new LinkedHashMap<>();
            for (Map<String, Object> t : tenders) {
                if (PosGiftCardService.METHOD.equals(t.get("method"))) {
                    perCard.merge(t.get("reference").toString().trim().toUpperCase(), dec(t.get("amount")),
                            BigDecimal::add);
                }
            }
            perCard.forEach(giftCards::assertSpendable);
            BigDecimal creditTotal = BigDecimal.ZERO;
            for (Map<String, Object> t : tenders) {
                if ("store_credit".equals(t.get("method"))) {
                    creditTotal = creditTotal.add(dec(t.get("amount")));
                }
            }
            if (creditTotal.signum() > 0) {
                if (partnerId == null) {
                    throw ApiException.badRequest("Select the customer who owns this store credit");
                }
                Map<String, Object> credit = SqlRows.one(jdbc.sql("SELECT * FROM \"StoreCredit\" WHERE \"organizationId\" = ?"
                        + " AND \"partnerId\" = ? LIMIT 1").params(org(), partnerId));
                if (credit == null || !Boolean.TRUE.equals(credit.get("isActive"))
                        || (credit.get("expiresAt") != null && !((Instant) credit.get("expiresAt")).isAfter(Instant.now()))
                        || creditTotal.compareTo(SqlRows.dec(credit, "balance")) > 0) {
                    throw ApiException.badRequest("Customer store credit is unavailable, expired or insufficient");
                }
            }
        });
    }

    /** Saved-order variant of {@link #preflightPayment} (ADR-S099: the total includes any service charge). */
    public void preflightOrderPayment(Map<String, Object> order, Map<String, Object> input) {
        List<Map<String, Object>> items = order.get("items") != null ? PosOrdersService.maps(order.get("items"))
                : db.list(OrderItem.class, "\"orderId\" = ? AND cancelled = false", order.get("id"));
        Totals totals = serviceCharge.savedOrder(order, items, input).withCharge();
        String partnerId = input.get("partnerId") != null ? (String) input.get("partnerId") : (String) order.get("partnerId");
        // R-series: the payment covers the rounded bill (currency, and the cash increment on what is paid in cash).
        BigDecimal due = rounding.target(totals.total(), rounding.paid(input));
        // A price that moved since the sale was saved is said as such: every tender of it misses the bill by the same
        // amount, and "Tenders sum … does not match" told neither the cashier nor the till what to do.
        assertExpectedTotal(input.get("expectedTotal"), due,
                rounding.target(totals.total(), PosRounding.Paid.NO_CASH));
        preflightPayment(due.doubleValue(), input, partnerId, (String) order.get("branchId"), (String) order.get("id"));
        List<PosLines.Resolved> captured = new ArrayList<>();
        items.forEach(i -> captured.add(PosLines.itemToResolved(i)));
        assertTillCapture(captured, input.get("cashSessionId") != null ? (String) input.get("cashSessionId")
                : (String) order.get("cashSessionId"));
    }

    /**
     * R-series: the lines of a saved order that sell below cost or below the smallest margin, refused without a
     * manager's approval and a reason before anything of the payment is written ({@link PosBelowCost#check}).
     */
    public void preflightBelowCost(Map<String, Object> order, List<Map<String, Object>> items, Map<String, Object> input) {
        if (!belowCost.active()) {
            return;
        }
        List<Map<String, Object>> live = items.stream().filter(i -> !Boolean.TRUE.equals(i.get("cancelled"))).toList();
        Object partnerId = PosSql.truthy(input.get("partnerId")) ? input.get("partnerId") : order.get("partnerId");
        belowCost.check(live, serviceCharge.savedOrder(order, live, input).totals().prepared(),
                PosBelowCost.Bill.of(order, partnerId, input.get("cashSessionId")), input);
    }

    /** The total the till showed must be the bill's: {@code due}, or {@code plain} = the same without cash rounding. */
    private static void assertExpectedTotal(Object expectedTotal, BigDecimal due, BigDecimal plain) {
        if (expectedTotal == null) {
            return;
        }
        BigDecimal expected = dec(expectedTotal);
        BigDecimal eps = new BigDecimal("0.000001");
        if (due.subtract(expected).abs().compareTo(eps) > 0 && plain.subtract(expected).abs().compareTo(eps) > 0) {
            throw ApiException.badRequest(PosOrdersService.PRICE_CHANGED);
        }
    }

    /** {@code inventory.stockPostingTiming}. */
    public String stockPostingTiming() {
        return settings.resolveString("inventory.stockPostingTiming", SettingContext.EMPTY);
    }

    private PosStockSnapshot stockSnapshot;

    /** IIP P2-2: the per-line stock snapshot, shared with kitchen waste (setter: keeps the constructor unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setStockSnapshot(PosStockSnapshot stockSnapshot) {
        this.stockSnapshot = stockSnapshot;
    }

    /**
     * Enqueue a durable stock-posting job with its recipe snapshot. Hardening R4 (owner-approved 2026-11-23): one job
     * per sale, whatever the trigger — the key is {@code sale:<orderId>} ({@code sale:<invoiceId>} without an order),
     * and a job the sale already has (also one keyed the earlier way, {@code <trigger>:<invoice|order>}) takes the
     * invoice instead of a second job, so a timing change between the order and its bill never issues twice.
     */
    public void enqueueStockPosting(String orderId, String invoiceId, String invoiceNumber, String trigger) {
        String orgId = org();
        String idempotencyKey = saleJobKey(orderId, invoiceId);
        if (saleHasJob(orgId, orderId, invoiceId)) {
            if (invoiceId != null && orderId != null) {
                attachInvoiceToOrderJob(orgId, orderId, invoiceId, invoiceNumber);
            }
            return;
        }
        Map<String, Object> recipeSnapshot = new LinkedHashMap<>();
        for (Map<String, Object> item : itemsWithModifiers(orderId)) {
            Map<String, Object> entry = stockSnapshot.entry(item, orgId);
            if (entry != null) {
                recipeSnapshot.put((String) item.get("id"), entry);
            }
        }
        try {
            Savepoints.run(jdbc, () -> db.insert(StockPostingJob.class, Obj.of("organizationId", orgId,
                    "invoiceId", invoiceId, "invoiceNumber", invoiceNumber, "orderId", orderId, "postingTrigger", trigger,
                    "idempotencyKey", idempotencyKey, "recipeSnapshot", PosDb.json(recipeSnapshot),
                    "nextRetryAt", PosDb.raw(NOW))));
        } catch (DuplicateKeyException e) {
            // already enqueued
        }
    }

    /** Trigger of a job enqueued because the sale's own timing trigger was missed (IPR X-8). */
    static final String TIMING_CATCH_UP = "timing_catch_up";

    /**
     * IPR X-8: a billed order whose stock trigger was missed because the timing changed in between (billed under
     * {@code at_payment} or an order-level timing, closed under {@code at_invoice}; billed under {@code at_invoice} is
     * enqueued at once) gets its one job when it closes: every automatic timing has passed by then, except the
     * fulfilment ones (their own event still comes) and {@code manual} (the organisation deducts by hand). No-op when
     * the sale already has a job (R4: one per sale). Returns whether a job was enqueued.
     */
    @org.springframework.transaction.annotation.Transactional
    public boolean ensureSaleStockJob(String orderId) {
        if (orderId == null) {
            return false;
        }
        String timing = stockPostingTiming();
        if ("manual".equals(timing) || "at_fulfillment_complete".equals(timing)
                || "at_fulfillment_start".equals(timing)) {
            return false;
        }
        String orgId = org();
        Map<String, Object> order = SqlRows.one(jdbc.sql("SELECT o.\"invoiceId\", i.\"invoiceNumber\" FROM \"Order\" o"
                + " LEFT JOIN \"Invoice\" i ON i.id = o.\"invoiceId\" WHERE o.id = ? AND o.\"organizationId\" = ?")
                .params(orderId, orgId));
        if (order == null || order.get("invoiceId") == null) {
            return false;
        }
        String invoiceId = (String) order.get("invoiceId");
        if (saleHasJob(orgId, orderId, invoiceId)) {
            return false;
        }
        log.warn("[stock] order {} closed with no stock posting job (timing changed to {}): enqueued", orderId, timing);
        enqueueStockPosting(orderId, invoiceId, (String) order.get("invoiceNumber"), TIMING_CATCH_UP);
        return true;
    }

    /** R4: the stock-posting job key of a sale — its order, else its invoice — independent of the trigger. */
    static String saleJobKey(String orderId, String invoiceId) {
        return "sale:" + (orderId != null ? orderId : invoiceId);
    }

    /** R4: whether the sale already has a stock-posting job, keyed either way (any status). */
    private boolean saleHasJob(String orgId, String orderId, String invoiceId) {
        if (orderId == null && invoiceId == null) {
            return false;
        }
        return jdbc.sql("SELECT count(*) FROM \"StockPostingJob\" WHERE \"organizationId\" = ? AND (\"idempotencyKey\" = ?"
                        + " OR \"orderId\" = ? OR \"invoiceId\" = ?)")
                .params(orgId, saleJobKey(orderId, invoiceId), orderId == null ? "" : orderId,
                        invoiceId == null ? "" : invoiceId)
                .query(Long.class).single() > 0;
    }

    /** T-1: the order's job (enqueued by an order-level timing) takes the invoice for its units, reference, refunds. */
    private void attachInvoiceToOrderJob(String orgId, String orderId, String invoiceId, String invoiceNumber) {
        jdbc.sql("UPDATE \"StockPostingJob\" SET \"invoiceId\" = ?, \"invoiceNumber\" = ?"
                + " WHERE \"orderId\" = ? AND \"organizationId\" = ? AND \"invoiceId\" IS NULL").params(invoiceId,
                        invoiceNumber, orderId, orgId).update();
    }

    // ─── generate invoice ───

    /** Read an invoice with items and receipts. */
    public Map<String, Object> findInvoice(String invoiceId) {
        Map<String, Object> inv = db.first(Invoice.class, "id = ? AND \"organizationId\" = ?", invoiceId, org());
        if (inv == null) {
            return null;
        }
        inv.put("items", db.list(InvoiceItem.class, "\"invoiceId\" = ? ORDER BY \"lineNumber\" ASC", invoiceId));
        inv.put("receipts", db.list(Receipt.class, "\"invoiceId\" = ? ORDER BY \"createdAt\", id", invoiceId));
        return inv;
    }

    public Map<String, Object> generateInvoice(String orderId, Map<String, Object> dto) {
        return generateInvoice(orderId, dto, false);
    }

    /**
     * Bill an order: Invoice + items, GL, stock job, order → completed. {@code external} = inside the caller's
     * transaction (post-commit side effects skipped).
     */
    public Map<String, Object> generateInvoice(String orderId, Map<String, Object> dtoIn, boolean external) {
        return generateInvoice(orderId, dtoIn, external, false);
    }

    /**
     * ADR-S099: bill a POS sale (counter checkout, tab / order settle, split bill, the POS invoice route). Only these
     * carry the restaurant service charge; rental, repair and back-office orders billed through
     * {@link #generateInvoice(String, Map, boolean)} never do.
     */
    public Map<String, Object> generatePosInvoice(String orderId, Map<String, Object> dto, boolean external) {
        return generateInvoice(orderId, dto, external, true);
    }

    /** In the request of a settle for another customer than the sale was saved for: the list that made its prices. */
    static final String PRICED_ON = "_pricedOn";

    /** In the request of a settle that read the order as not billed yet: it means to write the bill itself. */
    static final String NOT_BILLED_YET = "notBilledYet";

    /**
     * An order has its bill already. Whoever asks for it gets it; a settle that meant to write it was overtaken by
     * another till at this very moment. That till takes the payment: this one is refused before it writes anything.
     */
    private static void assertNotOvertaken(Map<String, Object> dto) {
        if (Boolean.TRUE.equals(dto.get(NOT_BILLED_YET))) {
            throw ApiException.badRequest("This order is already billed; collect against its existing invoice");
        }
    }

    private Map<String, Object> generateInvoice(String orderId, Map<String, Object> dtoIn, boolean external,
            boolean posSale) {
        Map<String, Object> dto = new LinkedHashMap<>(dtoIn == null ? Map.of() : dtoIn);
        String orgId = org();
        Map<String, Object> order = db.first(Order.class, "id = ? AND \"organizationId\" = ?", orderId, orgId);
        if (order == null) {
            throw ApiException.notFound("Order not found");
        }
        if ("cancelled".equals(order.get("status"))) {
            throw ApiException.badRequest("Cannot bill a cancelled order");
        }
        if (order.get("invoiceId") != null) {
            assertNotOvertaken(dto);
            return findInvoice((String) order.get("invoiceId"));
        }
        if (dto.get("expectedVersion") != null && num(dto.get("expectedVersion")) != PosSql.intOf(order.get("version"))) {
            throw ApiException.badRequest("Saved order changed; review the current order before billing");
        }
        List<Map<String, Object>> items = itemsWithModifiers(orderId);
        if (items.isEmpty()) {
            throw ApiException.badRequest("Order has no items to bill");
        }
        List<String> unquantified = new ArrayList<>();
        for (Map<String, Object> it : items) {
            if (num(it.get("quantity")) <= 0) {
                unquantified.add((String) it.get("description"));
            }
        }
        if (!unquantified.isEmpty()) {
            throw ApiException.badRequest("Set a quantity before billing: " + String.join(", ", unquantified));
        }
        String timing = stockPostingTiming();
        List<Map<String, Object>> toIssue = notIssued(orderId, orgId, items);
        String atpMode = settings.resolveString("inventory.atpMode", SettingContext.EMPTY);
        if (atpMode != null && !"post_commit".equals(atpMode)) {
            atpCheck(toIssue, atpMode, order.get("cashSessionId") != null ? (String) order.get("cashSessionId")
                    : (String) dto.get("cashSessionId"), orderId);
        }
        assertBlockedItemsInStock(toIssue, order.get("cashSessionId") != null
                ? (String) order.get("cashSessionId") : (String) dto.get("cashSessionId"));
        if (!com.inventoryerp.kernel.common.OfflineReplay.active()) {
            assertVariantsChosen(items, order.get("cashSessionId") != null ? (String) order.get("cashSessionId")
                    : (String) dto.get("cashSessionId"));
        }
        String txDiscType = dto.get("transactionDiscountType") != null ? dto.get("transactionDiscountType").toString()
                : order.get("transactionDiscountType") != null ? order.get("transactionDiscountType").toString() : "percentage";
        double txDiscValue = "fixed_amount".equals(txDiscType)
                ? num(dto.get("transactionDiscountAmount") != null ? dto.get("transactionDiscountAmount")
                        : order.get("transactionDiscountAmount"))
                : num(dto.get("transactionDiscountPercent") != null ? dto.get("transactionDiscountPercent")
                        : order.get("transactionDiscountPercent"));
        Object discountReason = dto.get("discountReason") != null ? dto.get("discountReason") : order.get("discountReason");
        List<Map<String, Object>> fullLineInputs = new ArrayList<>();
        for (Map<String, Object> it : items) {
            Map<String, Object> l = new LinkedHashMap<>();
            l.put("productId", it.get("productId"));
            l.put("menuItemId", it.get("menuItemId"));
            l.put("variantId", it.get("variantId"));
            l.put("variantName", it.get("variantName"));
            l.put("description", it.get("description"));
            l.put("quantity", num(it.get("quantity")));
            l.put("unitPrice", num(it.get("unitPrice")));
            l.put("taxId", it.get("taxId"));
            l.put("discountPercent", num(it.get("discountPercent")));
            l.put("discountType", it.get("discountType") == null ? "percentage" : it.get("discountType").toString());
            l.put("discountAmount", PosSql.truthy(it.get("discountAmount")) ? num(it.get("discountAmount")) : null);
            l.put("discountReason", it.get("discountReason"));
            l.put("discountSource", "manual");
            l.put("taxInclusive", it.get("taxInclusive"));
            if (it.get("originalUnitPrice") != null && it.get("priceOverrideBy") == null) {
                l.put("originalUnitPrice", it.get("originalUnitPrice")); // R-series: an unapproved price change
            }
            fullLineInputs.add(l);
        }
        // ADR-S113: whatever route bills it, a sale with a chosen price list needs its approval
        PosSaleApprovals.Sale sale = approvals.sale(order, (String) order.get("partnerId"), items, dto);
        approvals.attach(dto, sale, orderId);
        String discountApprover = PricingPolicy.approver(dto, "discount");
        Map<String, Object> discountInput = new LinkedHashMap<>(dto);
        discountInput.put("transactionDiscountType", txDiscType);
        discountInput.put("transactionDiscountAmount", "fixed_amount".equals(txDiscType) ? txDiscValue : 0);
        discountInput.put("transactionDiscountPercent", "percentage".equals(txDiscType) ? txDiscValue : 0);
        discountInput.put("discountReason", discountReason);
        pricing.assertAuthority(fullLineInputs, discountInput, sale);
        List<Map<String, Object>> lineInputs = PricingPolicy.discountedLines(fullLineInputs, discountInput);
        // R-series: whatever route a till sale takes, a line below cost is approved and reasoned here, and recorded with
        // the invoice below.
        PosBelowCost.Finding below = !posSale || !belowCost.active() ? PosBelowCost.Finding.NONE
                : belowCost.check(items, builder.prepareLines(PosLines.lineInputs(lineInputs)).prepared(),
                        PosBelowCost.Bill.of(order, order.get("partnerId"), dto.get("cashSessionId")), dto);
        // ADR-S113: for the reports, which list this sale was priced with, chosen by hand or not. The back office can
        // bill a parked till sale as well: then only a list that was chosen is known.
        String pricelistId = !posSale ? (String) order.get("pricelistId")
                : dto.containsKey(PRICED_ON) ? (String) dto.get(PRICED_ON)
                : tillLists.inForce((String) order.get("pricelistId"), (String) order.get("partnerId"));
        // R-series (audit P2-21): the number's year is the organisation's local year (Kampala: 1 Jan 00:00–03:00 was
        // numbered with the previous year in UTC).
        int year = localYear(orgId);
        Instant occurredAt = OccurredAt.resolveRecorded((String) dto.get("occurredAt"), "pos.invoice");

        Map<String, Object> invoice = tx.execute(st -> {
            // A supervisor chose the shift this late sale goes into: the one its order was saved in is closed.
            boolean chosen = com.inventoryerp.kernel.common.OfflineReplay.supervisedShift(dto.get("cashSessionId"));
            String cashSessionId = order.get("cashSessionId") != null && !chosen ? (String) order.get("cashSessionId")
                    : (String) dto.get("cashSessionId");
            if (!chosen && order.get("cashSessionId") != null && dto.get("cashSessionId") != null
                    && !order.get("cashSessionId").equals(dto.get("cashSessionId"))) {
                throw ApiException.badRequest("Order belongs to another register session");
            }
            if (cashSessionId != null) {
                jdbc.sql("SELECT id FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                        .params(cashSessionId, orgId).query().listOfRows();
                String status = jdbc.sql("SELECT status::text FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ?")
                        .params(cashSessionId, orgId).query(String.class).optional().orElse(null);
                if (!"open".equals(status)) {
                    throw ApiException.badRequest("The order register session is closed");
                }
            }
            jdbc.sql("SELECT id FROM \"Order\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(orderId, orgId)
                    .query().listOfRows();
            Map<String, Object> locked = SqlRows.one(jdbc.sql("SELECT \"invoiceId\", version FROM \"Order\" WHERE id = ?"
                    + " AND \"organizationId\" = ?").params(orderId, orgId));
            if (locked != null && locked.get("invoiceId") != null) {
                assertNotOvertaken(dto);
                return db.first(Invoice.class, "id = ?", locked.get("invoiceId"));
            }
            if (locked == null || PosSql.intOf(locked.get("version")) != PosSql.intOf(order.get("version"))) {
                throw ApiException.badRequest("Order changed while billing. Refresh the saved order and quote.");
            }
            // Post-parity (owner-approved 2026-11-10): re-check split bills under the Order lock. The settle routes
            // checked before taking any lock, so a full settle racing a split-bill settle billed the split items twice.
            if (jdbc.sql("SELECT count(*) FROM \"SplitBill\" WHERE \"sourceOrderId\" = ? AND \"organizationId\" = ?"
                    + " AND status::text <> 'void'").params(orderId, orgId).query(Long.class).single() > 0) {
                throw ApiException.badRequest("This order has a split in progress — settle each split bill instead.");
            }
            approvals.claim(orderId, discountInput);
            // with the bill, so that an order whose bill is refused does not count as approved
            stampPriceOverride(orderId, discountInput.get(PricingPolicy.PRICE_OVERRIDE_BY));
            if ((order.get("cashSessionId") == null || chosen) && cashSessionId != null) {
                db.update(Order.class, Obj.of("cashSessionId", cashSessionId), "id = ?", orderId);
            }
            List<DocumentBuilderService.LineInput> inputs = PosLines.lineInputs(lineInputs);
            Totals itemTotals = builder.prepareLines(inputs);
            // ADR-S099: the service charge is one more line of the same invoice (own revenue account, own tax).
            PosServiceCharge.Charge charge = posSale && serviceCharge != null
                    ? serviceCharge.compute(inputs, itemTotals, order.get("orderType"), true) : null;
            Totals charged = charge == null ? itemTotals : charge.totals();
            // R-series: a rounding line takes the bill to whole currency units (and what is paid in cash to the cash
            // increment; a split bill is one of these bills too).
            PosRounding.Paid paid = dto.get("paid") instanceof PosRounding.Paid p ? p : PosRounding.Paid.NO_CASH;
            PosRounding.Rounded rounded = posSale && rounding != null
                    ? rounding.apply(PosServiceCharge.chargedInputs(inputs, charge), charged, paid, true)
                    : new PosRounding.Rounded(charged, BigDecimal.ZERO);
            Totals totals = rounded.totals();
            assertExpectedTotal(dto.get("expectedTotal"), totals.total(),
                    rounding == null || !posSale ? totals.total()
                            : rounding.target(charged.total(), PosRounding.Paid.NO_CASH));
            // SF-02: POS and sales invoices share one gap-free INV series per organization and year, so a number is
            // never issued twice (the POS used its own counter with the same prefix).
            String invoiceNumber = gapless != null ? gapless.next("invoice:" + year, "INV-" + year + "-", 6)
                    : sequence.next("invoice:" + year, "INV-" + year + "-", 6);
            // POS readiness W2 (owner decision 2026-12-08): a sale that happened in a period closed since (an offline
            // sale synced late) is dated on the first open day — today — and flagged, instead of being refused.
            Instant issueDate = openSaleDate(occurredAt);
            ZoneId zone;
            try {
                zone = OrgDates.orgTimezone(jdbc, orgId);
            } catch (RuntimeException e) {
                zone = ZoneOffset.UTC;
            }
            Instant businessDate = OrgDates.tradingDate(issueDate, zone);
            Map<String, Object> inv = db.insert(Invoice.class, Obj.of("organizationId", orgId,
                    "invoiceNumber", invoiceNumber, "orderId", orderId, "partnerId", order.get("partnerId"),
                    "pricelistId", pricelistId,
                    "branchId", dto.get("branchId") != null ? dto.get("branchId") : order.get("branchId"),
                    "cashSessionId", cashSessionId, "waiterId", order.get("waiterId"), "tableId", order.get("tableId"),
                    "issueDate", issueDate, "businessDate", businessDate.atOffset(ZoneOffset.UTC).toLocalDate(),
                    "subtotal", totals.subtotal(), "discountTotal", totals.discountTotal(), "discountType", txDiscType,
                    "discountValue", PosSql.decOf(txDiscValue), "discountSource", "manual", "discountReason", discountReason,
                    "discountAppliedBy", user(), "discountApprovedBy", discountApprover,
                    "discountApprovedAt", discountApprover != null ? PosDb.raw(NOW) : null,
                    "taxAmount", totals.taxAmount(), "totalAmount", totals.total(), "amountResidual", totals.total(),
                    "status", "draft", "settlementStatus", "unsettled", "paymentMode", dto.get("paymentMode"),
                    "paymentTermId", dto.get("paymentTermId") != null ? dto.get("paymentTermId") : order.get("paymentTermId"),
                    "reference", order.get("orderNumber"), "notes", order.get("notes"), "createdBy", user()));
            String invId = (String) inv.get("id");
            if (occurredAt != null && !issueDate.equals(occurredAt)) {
                flagClosedPeriod("pos.invoice", inv, occurredAt, issueDate);
            }
            belowCost.record(below, invId, invoiceNumber, orderId, cashSessionId);
            approvals.record(sale, orderId, inv, discountInput);
            for (int i = 0; i < totals.prepared().size(); i++) {
                PreparedLine p = totals.prepared().get(i);
                boolean roundingLine = rounded.hasLine() && i == totals.prepared().size() - 1;
                Map<String, Object> src = i < items.size() ? items.get(i)
                        : Map.of("lineKind", roundingLine ? PosRounding.LINE_KIND : PosServiceCharge.LINE_KIND);
                Grouped accounts = builder.groupForPosting((String) order.get("partnerId"), List.of(p.asRow()), "sales", null);
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("organizationId", orgId);
                data.put("invoiceId", invId);
                data.put("productId", p.productId());
                data.put("menuItemId", p.menuItemId());
                data.put("variantId", p.variantId());
                data.put("variantName", p.variantName());
                data.put("accompanimentOptionIds", PosSql.strings(src.get("accompanimentOptionIds")));
                data.put("accountId", accounts.itemByAccount().isEmpty() ? null : accounts.itemByAccount().keySet().iterator().next());
                data.put("taxAccountId", accounts.taxByAccount().isEmpty() ? null
                        : accounts.taxByAccount().keySet().iterator().next());
                data.put("description", p.description());
                data.put("quantity", p.quantity());
                data.put("unitPrice", p.unitPrice());
                data.put("discountPercent", p.discountPercent());
                data.put("discountType", p.discountType() == null ? "percentage" : p.discountType());
                data.put("discountAmount", p.discountAmount() == null ? BigDecimal.ZERO : p.discountAmount());
                data.put("discountReason", p.discountReason());
                data.put("discountSource", p.discountSource() == null ? "manual" : p.discountSource());
                data.put("discountAppliedBy", user());
                data.put("taxId", p.taxId());
                data.put("taxInclusive", p.taxInclusive());
                data.put("subtotal", p.subtotal());
                data.put("taxAmount", p.taxAmount());
                data.put("total", p.total());
                data.put("lineNumber", p.lineNumber());
                data.put("uomId", p.uomId());
                data.put("uomFactor", p.uomFactor());
                boolean serviceLine = PosServiceCharge.LINE_KIND.equals(src.get("lineKind"))
                        || PosRounding.LINE_KIND.equals(src.get("lineKind"));
                data.put("punchedById", serviceLine ? null
                        : src.get("punchedById") != null ? src.get("punchedById") : order.get("waiterId"));
                data.put("punchedByName", src.get("punchedByName"));
                if (serviceLine) {
                    data.put("lineKind", src.get("lineKind"));
                } else {
                    data.put("orderItemId", src.get("id")); // V850: the order line, whatever its number
                }
                Map<String, Object> item = db.insert(InvoiceItem.class, data);
                for (Object o : PosSql.list(src.get("modifiers"))) {
                    Map<String, Object> m = PosSql.map(o);
                    db.insert(InvoiceItemModifier.class, Obj.of("organizationId", orgId, "invoiceItemId", item.get("id"),
                            "modifierId", m.get("modifierId"), "name", m.get("name"), "kitchenPrintName", m.get("kitchenPrintName"),
                            "priceDelta", m.get("priceDelta")));
                }
            }
            BusinessOutcome.record(jdbc, Obj.of("invoiceId", invId, "invoiceNumber", invoiceNumber, "orderId", orderId,
                    "orderNumber", order.get("orderNumber"), "total", PosSql.js(inv.get("totalAmount"))), false);
            List<Map<String, Object>> dbItems = db.list(InvoiceItem.class, "\"invoiceId\" = ?", invId);
            Map<String, Object> dims = new LinkedHashMap<>();
            dims.put("source", "pos");
            if (cashSessionId != null) {
                dims.put("cashSessionId", cashSessionId);
            }
            if (order.get("waiterId") != null) {
                dims.put("cashierId", order.get("waiterId"));
            }
            if (order.get("deviceId") != null) {
                dims.put("registerId", order.get("deviceId"));
            }
            String journalEntryId = postInvoiceGl(inv, dbItems, dims);
            db.update(Invoice.class, Obj.of("journalEntryId", journalEntryId, "status", "posted", "postedAt", PosDb.raw(NOW),
                    "postedBy", user()), "id = ?", invId);
            if ("at_invoice".equals(timing)) {
                enqueueStockPosting(orderId, invId, invoiceNumber, "at_invoice");
            } else {
                // T-1: the order's job (other timings) takes this invoice for its units, reference and refunds.
                attachInvoiceToOrderJob(orgId, orderId, invId, invoiceNumber);
            }
            workflows.transition("order", orderId, "complete", Obj.of("invoiceId", invId, "invoiceNumber", invoiceNumber),
                    order);
            db.update(Order.class, Obj.of("invoiceId", invId), "id = ?", orderId);
            snapshots.record("order", orderId);
            Map<String, Object> out = db.first(Invoice.class, "id = ?", invId);
            out.put("items", db.list(InvoiceItem.class, "\"invoiceId\" = ? ORDER BY \"lineNumber\" ASC", invId));
            return out;
        });
        if (!external) {
            try {
                reserveForInvoice(invoice, orderId);
            } catch (RuntimeException e) {
                log.warn("reservation skipped for {}: {}", invoice.get("invoiceNumber"), e.getMessage());
            }
            fiscalizeInvoice(invoice);
            events.publishOnCommit(DomainEvents.POS_ORDER_INVOICED, Obj.of("organizationId", orgId, "orderId", orderId,
                    "invoiceId", invoice.get("id"), "invoiceNumber", invoice.get("invoiceNumber")));
            audit.record(AuditInput.of("Invoice", (String) invoice.get("id"), "post", null, Obj.of("kind", "invoice_generated",
                    "orderId", orderId, "total", JsNumbers.dec(SqlRows.dec(invoice, "totalAmount")))));
        }
        return invoice;
    }

    /**
     * IIP P2-1: availability at the till's location (the session's register location, else its register's), where the
     * sale issues — not the default warehouse. Under an offline replay a strict shortfall is accepted and flagged
     * ({@code offline_atp_shortfall}), never refused: the sale was already paid on the device (owner decision 3).
     */
    private void atpCheck(List<Map<String, Object>> items, String atpMode, String cashSessionId, String orderId) {
        String orgId = org();
        String warehouse = locations.resolve(orgId, sessionLocation(cashSessionId));
        if (warehouse == null) {
            return;
        }
        for (Map<String, Object> it : items) {
            if (it.get("rentalFeeType") != null) {
                continue; // R1: a fee line needs no stock
            }
            if (it.get("comboId") != null) {
                List<Map<String, Object>> comps = SqlRows.list(jdbc.sql("SELECT ci.\"productId\", ci.\"variantId\","
                        + " ci.quantity, p.\"salesUomId\" FROM \"ComboItem\" ci JOIN \"Combo\" c ON c.id = ci.\"comboId\""
                        + " LEFT JOIN \"Product\" p ON p.id = ci.\"productId\" AND p.\"organizationId\" = c.\"organizationId\""
                        + " WHERE c.id = ? AND c.\"organizationId\" = ? AND c.\"isActive\" = true").params(it.get("comboId"), orgId));
                if (comps.isEmpty()) {
                    throw new IllegalStateException("Combo is unavailable or has no stock components");
                }
                for (Map<String, Object> c : comps) {
                    BigDecimal q = Money.qtyMul(c.get("quantity"), it.get("quantity"));
                    if (!(q.signum() > 0)) {
                        throw new IllegalStateException("Combo component quantities must be greater than zero");
                    }
                    BigDecimal base = baseQty((String) c.get("productId"), (String) c.get("salesUomId"), q);
                    if (base == null) {
                        continue;
                    }
                    atp((String) c.get("productId"), (String) c.get("variantId"), warehouse, base,
                            "Low stock for \"" + it.get("description")
                            + "\": need " + JsNumbers.dec(base) + " of component, %s available", atpMode, orderId);
                }
            } else if (it.get("menuItemId") != null) {
                for (Map<String, Object> ing : SqlRows.list(jdbc.sql("SELECT \"productId\", \"variantId\", quantity,"
                        + " \"uomId\" FROM \"MenuProduct\" WHERE \"menuItemId\" = ? AND \"organizationId\" = ?")
                        .params(it.get("menuItemId"), orgId))) {
                    BigDecimal q = Money.qtyMul(ing.get("quantity"), it.get("quantity"));
                    BigDecimal base = baseQty((String) ing.get("productId"), (String) ing.get("uomId"), q);
                    if (base == null) {
                        continue;
                    }
                    atp((String) ing.get("productId"), (String) ing.get("variantId"), warehouse, base,
                            "Low stock for \"" + it.get("description")
                            + "\": need " + JsNumbers.dec(base) + " of ingredient, %s available", atpMode, orderId);
                }
            } else if (it.get("productId") != null) {
                String productId = (String) it.get("productId");
                BigDecimal base = baseQty(productId, salesUnit(productId), dec(it.get("quantity")));
                if (base == null) {
                    continue;
                }
                atp(productId, (String) it.get("variantId"), warehouse, base, "Low stock for \"" + it.get("description")
                        + "\": need " + JsFormat.str(base.doubleValue()) + ", %s available", atpMode, orderId);
            }
        }
    }

    /**
     * POS readiness W2 (2026-12-14): an item whose stock policy is {@code block} is refused here, before the bill and
     * the payment, when the till's location cannot cover it. The stock engine refuses that issue anyway
     * ({@code StockService.issue}: policy {@code block} with negative stock off, or a lot-tracked item) — but only when
     * the sale's stock is posted, after the customer has paid, which left a paid sale with no stock movement. The
     * quantities of one product are summed over the bill, in the base unit, against what is on hand and not reserved
     * for another document. An offline sale is never refused (owner decision 1): it was already paid on the device and
     * its failed line is handled on the posting monitor. Whatever {@code inventory.atpMode} says.
     *
     * <p>The same pass refuses a bill with a stock-moving line when the till has no stock location at all (no active
     * register location, no {@code pos.stockLocationId}, and more than one warehouse): its stock job could only fail.
     *
     * <p>{@code items} leaves out the lines already issued ({@link #notIssued}).
     */
    private void assertBlockedItemsInStock(List<Map<String, Object>> items, String cashSessionId) {
        String orgId = org();
        if (com.inventoryerp.kernel.common.OfflineReplay.active()) {
            return;
        }
        String warehouse = locations.resolve(orgId, sessionLocation(cashSessionId));
        Map<List<String>, BigDecimal> need = new LinkedHashMap<>();
        for (Map<String, Object> it : items) {
            if (noStockLine(it)) {
                continue;
            }
            BigDecimal lineQty = dec(it.get("quantity"));
            if (lineQty.signum() <= 0) {
                continue;
            }
            if (it.get("comboId") != null) {
                for (Map<String, Object> c : SqlRows.list(jdbc.sql("SELECT ci.\"productId\", ci.\"variantId\","
                        + " ci.quantity, p.\"salesUomId\" FROM \"ComboItem\" ci JOIN \"Combo\" c ON c.id = ci.\"comboId\""
                        + " LEFT JOIN \"Product\" p ON p.id = ci.\"productId\" AND p.\"organizationId\" = c.\"organizationId\""
                        + " WHERE c.id = ? AND c.\"organizationId\" = ?").params(it.get("comboId"), orgId))) {
                    addNeed(need, (String) c.get("productId"), (String) c.get("variantId"), baseQty((String) c.get("productId"),
                            (String) c.get("salesUomId"), Money.qtyMul(c.get("quantity"), lineQty)));
                }
            } else if (it.get("menuItemId") != null) {
                // as the recipe issue: only an inventory-tracked menu item, times its size variant's multiplier
                if (!Boolean.TRUE.equals(jdbc.sql("SELECT \"isInventoryTracked\" FROM \"MenuItem\" WHERE id = ? AND"
                        + " \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(it.get("menuItemId"), orgId)
                        .query(Boolean.class).optional().orElse(null))) {
                    continue;
                }
                double multiplier = 1;
                if (it.get("variantId") != null) {
                    Object m = jdbc.sql("SELECT \"qtyMultiplier\" FROM \"MenuItemVariant\" WHERE id = ? AND \"menuItemId\" = ?"
                            + " AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(it.get("variantId"),
                                    it.get("menuItemId"), orgId).query(PosSql.SCALAR).optional().orElse(null);
                    double mv = m == null ? 1 : num(m);
                    multiplier = Double.isFinite(mv) && mv > 0 ? mv : 1;
                }
                BigDecimal effective = Money.qtyMul(lineQty, multiplier);
                for (Map<String, Object> ing : SqlRows.list(jdbc.sql("SELECT \"productId\", \"variantId\", quantity,"
                        + " \"uomId\" FROM \"MenuProduct\" WHERE \"menuItemId\" = ? AND \"organizationId\" = ?")
                        .params(it.get("menuItemId"), orgId))) {
                    addNeed(need, (String) ing.get("productId"), (String) ing.get("variantId"), baseQty((String) ing.get("productId"),
                            (String) ing.get("uomId"), Money.qtyMul(ing.get("quantity"), effective)));
                }
            } else if (it.get("productId") != null) {
                String productId = (String) it.get("productId");
                addNeed(need, productId, (String) it.get("variantId"), baseQty(productId, salesUnit(productId), lineQty));
            }
        }
        for (Map.Entry<List<String>, BigDecimal> e : need.entrySet()) {
            String productId = e.getKey().get(0);
            String variantId = e.getKey().get(1);
            Map<String, Object> p = SqlRows.one(jdbc.sql("SELECT name, \"categoryId\", \"trackInventory\", \"batchTracking\","
                    + " \"productType\"::text AS t, \"stockPolicy\"::text AS policy FROM \"Product\" WHERE id = ? AND"
                    + " \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(productId, orgId));
            if (p == null || !Boolean.TRUE.equals(p.get("trackInventory"))
                    || !("stockable".equals(p.get("t")) || "consumable".equals(p.get("t")))) {
                continue;
            }
            if (warehouse == null) {
                // No location to issue from: the stock job of this sale could only fail (it did, silently, and the
                // availability checks were skipped). Refused before the bill instead.
                throw ApiException.badRequest("This till has no active stock location, so the stock of " + p.get("name")
                        + " cannot be issued. Set the register's location or the POS stock location first");
            }
            if (!"block".equals(p.get("policy"))) {
                continue;
            }
            boolean allowNegative = settings.resolveBool("inventory.allowNegativeStock", new SettingContext(productId,
                    (String) p.get("categoryId"), warehouse));
            if (allowNegative && !Boolean.TRUE.equals(p.get("batchTracking"))) {
                continue; // the engine lets this one go short (and warns): not a refusal at posting either
            }
            BigDecimal available = dec(reservations.availableToPromise(productId, warehouse, variantId).get("available"));
            if (e.getValue().compareTo(available) > 0) {
                throw ApiException.badRequest("Insufficient stock for " + p.get("name") + ": on hand "
                        + JsNumbers.dec(available.max(BigDecimal.ZERO)) + ", requested " + JsNumbers.dec(e.getValue()) + ".");
            }
        }
    }

    private static void addNeed(Map<List<String>, BigDecimal> need, String productId, String variantId, BigDecimal base) {
        if (productId != null && base != null && base.signum() > 0) {
            need.merge(java.util.Arrays.asList(productId, variantId), base, BigDecimal::add);
        }
    }

    /**
     * Post-parity (ADR-S072, review R2): availability is read for the line's own quant (a product variant's stock
     * lives in its variant quant, ADR-S058) and compared in the base unit the stock is kept in. Nest compared the
     * sale-unit quantity with the parent product's base-unit stock.
     */
    private void atp(String productId, String variantId, String warehouse, BigDecimal q, String template,
            String atpMode, String orderId) {
        Map<String, Object> atp = reservations.availableToPromise(productId, warehouse, variantId);
        BigDecimal available = dec(atp.get("available"));
        if (q.compareTo(available) > 0) {
            String msg = String.format(template, PosSql.jsString(atp.get("available")));
            if ("strict".equals(atpMode) && com.inventoryerp.kernel.common.OfflineReplay.active()) {
                flagOfflineShortfall(orderId, productId, variantId, warehouse, q, available, msg);
                return;
            }
            if ("strict".equals(atpMode)) {
                throw ApiException.badRequest(msg);
            }
            log.warn("[atp] {}", msg);
        }
    }

    /** {@code occurredAt} when a sale can still be dated then (or now when the client sent none), else now. */
    private Instant openSaleDate(Instant occurredAt) {
        return occurredAt != null && posting.saleDateOpen(occurredAt) ? occurredAt : Instant.now();
    }

    /**
     * POS readiness W2 (owner decision 2026-12-08): the review flag of a sale (or its payment) that happened in a
     * closed or locked period and was dated on the first open day. One open flag per bill, listed with the offline
     * discrepancies ({@code offline_closed_period}); it never holds a period close.
     */
    private void flagClosedPeriod(String source, Map<String, Object> invoice, Instant deviceTime, Instant postedAt) {
        String orgId = org();
        String invoiceId = (String) invoice.get("id");
        log.warn("[period] {} of {} happened {} in a closed or locked period; dated {}", source,
                invoice.get("invoiceNumber"), deviceTime, postedAt);
        if (jdbc.sql("SELECT count(*) FROM \"InventoryException\" WHERE \"organizationId\" = ? AND kind ="
                + " 'offline_closed_period' AND status = 'open' AND \"invoiceId\" = ?").params(orgId, invoiceId)
                .query(Long.class).single() > 0) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("source", source);
        payload.put("opType", source);
        payload.put("documentType", "pos_invoice");
        payload.put("documentId", invoiceId);
        payload.put("documentCode", invoice.get("invoiceNumber"));
        payload.put("occurredAt", deviceTime.toString());
        payload.put("deviceTime", deviceTime.toString());
        payload.put("storedTime", postedAt.toString());
        if (invoice.get("orderId") != null) {
            Map<String, Object> order = SqlRows.one(jdbc.sql("SELECT \"deviceId\", \"branchId\" FROM \"Order\" WHERE"
                    + " id = ? AND \"organizationId\" = ?").params(invoice.get("orderId"), orgId));
            if (order != null) {
                payload.put("orderId", invoice.get("orderId"));
                payload.put("deviceId", order.get("deviceId"));
                payload.put("branchId", order.get("branchId"));
            }
        }
        jdbc.sql("INSERT INTO \"InventoryException\" (id, \"organizationId\", \"invoiceId\", \"invoiceNumber\","
                + " description, quantity, kind, reason, payload, status) VALUES (?, ?, ?, ?, ?, 0,"
                + " 'offline_closed_period', ?, ?::jsonb, 'open')").params(java.util.UUID.randomUUID().toString(), orgId,
                        invoiceId, invoice.get("invoiceNumber"), "Sale dated on the first open day",
                        "The sale happened on " + day(deviceTime) + ", in a period that is closed or locked. Its"
                                + " revenue and payment were posted on " + day(postedAt) + ". Review which period it"
                                + " belongs to.", EntityJson.toJson(payload)).update();
    }

    /** IIP P2-1: an offline sale short under strict ATP, flagged on the offline discrepancy report. */
    private void flagOfflineShortfall(String orderId, String productId, String variantId, String locationId,
            BigDecimal needed, BigDecimal available, String msg) {
        log.warn("[atp] offline replay accepted short: {}", msg);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("orderId", orderId);
        // IIP R1 (P3-1): the discrepancy report filters on the device and branch of the payload
        Map<String, Object> order = SqlRows.one(jdbc.sql("SELECT \"deviceId\", \"branchId\", \"orderNumber\" FROM"
                + " \"Order\" WHERE id = ? AND \"organizationId\" = ?").params(orderId, org()));
        if (order != null) {
            payload.put("deviceId", order.get("deviceId"));
            payload.put("branchId", order.get("branchId"));
            payload.put("documentType", "pos_order");
            payload.put("documentId", orderId);
            payload.put("documentCode", order.get("orderNumber"));
        }
        payload.put("variantId", variantId);
        payload.put("needed", JsNumbers.dec(needed));
        payload.put("available", JsNumbers.dec(available));
        jdbc.sql("INSERT INTO \"InventoryException\" (id, \"organizationId\", \"locationId\", \"productId\","
                + " description, quantity, kind, reason, payload, status) VALUES (?, ?, ?, ?, ?, ?,"
                + " 'offline_atp_shortfall', ?, ?::jsonb, 'open')").params(java.util.UUID.randomUUID().toString(), org(),
                        locationId, productId, "Sold offline beyond available stock", needed.subtract(available),
                        msg.length() > 1000 ? msg.substring(0, 1000) : msg, EntityJson.toJson(payload)).update();
    }

    /**
     * The invoice line (id, uomId, uomFactor) of each order line of {@code items} (an order's live lines in line
     * order). New bills name their order line ({@code InvoiceItem.orderItemId}, V850). A bill written before V850 is
     * matched by position: its lines were written from the order's live lines in that same order, so the n-th sold
     * line of the invoice is the n-th live line of the order; a position whose product or menu item differs (the
     * order changed since) is left unmatched rather than guessed.
     */
    private Map<String, Map<String, Object>> invoiceItemsByOrderItem(String invoiceId, List<Map<String, Object>> items) {
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT id, \"orderItemId\", \"productId\","
                + " \"menuItemId\", \"uomId\", \"uomFactor\" FROM \"InvoiceItem\" WHERE \"invoiceId\" = ? AND"
                + " \"organizationId\" = ? AND \"lineKind\" IS NULL ORDER BY \"lineNumber\" ASC").params(invoiceId, org()));
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        boolean linked = rows.stream().anyMatch(r -> r.get("orderItemId") != null);
        if (linked) {
            for (Map<String, Object> r : rows) {
                if (r.get("orderItemId") != null) {
                    out.put((String) r.get("orderItemId"), r);
                }
            }
            return out;
        }
        if (rows.size() != items.size()) {
            return out;
        }
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> r = rows.get(i);
            Map<String, Object> it = items.get(i);
            if (Objects.equals(r.get("productId"), it.get("productId"))
                    && Objects.equals(r.get("menuItemId"), it.get("menuItemId"))) {
                out.put((String) it.get("id"), r);
            }
        }
        return out;
    }

    /** The order line invoice line {@code invoiceItemId} was billed from, or null (see {@link #invoiceItemsByOrderItem}). */
    private String orderItemOfInvoiceItem(String invoiceId, String orderId, String invoiceItemId) {
        List<Map<String, Object>> items = db.list(OrderItem.class, "\"orderId\" = ? AND cancelled = false"
                + " ORDER BY \"lineNumber\" ASC", orderId);
        for (Map.Entry<String, Map<String, Object>> e : invoiceItemsByOrderItem(invoiceId, items).entrySet()) {
            if (invoiceItemId.equals(e.getValue().get("id"))) {
                return e.getKey();
            }
        }
        return null;
    }

    private List<Map<String, Object>> itemsWithModifiers(String orderId) {
        List<Map<String, Object>> items = db.list(OrderItem.class, "\"orderId\" = ? AND cancelled = false"
                + " ORDER BY \"lineNumber\" ASC", orderId);
        PosModifiers.attach(jdbc, items, OrderItemModifier.class, "OrderItemModifier", "orderItemId");
        return items;
    }

    /** Dr AR / Cr revenue + output tax at the discounted amounts. */
    private String postInvoiceGl(Map<String, Object> invoice, List<Map<String, Object>> items, Map<String, Object> dims) {
        Grouped g = builder.groupForPosting((String) invoice.get("partnerId"), items, "sales", null);
        String counter = g.counterAccount();
        db.update(Invoice.class, Obj.of("receivableAccountId", counter), "id = ?", invoice.get("id"));
        String partnerId = (String) invoice.get("partnerId");
        List<PostingRequest.Line> lines = new ArrayList<>();
        lines.add(new PostingRequest.Line(counter, JsNumbers.dec(SqlRows.dec(invoice, "totalAmount")), null, partnerId,
                "Invoice " + invoice.get("invoiceNumber"), null, null, null));
        // R-series: a rounding line that takes the bill down is a debit (posting lines are never negative). An account
        // to which only items given away go has nothing to post (a line of 0 is refused, and the sale with it).
        g.itemByAccount().entrySet().stream().filter(e -> e.getValue().signum() != 0).forEach(e -> lines.add(
                e.getValue().signum() < 0
                        ? new PostingRequest.Line(e.getKey(), JsNumbers.dec(e.getValue().negate()), null, partnerId,
                                "Rounding", null, null, null)
                        : new PostingRequest.Line(e.getKey(), null, JsNumbers.dec(e.getValue()), partnerId, "Revenue",
                                null, null, null)));
        // per tax account of each line's tax (a group's children each to their own account), the same split refunds
        // reverse (review 2026-11-15, P-6: stored items carry no breakdown, so a group posted wholly to one account)
        Map<String, BigDecimal> taxByAccount = new LinkedHashMap<>();
        for (Map<String, Object> it : items) {
            taxSplit((String) it.get("taxId"), SqlRows.dec(it, "taxAmount"))
                    .forEach((acc, amt) -> taxByAccount.merge(acc, amt, BigDecimal::add));
        }
        taxByAccount.forEach((acc, amount) -> lines.add(new PostingRequest.Line(acc, null, JsNumbers.dec(amount), null,
                "Output tax", null, null, null)));
        Map<String, Object> entry = posting.post(new PostingRequest("SALES", (Instant) invoice.get("issueDate"),
                "Invoice " + invoice.get("invoiceNumber"), (String) invoice.get("currencyId"),
                PosSql.js(invoice.get("exchangeRate")), "pos_invoice", (String) invoice.get("id"), "primary",
                "pos_invoice:" + invoice.get("id") + ":primary", (String) invoice.get("branchId"), null, dims, lines));
        return (String) entry.get("id");
    }

    /**
     * A line's output tax by GL account: a plain tax to its account (or {@code tax_payable}); a group tax over its
     * ordered children in proportion to what each charges (compound children on the running total), the rounding
     * remainder on the last. Withholding and reverse-charge taxes post nothing here, as on back-office invoices.
     */
    Map<String, BigDecimal> taxSplit(String taxId, BigDecimal tax) {
        // Wave C: shares at the money scale (was 6 dp: fractional UGX on child VAT accounts until the last refund)
        return PosTaxSplit.split(jdbc, determination, org(), taxId, tax, builder.moneyScale());
    }

    // ─── payments ───

    /** Tolerance of the tender equality checks (Nest: 0.000001 on JS numbers). */
    private static final BigDecimal TENDER_EPSILON = new BigDecimal("0.000001");

    /**
     * Sum of the tender amounts as an exact decimal. Post-parity: Nest added JS doubles, so a change or tender sum
     * could come back as {@code 10.670000000000002}; each amount is now taken as the decimal the client sent.
     */
    @SuppressWarnings("unchecked")
    static BigDecimal tenderSum(List<Map<String, Object>> tenders) {
        BigDecimal sum = BigDecimal.ZERO;
        for (Map<String, Object> t : tenders) {
            sum = sum.add(PosSql.dec(t.get("amount")));
        }
        return sum;
    }

    /** {@code max(0, handed − tendered)} as an exact decimal, as a JSON number. */
    static Number changeOf(Object amountTendered, BigDecimal tendersSum) {
        BigDecimal handed = amountTendered != null ? PosSql.dec(amountTendered) : tendersSum;
        return PosSql.js(handed.subtract(tendersSum).max(BigDecimal.ZERO));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> normalizeTenders(Map<String, Object> dto, double residualIn, boolean allowPartial) {
        List<Object> tenders = PosSql.list(dto.get("tenders"));
        if (!tenders.isEmpty()) {
            for (Object o : tenders) {
                double amt = num(((Map<String, Object>) o).get("amount"));
                if (!Double.isFinite(amt) || amt <= 0) {
                    throw ApiException.badRequest("Tender amounts must be positive finite numbers");
                }
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object o : tenders) {
                Map<String, Object> t = new LinkedHashMap<>((Map<String, Object>) o);
                if (PosGiftCardService.METHOD.equals(t.get("method"))) {
                    // R-series: a gift card tender names its card (reference = code) and pays from its liability
                    if (t.get("reference") == null || t.get("reference").toString().isBlank()) {
                        throw ApiException.badRequest("Enter the gift card code");
                    }
                    if (com.inventoryerp.kernel.common.OfflineReplay.active()) {
                        throw ApiException.badRequest("Gift cards cannot be taken offline");
                    }
                    t.put("accountId", giftCards.account());
                }
                out.add(t);
            }
            BigDecimal sum = tenderSum(out);
            BigDecimal residual = PosSql.decOf(residualIn);
            if (sum.compareTo(residual.add(TENDER_EPSILON)) > 0) {
                throw ApiException.badRequest("Tenders sum " + JsFormat.str(sum.doubleValue()) + " exceeds amount due "
                        + JsFormat.str(residualIn));
            }
            if (sum.compareTo(residual.subtract(TENDER_EPSILON)) < 0 && !allowPartial) {
                throw ApiException.badRequest("Tenders sum " + JsFormat.str(sum.doubleValue()) + " does not match amount due "
                        + JsFormat.str(residualIn));
            }
            return out;
        }
        Object method = dto.get("paymentMethod");
        return List.of(Obj.of("method", method == null ? "cash" : method, "amount", residualIn));
    }

    private boolean sharedDrawer() {
        Object cfg = jdbc.sql("SELECT config FROM \"OrganizationModule\" WHERE \"organizationId\" = ? AND \"moduleName\" = 'pos'")
                .param(org()).query(PosSql.SCALAR).optional().map(PosSql::java).orElse(null);
        return cfg instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("sharedDrawer"));
    }

    public Map<String, Object> receivePayment(String invoiceId, Map<String, Object> dto) {
        return receivePayment(invoiceId, dto, false);
    }

    /** Receive one or more payments against an invoice and settle it (one tx, invoice row locked). */
    public Map<String, Object> receivePayment(String invoiceId, Map<String, Object> dto, boolean external) {
        return receive(invoiceId, dto, external, false);
    }

    /**
     * ADR-S106 section 18: a payment a till takes on a bill that was sold on credit. What it says of other currencies
     * is checked before anything is written, as at a sale ({@link #preflightTill}), so that a refusal may be sent
     * again. Cash closes the bill in the steps the company's cash changes hands in ({@link PosRounding#settling}); the
     * exact amount is taken as before.
     */
    public Map<String, Object> collect(String invoiceId, Map<String, Object> dto) {
        preflightTill(dto);
        return receive(invoiceId, dto, false, true);
    }

    /**
     * What {@code dto} pays more ({@code > 0}) or less than {@code open} and still closes the bill, because cash
     * changes hands in steps; nothing when it pays exactly what is open, a part of it or too much.
     */
    private BigDecimal offBySteps(Map<String, Object> dto, BigDecimal open) {
        if (rounding == null || PosSql.list(dto.get("tenders")).isEmpty()) {
            return BigDecimal.ZERO;
        }
        PosRounding.Paid paid = rounding.paid(dto);
        BigDecimal closing = rounding.settling(open, paid);
        return paid.sum() != null && paid.sum().compareTo(closing) == 0 ? closing.subtract(open) : BigDecimal.ZERO;
    }

    /** The tender that carries what the cash was rounded by: the last in own cash, else in another currency. */
    private int roundedTender(List<Map<String, Object>> tenders) {
        int other = -1;
        for (int i = tenders.size() - 1; i >= 0; i--) {
            boolean foreign = com.inventoryerp.accounting.application.TillTenderService.isForeign(
                    (String) tenders.get(i).get("tenderCurrency"), posting.baseCurrency());
            if ("cash".equals(tenders.get(i).get("method")) && !foreign) {
                return i;
            }
            if (foreign && other < 0) {
                other = i;
            }
        }
        return other;
    }

    private Map<String, Object> receive(String invoiceId, Map<String, Object> dto, boolean external,
            boolean cashInSteps) {
        String orgId = org();
        Map<String, Object> result = tx.execute(st -> {
            Object cashSessionId = dto.get("cashSessionId");
            if (cashSessionId != null) {
                jdbc.sql("SELECT id FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                        .params(cashSessionId, orgId).query().listOfRows();
            }
            jdbc.sql("SELECT id FROM \"Invoice\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(invoiceId, orgId)
                    .query().listOfRows();
            Map<String, Object> invoice = db.first(Invoice.class, "id = ? AND \"organizationId\" = ?", invoiceId, orgId);
            if (invoice == null) {
                throw ApiException.notFound("Invoice not found");
            }
            if ("cancelled".equals(invoice.get("status")) || "refunded".equals(invoice.get("status"))) {
                throw ApiException.badRequest("Invoice is " + invoice.get("status"));
            }
            double residual = num(invoice.get("amountResidual"));
            if (residual <= 0) {
                throw ApiException.badRequest("Invoice is already fully paid");
            }
            boolean skipGl = invoice.get("receivableAccountId") == null
                    && List.of("cash", "card", "mobile_money").contains(invoice.get("paymentMode"));
            if (skipGl) {
                throw ApiException.badRequest(
                        "Legacy invoice uses a cash/bank posting. Reconcile its original journal before collecting payment.");
            }
            BigDecimal rounded = cashInSteps ? offBySteps(dto, dec(invoice.get("amountResidual"))) : BigDecimal.ZERO;
            List<Map<String, Object>> tenders = normalizeTenders(dto, rounded.signum() == 0 ? residual
                    : PosSql.decOf(residual).add(rounded).doubleValue(), Boolean.TRUE.equals(dto.get("allowPartial")));
            int roundedIndex = rounded.signum() == 0 ? -1 : roundedTender(tenders);
            BigDecimal tendersSum = tenderSum(tenders);
            // ADR-S100: a tip rides on the payment (never on the invoice); a cash tip comes out of the cash handed over.
            PosTipsService.Tip tip = PosTipsService.parse(dto.get("tip"));
            if (tip != null) {
                tips.preflight(tip, cashSessionId);
            }
            BigDecimal cashTip = tip != null && "cash".equals(tip.method()) ? tip.amount() : BigDecimal.ZERO;
            boolean anyCash = tenders.stream().anyMatch(t -> "cash".equals(t.get("method")));
            if (anyCash && !PosSql.truthy(cashSessionId)) {
                throw ApiException.badRequest("Select an open register for a cash payment");
            }
            Instant occurredAt = OccurredAt.resolveRecorded((String) dto.get("occurredAt"), "pos.payment");
            // ADR-S106: tenders and change in till currencies, resolved under the shift's lock. The value handed over
            // is then the sum of what each tender is worth, and the single "cash handed over" figure is not read.
            com.inventoryerp.accounting.application.TillTenderService.Plan plan = !namesTillCurrency(tenders, dto) ? null
                    : till.plan(tenderInputs(tenders), changeInputs(dto.get("change")), (String) cashSessionId, cashTip,
                            cashSteps(), occurredAt, true);
            Object amountTendered = plan != null ? PosSql.js(plan.handed()) : dto.get("amountTendered");
            if (amountTendered == null && rounded.signum() != 0) {
                // the payment is booked for what was open; the receipt says what was handed over for it
                amountTendered = PosSql.js(tendersSum.add(cashTip));
            }
            if (amountTendered != null) {
                double h = num(amountTendered);
                if (!Double.isFinite(h) || PosSql.dec(amountTendered).compareTo(tendersSum.add(cashTip)) < 0
                        || (!anyCash && PosSql.dec(amountTendered).compareTo(tendersSum) > 0)) {
                    throw ApiException.badRequest("Cash handed over is invalid for these tenders");
                }
            }
            Instant paidAt = openSaleDate(occurredAt);
            if (occurredAt != null && !paidAt.equals(occurredAt)) {
                flagClosedPeriod("pos.payment", invoice, occurredAt, paidAt);
            }
            String paymentDate = JsonConfig.toJsIso(paidAt);
            boolean shared = sharedDrawer()
                    || com.inventoryerp.kernel.common.OfflineReplay.supervisedShift(dto.get("cashSessionId"));
            String lastPaymentId = null;
            List<String> paymentIds = new ArrayList<>();
            boolean tillSides = plan != null && plan.foreign();
            List<Integer> order = new ArrayList<>();
            if (tillSides) {
                order.addAll(plan.order()); // the over-tendered one last: its change leaves after the sale's money is in
            } else {
                for (int i = 0; i < tenders.size(); i++) {
                    order.add(i);
                }
            }
            for (int index : order) {
                Map<String, Object> t = tenders.get(index);
                BigDecimal amount = dec(t.get("amount"));
                com.inventoryerp.accounting.application.TillTenderService.Side side = tillSides
                        ? plan.sides().get(index) : null;
                if (index == roundedIndex) {
                    // the payment pays what is open on the bill; the drawer has what was handed over
                    amount = amount.subtract(rounded);
                    side = com.inventoryerp.accounting.application.TillTenderService.Side.roundedBy(side,
                            rounded.negate(), rounding.account());
                }
                boolean foreignCash = side != null && side.tender() != null && "cash".equals(t.get("method"));
                PaymentService.PaymentInput receipt = new PaymentService.PaymentInput(
                        (String) invoice.get("partnerId"), paymentDate, amount, (String) t.get("method"),
                        foreignCash ? null : (String) t.get("accountId"), (String) t.get("reference"), null,
                        List.of(new PaymentService.AllocationInput(null, invoiceId, amount)), (String) cashSessionId,
                        null, null, null);
                Map<String, Object> payment = side == null ? payments.createReceipt(receipt, true, shared)
                        : payments.createTillReceipt(receipt, side, shared);
                if (side != null && side.tender() != null && side.tender().review()) {
                    // rule 12: an offline sale keeps the rate its till used; this one was not the rate in force then
                    audit.recordInTx(AuditInput.of("Invoice", invoiceId, "update", null, Obj.of("kind",
                            "offline_till_rate_variance", "currency", side.tender().currency(), "rate",
                            PosSql.js(side.tender().rate()), "rateId", side.tender().rateId(), "paymentId",
                            payment.get("id"))));
                }
                if (payment != null && payment.get("id") != null) {
                    lastPaymentId = (String) payment.get("id");
                    paymentIds.add(lastPaymentId);
                    if (PosGiftCardService.METHOD.equals(t.get("method"))) {
                        giftCards.redeem(t.get("reference").toString(), amount, lastPaymentId);
                    }
                }
            }
            Map<String, Object> fresh = db.first(Invoice.class, "id = ?", invoiceId);
            boolean settled = num(fresh.get("amountResidual")) <= 0;
            boolean wasCredit = "credit".equals(invoice.get("paymentMode"));
            String settlementStatus = settled ? "settled" : "partially_settled";
            Object paymentMode = invoice.get("paymentMode");
            if (settled) {
                if (wasCredit) {
                    paymentMode = "credit";
                } else {
                    Set<String> modes = new LinkedHashSet<>();
                    for (Map<String, Object> a : SqlRows.list(jdbc.sql("SELECT p.\"paymentMethod\", p.direction::text AS direction"
                            + " FROM \"PaymentAllocation\" a LEFT JOIN \"Payment\" p ON p.id = a.\"paymentId\""
                            + " WHERE a.\"invoiceId\" = ? AND a.\"organizationId\" = ? ORDER BY a.id").params(invoiceId, orgId))) {
                        String dir = a.get("direction") == null ? "inbound" : (String) a.get("direction");
                        if ("inbound".equals(dir)) {
                            modes.add(MODE_FROM_METHOD.getOrDefault(String.valueOf(a.get("paymentMethod")), "cash"));
                        }
                    }
                    paymentMode = modes.size() > 1 ? "mixed" : modes.isEmpty() ? "cash" : modes.iterator().next();
                }
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("settlementStatus", settlementStatus);
            data.put("status", settled ? "paid" : invoice.get("status"));
            data.put("settledBy", user());
            data.put("version", PosDb.raw("version + 1"));
            if (settled) {
                data.put("paymentMode", paymentMode);
            }
            if (settled && amountTendered != null) {
                // Of a bill paid in parts the receipt names the rounding or the other currency of any of them: it adds
                // up with what was handed over in all.
                BigDecimal earlier = cashInSteps && (tillSides || rounded.signum() != 0)
                        ? dec(invoice.get("amountPaid")) : BigDecimal.ZERO;
                data.put("amountTendered", earlier.add(dec(amountTendered)));
            }
            db.update(Invoice.class, data, "id = ?", invoiceId);
            String receiptType = settled ? (wasCredit ? "settlement_receipt" : "payment_receipt") : "partial_payment_receipt";
            Map<String, Object> receipt = createReceipt(invoice, receiptType, lastPaymentId);
            if (settled) {
                createReceipt(invoice, "merchant_copy", lastPaymentId);
            }
            Map<String, Object> closed = settled ? closeOrderForInvoice(invoiceId) : null;
            Map<String, Object> tipView = tip == null ? null
                    : PosTipsService.view(tips.record(invoice, tip, (String) cashSessionId));
            // ADR-S106: the change that was given, whose part in the company's currency may have been rounded
            Number change = tillSides ? PosSql.js(plan.given()) : changeOf(amountTendered, tendersSum.add(cashTip));
            // ADR-S106 (additive): how the change was given, when any tender or leg was in another currency
            List<Map<String, Object>> changeLines = tillSides && !plan.change().isEmpty() ? legViews(plan.change())
                    : null;
            Map<String, Object> outcome = Obj.of("invoiceId", invoiceId, "invoiceNumber", invoice.get("invoiceNumber"),
                    "total", PosSql.js(invoice.get("totalAmount")), "settlementStatus", settlementStatus,
                    "paymentMode", paymentMode, "receiptId", receipt.get("id"), "paymentIds", paymentIds,
                    "change", change, "amountDue", PosSql.js(fresh.get("amountResidual")), "settleMode", "tender");
            if (changeLines != null) {
                outcome.put("changeLines", changeLines);
            }
            if (tipView != null) {
                outcome.put("tip", tipView);
            }
            BusinessOutcome.record(jdbc, outcome, true);
            Map<String, Object> res = Obj.of("paymentIds", paymentIds, "settled", settled, "paymentMode", paymentMode,
                    "settlementStatus", settlementStatus, "receiptId", receipt.get("id"), "closed", closed,
                    "invoiceNumber", invoice.get("invoiceNumber"), "change", change);
            if (changeLines != null) {
                res.put("changeLines", changeLines);
            }
            if (tipView != null) {
                res.put("tip", tipView);
            }
            return res;
        });
        if (!external) {
            printReceiptSafe(invoiceId);
        }
        if (Boolean.TRUE.equals(result.get("settled")) && !external) {
            Map<String, Object> closed = PosSql.map(result.get("closed"));
            if (closed != null) {
                events.publishOnCommit(DomainEvents.POS_ORDER_CLOSED, Obj.of("organizationId", orgId, "orderId", closed.get("orderId"),
                        "invoiceId", invoiceId));
            }
            events.publishOnCommit(DomainEvents.POS_INVOICE_SETTLED, Obj.of("organizationId", orgId, "invoiceId", invoiceId,
                    "invoiceNumber", result.get("invoiceNumber"), "paymentMode", result.get("paymentMode")));
        }
        Map<String, Object> paid = Obj.of("paymentIds", result.get("paymentIds"), "invoiceId", invoiceId,
                "settlementStatus", result.get("settlementStatus"), "paymentMode", result.get("paymentMode"),
                "receiptId", result.get("receiptId"), "change", result.get("change"));
        if (result.get("changeLines") != null) {
            paid.put("changeLines", result.get("changeLines"));
        }
        if (result.get("tip") != null) {
            paid.put("tip", result.get("tip"));
        }
        return paid;
    }

    /** Post-commit side effects of a payment taken inside a caller's transaction. */
    public void afterExternalPaymentCommit(String invoiceId) {
        Map<String, Object> invoice = findInvoice(invoiceId);
        if (invoice == null) {
            return;
        }
        printReceiptSafe(invoiceId);
        events.publishOnCommit(DomainEvents.POS_INVOICE_SETTLED, Obj.of("organizationId", org(), "invoiceId", invoiceId,
                "invoiceNumber", invoice.get("invoiceNumber"), "paymentMode",
                invoice.get("paymentMode") == null ? "mixed" : invoice.get("paymentMode")));
    }

    /** Settle on credit (postpaid house account). */
    public Map<String, Object> settleCredit(String invoiceId, Map<String, Object> dtoIn) {
        Map<String, Object> dto = dtoIn == null ? Map.of() : dtoIn;
        String orgId = org();
        Map<String, Object> result = tx.execute(st -> {
            jdbc.sql("SELECT id FROM \"Invoice\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(invoiceId, orgId)
                    .query().listOfRows();
            Map<String, Object> invoice = db.first(Invoice.class, "id = ? AND \"organizationId\" = ?", invoiceId, orgId);
            if (invoice == null) {
                throw ApiException.notFound("Invoice not found");
            }
            if ("cancelled".equals(invoice.get("status")) || "refunded".equals(invoice.get("status"))) {
                throw ApiException.badRequest("Invoice is " + invoice.get("status"));
            }
            if ("credit".equals(invoice.get("paymentMode"))) {
                throw ApiException.badRequest("Invoice is already settled on credit");
            }
            if (num(invoice.get("amountResidual")) <= 0.001) {
                throw ApiException.badRequest("Invoice is already settled");
            }
            Map<String, Object> partner = SqlRows.one(jdbc.sql("SELECT code, \"paymentTermId\" FROM \"Partner\" WHERE id = ?"
                    + " AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(invoice.get("partnerId"), orgId));
            if (partner == null || partner.get("code") == null || "WALKIN".equals(partner.get("code"))) {
                throw ApiException.badRequest(
                        "A credit sale needs a named customer — walk-in invoices cannot be settled on account");
            }
            if (!com.inventoryerp.kernel.common.OfflineReplay.active()) { // offline: flagged by preflightPayment
                assertCreditAllowed((String) invoice.get("partnerId"), SqlRows.dec(invoice, "amountResidual"),
                        (String) invoice.get("branchId"), (String) invoice.get("orderId"));
            }
            Map<String, Object> onAccount = Obj.of("paymentMode", "credit", "settlementStatus", "unsettled", "settledBy",
                    user(), "version", PosDb.raw("version + 1"));
            // Without a due date every statement and ageing counts the days from the sale: overdue the day after.
            Object term = invoice.get("paymentTermId") != null ? invoice.get("paymentTermId") : partner.get("paymentTermId");
            if (term != null && invoice.get("dueDate") == null) {
                onAccount.put("paymentTermId", term);
                onAccount.put("dueDate", terms.dueDateFor((String) term, (Instant) invoice.get("issueDate"),
                        BusinessZone.get()));
            }
            db.update(Invoice.class, onAccount, "id = ?", invoiceId);
            Map<String, Object> receipt = createReceipt(invoice, "credit_issue_receipt", null);
            Map<String, Object> closed = closeOrderForInvoice(invoiceId);
            BusinessOutcome.record(jdbc, Obj.of("invoiceId", invoiceId, "invoiceNumber", invoice.get("invoiceNumber"),
                    "total", PosSql.js(invoice.get("totalAmount")), "receiptId", receipt.get("id"),
                    "settlementStatus", "unsettled", "paymentMode", "credit", "settleMode", "credit",
                    "amountDue", PosSql.js(invoice.get("amountResidual")), "change", 0), true);
            return Obj.of("receiptId", receipt.get("id"), "closed", closed, "invoiceNumber", invoice.get("invoiceNumber"),
                    "partnerId", invoice.get("partnerId"), "amount", JsNumbers.dec(SqlRows.dec(invoice, "amountResidual")));
        });
        Map<String, Object> closed = PosSql.map(result.get("closed"));
        if (closed != null) {
            events.publishOnCommit(DomainEvents.POS_ORDER_CLOSED, Obj.of("organizationId", orgId, "orderId", closed.get("orderId"),
                    "invoiceId", invoiceId));
        }
        events.publishOnCommit(DomainEvents.POS_INVOICE_CREDITED, Obj.of("organizationId", orgId, "invoiceId", invoiceId,
                "invoiceNumber", result.get("invoiceNumber"), "partnerId", result.get("partnerId"),
                "amount", result.get("amount")));
        audit.record(AuditInput.of("Invoice", invoiceId, "update", null, Obj.of("kind", "credit_issue",
                "notes", dto.get("notes"))));
        return Obj.of("invoiceId", invoiceId, "settlementStatus", "unsettled", "paymentMode", "credit",
                "receiptId", result.get("receiptId"));
    }

    /** Write off the outstanding balance (Dr bad debt / Cr AR). */
    public Map<String, Object> writeOff(String invoiceId, Map<String, Object> dto) {
        List<String> perms = pricing.currentPermissions(user());
        if (!perms.contains("pos:write_off")) {
            throw ApiException.badRequest("Write-off permission is required");
        }
        String reason = dto.get("reason") == null ? "" : dto.get("reason").toString();
        if (reason.trim().isEmpty()) {
            throw ApiException.badRequest("A reason is required to write off an invoice");
        }
        String orgId = org();
        return tx.execute(st -> {
            jdbc.sql("SELECT id FROM \"Invoice\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(invoiceId, orgId)
                    .query().listOfRows();
            Map<String, Object> invoice = db.first(Invoice.class, "id = ? AND \"organizationId\" = ?", invoiceId, orgId);
            if (invoice == null) {
                throw ApiException.notFound("Invoice not found");
            }
            BigDecimal residual = SqlRows.dec(invoice, "amountResidual");
            if (residual.compareTo(new BigDecimal("0.001")) <= 0) {
                throw ApiException.badRequest("Nothing to write off");
            }
            // Accounting Wave D6 (deviation: Nest checks the permission only): with the pos_write_off pair on, whoever
            // took the order or billed the sale cannot write its balance off (a credit sale to a friend, then gone).
            if (sod != null) {
                List<String> makers = new ArrayList<>(java.util.Arrays.asList((String) invoice.get("createdBy"),
                        (String) invoice.get("postedBy")));
                makers.addAll(jdbc.sql("SELECT \"createdBy\" FROM \"Order\" WHERE \"invoiceId\" = ? AND"
                        + " \"organizationId\" = ? AND \"createdBy\" IS NOT NULL").params(invoiceId, orgId)
                        .query(String.class).list());
                sod.assertSeparated(com.inventoryerp.kernel.approvals.SegregationOfDutiesService.POS_WRITE_OFF,
                        "Invoice", invoiceId, makers);
            }
            String badDebt = determination.mapped("bad_debt");
            // Control-account policy (V518, "close now"): the bad_debt mapping is configuration, but on a designated
            // AR / AP account the write-off would be Dr AR / Cr AR (or move AR onto AP) outside the sub-ledger.
            com.inventoryerp.accounting.application.ControlAccountGuards.assertNotControl(jdbc, orgId,
                    "POS write-off (bad_debt account mapping)", badDebt);
            String ar = (String) invoice.get("receivableAccountId");
            if (ar == null) {
                throw ApiException.badRequest(
                        "Verify the original invoice receivable account before writing off a legacy invoice");
            }
            String amt = JsNumbers.dec(residual);
            posting.post(new PostingRequest("GEN", Instant.now(), "Write-off " + invoice.get("invoiceNumber") + " — " + reason,
                    null, null, "pos_invoice_writeoff", invoiceId, null, "pos_writeoff:" + invoiceId, (String) invoice.get("branchId"),
                    null, null,
                    List.of(new PostingRequest.Line(badDebt, amt, null, null, null, null, null, null),
                            new PostingRequest.Line(ar, null, amt, (String) invoice.get("partnerId"), null, null, null, null))));
            db.update(Invoice.class, Obj.of("settlementStatus", "written_off", "amountResidual", 0,
                    "version", PosDb.raw("version + 1")), "id = ?", invoiceId);
            List<String> tables = jdbc.sql("SELECT \"tableId\" FROM \"Order\" WHERE \"invoiceId\" = ? AND \"organizationId\" = ?")
                    .params(invoiceId, orgId).query(String.class).list();
            db.updateMany(Order.class, Obj.of("status", "closed", "closedAt", PosDb.raw(NOW)),
                    "\"invoiceId\" = ? AND \"organizationId\" = ?", invoiceId, orgId);
            for (String t : tables) {
                TableStatus.recompute(jdbc, orgId, t);
            }
            audit.recordInTx(AuditInput.of("Invoice", invoiceId, "update", null, Obj.of("kind", "write_off",
                    "reason", reason, "amount", amt)));
            events.publishOnCommit(DomainEvents.POS_INVOICE_WRITTEN_OFF, Obj.of("organizationId", orgId, "invoiceId", invoiceId,
                    "invoiceNumber", invoice.get("invoiceNumber"), "amount", amt));
            Map<String, Object> outcome = Obj.of("invoiceId", invoiceId, "settlementStatus", "written_off", "amount", amt);
            BusinessOutcome.record(jdbc, outcome, true);
            return outcome;
        });
    }

    // ─── refund ───

    /** Refund / void a settled invoice (full or per line); GL reversal, payout over original tenders, disposition. */
    public Map<String, Object> refund(String invoiceId, String reason, String overrideById, String overridePin,
            String stockDisposition, String cashSessionId, List<Map<String, Object>> linesIn) {
        return refund(invoiceId, reason, overrideById, overridePin, stockDisposition, cashSessionId, linesIn, null);
    }

    /**
     * {@link #refund} with R-series {@code refundTo}: {@code original} (default: back over the sale's tenders) or
     * {@code store_credit} (the customer's store credit, e.g. for an exchange).
     */
    public Map<String, Object> refund(String invoiceId, String reason, String overrideById, String overridePin,
            String stockDisposition, String cashSessionId, List<Map<String, Object>> linesIn, String refundTo) {
        return refund(invoiceId, reason, overrideById, overridePin, stockDisposition, cashSessionId, linesIn, refundTo,
                null);
    }

    /**
     * {@link #refund} with ADR-S106 {@code refundPolicy}: how cash that came in another currency goes back
     * ({@code base_original}, {@code tender_original} or {@code tender_current}); {@code null} uses the company's
     * default. The value refunded is the same whatever the policy.
     */
    public Map<String, Object> refund(String invoiceId, String reason, String overrideById, String overridePin,
            String stockDisposition, String cashSessionId, List<Map<String, Object>> linesIn, String refundTo,
            String refundPolicy) {
        if (!List.of("restock", "waste", "no_return").contains(stockDisposition == null ? "" : stockDisposition)) {
            if (reason == null || reason.trim().isEmpty()) {
                throw ApiException.badRequest("A refund reason is required");
            }
            if (overrideById == null || overrideById.isEmpty()) {
                throw ApiException.badRequest("Manager approval is required for a refund");
            }
            overrides.verifyOperationApproval(overrideById, overridePin, "manual_refund");
            throw ApiException.badRequest("Choose the returned goods disposition");
        }
        if ("restock".equals(stockDisposition)) {
            // IIP R1 (P3-2): the reason and the manager approval are checked before any stock is posted
            if (reason == null || reason.trim().isEmpty()) {
                throw ApiException.badRequest("A refund reason is required");
            }
            if (overrideById == null || overrideById.isEmpty()) {
                throw ApiException.badRequest("Manager approval is required for a refund");
            }
            overrides.verifyOperationApproval(overrideById, overridePin, "manual_refund");
            // IIP X-6: a restock first posts the sale's pending stock (as the offline replay does,
            // SyncPushService.drainSaleStockPostings): claimed, per-line keyed work, safe to repeat, run outside any
            // caller transaction (each line commits on its own, as in the worker). A failure leaves the job pending and
            // the refund refuses below.
            TransactionTemplate outside = new TransactionTemplate(tx.getTransactionManager());
            outside.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
            outside.executeWithoutResult(st -> {
                long until = System.nanoTime() + RUNNING_JOB_WAIT_MS * 1_000_000L;
                for (String job : pendingStockPostingJobs(invoiceId)) {
                    try {
                        processStockPostingJob(job);
                        // The worker holds the job at this very moment (it runs every 30 seconds): it is done in a
                        // blink, so the void of a sale rung up seconds ago waits for it instead of being refused.
                        while (stockJobRunning(job) && System.nanoTime() < until) {
                            Thread.sleep(100);
                            processStockPostingJob(job);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (RuntimeException e) {
                        log.warn("stock posting {} before refund failed: {}", job, e.toString());
                    }
                }
            });
        }
        return refundAs(invoiceId, reason, overrideById, overridePin, stockDisposition, cashSessionId, linesIn,
                refundTo, refundPolicy);
    }

    /** How long a refund waits for the worker that is booking the stock of its sale right now. */
    private static final long RUNNING_JOB_WAIT_MS = 5_000L;

    /** The job is held by another runner that is still at work (not by a claim that went stale). */
    private boolean stockJobRunning(String jobId) {
        return jdbc.sql("SELECT count(*) FROM \"StockPostingJob\" WHERE id = ? AND \"organizationId\" = ?"
                        + " AND status = 'processing' AND \"claimedAt\" >= ?")
                .params(jobId, org(), java.sql.Timestamp.from(Instant.now().minusMillis(STALE_CLAIM_MS)))
                .query(Long.class).single() > 0;
    }

    /**
     * R1 (P1-3): an offline refund / void whose sale's stock posting is still not done after a drain. The refund
     * (money, GL, refunded quantities) applies with {@code stockDisposition = hold}: nothing is restocked here, and the
     * sync layer raises an {@code offline_held_posting} exception so a supervisor restocks the goods once the sale's
     * issue is resolved. Never reachable from the online route.
     */
    public Map<String, Object> refundWithHeldStock(String invoiceId, String reason, String overrideById,
            String overridePin, String cashSessionId, List<Map<String, Object>> linesIn, String refundPolicy) {
        return refundAs(invoiceId, reason, overrideById, overridePin, "hold", cashSessionId, linesIn, null,
                refundPolicy);
    }

    /**
     * R1 (P1-3): the stock-posting jobs of a sale that are not done — the invoice's, and (T-1) its order's not yet
     * carrying the invoice. IIP R1 (P3-2): an abandoned job is not pending (it will never post), as the online refund
     * already treats it (X-6).
     */
    public List<String> pendingStockPostingJobs(String invoiceId) {
        String orgId = org();
        return jdbc.sql("SELECT j.id FROM \"StockPostingJob\" j WHERE j.\"organizationId\" = ?"
                        + " AND j.status::text NOT IN ('done', 'abandoned') AND (j.\"invoiceId\" = ? OR (j.\"invoiceId\" IS NULL"
                        + " AND j.\"orderId\" = (SELECT i.\"orderId\" FROM \"Invoice\" i WHERE i.id = ?"
                        + " AND i.\"organizationId\" = ?))) ORDER BY j.\"createdAt\", j.id")
                .params(orgId, invoiceId, invoiceId, orgId).query(String.class).list();
    }

    private Map<String, Object> refundAs(String invoiceId, String reason, String overrideById, String overridePin,
            String stockDisposition, String cashSessionId, List<Map<String, Object>> linesIn, String refundTo,
            String refundPolicy) {
        if (reason == null || reason.trim().isEmpty()) {
            throw ApiException.badRequest("A refund reason is required");
        }
        // ADR-S106 rule 8: the pay-out policy for cash that came in another currency. A refund replayed from an offline
        // till that names none was paid out in the company's currency (a till that knows nothing of this).
        MultiCurrencySettings currencySettings = posSettings == null ? MultiCurrencySettings.of(null)
                : posSettings.multiCurrency();
        if (refundPolicy != null && !currencySettings.refundPolicies().contains(refundPolicy)) {
            throw ApiException.badRequest("Refund policy " + refundPolicy + " is not allowed for this company");
        }
        String payoutPolicy = refundPolicy != null ? refundPolicy
                : com.inventoryerp.kernel.common.OfflineReplay.active() ? "base_original"
                : currencySettings.defaultRefundPolicy();
        boolean toStoreCredit = "store_credit".equals(refundTo);
        if (refundTo != null && !toStoreCredit && !"original".equals(refundTo)) {
            throw ApiException.badRequest("refundTo must be original or store_credit");
        }
        RetailSettings retail = posSettings == null ? RetailSettings.of(null) : posSettings.retail();
        if (toStoreCredit && !retail.refundToStoreCredit()) {
            throw ApiException.badRequest("Refunds to store credit are turned off");
        }
        if (overrideById == null || overrideById.isEmpty()) {
            throw ApiException.badRequest("Manager approval is required for a refund");
        }
        overrides.verifyOperationApproval(overrideById, overridePin, "manual_refund");
        String orgId = org();
        return tx.execute(st -> {
            // Shifts before the invoice, in id order: the refund's own and (Wave D, D5) the shifts that hold the bill's
            // tips, which a full refund gives back. One order for every refund, so two of them cannot deadlock.
            java.util.TreeSet<String> shifts = new java.util.TreeSet<>(tips == null ? List.of() : tips.shiftsOf(invoiceId));
            if (cashSessionId != null) {
                shifts.add(cashSessionId);
            }
            for (String shift : shifts) {
                jdbc.sql("SELECT id FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                        .params(shift, orgId).query().listOfRows();
            }
            jdbc.sql("SELECT id FROM \"Invoice\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(invoiceId, orgId)
                    .query().listOfRows();
            Map<String, Object> inv = db.first(Invoice.class, "id = ? AND \"organizationId\" = ?", invoiceId, orgId);
            if (inv == null) {
                throw ApiException.notFound("Invoice not found");
            }
            List<Map<String, Object>> invItems = db.list(InvoiceItem.class, "\"invoiceId\" = ?", invoiceId);
            if ("refunded".equals(inv.get("status")) || "cancelled".equals(inv.get("status"))
                    || "written_off".equals(inv.get("settlementStatus"))) {
                throw ApiException.badRequest("Invoice cannot be refunded");
            }
            if (inv.get("receivableAccountId") == null) {
                throw ApiException.badRequest("Reconcile this legacy invoice’s original posting before refunding it");
            }
            // R-series: the organisation's return window (an offline refund already happened at the till).
            if (retail.returnWindowDays() != null && !com.inventoryerp.kernel.common.OfflineReplay.active()
                    && inv.get("issueDate") instanceof Instant issued
                    && issued.isBefore(Instant.now().minus(java.time.Duration.ofDays(retail.returnWindowDays())))) {
                throw ApiException.badRequest("This sale is outside the " + retail.returnWindowDays()
                        + "-day return window");
            }
            String creditPartner = (String) inv.get("partnerId");
            if (toStoreCredit && (creditPartner == null || "WALKIN".equals(jdbc.sql("SELECT code FROM \"Partner\" WHERE"
                    + " id = ? AND \"organizationId\" = ?").params(creditPartner, orgId).query(String.class).optional()
                    .orElse(null)))) {
                throw ApiException.badRequest("A refund to store credit needs a named customer on the sale");
            }
            Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
            invItems.forEach(it -> byId.put((String) it.get("id"), it));
            List<Map<String, Object>> requested = new ArrayList<>();
            if (linesIn != null) {
                requested.addAll(linesIn);
            } else {
                for (Map<String, Object> it : invItems) {
                    // Wave D (D5): the remaining quantity stays a decimal (it went through a double before)
                    BigDecimal q = SqlRows.dec(it, "quantity").subtract(SqlRows.dec(it, "refundedQty"));
                    if (q.signum() > 0) {
                        requested.add(Obj.of("lineId", it.get("id"), "quantity", q));
                    }
                }
            }
            if (requested.isEmpty()) {
                throw ApiException.badRequest("Nothing remains to refund");
            }
            if (linesIn != null) {
                addRoundingLine(invItems, requested);
                addServiceChargeShare(invItems, byId, requested);
            }
            boolean everythingBack = allBack(invItems, requested, it -> false);
            Set<Object> seen = new HashSet<>();
            List<Object[]> selections = new ArrayList<>();
            for (Map<String, Object> sel : requested) {
                if (!seen.add(sel.get("lineId"))) {
                    throw ApiException.badRequest("Duplicate refund line");
                }
                Map<String, Object> src = byId.get((String) sel.get("lineId"));
                if (src == null) {
                    throw ApiException.badRequest("Refund line is not on this invoice");
                }
                BigDecimal quantity = dec(sel.get("quantity"));
                BigDecimal remaining = SqlRows.dec(src, "quantity").subtract(SqlRows.dec(src, "refundedQty"));
                if (quantity.signum() <= 0 || quantity.compareTo(remaining) > 0) {
                    throw ApiException.badRequest("Refund quantity exceeds the remaining quantity");
                }
                if ("restock".equals(stockDisposition) && src.get("productId") == null && src.get("menuItemId") == null
                        && !PosServiceCharge.LINE_KIND.equals(src.get("lineKind"))
                        && !PosRounding.LINE_KIND.equals(src.get("lineKind"))) {
                    throw ApiException.badRequest("Cannot restock this line type");
                }
                selections.add(new Object[] {src, quantity});
            }
            BigDecimal total = BigDecimal.ZERO;
            List<PostingRequest.Line> journal = new ArrayList<>();
            List<Map<String, Object>> refundItems = new ArrayList<>();
            String partnerId = (String) inv.get("partnerId");
            // Value already refunded per line (earlier partial refunds), for the last-units rule below.
            Map<String, BigDecimal[]> refundedValue = new HashMap<>();
            jdbc.sql("SELECT e->>'lineId' AS line, coalesce(sum((e->>'subtotal')::numeric), 0) AS sub,"
                            + " coalesce(sum((e->>'taxAmount')::numeric), 0) AS tax FROM \"PosRefund\" r,"
                            + " jsonb_array_elements(r.items::jsonb) e WHERE r.\"invoiceId\" = ? AND r.\"organizationId\" = ?"
                            + " GROUP BY 1")
                    .params(invoiceId, orgId).query((rs, n) -> refundedValue.put(rs.getString("line"),
                            new BigDecimal[] {rs.getBigDecimal("sub"), rs.getBigDecimal("tax")}))
                    .list();
            BigDecimal[] refundTax = {BigDecimal.ZERO}; // R-series: the credit note's tax
            for (Object[] s : selections) {
                @SuppressWarnings("unchecked")
                Map<String, Object> src = (Map<String, Object>) s[0];
                BigDecimal quantity = (BigDecimal) s[1];
                BigDecimal fraction = Money.div(quantity, SqlRows.dec(src, "quantity"));
                BigDecimal subtotal = SqlRows.dec(src, "subtotal").multiply(fraction).setScale(6, RoundingMode.HALF_UP);
                BigDecimal tax = SqlRows.dec(src, "taxAmount").multiply(fraction).setScale(6, RoundingMode.HALF_UP);
                // Post-parity: the last units of a line refund exactly what is left of its value. Nest rounded each
                // partial refund on its own, so the overshoot (e.g. 6 × 6.666667 = 40.000002) rejected the last unit.
                BigDecimal remainingQty = SqlRows.dec(src, "quantity").subtract(SqlRows.dec(src, "refundedQty"));
                if (quantity.compareTo(remainingQty) == 0) {
                    BigDecimal[] done = refundedValue.getOrDefault((String) src.get("id"),
                            new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO});
                    subtotal = restOf(SqlRows.dec(src, "subtotal"), done[0]);
                    tax = restOf(SqlRows.dec(src, "taxAmount"), done[1]);
                } else if (PosServiceCharge.LINE_KIND.equals(src.get("lineKind"))) {
                    // ADR-S099: the charge's proportional share is whole currency units, like the charge itself.
                    int scale = builder.moneyScale();
                    subtotal = subtotal.setScale(scale, RoundingMode.HALF_UP);
                    tax = tax.setScale(scale, RoundingMode.HALF_UP);
                }
                total = total.add(subtotal).add(tax);
                refundTax[0] = refundTax[0].add(tax);
                if (src.get("accountId") == null) {
                    throw ApiException.badRequest(
                            "Original line revenue account is missing; reconcile the invoice before refunding");
                }
                if (subtotal.signum() != 0) { // an item given away has nothing to post back
                    journal.add(subtotal.signum() < 0
                            ? new PostingRequest.Line((String) src.get("accountId"), null,
                                    JsNumbers.dec(subtotal.negate()), partnerId, null, null, null, null)
                            : new PostingRequest.Line((String) src.get("accountId"), JsNumbers.dec(subtotal), null,
                                    partnerId, null, null, null, null));
                }
                if (tax.signum() > 0) {
                    if (src.get("taxAccountId") == null && src.get("taxId") == null) {
                        throw ApiException.badRequest("Original tax posting account is missing");
                    }
                    Map<String, BigDecimal> split = src.get("taxId") == null
                            ? Map.of((String) src.get("taxAccountId"), tax) : taxSplit((String) src.get("taxId"), tax);
                    split.forEach((acc, amt) -> journal.add(new PostingRequest.Line(acc, JsNumbers.dec(amt), null, null,
                            null, null, null, null)));
                }
                refundItems.add(Obj.of("lineId", src.get("id"), "quantity", JsNumbers.dec(quantity),
                        "subtotal", JsNumbers.dec(subtotal), "taxAmount", JsNumbers.dec(tax)));
            }
            // R-series: a refund pays whole currency units (UGX 0 decimals). The difference to the line shares goes to
            // the rounding account; the last refund of an invoice takes exactly what is left of it.
            BigDecimal leftOnInvoice = SqlRows.dec(inv, "totalAmount").subtract(SqlRows.dec(inv, "amountRefunded"));
            BigDecimal roundedTotal = rounding == null ? total
                    : total.setScale(builder.moneyScale(), RoundingMode.HALF_UP);
            BigDecimal unit = BigDecimal.ONE.movePointLeft(builder.moneyScale());
            // What the refunds before this one were rounded by: with everything back, this one takes it back again.
            BigDecimal roundedBefore = SqlRows.dec(inv, "amountRefunded");
            for (BigDecimal[] done : refundedValue.values()) {
                roundedBefore = roundedBefore.subtract(done[0]).subtract(done[1]);
            }
            // With goods still out, their value can be more than is left of the bill by what it and those refunds were
            // rounded by, when what stays out is worth less than that (a bag of 10 on a bill rounded down by 35): the
            // refund then takes all that is left.
            BigDecimal byRounding = everythingBack ? roundedBefore
                    : roundedBefore.subtract(roundingOut(invItems, requested)).max(BigDecimal.ZERO);
            BigDecimal over = total.subtract(leftOnInvoice).subtract(byRounding);
            if (rounding != null && (everythingBack ? over.abs().compareTo(unit) < 0
                    : roundedTotal.compareTo(leftOnInvoice) > 0 && over.compareTo(unit) < 0)) {
                roundedTotal = leftOnInvoice;
            }
            BigDecimal residual = SqlRows.dec(inv, "amountResidual");
            List<Map<String, Object>> allocs = SqlRows.list(jdbc.sql("SELECT a.id, a.\"paymentId\", a.amount, a.\"refundedAmount\","
                    + " p.\"paymentMethod\", p.\"accountId\", p.\"paymentNumber\", p.\"tenderCurrencyId\""
                    + " FROM \"PaymentAllocation\" a JOIN \"Payment\" p"
                    + " ON p.id = a.\"paymentId\" WHERE a.\"invoiceId\" = ? AND a.\"organizationId\" = ?"
                    + " AND p.direction::text = 'inbound' AND p.status::text <> 'cancelled' ORDER BY p.\"createdAt\","
                    + " length(p.\"paymentNumber\"), p.\"paymentNumber\"").params(invoiceId, orgId));
            RefundPayout plan = RefundPayout.of(allocs, roundedTotal.subtract(residual.min(roundedTotal)),
                    builder.moneyScale());
            if (rounding != null && !everythingBack && !toStoreCredit) {
                // What goes back in cash is rounded like what came in: only the cash, and never up to all that is left
                // of the bill while goods of it are still out. A share that goes back in the notes it came in is not:
                // of that, what no note covers is rounded when it is paid out (TillTenderService.refund).
                RefundPayout inCash = plan.withCash(rounding::cash, "base_original".equals(payoutPolicy));
                BigDecimal withCash = roundedTotal.subtract(plan.total()).add(inCash.total());
                if (withCash.compareTo(leftOnInvoice) < 0) {
                    plan = inCash;
                    roundedTotal = withCash;
                }
            }
            BigDecimal roundingDiff = roundedTotal.subtract(total);
            if (roundingDiff.signum() != 0) {
                String roundingAccount = rounding.account();
                journal.add(roundingDiff.signum() > 0
                        ? new PostingRequest.Line(roundingAccount, JsNumbers.dec(roundingDiff), null, partnerId,
                                "Rounding", null, null, null)
                        : new PostingRequest.Line(roundingAccount, null, JsNumbers.dec(roundingDiff.negate()), partnerId,
                                "Rounding", null, null, null));
                total = roundedTotal;
            }
            if (total.signum() <= 0 || SqlRows.dec(inv, "amountRefunded").add(total)
                    .compareTo(SqlRows.dec(inv, "totalAmount").add(new BigDecimal("0.000001"))) > 0) {
                throw ApiException.badRequest("Refund exceeds remaining invoice value");
            }
            Map<String, Object> refund = db.insert(PosRefund.class, Obj.of("cashSessionId", cashSessionId,
                    "organizationId", orgId, "invoiceId", invoiceId, "amount", total, "reason", reason.trim(),
                    "stockDisposition", stockDisposition, "items", PosDb.json(refundItems), "payments", PosDb.json(List.of()),
                    "approvedById", overrideById, "createdBy", user()));
            String refundId = (String) refund.get("id");
            journal.add(new PostingRequest.Line((String) inv.get("receivableAccountId"), null, JsNumbers.dec(total), partnerId,
                    null, null, null, null));
            // Post-parity: the refund reverses revenue, tax and AR in the sale's currency at the sale's rate, as the
            // sale journal posted them (Nest booked it with no currency, i.e. nominal = base, on every receipt).
            Map<String, Object> entry = posting.post(new PostingRequest("SALES", Instant.now(),
                    "Refund " + inv.get("invoiceNumber") + ": " + reason, (String) inv.get("currencyId"),
                    PosSql.js(inv.get("exchangeRate")), "pos_refund", refundId, null,
                    "pos_refund:" + refundId, (String) inv.get("branchId"), null, null, journal));
            BigDecimal arReduction = residual.compareTo(total) < 0 ? residual : total;
            BigDecimal payout = total.subtract(arReduction);
            for (String pid : new TreeSet<>(allocs.stream().map(a -> (String) a.get("paymentId")).toList())) {
                jdbc.sql("SELECT id FROM \"Payment\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(pid, orgId)
                        .query().listOfRows();
            }
            if (payout.compareTo(plan.total()) != 0) {
                throw ApiException.badRequest("Collected payment allocations do not cover this refund");
            }
            List<Map<String, Object>> paymentLinks = new ArrayList<>();
            List<com.inventoryerp.accounting.application.TillTenderService.Leg> payoutLegs = new ArrayList<>();
            boolean tillPayout = false;
            BigDecimal payoutBase = BigDecimal.ZERO;
            BigDecimal payoutTotal = payout;
            if (toStoreCredit && payout.signum() > 0) {
                // R-series (exchange flow): the money stays with the business as the customer's store credit.
                Map<String, Object> credited = loyalty.creditFromRefund(partnerId, payout,
                        (String) inv.get("receivableAccountId"), refundId, (String) inv.get("invoiceNumber"));
                paymentLinks.add(Obj.of("method", "store_credit", "amount", JsNumbers.dec(payout),
                        "storeCreditBalance", credited.get("balance")));
                payout = BigDecimal.ZERO;
            }
            // R-series (audit P1-12): cash goes back from the caller's own shift unless the drawer is shared or the
            // caller may take cash out of any drawer (a manager); an offline refund already happened at that till.
            boolean otherDrawerOk = com.inventoryerp.kernel.common.OfflineReplay.active()
                    || (posSettings != null && posSettings.sharedDrawer())
                    || com.inventoryerp.kernel.tenancy.TenantContext.has(Permissions.CASH_SESSION__CASH_OUT);
            com.inventoryerp.accounting.application.TillTenderService.OwnCash ownCash = till == null ? null
                    : till.ownCash(invoiceId, plan.byPayment());
            for (RefundPayout.Share s : payout.signum() > 0 ? plan.ownFirst() : List.<RefundPayout.Share>of()) {
                Map<String, Object> a = s.allocation();
                BigDecimal share = s.amount();
                String method = (String) a.get("paymentMethod");
                if ("cash".equals(method) && cashSessionId == null) {
                    throw ApiException.badRequest("Select the current open register for the cash refund");
                }
                PaymentService.PaymentInput back = new PaymentService.PaymentInput(partnerId,
                        JsonConfig.toJsIso(Instant.now()), share, method,
                        "cash".equals(method) ? null : (String) a.get("accountId"),
                        "Refund " + refundId + " of " + a.get("paymentNumber"), null, null, cashSessionId, null, null,
                        (String) a.get("paymentId"));
                // ADR-S106 rule 8: a share of a payment taken in another currency follows that payment
                com.inventoryerp.accounting.application.TillTenderService.Side side = till == null ? null
                        : till.refund((String) a.get("paymentId"), share, payoutPolicy, cashSessionId, cashSteps(),
                                ownCash, true);
                Map<String, Object> returned = side == null ? payments.createCustomerRefund(back, true, otherDrawerOk)
                        : payments.createTillRefund(back, side, otherDrawerOk);
                if (side != null) {
                    tillPayout = true;
                    payoutLegs.addAll(side.legs());
                    ownCash = ownCash.plus(side.baseLegTotal().subtract(side.rounding()), side.baseLegTotal());
                    for (com.inventoryerp.accounting.application.TillTenderService.Leg l : side.legs()) {
                        ownCash = s.cash() && l.foreign() ? ownCash.inNotes(l.value()) : ownCash;
                    }
                } else {
                    payoutBase = payoutBase.add(share);
                    if (s.cash() && ownCash != null) {
                        ownCash = ownCash.plus(share, share);
                    }
                }
                if (PosGiftCardService.METHOD.equals(method)) {
                    giftCards.refund((String) a.get("paymentId"), share, (String) returned.get("id"));
                }
                jdbc.sql("UPDATE \"Payment\" SET \"refundedAmount\" = \"refundedAmount\" + ?, \"updatedAt\" = " + NOW
                        + " WHERE id = ?").params(share, a.get("paymentId")).update();
                jdbc.sql("UPDATE \"PaymentAllocation\" SET \"refundedAmount\" = \"refundedAmount\" + ? WHERE id = ?")
                        .params(share, a.get("id")).update();
                paymentLinks.add(Obj.of("originalPaymentId", a.get("paymentId"), "paymentId", returned.get("id"),
                        "amount", JsNumbers.dec(share), "accountId", returned.get("accountId")));
            }
            if ("restock".equals(stockDisposition)) {
                // T-1: an order-timed job may not carry the invoice yet; it is found by the order.
                long jobs = jdbc.sql("SELECT count(*) FROM \"StockPostingJob\" WHERE (\"invoiceId\" = ? OR (\"orderId\" = ?"
                        + " AND \"invoiceId\" IS NULL)) AND \"organizationId\" = ? AND status NOT IN ('done', 'abandoned')")
                        .params(invoiceId,
                                inv.get("orderId") == null ? "" : inv.get("orderId"), orgId).query(Long.class).single();
                if (jobs > 0) {
                    throw ApiException.badRequest("Resolve pending stock posting before restocking this return");
                }
                for (Object[] s : selections) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> src = (Map<String, Object>) s[0];
                    if (PosServiceCharge.LINE_KIND.equals(src.get("lineKind"))
                            || PosRounding.LINE_KIND.equals(src.get("lineKind"))) {
                        continue; // ADR-S099 / R-series: a service charge or rounding line has no goods to return
                    }
                    restockLine(inv, invItems, src, (BigDecimal) s[1], refundId);
                }
            }
            for (Object[] s : selections) {
                @SuppressWarnings("unchecked")
                Map<String, Object> src = (Map<String, Object>) s[0];
                jdbc.sql("UPDATE \"InvoiceItem\" SET \"refundedQty\" = \"refundedQty\" + ? WHERE id = ?")
                        .params(s[1], src.get("id")).update();
            }
            BigDecimal refunded = SqlRows.dec(inv, "amountRefunded").add(total);
            boolean fully = refunded.compareTo(SqlRows.dec(inv, "totalAmount").subtract(new BigDecimal("0.000001"))) >= 0;
            Map<String, Object> data = Obj.of("amountRefunded", refunded, "amountResidual", residual.subtract(arReduction),
                    "refundedBy", user(), "version", PosDb.raw("version + 1"));
            if (fully) {
                data.put("status", "refunded");
                data.put("settlementStatus", "settled");
            } else if ("credit".equals(inv.get("paymentMode")) && residual.signum() > 0
                    && residual.compareTo(arReduction) <= 0) {
                data.put("settlementStatus", "settled"); // paid in part, the rest brought back: nothing is owed any more
            }
            db.update(Invoice.class, data, "id = ?", invoiceId);
            if (loyalty != null && partnerId != null && SqlRows.dec(inv, "totalAmount").signum() > 0) {
                // R-series (audit P1-5): the refund takes back the points its sale earned, in proportion.
                loyalty.reverseForRefund(partnerId, invoiceId, Money.div(total, SqlRows.dec(inv, "totalAmount")), fully);
            }
            db.update(PosRefund.class, Obj.of("payments", PosDb.json(paymentLinks), "journalEntryId", entry.get("id")),
                    "id = ?", refundId);
            audit.recordInTx(AuditInput.of("Invoice", invoiceId, "update", null, Obj.of("refundId", refundId,
                    "amount", JsNumbers.dec(total), "reason", reason, "stockDisposition", stockDisposition,
                    "payments", paymentLinks, "approvedById", overrideById)));
            fiscalCreditNote(invoiceId, refundId, total, refundTax[0], reason);
            Map<String, Object> closed = fully ? closeOrderForInvoice(invoiceId) : null;
            if (fully && reason.startsWith(VOID)) {
                stopKitchen((String) inv.get("orderId"));
            }
            Map<String, Object> outcome = Obj.of("invoiceId", invoiceId, "refundId", refundId,
                    "status", fully ? "refunded" : "partially_refunded", "amount", JsNumbers.dec(total),
                    "amountReturned", JsNumbers.dec(payoutTotal), "payments", paymentLinks, "closed", closed);
            if (tillPayout) {
                // ADR-S106 (additive): what to hand back per currency, when any of it is not the company's currency or
                // is not the amount refunded to the shilling
                outcome.put("refundPolicy", payoutPolicy);
                outcome.put("payoutLines", payoutLines(payoutLegs, payoutBase));
            }
            // Wave D (D5, owner decision S3): a bill refunded in full gives its tip back too (additive `tips`, only
            // when the bill had one); a partial refund leaves the tip to the manual reversal
            Map<String, Object> tipsBack = fully && tips != null ? tips.reverseForRefund(invoiceId, reason) : null;
            if (tipsBack != null) {
                outcome.put("tips", tipsBack);
            }
            BusinessOutcome.record(jdbc, outcome, true);
            return outcome;
        });
    }

    /** A voided sale is not cooked: its tickets leave the kitchen screen, unless another bill of the order stands. */
    private void stopKitchen(String orderId) {
        if (kitchen == null || orderId == null) {
            return;
        }
        long standing = jdbc.sql("SELECT count(*) FROM \"Invoice\" WHERE \"orderId\" = ? AND \"organizationId\" = ?"
                + " AND status::text NOT IN ('refunded', 'cancelled')").params(orderId, org()).query(Long.class)
                .single();
        if (standing == 0) {
            kitchen.cancelTicketsForOrder(orderId, "Sale voided");
        }
    }

    /** ADR-S106: a refund's pay-out added up per currency (the company's own currency last). */
    private List<Map<String, Object>> payoutLines(
            List<com.inventoryerp.accounting.application.TillTenderService.Leg> legs, BigDecimal otherShares) {
        Map<String, BigDecimal[]> foreign = new LinkedHashMap<>();
        BigDecimal own = otherShares;
        String ownCurrency = posting.baseCurrency();
        for (com.inventoryerp.accounting.application.TillTenderService.Leg l : legs) {
            if (l.foreign()) {
                BigDecimal[] sum = foreign.computeIfAbsent(l.currency(), k -> new BigDecimal[] {BigDecimal.ZERO,
                        BigDecimal.ZERO});
                sum[0] = sum[0].add(l.amount());
                sum[1] = sum[1].add(l.value());
            } else {
                own = own.add(l.amount());
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        foreign.forEach((currency, sum) -> out.add(Obj.of("currency", currency, "amount", PosSql.js(sum[0]), "value",
                PosSql.js(sum[1]))));
        if (own.signum() > 0) {
            out.add(Obj.of("currency", ownCurrency, "amount", PosSql.js(own), "value", PosSql.js(own)));
        }
        return out;
    }

    /** What is left of a line's value, never past nothing. A bill that was rounded down has a line below zero. */
    private static BigDecimal restOf(BigDecimal value, BigDecimal done) {
        BigDecimal rest = value.subtract(done);
        return value.signum() < 0 ? rest.min(BigDecimal.ZERO) : rest.max(BigDecimal.ZERO);
    }

    /**
     * Whether this refund takes back all that is left of the bill, the lines {@code but} aside. An item that was free
     * holds nothing back: with everything that was paid for returned, the bill is refunded in full.
     */
    private static boolean allBack(List<Map<String, Object>> invItems, List<Map<String, Object>> requested,
            java.util.function.Predicate<Map<String, Object>> but) {
        Map<String, BigDecimal> asked = new HashMap<>();
        requested.forEach(r -> asked.merge(String.valueOf(r.get("lineId")), dec(r.get("quantity")), BigDecimal::add));
        return invItems.stream().filter(it -> !but.test(it) && (SqlRows.dec(it, "subtotal").signum() != 0
                        || SqlRows.dec(it, "taxAmount").signum() != 0))
                .allMatch(it -> SqlRows.dec(it, "refundedQty").add(asked.getOrDefault((String) it.get("id"),
                        BigDecimal.ZERO)).compareTo(SqlRows.dec(it, "quantity")) >= 0);
    }

    /**
     * R-series: the rounding of a bill goes back with the last of its goods. It is no item a cashier counts, so a refund
     * that names every item and not the rounding is one of the whole bill: a bill rounded down was refused ("Refund
     * exceeds remaining invoice value"), and one rounded up stayed open for the difference.
     */
    private static void addRoundingLine(List<Map<String, Object>> invItems, List<Map<String, Object>> requested) {
        Map<String, Object> line = invItems.stream().filter(it -> PosRounding.LINE_KIND.equals(it.get("lineKind")))
                .findFirst().orElse(null);
        if (line == null || requested.stream().anyMatch(r -> line.get("id").equals(r.get("lineId")))) {
            return;
        }
        BigDecimal left = SqlRows.dec(line, "quantity").subtract(SqlRows.dec(line, "refundedQty"));
        if (left.signum() > 0 && allBack(invItems, requested, it -> it.get("lineKind") != null)) {
            requested.add(Obj.of("lineId", line.get("id"), "quantity", left));
        }
    }

    /** What the bill was rounded by, unless this refund or one before it takes it back. */
    private static BigDecimal roundingOut(List<Map<String, Object>> invItems, List<Map<String, Object>> requested) {
        return invItems.stream().filter(it -> PosRounding.LINE_KIND.equals(it.get("lineKind"))
                        && SqlRows.dec(it, "refundedQty").signum() == 0
                        && requested.stream().noneMatch(r -> it.get("id").equals(r.get("lineId"))))
                .map(it -> SqlRows.dec(it, "subtotal")).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * ADR-S099: a partial refund of sold items also refunds the service charge in proportion — the refunded items' net
     * value over the bill's item net value (6 decimals, HALF_UP), and exactly what is left of it once every item is
     * refunded. Added only when the request does not name the service-charge line itself.
     */
    private static void addServiceChargeShare(List<Map<String, Object>> invItems, Map<String, Map<String, Object>> byId,
            List<Map<String, Object>> requested) {
        Map<String, Object> svc = invItems.stream().filter(it -> PosServiceCharge.LINE_KIND.equals(it.get("lineKind")))
                .findFirst().orElse(null);
        if (svc == null || requested.stream().anyMatch(r -> svc.get("id").equals(r.get("lineId")))) {
            return;
        }
        BigDecimal left = SqlRows.dec(svc, "quantity").subtract(SqlRows.dec(svc, "refundedQty"));
        BigDecimal itemsNet = BigDecimal.ZERO;
        for (Map<String, Object> it : invItems) {
            if (it != svc && !PosRounding.LINE_KIND.equals(it.get("lineKind"))) {
                itemsNet = itemsNet.add(SqlRows.dec(it, "subtotal"));
            }
        }
        if (left.signum() <= 0 || itemsNet.signum() <= 0) {
            return;
        }
        BigDecimal refundedNet = BigDecimal.ZERO;
        for (Map<String, Object> r : requested) {
            Map<String, Object> src = byId.get((String) r.get("lineId"));
            if (src == null || SqlRows.dec(src, "quantity").signum() == 0) {
                return; // refused below with the usual message
            }
            if (!PosRounding.LINE_KIND.equals(src.get("lineKind"))) {
                refundedNet = refundedNet.add(Money.div(SqlRows.dec(src, "subtotal").multiply(dec(r.get("quantity"))),
                        SqlRows.dec(src, "quantity")));
            }
        }
        BigDecimal share = allBack(invItems, requested, it -> it == svc) ? left
                : refundedNet.divide(itemsNet, 6, RoundingMode.HALF_UP).min(left);
        if (share.signum() > 0) {
            requested.add(Obj.of("lineId", svc.get("id"), "quantity", share));
        }
    }

    private void restockLine(Map<String, Object> inv, List<Map<String, Object>> invItems, Map<String, Object> src,
            BigDecimal quantity, String refundId) {
        if (restockLinked(inv, src, quantity, refundId)) {
            return;
        }
        // IIP X-6: the sale's job was abandoned (a supervisor gave up on it): a line it never issued has nothing to
        // bring back. Only linked issue rows (above) are restocked.
        if (jdbc.sql("SELECT count(*) FROM \"StockPostingJob\" WHERE \"organizationId\" = ? AND status = 'abandoned' AND"
                + " (\"invoiceId\" = ? OR (\"orderId\" = ? AND \"invoiceId\" IS NULL))").params(org(), inv.get("id"),
                        orderKey(inv)).query(Long.class).single() > 0) {
            return;
        }
        // A line issued before R4 (its issue rows carry no sourceLineId): the proportional restock it always had.
        String orgId = org();
        List<Map<String, Object>> ingredients = db.list(InvoiceItemRecipeIngredient.class,
                "\"invoiceItemId\" = ? AND \"organizationId\" = ?", src.get("id"), orgId);
        if (!ingredients.isEmpty()) {
            String locId = saleLocation(inv);
            if (locId == null) {
                throw ApiException.badRequest("No active warehouse configured — cannot restock inventory");
            }
            BigDecimal fraction = Money.div(quantity, SqlRows.dec(src, "quantity"));
            for (Map<String, Object> ing : ingredients) {
                BigDecimal baseQty = ing.get("baseQuantity") != null ? SqlRows.dec(ing, "baseQuantity")
                        : SqlRows.dec(ing, "unitCost").signum() > 0
                                ? Money.div(SqlRows.dec(ing, "totalValue"), SqlRows.dec(ing, "unitCost"))
                                : SqlRows.dec(ing, "quantity");
                BigDecimal returnQty = baseQty.multiply(fraction).setScale(6, RoundingMode.HALF_UP);
                // W3 (V863): a recipe ingredient or combo component issued from a variant goes back to that variant
                String ingVariant = ing.get("variantId") != null ? (String) ing.get("variantId")
                        : src.get("menuItemId") == null && ing.get("componentType") == null
                                && java.util.Objects.equals(ing.get("productId"), src.get("productId"))
                                        ? issuedVariant(inv, src.get("productId"), (String) src.get("variantId")) : null;
                // IPR 1d: never more than the sale still has out of the product (earlier voids, refunds, cancels).
                returnQty = Money.min(returnQty, stillOut(inv, (String) ing.get("productId"), ingVariant));
                if (returnQty.signum() <= 0) {
                    continue;
                }
                BigDecimal returnValue = SqlRows.dec(ing, "totalValue").multiply(fraction);
                StockMove mv = StockMove.of((String) ing.get("productId"), locId, PosSql.decOf(returnQty.doubleValue()));
                // A plain product line's snapshot row is the product itself: restock the variant it was sold from.
                mv.variantId = ingVariant;
                mv.unitCost = PosSql.decOf((SqlRows.dec(ing, "totalValue").signum() > 0
                        ? Money.div(returnValue, returnQty) : SqlRows.dec(ing, "unitCost")).doubleValue());
                mv.reference = "Refund " + refundId;
                mv.sourceType = "pos_refund";
                mv.sourceId = refundId;
                stock.receiveReturn(mv);
            }
            return;
        }
        String issuedVariant = issuedVariant(inv, src.get("productId"), (String) src.get("variantId"));
        List<Map<String, Object>> issues = SqlRows.list(jdbc.sql("SELECT \"locationId\", \"quantityChange\", \"unitCost\""
                + " FROM \"InventoryLedger\" WHERE \"organizationId\" = ? AND \"productId\" = ? AND \"variantId\" IS NOT DISTINCT FROM ?"
                + " AND " + SALE_ISSUE + " AND \"quantityChange\" < 0")
                .params(orgId, src.get("productId"), issuedVariant, inv.get("id"), orderKey(inv)));
        Set<Object> locs = new LinkedHashSet<>();
        issues.forEach(i -> locs.add(i.get("locationId")));
        if (locs.isEmpty() && neverIssuesStock(src)) {
            return;
        }
        if (locs.size() != 1) {
            throw ApiException.badRequest(
                    "Original stock issue location is missing or ambiguous; resolve the stock disposition first");
        }
        Map<String, Object> product = db.first(Product.class, "id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL",
                src.get("productId"), orgId);
        if (product == null || Boolean.TRUE.equals(product.get("serialTracking")) || Boolean.TRUE.equals(product.get("batchTracking"))) {
            throw ApiException.badRequest("Tracked returns require an identified stock return; choose no return and record"
                    + " the stock disposition separately");
        }
        BigDecimal issuedQty = BigDecimal.ZERO;
        BigDecimal issuedValue = BigDecimal.ZERO;
        for (Map<String, Object> i : issues) {
            BigDecimal q = SqlRows.dec(i, "quantityChange").abs();
            issuedQty = issuedQty.add(q);
            issuedValue = issuedValue.add(q.multiply(SqlRows.dec(i, "unitCost")));
        }
        BigDecimal unitCost = Money.div(issuedValue, issuedQty);
        BigDecimal soldQty = BigDecimal.ZERO;
        for (Map<String, Object> it : invItems) {
            if (java.util.Objects.equals(it.get("productId"), src.get("productId"))
                    && java.util.Objects.equals(it.get("variantId"), src.get("variantId")) && it.get("menuItemId") == null) {
                soldQty = soldQty.add(SqlRows.dec(it, "quantity"));
            }
        }
        BigDecimal returned = Money.div(issuedQty.multiply(quantity), soldQty).setScale(6, RoundingMode.HALF_UP);
        // IPR 1d: capped by what the sale still has out (net of every earlier void, refund or cancel row), so a void
        // and a refund of the same line never bring back more than was issued.
        returned = Money.min(returned, stillOut(inv, (String) src.get("productId"), issuedVariant));
        if (returned.signum() <= 0) {
            return;
        }
        StockMove mv = StockMove.of((String) src.get("productId"), (String) locs.iterator().next(),
                PosSql.decOf(returned.doubleValue()));
        mv.variantId = issuedVariant;
        mv.unitCost = PosSql.decOf(unitCost.doubleValue());
        mv.reference = "Refund " + refundId;
        mv.sourceType = "pos_refund";
        mv.sourceId = refundId;
        stock.receiveReturn(mv);
    }

    /**
     * IPR 1d (lines issued before R4, restocked proportionally): what a sale still has out of one product and variant —
     * Σ of its issue rows (every sale issue type, keyed by the invoice, the order, or an order / invoice line) net of
     * every row that brought units back: rows linked to those issue rows ({@code reversesLedgerId}: voids, cancels,
     * linked refunds) and unlinked refunds of this invoice, voids of its order lines and cancels of its order. Never
     * below 0.
     */
    private BigDecimal stillOut(Map<String, Object> inv, String productId, String variantId) {
        String orgId = org();
        String orderId = orderKey(inv);
        List<String> keys = new ArrayList<>(List.of((String) inv.get("id")));
        List<String> orderItems = orderId.isEmpty() ? List.of() : jdbc.sql("SELECT id FROM \"OrderItem\" WHERE"
                + " \"orderId\" = ? AND \"organizationId\" = ?").params(orderId, orgId).query(String.class).list();
        if (!orderId.isEmpty()) {
            keys.add(orderId);
        }
        keys.addAll(orderItems);
        keys.addAll(jdbc.sql("SELECT id FROM \"InvoiceItem\" WHERE \"invoiceId\" = ?").param(inv.get("id"))
                .query(String.class).list());
        String[] keyArr = keys.toArray(String[]::new);
        String issues = "SELECT id FROM \"InventoryLedger\" WHERE \"organizationId\" = ? AND \"productId\" = ?"
                + " AND \"variantId\" IS NOT DISTINCT FROM ? AND \"quantityChange\" < 0 AND \"referenceType\" ="
                + " ANY(?::text[]) AND (\"referenceId\" = ANY(?::text[]) OR split_part(\"referenceId\", ':', 1) ="
                + " ANY(?::text[]))";
        BigDecimal issued = jdbc.sql("SELECT COALESCE(SUM(-\"quantityChange\"), 0) FROM \"InventoryLedger\" WHERE id IN ("
                        + issues + ")")
                .params(orgId, productId, variantId, SALE_ISSUE_TYPES, keyArr, keyArr).query(BigDecimal.class).single();
        BigDecimal back = jdbc.sql("SELECT COALESCE(SUM(r.\"quantityChange\"), 0) FROM \"InventoryLedger\" r WHERE"
                        + " r.\"organizationId\" = ? AND r.\"productId\" = ? AND r.\"variantId\" IS NOT DISTINCT FROM ?"
                        + " AND r.\"quantityChange\" > 0 AND (r.\"reversesLedgerId\" IN (" + issues + ")"
                        + " OR (r.\"reversesLedgerId\" IS NULL AND ((r.\"referenceType\" = 'pos_refund' AND"
                        + " r.\"referenceId\" IN (SELECT id FROM \"PosRefund\" WHERE \"invoiceId\" = ?))"
                        + " OR (r.\"referenceType\" = 'pos_order_void' AND r.\"referenceId\" = ANY(?::text[]))"
                        + " OR (r.\"referenceType\" = 'pos_order_cancel' AND r.\"referenceId\" = ?))))")
                .params(orgId, productId, variantId, orgId, productId, variantId, SALE_ISSUE_TYPES, keyArr, keyArr,
                        inv.get("id"), orderItems.toArray(String[]::new), orderId)
                .query(BigDecimal.class).single();
        return issued.subtract(back).max(BigDecimal.ZERO);
    }

    /** Ledger reference types of a POS sale's stock issue rows (product, recipe, combo and extra components). */
    private static final String[] SALE_ISSUE_TYPES = {"pos_invoice", "pos_order", "menu_recipe", "pos_invoice_combo",
            "pos_invoice_extra"};

    /**
     * A line whose sale took nothing out of stock, so its refund has nothing to bring back: a dish without stock
     * tracking or made of ingredients that are not counted (what a recipe did issue was found by its issue rows before
     * this is asked, and the sale's stock posting is finished), a service, a product that is not counted. A counted
     * product without an issue row is another matter: something is missing, and the refund says so.
     */
    private boolean neverIssuesStock(Map<String, Object> src) {
        if (src.get("productId") == null) {
            return src.get("menuItemId") != null;
        }
        Map<String, Object> p = SqlRows.one(jdbc.sql("SELECT \"trackInventory\", \"productType\"::text AS t"
                + " FROM \"Product\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL")
                .params(src.get("productId"), org()));
        return p != null && !(Boolean.TRUE.equals(p.get("trackInventory"))
                && List.of("stockable", "consumable").contains(String.valueOf(p.get("t"))));
    }

    /**
     * IPR SW-1 / X-5: restock a refunded line against the issue rows of that very line (their {@code sourceLineId}: the
     * order line it was sold on, or the invoice item) through {@link StockReversalService#returnFromSource}: each
     * product and component comes back with the lot, serial, location and cost it left with, the new rows name their
     * issue row ({@code reversesLedgerId}), and what earlier returns already brought back (an order-line void, an
     * earlier refund) is not returned again. The share returned is {@code quantity} of the line's not yet refunded
     * quantity (all of what is still returnable for the last part). A plain serial-tracked line is only restocked
     * whole: which units a part refund brings back cannot be told. Returns false when the line has no linked issue
     * row (sold before R4); nothing is posted then.
     */
    private boolean restockLinked(Map<String, Object> inv, Map<String, Object> src, BigDecimal quantity,
            String refundId) {
        String orgId = org();
        List<String> lineIds = new ArrayList<>(List.of((String) src.get("id")));
        if (inv.get("orderId") != null) {
            // Readiness 2026-12-08 (finding 1): the order line this invoice line was billed from, not the order line
            // that happens to carry the same number (after a void that is a neighbour, and its product came back).
            String orderItemId = orderItemOfInvoiceItem((String) inv.get("id"), (String) inv.get("orderId"),
                    (String) src.get("id"));
            if (orderItemId != null) {
                lineIds.add(orderItemId);
            }
        }
        List<String> codes = jdbc.sql("SELECT l.\"ledgerCode\" FROM \"InventoryLedger\" l WHERE l.\"organizationId\" = ?"
                        + " AND l.\"quantityChange\" < 0 AND l.\"sourceLineId\" = ANY(?::text[]) AND l.\"referenceType\" ="
                        + " ANY(?::text[]) GROUP BY l.\"ledgerCode\" ORDER BY min(l.\"createdAt\"), l.\"ledgerCode\"")
                .params(orgId, lineIds.toArray(String[]::new), SALE_ISSUE_TYPES).query(String.class).list();
        if (codes.isEmpty()) {
            return false;
        }
        BigDecimal lineQty = SqlRows.dec(src, "quantity");
        BigDecimal lineLeft = lineQty.subtract(SqlRows.dec(src, "refundedQty"));
        // IPR review (POS refund over-restock): a waste / no_return refund counts in refundedQty but restocked nothing,
        // so its units stay returnable on the issue rows. The last part is "whole" (everything still returnable) only
        // when every earlier refund of the line was a restock; otherwise the share is of the quantity issued for the
        // line (issued × quantity / line quantity), never more than is still returnable.
        BigDecimal notRestocked = jdbc.sql("SELECT COALESCE(SUM((i ->> 'quantity')::numeric), 0) FROM \"PosRefund\" r"
                        + " CROSS JOIN LATERAL jsonb_array_elements(r.items) i WHERE r.\"organizationId\" = ? AND"
                        + " r.\"invoiceId\" = ? AND r.id <> ? AND r.\"stockDisposition\" <> 'restock' AND i ->> 'lineId' = ?")
                .params(orgId, inv.get("id"), refundId, src.get("id")).query(BigDecimal.class).single();
        boolean lastPart = lineLeft.signum() <= 0 || quantity.compareTo(lineLeft) >= 0;
        boolean whole = lastPart && notRestocked.signum() == 0;
        if (!lastPart && src.get("menuItemId") == null && src.get("productId") != null) {
            Map<String, Object> product = db.first(Product.class, "id = ? AND \"organizationId\" = ?", src.get("productId"),
                    orgId);
            if (product != null && Boolean.TRUE.equals(product.get("serialTracking"))) {
                throw ApiException.badRequest("Tracked returns require an identified stock return; choose no return and"
                        + " record the stock disposition separately");
            }
        }
        StockReversalService.IssueSource source = StockReversalService.IssueSource.ledgerCodes(codes);
        Map<String, BigDecimal> issuedBy = new HashMap<>();
        for (Map<String, Object> row : SqlRows.list(jdbc.sql("SELECT \"productId\", COALESCE(\"variantId\", '') AS v,"
                + " SUM(-\"quantityChange\") AS q FROM \"InventoryLedger\" WHERE \"organizationId\" = ? AND"
                + " \"ledgerCode\" = ANY(?::text[]) AND \"quantityChange\" < 0 GROUP BY 1, 2")
                .params(orgId, codes.toArray(String[]::new)))) {
            issuedBy.put(row.get("productId") + "|" + row.get("v"), SqlRows.dec(row, "q"));
        }
        List<StockReversalService.ReturnLine> lines = new ArrayList<>();
        for (StockReversalService.Returnable r : reversals.returnableByProduct(source)) {
            BigDecimal issued = issuedBy.getOrDefault(r.productId() + "|" + (r.variantId() == null ? "" : r.variantId()),
                    r.quantity());
            BigDecimal q = whole || lineQty.signum() <= 0 ? r.quantity()
                    : Money.min(r.quantity(), issued.multiply(quantity).divide(lineQty, 6, RoundingMode.HALF_UP));
            if (q.signum() > 0) {
                lines.add(new StockReversalService.ReturnLine(r.productId(), r.variantId(), q, null, null, null, null,
                        (String) src.get("id")));
            }
        }
        if (!lines.isEmpty()) {
            reversals.returnFromSource(new StockReversalService.ReturnFromSource(source, lines, "pos_refund", refundId,
                    "Refund " + refundId, null, null, null, true, null));
        }
        return true;
    }

    private StockReversalService reversals;

    /** IPR SW-1: the engine's linked return (setter: keeps the constructor as it is). */
    @org.springframework.beans.factory.annotation.Autowired
    void setReversals(StockReversalService reversals) {
        this.reversals = reversals;
    }

    private String saleLocation(Map<String, Object> inv) {
        String orgId = org();
        String preferred = null;
        if (inv.get("cashSessionId") != null) {
            Map<String, Object> s = SqlRows.one(jdbc.sql("SELECT cs.\"registerLocationId\", cr.\"locationId\" FROM \"CashSession\" cs"
                    + " LEFT JOIN \"CashRegister\" cr ON cr.id = cs.\"cashRegisterId\" WHERE cs.id = ? AND cs.\"organizationId\" = ?")
                    .params(inv.get("cashSessionId"), orgId));
            if (s != null) {
                preferred = s.get("registerLocationId") != null ? (String) s.get("registerLocationId")
                        : (String) s.get("locationId");
            }
        }
        return locations.resolve(orgId, preferred);
    }

    // ─── receipts / close ───

    private Map<String, Object> createReceipt(Map<String, Object> invoice, String type, String paymentId) {
        String orgId = org();
        String receiptNumber = sequence.next("receipt", "RCT-", 6);
        Map<String, Object> receipt = db.insert(Receipt.class, Obj.of("organizationId", orgId, "invoiceId", invoice.get("id"),
                "receiptNumber", receiptNumber, "type", type, "paymentId", paymentId, "printedById", user()));
        for (Map<String, Object> it : db.list(InvoiceItem.class, "\"invoiceId\" = ? ORDER BY \"lineNumber\" ASC",
                invoice.get("id"))) {
            db.insert(ReceiptItem.class, Obj.of("organizationId", orgId, "receiptId", receipt.get("id"),
                    "invoiceItemId", it.get("id"), "description", it.get("description"), "quantity", it.get("quantity"),
                    "unitPrice", it.get("unitPrice"), "total", it.get("total"), "lineNumber", it.get("lineNumber")));
        }
        return receipt;
    }

    private void printReceiptSafe(String invoiceId) {
        try {
            receipts.printWithSale(invoiceId, user());
        } catch (RuntimeException e) {
            log.warn("auto-print receipt failed for {}: {}", invoiceId, e.getMessage());
        }
    }

    /** Close the order of an invoice and free its table (caller's transaction). */
    Map<String, Object> closeOrderForInvoice(String invoiceId) {
        String orgId = org();
        Map<String, Object> order = db.first(Order.class, "\"invoiceId\" = ? AND \"organizationId\" = ?", invoiceId, orgId);
        if (order == null) {
            return null;
        }
        if (!"closed".equals(order.get("status"))) {
            workflows.transition("order", (String) order.get("id"), "close", Obj.of("invoiceId", invoiceId), order);
        }
        db.update(Order.class, Obj.of("closedAt", PosDb.raw(NOW)), "id = ?", order.get("id"));
        String tableId = (String) order.get("tableId");
        if (tableId != null) {
            jdbc.sql("UPDATE \"PosTableOrder\" SET \"closedAt\" = " + NOW + ", \"updatedAt\" = " + NOW + " WHERE"
                    + " \"organizationId\" = ? AND \"tableId\" = ? AND \"orderId\" = ? AND \"closedAt\" IS NULL")
                    .params(orgId, tableId, order.get("id")).update();
        }
        TableStatus.recompute(jdbc, orgId, tableId);
        return Obj.of("orderId", order.get("id"), "tableId", tableId);
    }

    /**
     * Credit control under row locks (D3); an unset limit fails closed unless the org allows unlimited credit.
     *
     * @param saleOrderId the order this sale comes from; its amount is {@code amount}, so it is not counted twice
     */
    private void assertCreditAllowed(String partnerId, BigDecimal amount, String branchId, String saleOrderId) {
        String problem = creditProblem(CreditStatus.resolve(jdbc, credit, org(), partnerId, branchId, saleOrderId, true),
                amount);
        if (problem != null) {
            throw ApiException.badRequest(problem);
        }
    }

    /** What {@link #assertCreditAllowed} would refuse, for the review of a sale an offline till already made; or null. */
    private Map<String, Object> offlineCreditProblem(String partnerId, BigDecimal amount, String branchId,
            String saleOrderId) {
        CreditStatus status = CreditStatus.resolve(jdbc, credit, org(), partnerId, branchId, saleOrderId, true);
        String problem = creditProblem(status, amount);
        return problem == null ? null : Obj.of("reason", problem, "limit", PosSql.js(status.creditLimit()), "owed",
                PosSql.js(status.outstanding()), "amount", PosSql.js(amount));
    }

    /** Why {@code amount} more cannot go on the customer's account, or null when it can. */
    private String creditProblem(CreditStatus status, BigDecimal amount) {
        if (status.creditHold()) {
            return "This customer is on credit hold — new credit sales are blocked";
        }
        if (!status.limited()) {
            return CreditStatus.unlimitedAllowed(jdbc, org()) ? null
                    : "This customer has no credit limit set, so they cannot buy on account. Set a credit limit on the"
                            + " customer first.";
        }
        return status.exceededBy(amount) ? "Credit limit exceeded: outstanding " + PosSql.jsString(status.outstanding())
                + " + " + PosSql.jsString(amount) + " > limit " + PosSql.jsString(status.creditLimit()) : null;
    }

    // ─── reservations / fiscal ───

    /** Whether the order's stock was already issued (its stock posting finished). */
    private boolean stockIssued(String orderId, String orgId) {
        return orderId != null && jdbc.sql("SELECT count(*) FROM \"StockPostingJob\" WHERE \"orderId\" = ? AND"
                + " \"organizationId\" = ? AND status = 'done'").params(orderId, orgId).query(Long.class).single() > 0;
    }

    /**
     * The order's lines whose stock has not been issued yet. Under an order-level stock timing the goods of a line may
     * have left before the bill: what is on hand now belongs to other sales, so availability is not asked again for
     * them. A line added after that issue is still checked.
     */
    private List<Map<String, Object>> notIssued(String orderId, String orgId, List<Map<String, Object>> items) {
        Set<String> issued = new java.util.HashSet<>(jdbc.sql("SELECT unnest(\"postedLineKeys\") FROM"
                + " \"StockPostingJob\" WHERE \"orderId\" = ? AND \"organizationId\" = ? AND status = 'done'")
                .params(orderId, orgId).query(String.class).list());
        return items.stream().filter(it -> !issued.contains(String.valueOf(it.get("id")))).toList();
    }

    private void reserveForInvoice(Map<String, Object> invoice, String orderId) {
        String mode = reservations.mode();
        if (mode == null || "none".equals(mode)) {
            return;
        }
        String orgId = org();
        // T-1: stock already issued for this order (posted at confirmation) is not reserved again — such a
        // reservation would never be consumed.
        if (stockIssued(orderId, orgId)) {
            return;
        }
        String warehouse = saleLocation(invoice); // IIP P2-1: at the till, where the sale issues
        if (warehouse == null) {
            return;
        }
        // Post-parity (ADR-S072, review R2): reserve per (product, variant) quant in base units, in BigDecimal.
        Map<List<String>, BigDecimal> byCell = new LinkedHashMap<>();
        for (Map<String, Object> it : db.list(OrderItem.class, "\"orderId\" = ? AND cancelled = false AND \"organizationId\" = ?",
                orderId, orgId)) {
            if (noStockLine(it)) {
                continue;
            }
            BigDecimal lineQty = dec(it.get("quantity"));
            if (it.get("menuItemId") != null) {
                Boolean tracked = jdbc.sql("SELECT \"isInventoryTracked\" FROM \"MenuItem\" WHERE id = ? AND \"organizationId\" = ?"
                        + " AND \"deletedAt\" IS NULL").params(it.get("menuItemId"), orgId).query(Boolean.class).optional().orElse(null);
                if (!Boolean.TRUE.equals(tracked)) {
                    continue;
                }
                List<Map<String, Object>> recipe = SqlRows.list(jdbc.sql("SELECT \"productId\", \"variantId\", quantity,"
                        + " \"uomId\" FROM \"MenuProduct\" WHERE \"menuItemId\" = ? AND \"organizationId\" = ?")
                        .params(it.get("menuItemId"), orgId));
                Set<String> trackedIngredients = trackedProducts(orgId, recipe.stream()
                        .map(r -> (String) r.get("productId")).toList());
                for (Map<String, Object> ing : recipe) {
                    if (!trackedIngredients.contains((String) ing.get("productId"))) {
                        continue; // not stock-tracked: never issued, so never reserved
                    }
                    BigDecimal q = baseQty((String) ing.get("productId"), (String) ing.get("uomId"),
                            Money.qtyMul(ing.get("quantity"), lineQty));
                    if (q != null && q.signum() > 0) {
                        byCell.merge(java.util.Arrays.asList((String) ing.get("productId"), (String) ing.get("variantId")), q,
                                BigDecimal::add);
                    }
                }
            } else if (it.get("productId") != null) {
                Map<String, Object> p = SqlRows.one(jdbc.sql("SELECT \"trackInventory\", \"productType\"::text AS t FROM \"Product\""
                        + " WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(it.get("productId"), orgId));
                if (p != null && Boolean.TRUE.equals(p.get("trackInventory"))
                        && ("stockable".equals(p.get("t")) || "consumable".equals(p.get("t"))) && lineQty.signum() > 0) {
                    String productId = (String) it.get("productId");
                    BigDecimal base = baseQty(productId, salesUnit(productId), lineQty);
                    if (base != null) {
                        byCell.merge(java.util.Arrays.asList(productId, (String) it.get("variantId")), base,
                                BigDecimal::add);
                    }
                }
            }
        }
        // Hardening R5b (P2-1): cells in the engine's lock order (product, variant).
        for (Map.Entry<List<String>, BigDecimal> e : com.inventoryerp.inventory.application.StockMove.inLockOrder(
                List.copyOf(byCell.entrySet()), c -> c.getKey().get(0), c -> c.getKey().get(1))) {
            reservations.reserve(new StockReservationService.Reserve(e.getKey().get(0), e.getKey().get(1), warehouse,
                    e.getValue(), "invoice", (String) invoice.get("id"), "POS bill " + invoice.get("invoiceNumber")));
        }
    }

    /**
     * Review M-9 (ADR-S072): an online sale of a stocked product with variants must name the variant, unless the till's
     * stock location still holds stock without one (from before the product got variants) — the same rule the stock
     * issue applies. An offline sale is never refused here (owner decision 1): its stock line is held at posting.
     */
    private void assertVariantsChosen(List<Map<String, Object>> items, String cashSessionId) {
        String orgId = org();
        String location = null;
        for (Map<String, Object> it : items) {
            if (it.get("productId") == null || it.get("variantId") != null || noStockLine(it)) {
                continue;
            }
            Map<String, Object> p = SqlRows.one(jdbc.sql("SELECT name, \"hasVariants\", \"trackInventory\","
                    + " \"productType\"::text AS t FROM \"Product\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(it.get("productId"), orgId));
            if (p == null || !Boolean.TRUE.equals(p.get("hasVariants")) || !Boolean.TRUE.equals(p.get("trackInventory"))
                    || !("stockable".equals(p.get("t")) || "consumable".equals(p.get("t")))) {
                continue;
            }
            if (location == null) {
                location = locations.resolve(orgId, sessionLocation(cashSessionId));
            }
            long legacy = location == null ? 0 : jdbc.sql("SELECT count(*) FROM \"StockItem\" WHERE \"organizationId\" = ?"
                    + " AND \"productId\" = ? AND \"variantId\" IS NULL AND \"locationId\" = ? AND quantity > 0")
                    .params(orgId, it.get("productId"), location).query(Long.class).single();
            if (legacy == 0) {
                throw ApiException.badRequest("Choose a variant for " + p.get("name"));
            }
        }
    }

    /**
     * A line that never moves stock from a POS bill: a rental agreement line or repair line (their own module moves the
     * goods) and — R1 (P0-1), a permanent rule — any fee or charge line ({@code rentalFeeType} set), whatever product
     * it names: a fee bills money, never goods.
     */
    static boolean noStockLine(Map<String, Object> it) {
        return it.get("rentalAgreementLineId") != null || it.get("repairOrderLineId") != null
                || it.get("rentalFeeType") != null;
    }

    /** The register location of a cash session (its own, else its register's), or null. */
    private String sessionLocation(String cashSessionId) {
        if (cashSessionId == null) {
            return null;
        }
        Map<String, Object> s = SqlRows.one(jdbc.sql("SELECT cs.\"registerLocationId\", cr.\"locationId\" FROM"
                + " \"CashSession\" cs LEFT JOIN \"CashRegister\" cr ON cr.id = cs.\"cashRegisterId\" WHERE cs.id = ?"
                + " AND cs.\"organizationId\" = ?").params(cashSessionId, org()));
        return s == null ? null : s.get("registerLocationId") != null ? (String) s.get("registerLocationId")
                : (String) s.get("locationId");
    }

    /**
     * The ledger rows of a POS sale's stock issue: against its invoice, or (T-1) against its order when the order was
     * posted before it was invoiced. Parameters: invoice id, then {@link #orderKey}.
     */
    private static final String SALE_ISSUE = "((\"referenceType\" = 'pos_invoice' AND \"referenceId\" = ?) OR"
            + " (\"referenceType\" = 'pos_order' AND \"referenceId\" = ?))";

    private static String orderKey(Map<String, Object> inv) {
        return inv.get("orderId") == null ? "" : (String) inv.get("orderId");
    }

    /**
     * Review M-10: the variant a POS invoice actually issued for a product line. A sale made before ADR-S072 (I1a)
     * issued the product without a variant even when the line names one; its refund restocks that stock.
     */
    private String issuedVariant(Map<String, Object> inv, Object productId, String variantId) {
        if (variantId == null) {
            return null;
        }
        String base = "SELECT count(*) FROM \"InventoryLedger\" WHERE \"organizationId\" = ? AND " + SALE_ISSUE
                + " AND \"productId\" = ? AND \"quantityChange\" < 0 AND ";
        long own = jdbc.sql(base + "\"variantId\" = ?").params(org(), inv.get("id"), orderKey(inv), productId, variantId)
                .query(Long.class).single();
        if (own > 0) {
            return variantId;
        }
        long legacy = jdbc.sql(base + "\"variantId\" IS NULL").params(org(), inv.get("id"), orderKey(inv), productId)
                .query(Long.class).single();
        return legacy > 0 ? null : variantId;
    }

    /**
     * Quantity in the product's base (stock) unit: {@code qty × factor(uomId → base)}, unrounded. A unit that does not
     * convert is refused with the conversion's own 400 (never 1:1, review Decision 1).
     */
    private BigDecimal baseQty(String productId, String uomId, BigDecimal qty) {
        if (productId == null || uomId == null) {
            return qty;
        }
        if (com.inventoryerp.kernel.common.OfflineReplay.active()) {
            // Owner decision 1: an offline sale is kept; a unit that does not convert skips the check / reservation
            // (null) and its stock line is held at posting.
            BigDecimal f = uom.tryFactorToBase(productId, uomId);
            return f == null ? null : qty.multiply(f);
        }
        return qty.multiply(uom.factorToBase(productId, uomId));
    }

    /** The product's default sales unit, which a POS product line is billed (and issued) in (ADR-S003). */
    private String salesUnit(String productId) {
        return jdbc.sql("SELECT \"salesUomId\" FROM \"Product\" WHERE id = ? AND \"organizationId\" = ?")
                .params(productId, org()).query(String.class).optional().orElse(null);
    }

    private org.springframework.beans.factory.ObjectProvider<PosFiscalPort> fiscal;

    private PosGiftCardService giftCards;

    @org.springframework.beans.factory.annotation.Autowired
    void setGiftCards(PosGiftCardService giftCards) {
        this.giftCards = giftCards;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setFiscal(org.springframework.beans.factory.ObjectProvider<PosFiscalPort>
            fiscal) {
        this.fiscal = fiscal;
    }

    /**
     * R-series (docs/spec/pos-retail.md "EFRIS", audit P0-7): a POS invoice is queued on the fiscal outbox for the
     * organisation's fiscal provider ({@code SalesSettings.fiscalProvider}; {@code none} = nothing). The fiscal job sends
     * it (EFRIS T109); the FDN, verification code and QR land on the invoice and its receipt. A queueing failure never
     * fails the paid sale: it is logged and audited for follow-up.
     */
    private void fiscalizeInvoice(Map<String, Object> invoice) {
        PosFiscalPort f = fiscal == null ? null : fiscal.getIfAvailable();
        if (f == null) {
            return;
        }
        try {
            f.requestForPosInvoice((String) invoice.get("id"), "issue", fiscalPayload(invoice), null);
        } catch (RuntimeException e) {
            log.warn("[fiscal] invoice {} not queued: {}", invoice.get("invoiceNumber"), e.toString());
            audit.record(AuditInput.of("Invoice", (String) invoice.get("id"), "update", null, Obj.of("kind",
                    "fiscalization_not_queued", "error", e.getMessage(), "invoiceNumber", invoice.get("invoiceNumber"))));
        }
    }

    /** R-series: the invoice's fiscal registration ({@code status, fdn, verificationCode, qrCode}), or null. */
    public Map<String, Object> fiscalView(String invoiceId) {
        PosFiscalPort f = fiscal == null ? null : fiscal.getIfAvailable();
        try {
            return f == null || invoiceId == null ? null : f.posFiscal(invoiceId);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** R-series: a POS refund of a fiscally issued invoice queues a credit note (EFRIS T110). */
    private void fiscalCreditNote(String invoiceId, String refundId, BigDecimal amount, BigDecimal taxAmount,
            String reason) {
        PosFiscalPort f = fiscal == null ? null : fiscal.getIfAvailable();
        if (f == null) {
            return;
        }
        try {
            Map<String, Object> issued = f.posFiscal(invoiceId);
            if (issued == null) {
                return; // never sent to the authority: nothing to credit
            }
            f.requestForPosInvoice(invoiceId, "credit_note", Obj.of("originalInvoiceId", invoiceId, "refundId",
                    refundId, "amount", PosSql.js(amount), "taxAmount", PosSql.js(taxAmount), "reason", reason,
                    "issuedAt", Instant.now().toString()), reason);
        } catch (RuntimeException e) {
            log.warn("[fiscal] credit note for {} not queued: {}", invoiceId, e.toString());
            audit.record(AuditInput.of("Invoice", invoiceId, "update", null, Obj.of("kind",
                    "fiscal_credit_note_not_queued", "refundId", refundId, "error", e.getMessage())));
        }
    }

    /** The provider-neutral fiscal payload of a POS invoice: header, buyer, lines with their tax rate. */
    private Map<String, Object> fiscalPayload(Map<String, Object> invoice) {
        String orgId = org();
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT ii.description, ii.quantity, ii.total, ii.\"taxAmount\","
                + " coalesce(t.rate, 0) AS \"taxRate\", coalesce(p.code, p.sku) AS code FROM \"InvoiceItem\" ii"
                + " LEFT JOIN \"Tax\" t ON t.id = ii.\"taxId\" LEFT JOIN \"Product\" p ON p.id = ii.\"productId\""
                + " WHERE ii.\"invoiceId\" = ? AND ii.\"organizationId\" = ? AND ii.total <> 0 ORDER BY ii.\"lineNumber\"")
                .params(invoice.get("id"), orgId))) {
            lines.add(Obj.of("description", r.get("description"), "code", r.get("code"), "quantity",
                    PosSql.js(r.get("quantity")), "total", PosSql.js(r.get("total")), "taxAmount",
                    PosSql.js(r.get("taxAmount")), "taxRate", PosSql.js(r.get("taxRate"))));
        }
        Map<String, Object> buyer = invoice.get("partnerId") == null ? null : SqlRows.one(jdbc.sql("SELECT name,"
                + " \"taxNumber\" AS tin, phone FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ? AND"
                + " code <> 'WALKIN'").params(invoice.get("partnerId"), orgId));
        String operator = com.inventoryerp.kernel.tenancy.TenantContext.userId() == null ? null : jdbc.sql("SELECT coalesce(nullif(trim(coalesce("
                + "\"firstName\", '') || ' ' || coalesce(\"lastName\", '')), ''), email) FROM \"User\" WHERE id = ?")
                .param(com.inventoryerp.kernel.tenancy.TenantContext.userId()).query(String.class).optional().orElse(null);
        Object issuedAt = invoice.get("createdAt") instanceof Instant i ? i.toString() : Instant.now().toString();
        return Obj.of("invoiceNumber", invoice.get("invoiceNumber"), "issuedAt", issuedAt, "currency",
                invoice.get("currency"), "totalAmount", PosSql.js(invoice.get("totalAmount")), "taxAmount",
                PosSql.js(invoice.get("taxAmount")), "operator", operator, "buyer", buyer == null ? Map.of() : buyer,
                "lines", lines);
    }

    /**
     * R-series (docs/spec/pos-retail.md, audit P0-8): before payment, the serials and lots the till captured are checked
     * where the sale issues (the till's location). {@code retail.serialCapture = required}: a serial-tracked line needs
     * one scanned serial per unit; scanned serials must be in stock there. {@code retail.expiredStock = block}: an
     * expiry-tracked line is refused when the unexpired stock there does not cover it, or its picked lot has expired.
     * Never applied to an offline replay (the sale already happened; the stock job falls back to any unit / lot).
     */
    public void assertTillCapture(List<PosLines.Resolved> lines, String cashSessionId) {
        if (com.inventoryerp.kernel.common.OfflineReplay.active() || lines == null || lines.isEmpty()) {
            return;
        }
        RetailSettings rs = posSettings == null ? RetailSettings.of(null) : posSettings.retail();
        String orgId = org();
        String location = null;
        boolean located = false;
        for (PosLines.Resolved l : lines) {
            if (l.productId() == null || l.menuItemId() != null || l.comboId() != null) {
                continue;
            }
            Map<String, Object> p = SqlRows.one(jdbc.sql("SELECT name, \"serialTracking\", \"batchTracking\","
                    + " \"expiryTracking\", \"trackInventory\" FROM \"Product\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(l.productId(), orgId));
            if (p == null || !Boolean.TRUE.equals(p.get("trackInventory"))) {
                continue;
            }
            if (!located) {
                location = locations.resolve(orgId, sessionLocation(cashSessionId));
                located = true;
            }
            String name = String.valueOf(p.get("name"));
            // POS readiness W2: serials and lots are counted in the base (stock) unit, so a line sold in a larger
            // sales unit is compared in that unit too (it was compared 1:1 before).
            BigDecimal qty = baseQty(l.productId(), salesUnit(l.productId()), BigDecimal.valueOf(l.quantity()));
            List<String> serials = l.extras().serialNumbers() == null ? List.of() : l.extras().serialNumbers();
            if (Boolean.TRUE.equals(p.get("serialTracking")) && !"off".equals(rs.serialCapture())) {
                if ("required".equals(rs.serialCapture()) && qty.compareTo(BigDecimal.valueOf(serials.size())) != 0) {
                    throw ApiException.badRequest("Scan the serial number of each unit of " + name + " ("
                            + PosSql.jsString(PosSql.js(qty)) + " needed, " + serials.size() + " scanned)");
                }
                if (BigDecimal.valueOf(serials.size()).compareTo(qty) > 0) {
                    throw ApiException.badRequest("More serial numbers than units of " + name);
                }
                if (!serials.isEmpty() && location != null) {
                    List<String> found = jdbc.sql("SELECT \"serialNumber\" FROM \"InventorySerial\" WHERE"
                            + " \"organizationId\" = ? AND \"productId\" = ? AND \"variantId\" IS NOT DISTINCT FROM ?"
                            + " AND \"locationId\" = ? AND status = 'in_stock' AND \"serialNumber\" = ANY(?::text[])")
                            .params(orgId, l.productId(), l.variantId(), location, serials.toArray(String[]::new))
                            .query(String.class).list();
                    List<String> missing = serials.stream().filter(sn -> !found.contains(sn)).toList();
                    if (!missing.isEmpty()) {
                        throw ApiException.badRequest("Serial number(s) not in stock at this till: "
                                + String.join(", ", missing));
                    }
                }
            }
            boolean lots = Boolean.TRUE.equals(p.get("batchTracking")) || Boolean.TRUE.equals(p.get("expiryTracking"));
            if (lots && l.extras().lotId() != null) {
                Map<String, Object> lot = SqlRows.one(jdbc.sql("SELECT \"expiryDate\" < company_today() AS expired FROM"
                        + " \"InventoryBatch\" WHERE id = ? AND \"organizationId\" = ? AND \"productId\" = ?")
                        .params(l.extras().lotId(), orgId, l.productId()));
                if (lot == null) {
                    throw ApiException.badRequest("The picked lot does not belong to " + name);
                }
                if ("block".equals(rs.expiredStock()) && Boolean.TRUE.equals(lot.get("expired"))) {
                    throw ApiException.badRequest("The picked lot of " + name + " has expired and cannot be sold");
                }
            }
            if (lots && "block".equals(rs.expiredStock()) && location != null) {
                BigDecimal sellable = jdbc.sql("SELECT coalesce(sum(quantity), 0) FROM \"InventoryBatch\" WHERE"
                        + " \"organizationId\" = ? AND \"productId\" = ? AND \"variantId\" IS NOT DISTINCT FROM ? AND"
                        + " \"locationId\" = ? AND \"isActive\" = true"
                        + " AND quantity > 0 AND (\"expiryDate\" IS NULL OR \"expiryDate\" >= company_today())")
                        .params(orgId, l.productId(), l.variantId(), location).query(BigDecimal.class).single();
                BigDecimal expired = jdbc.sql("SELECT coalesce(sum(quantity), 0) FROM \"InventoryBatch\" WHERE"
                        + " \"organizationId\" = ? AND \"productId\" = ? AND \"variantId\" IS NOT DISTINCT FROM ? AND"
                        + " \"locationId\" = ? AND \"isActive\" = true"
                        + " AND quantity > 0 AND \"expiryDate\" < company_today()")
                        .params(orgId, l.productId(), l.variantId(), location).query(BigDecimal.class).single();
                // only refused when expired stock is what would be sold (no lots at all = not lot-managed here)
                if (expired.signum() > 0 && sellable.compareTo(qty) < 0) {
                    throw ApiException.badRequest("Only " + PosSql.jsString(PosSql.js(sellable)) + " unexpired unit(s) of "
                            + name + " in stock; expired stock cannot be sold");
                }
            }
        }
    }

    /** R-series: who approved the order's manual price changes (V766 {@code OrderItem.priceOverrideBy}). */
    private void stampPriceOverride(String orderId, Object approverId) {
        if (orderId == null || approverId == null) {
            return;
        }
        jdbc.sql("UPDATE \"OrderItem\" SET \"priceOverrideBy\" = ? WHERE \"orderId\" = ? AND \"organizationId\" = ?"
                + " AND \"originalUnitPrice\" IS NOT NULL AND \"priceOverrideBy\" IS NULL")
                .params(approverId.toString(), orderId, org()).update();
    }

    private int localYear(String orgId) {
        try {
            return Instant.now().atZone(OrgDates.orgTimezone(jdbc, orgId)).getYear();
        } catch (RuntimeException e) {
            return BusinessZone.today().getYear();
        }
    }

    // ─── stock posting jobs ───

    /** A claim older than this is presumed abandoned (crashed worker) and may be taken over (as the worker does). */
    static final long STALE_CLAIM_MS = 60_000L;

    /**
     * Process one durable stock-posting job (worker tenant scope), claiming it first. Callers that do not hold a claim
     * (the shift-close drain, the sync close drain, tests) go through here.
     */
    public void processStockPostingJob(String jobId) {
        processStockPostingJob(jobId, null);
    }

    /**
     * Process one job under a claim. {@code claimToken} is the worker's batch claim; null = claim it here.
     * Post-parity (review R3): every runner holds the job's claim ({@code status = processing} + its token) while it
     * works, and the completion / failure writes apply only while that claim is still its own. A job another runner
     * holds (fresh claim), or a done job, is left alone. Nest's shift and sync drains ran pending jobs unclaimed, so a
     * monitor retry or a second drain could run (and re-open) a job already being processed.
     */
    public void processStockPostingJob(String jobId, String claimToken) {
        String orgId = org();
        String token = claimToken != null ? claimToken : claim(jobId, orgId);
        if (token == null) {
            return;
        }
        Map<String, Object> job = db.first(StockPostingJob.class, "id = ? AND \"organizationId\" = ? AND \"claimToken\" = ?",
                jobId, orgId, token);
        if (job == null || "done".equals(job.get("status"))) {
            return;
        }
        Ctx ctx = adoptInvoice(jobId, new Ctx((String) job.get("invoiceId"), (String) job.get("invoiceNumber"),
                (String) job.get("orderId")));
        try {
            // Post-parity (ADR-S072, owner requirement R-B): Nest ran the whole job in one transaction with a
            // savepoint per line, but a line failing inside StockService (its own @Transactional) marked that
            // transaction rollback-only and undid every good line. Each line now commits on its own together with its
            // key on the job (postOnce); this read and the completion below are short transactions of their own.
            Map<String, Object> current = tx.execute(st -> {
                Map<String, Object> locked = SqlRows.one(jdbc.sql("SELECT status, \"claimToken\" FROM \"StockPostingJob\""
                        + " WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(jobId, orgId));
                if (locked == null || "done".equals(locked.get("status")) || !token.equals(locked.get("claimToken"))) {
                    return null; // done, or the claim is gone (an order cancel abandoned the job, a takeover)
                }
                // R4: an order cancelled before this job ran never issues (re-checked under the job lock, which an
                // order cancel takes too).
                if (ctx.invoiceId() == null && ctx.orderId() != null && orderCancelled(ctx.orderId())) {
                    jdbc.sql("UPDATE \"StockPostingJob\" SET status = 'abandoned', \"claimToken\" = NULL,"
                            + " \"claimedAt\" = NULL, \"processedAt\" = " + NOW + ", \"lastError\" = ? WHERE id = ?"
                            + " AND \"organizationId\" = ?").params(OrderStockReversalService.CANCELLED_NOTE
                                    + " before its stock posting ran; nothing was issued", jobId, orgId).update();
                    return null;
                }
                return db.first(StockPostingJob.class, "id = ?", jobId);
            });
            if (current == null) {
                return;
            }
            List<Map<String, Object>> items = ctx.orderId() == null ? List.of() : itemsWithModifiers(ctx.orderId());
            Object snapshotRaw = PosSql.java(current.get("recipeSnapshot") != null ? current.get("recipeSnapshot")
                    : job.get("recipeSnapshot"));
            Map<String, Object> snapshots = snapshotRaw instanceof Map<?, ?> ? PosSql.map(snapshotRaw) : Map.of();
            Ctx dated = tx.execute(st -> datedForStock(ctx)); // the fiscal-period check needs a transaction
            Object[] result = issueStockForItems(jobId, items, dated,
                    new LinkedHashSet<>(PosSql.strings(current.get("postedLineKeys"))), snapshots);
            Integer failures = tx.execute(st -> {
                Map<String, Object> locked = SqlRows.one(jdbc.sql("SELECT status, attempts, \"maxAttempts\","
                        + " \"postedLineKeys\", \"claimToken\" FROM \"StockPostingJob\" WHERE id = ? AND \"organizationId\" = ?"
                        + " FOR UPDATE").params(jobId, orgId));
                if (locked == null || "done".equals(locked.get("status")) || !token.equals(locked.get("claimToken"))) {
                    return null; // done, or the claim went stale and another runner took the job over
                }
                completeJob(jobId, (int) result[0], PosSql.strings(locked.get("postedLineKeys")),
                        PosSql.intOf(locked.get("attempts")), PosSql.intOf(locked.get("maxAttempts")), (String) result[2]);
                return (int) result[0];
            });
            if (failures == null) {
                return;
            }
            if (failures > 0) {
                alertStockPostingFailure(ctx, failures + " line(s) could not be deducted", failures);
            }
            if (ctx.invoiceId() != null && failures == 0) {
                try {
                    reservations.consume("invoice", ctx.invoiceId());
                } catch (RuntimeException e) {
                    log.warn("reservation consume failed for {}: {}", ctx.invoiceNumber(), e.getMessage());
                }
            }
        } catch (RuntimeException e) {
            log.warn("[stock] posting job {} ({}) failed: {}", jobId, ctx.invoiceNumber(), e.toString());
            int attempts = PosSql.intOf(job.get("attempts")) + 1;
            String raw = e.getMessage() == null ? e.toString() : e.getMessage();
            String msg = raw.length() > 500 ? raw.substring(0, 500) : raw;
            if (attempts >= PosSql.intOf(job.get("maxAttempts"))) {
                if (db.updateMany(StockPostingJob.class, Obj.of("status", "failed", "attempts", attempts, "lastError", msg,
                        "claimToken", null, "claimedAt", null, "processedAt", PosDb.raw(NOW)), "id = ? AND \"claimToken\" = ?",
                        jobId, token) == 0) {
                    return; // claim lost: the runner that took the job over owns its outcome
                }
                if (ctx.invoiceId() != null) {
                    try {
                        reservations.release("invoice", ctx.invoiceId());
                    } catch (RuntimeException re) {
                        log.warn("reservation release failed for {}: {}", ctx.invoiceNumber(), re.getMessage());
                    }
                }
                recordInventoryException(ctx, "whole_invoice", null, null, "whole-invoice stock deduction", 0, null, msg,
                        stackOf(e), null);
                alertStockPostingFailure(ctx, msg, 0);
            } else {
                long backoff = Math.min(60_000L * attempts, 15 * 60_000L);
                db.updateMany(StockPostingJob.class, Obj.of("status", "pending", "attempts", attempts, "lastError", msg,
                        "claimToken", null, "claimedAt", null, "nextRetryAt", Instant.now().plusMillis(backoff)),
                        "id = ? AND \"claimToken\" = ?", jobId, token);
            }
        }
    }

    /**
     * Claim a job that is not running: pending, failed (a close drain retries it), or held by a stale claim. One
     * atomic update, so of two concurrent runners exactly one gets the token. Null = someone else holds it, or done.
     */
    private String claim(String jobId, String orgId) {
        String token = java.util.UUID.randomUUID().toString();
        int claimed = jdbc.sql("UPDATE \"StockPostingJob\" SET \"claimToken\" = ?, \"claimedAt\" = NOW(), status = 'processing'"
                + " WHERE id = ? AND \"organizationId\" = ? AND (status IN ('pending', 'failed')"
                + " OR (status = 'processing' AND (\"claimedAt\" IS NULL OR \"claimedAt\" < ?)))")
                .params(token, jobId, orgId, java.sql.Timestamp.from(Instant.now().minusMillis(STALE_CLAIM_MS))).update();
        return claimed == 0 ? null : token;
    }

    /**
     * The stock moves of a sale (and their COGS) are dated at the sale — the invoice issue date its revenue is posted
     * on, else the order's creation — not when the queue drains, so COGS lands in the revenue's period. When that date
     * can no longer be posted to (books lock, closed / locked period), they post today, the first permissible open
     * date (as a journal reversal does), and the ledger note says so.
     */
    /**
     * R4: the order is cancelled — not superseded by a split or merge, whose goods are still sold through the orders
     * that took its lines.
     */
    private boolean orderCancelled(String orderId) {
        Map<String, Object> o = SqlRows.one(jdbc.sql("SELECT status::text AS status, \"cancelReason\" FROM \"Order\""
                + " WHERE id = ? AND \"organizationId\" = ?").params(orderId, org()));
        if (o == null || !"cancelled".equals(o.get("status"))) {
            return false;
        }
        String reason = (String) o.get("cancelReason");
        return reason == null || !(reason.startsWith("Merged into ") || reason.startsWith("Split into "));
    }

    /**
     * R4: the order line's quantity now, read under the job lock a void takes too: null when the line was voided. An
     * order posted before it is billed can still change while its job runs.
     */
    private BigDecimal freshQty(Object orderItemId) {
        Map<String, Object> r = SqlRows.one(jdbc.sql("SELECT quantity, cancelled FROM \"OrderItem\" WHERE id = ?"
                + " AND \"organizationId\" = ?").params(orderItemId, org()));
        return r == null || Boolean.TRUE.equals(r.get("cancelled")) ? null : dec(r.get("quantity"));
    }

    /**
     * T-1 (ADR-S072): a job enqueued by an order-level timing ({@code at_confirmation}, {@code at_payment},
     * {@code at_fulfillment_complete}) has no invoice. Once its order has one, the job takes it: its frozen units,
     * till location, ledger reference and reservations. Without one it posts against the order ({@code pos_order}).
     */
    private Ctx adoptInvoice(String jobId, Ctx ctx) {
        if (ctx.invoiceId() != null || ctx.orderId() == null) {
            return ctx;
        }
        Map<String, Object> inv = SqlRows.one(jdbc.sql("SELECT i.id, i.\"invoiceNumber\" FROM \"Order\" o JOIN \"Invoice\" i"
                + " ON i.id = o.\"invoiceId\" WHERE o.id = ? AND o.\"organizationId\" = ?").params(ctx.orderId(), org()));
        if (inv == null) {
            return ctx;
        }
        jdbc.sql("UPDATE \"StockPostingJob\" SET \"invoiceId\" = ?, \"invoiceNumber\" = ?"
                + " WHERE id = ? AND \"organizationId\" = ? AND \"invoiceId\" IS NULL").params(inv.get("id"),
                        inv.get("invoiceNumber"), jobId, org()).update();
        return new Ctx((String) inv.get("id"), (String) inv.get("invoiceNumber"), ctx.orderId());
    }

    private Ctx datedForStock(Ctx ctx) {
        Instant sale = null;
        if (ctx.invoiceId() != null) {
            sale = jdbc.sql("SELECT \"issueDate\" FROM \"Invoice\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(ctx.invoiceId(), org()).query((rs, n) -> utc(rs.getTimestamp(1))).optional().orElse(null);
        }
        if (sale == null && ctx.orderId() != null) {
            sale = jdbc.sql("SELECT \"createdAt\" FROM \"Order\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(ctx.orderId(), org()).query((rs, n) -> utc(rs.getTimestamp(1))).optional().orElse(null);
        }
        if (sale == null) {
            return ctx;
        }
        Instant date = posting.openDateOrToday(sale);
        String note = date.equals(sale) ? null : "Stock and COGS dated " + day(date) + ": the sale date "
                + day(sale) + " is in a closed or locked period";
        if (note != null) {
            log.warn("[stock] {} on {}", note, ctx.invoiceNumber());
        }
        return new Ctx(ctx.invoiceId(), ctx.invoiceNumber(), ctx.orderId(), date, note, sale);
    }

    private static Instant utc(java.sql.Timestamp t) {
        return t == null ? null : t.toLocalDateTime().toInstant(java.time.ZoneOffset.UTC);
    }

    private static String day(Instant i) {
        return BusinessZone.day(i).toString();
    }

    /** Date a drain move at the sale (see {@link #datedForStock}). */
    private static void dated(StockMove mv, Ctx ctx) {
        mv.date = ctx.stockDate();
        // ADR-S088: the goods left at the sale (checkout / device occurredAt), even when the posting date moved.
        mv.effectiveAt = ctx.saleAt();
        if (ctx.stockDateNote() != null) {
            mv.notes = mv.notes == null ? ctx.stockDateNote() : mv.notes + " · " + ctx.stockDateNote();
        }
    }

    private static String stackOf(Throwable e) {
        java.io.StringWriter w = new java.io.StringWriter();
        e.printStackTrace(new java.io.PrintWriter(w));
        String s = w.toString();
        return s.length() > 4000 ? s.substring(0, 4000) : s;
    }

    private void completeJob(String jobId, int failures, List<String> postedLineKeys, int attemptsIn, int maxAttempts,
            String lastError) {
        if (failures == 0) {
            db.update(StockPostingJob.class, Obj.of("status", "done", "processedAt", PosDb.raw(NOW), "claimToken", null,
                    "claimedAt", null, "lastError", null, "postedLineKeys", postedLineKeys), "id = ?", jobId);
            return;
        }
        int attempts = attemptsIn + 1;
        boolean exhausted = attempts >= maxAttempts;
        String err = (failures + " line(s) could not be deducted and need review" + (lastError != null ? ": " + lastError : ""));
        Map<String, Object> data = Obj.of("status", exhausted ? "failed" : "pending", "attempts", attempts,
                "postedLineKeys", postedLineKeys, "lastError", err.length() > 500 ? err.substring(0, 500) : err,
                "claimToken", null, "claimedAt", null,
                "nextRetryAt", Instant.now().plusMillis(Math.min(60_000L * attempts, 15 * 60_000L)));
        if (exhausted) {
            data.put("processedAt", PosDb.raw(NOW));
        }
        db.update(StockPostingJob.class, data, "id = ?", jobId);
    }

    /** {failures, postedLineKeys, lastError}. Throws only on a systemic failure (no warehouse). */
    private Object[] issueStockForItems(String jobId, List<Map<String, Object>> items, Ctx ctx, Set<String> alreadyPosted,
            Map<String, Object> snapshots) {
        String orgId = org();
        String preferred = null;
        if (ctx.invoiceId() == null && ctx.orderId() != null) {
            // T-1: an order posted before it is invoiced issues at its till's location, as its invoice would.
            preferred = sessionLocation(jdbc.sql("SELECT \"cashSessionId\" FROM \"Order\" WHERE id = ? AND"
                    + " \"organizationId\" = ?").params(ctx.orderId(), orgId).query(String.class).optional().orElse(null));
        }
        if (ctx.invoiceId() != null) {
            Map<String, Object> inv = db.first(Invoice.class, "id = ? AND \"organizationId\" = ?", ctx.invoiceId(), orgId);
            if (inv != null) {
                String loc = null;
                if (inv.get("cashSessionId") != null) {
                    Map<String, Object> s = SqlRows.one(jdbc.sql("SELECT cs.\"registerLocationId\", cr.\"locationId\" FROM"
                            + " \"CashSession\" cs LEFT JOIN \"CashRegister\" cr ON cr.id = cs.\"cashRegisterId\""
                            + " WHERE cs.id = ? AND cs.\"organizationId\" = ?").params(inv.get("cashSessionId"), orgId));
                    if (s != null) {
                        loc = s.get("registerLocationId") != null ? (String) s.get("registerLocationId") : (String) s.get("locationId");
                    }
                }
                preferred = loc;
            }
        }
        String warehouse = locations.resolve(orgId, preferred);
        if (warehouse == null) {
            throw new IllegalStateException("No active warehouse configured — cannot deduct stock");
        }
        // Readiness 2026-12-08 (finding 1): the invoice line of each order line, by the order line itself. The two
        // were matched by lineNumber, which differs as soon as a line was voided (the order keeps the gap, the invoice
        // numbers what is left 1..n): a neighbouring line's unit and cost snapshot were used.
        Map<String, Map<String, Object>> invoiceItemOf = ctx.invoiceId() == null ? Map.of()
                : invoiceItemsByOrderItem(ctx.invoiceId(), items);
        String reference = ctx.invoiceNumber();
        String ref = "POS bill " + reference;
        int[] failures = {0};
        String[] lastError = {null};
        Set<String> posted = new LinkedHashSet<>(alreadyPosted);
        for (Map<String, Object> it : items) {
            if (noStockLine(it)) {
                continue;
            }
            Map<String, Object> invoiceItem = invoiceItemOf.get((String) it.get("id"));
            String invoiceItemId = invoiceItem == null ? null : (String) invoiceItem.get("id");
            String lineKey = String.valueOf(it.get("id"));
            // Issue in the unit frozen on the invoice item (ADR-S003), not the product's current sales unit.
            Map<String, Object> unit = invoiceItem != null && (invoiceItem.get("uomFactor") != null
                    || invoiceItem.get("uomId") != null) ? invoiceItem : null;
            Map<String, Object> line = unit == null ? it : new LinkedHashMap<>(it);
            if (unit != null) {
                line.put("uomId", unit.get("uomId"));
                line.put("uomFactor", unit.get("uomFactor"));
            }
            if (!posted.contains(lineKey)) {
                try {
                    postOnce(jobId, lineKey, () -> {
                        BigDecimal qty = freshQty(it.get("id"));
                        if (qty == null || qty.signum() <= 0) {
                            return; // voided since the job read the order
                        }
                        Map<String, Object> now = new LinkedHashMap<>(line);
                        now.put("quantity", qty);
                        issueLine(now, warehouse, ctx, ref, invoiceItemId, PosSql.map(snapshots.get((String) it.get("id"))));
                    });
                    posted.add(lineKey);
                } catch (RuntimeException e) {
                    log.error("[stock] issue failed for \"{}\" on {} (sale kept): {}", it.get("description"), reference,
                            e.getMessage());
                    recordFailure(ctx, failures, lastError, it.get("menuItemId") != null ? "menu_recipe" : "product",
                            (String) it.get("productId"), (String) it.get("menuItemId"), (String) it.get("description"),
                            num(it.get("quantity")), warehouse, e.getMessage() == null ? e.toString() : e.getMessage(),
                            stackOf(e), Obj.of("orderItemId", it.get("id"), "invoiceItemId", invoiceItemId, "reference", reference),
                            lineKey);
                }
            }
            for (Object[] f : moveLineExtras(jobId, it, dec(it.get("quantity")), warehouse, ref, ctx, invoiceItemId,
                    posted, PosSql.map(snapshots.get((String) it.get("id"))))) {
                RuntimeException err = (RuntimeException) f[3];
                recordFailure(ctx, failures, lastError, "line_extras", (String) f[2], (String) it.get("menuItemId"),
                        f[1] + " on " + (it.get("description") != null ? it.get("description")
                                : it.get("productId") != null ? it.get("productId") : it.get("menuItemId")),
                        num(it.get("quantity")), warehouse, err.getMessage() == null ? err.toString() : err.getMessage(),
                        stackOf(err), Obj.of("orderItemId", it.get("id"), "invoiceItemId", invoiceItemId, "reference", reference,
                                "componentId", f[0], "componentType", f[1]), lineKey + ":" + f[0]);
            }
        }
        return new Object[] {failures[0], new ArrayList<>(posted), lastError[0]};
    }

    /**
     * Post one line (or line extra) of job {@code jobId} in its own transaction, together with its {@code key} on the
     * job: a failure rolls back only this unit (owner requirement R-B), and the key — checked under the job row lock —
     * keeps a retry or a concurrent drain from issuing it twice. Returns false when it was already posted.
     */
    private boolean postOnce(String jobId, String key, Runnable body) {
        return Boolean.TRUE.equals(tx.execute(st -> {
            Map<String, Object> job = SqlRows.one(jdbc.sql("SELECT status, ? = ANY(\"postedLineKeys\") AS posted FROM"
                    + " \"StockPostingJob\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(key, jobId, org()));
            // R4: a job no longer running (an order cancel abandoned it while this runner worked) posts nothing more.
            if (job == null || Boolean.TRUE.equals(job.get("posted")) || !"processing".equals(job.get("status"))) {
                return false;
            }
            body.run();
            jdbc.sql("UPDATE \"StockPostingJob\" SET \"postedLineKeys\" = array_append(\"postedLineKeys\", ?) WHERE id = ?"
                    + " AND \"organizationId\" = ?").params(key, jobId, org()).update();
            // Review R4: an earlier attempt of this line left an open exception; the line is now posted, so close it
            // (the row and its history stay; the note says how it was settled). Same transaction as the issue.
            jdbc.sql("UPDATE \"InventoryException\" SET status = 'resolved', \"resolvedAt\" = " + NOW + ","
                    + " \"resolutionNote\" = 'Posted automatically when the stock posting job retried this line'"
                    + " WHERE \"organizationId\" = ? AND status = 'open' AND payload->>'lineKey' = ?"
                    + " AND \"invoiceId\" IS NOT DISTINCT FROM (SELECT \"invoiceId\" FROM \"StockPostingJob\" WHERE id = ?"
                    + " AND \"organizationId\" = ?)").params(org(), key, jobId, org()).update();
            return true;
        }));
    }

    private void recordFailure(Ctx ctx, int[] failures, String[] lastError, String kind, String productId,
            String menuItemId, String description, double quantity, String locationId, String reason, String stack,
            Map<String, Object> payload, String lineKey) {
        failures[0]++;
        lastError[0] = reason != null ? reason : lastError[0];
        long existing = jdbc.sql("SELECT count(*) FROM \"InventoryException\" WHERE \"organizationId\" = ?"
                        + " AND \"invoiceId\" IS NOT DISTINCT FROM ? AND status = 'open' AND kind = ? AND payload->>'lineKey' = ?")
                .params(org(), ctx.invoiceId(), kind, lineKey).query(Long.class).single();
        if (existing > 0) {
            return;
        }
        Map<String, Object> p = new LinkedHashMap<>(payload);
        p.put("lineKey", lineKey);
        try {
            Savepoints.run(jdbc, () -> recordInventoryException(ctx, kind, productId, menuItemId, description, quantity,
                    locationId, reason, stack, p));
        } catch (RuntimeException ignored) {
            // recording drift must not break the job
        }
    }

    private void issueLine(Map<String, Object> it, String warehouse, Ctx ctx, String ref, String invoiceItemId,
            Map<String, Object> snapshot) {
        String orgId = org();
        if (it.get("comboId") != null) {
            List<Object> components = snapshot != null && "combo".equals(snapshot.get("kind"))
                    ? PosSql.list(snapshot.get("components")) : List.of();
            if (components.isEmpty()) {
                throw new IllegalStateException("Combo has no immutable stock-component snapshot");
            }
            for (Object o : StockMove.inLockOrder(components, r -> (String) PosSql.map(r).get("productId"),
                    r -> (String) PosSql.map(r).get("variantId"))) {
                Map<String, Object> c = PosSql.map(o);
                BigDecimal quantity = Money.qtyMul(c.get("quantity"), it.get("quantity"));
                if (quantity.signum() <= 0) {
                    throw new IllegalStateException("Combo component quantities must be greater than zero");
                }
                if (!Boolean.TRUE.equals(c.get("trackInventory"))
                        || !List.of("stockable", "consumable").contains(String.valueOf(c.get("productType")))) {
                    continue;
                }
                StockMove mv = StockMove.of((String) c.get("productId"), warehouse, quantity);
                mv.variantId = (String) c.get("variantId"); // W3 (V863): a component kept per variant
                mv.uomId = (String) c.get("uomId");
                mv.uomFactor = factorOf(c); // U-4: the factor frozen at checkout
                mv.reference = ref;
                mv.sourceType = "pos_invoice_combo";
                mv.sourceId = it.get("id") + ":" + c.get("id");
                mv.sourceLineId = (String) it.get("id"); // R4: the order line it was issued for
                mv.honourSalesReservations = true; // IPR E-1a: refused only as a block-policy sale
                mv.reservationHolderIds = holders(ctx); // K-review (R2): the bill's own reservation
                dated(mv, ctx);
                StockMove.Issued r = stock.issue(mv);
                if (invoiceItemId != null) {
                    snapshotRow(invoiceItemId, ctx, (String) c.get("productId"), r, quantity, BigDecimal.ONE, "combo",
                            (String) c.get("id"), (String) c.get("variantId"));
                }
            }
        } else if (it.get("menuItemId") != null) {
            issueMenuItemRecipe((String) it.get("menuItemId"), it.get("quantity"), warehouse, ctx, ref,
                    (String) it.get("variantId"), invoiceItemId, snapshot, (String) it.get("id"));
        } else if (it.get("productId") != null) {
            Map<String, Object> product = db.first(Product.class, "id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL",
                    it.get("productId"), orgId);
            if (product != null && Boolean.TRUE.equals(product.get("trackInventory"))
                    && List.of("stockable", "consumable").contains(String.valueOf(product.get("productType")))) {
                StockMove mv = StockMove.of((String) it.get("productId"), warehouse, dec(it.get("quantity")));
                // Sell-in-sales-unit, frozen on the invoice item (ADR-S003); pre-V5 items use the live sales unit.
                // Decision 1: a held line (unit without factor, offline sale) is issued in its own unit, converted now —
                // it fails (and is retried, then quarantined) until that unit converts.
                mv.uomId = it.get("uomFactor") != null || it.get("uomId") != null ? (String) it.get("uomId")
                        : (String) product.get("salesUomId");
                mv.uomFactor = it.get("uomFactor") != null ? dec(it.get("uomFactor")) : null;
                // Post-parity (ADR-S072): a product line's variantId is a ProductVariant (ADR-S058); Nest issued the
                // parent product. Menu items never reach this branch, so a MenuItemVariant id is never passed here.
                mv.variantId = (String) it.get("variantId");
                mv.reference = ref;
                // T-1: before the order is invoiced the issue references the order.
                mv.sourceType = ctx.invoiceId() != null ? "pos_invoice" : "pos_order";
                mv.sourceId = ctx.invoiceId() != null ? ctx.invoiceId() : ctx.orderId();
                mv.sourceLineId = (String) it.get("id"); // R4: the order line it was issued for
                mv.honourSalesReservations = true; // IPR E-1a: refused only as a block-policy sale
                mv.reservationHolderIds = holders(ctx); // K-review (R2): the bill's own reservation
                // R-series (V766): the units scanned and the lot picked at the till. The serials are the units sold
                // (checked before payment); the lot is drawn first, then FEFO covers any rest.
                List<String> serials = PosSql.strings(it.get("serialNumbers"));
                if (!serials.isEmpty() && Boolean.TRUE.equals(product.get("serialTracking"))) {
                    mv.serialNumbers = serials;
                }
                if (it.get("lotId") != null) {
                    mv.pinnedBatchIds = List.of((String) it.get("lotId"));
                    mv.pinFallback = true;
                }
                dated(mv, ctx);
                StockMove.Issued r = stock.issue(mv);
                if (invoiceItemId != null) {
                    snapshotRow(invoiceItemId, ctx, (String) it.get("productId"), r, dec(it.get("quantity")), BigDecimal.ONE,
                            null, null);
                }
            }
        }
    }

    /**
     * K-review (R2): the holder ids of a sale drain, the bill's own {@code invoice} reservation (consumed once the
     * posting job is done), so the drain never flags its own reservation as overdrawn.
     */
    private static List<String> holders(Ctx ctx) {
        return ctx.invoiceId() == null ? null : List.of(ctx.invoiceId());
    }

    /** The snapshot's frozen factor of a unit-bearing component (null for its unit, or for older snapshots). */
    private static BigDecimal factorOf(Map<String, Object> component) {
        return component.get("uomId") == null || component.get("uomFactor") == null ? null
                : Money.dec(component.get("uomFactor"));
    }

    private void snapshotRow(String invoiceItemId, Ctx ctx, String productId, StockMove.Issued r, BigDecimal fallbackQty,
            BigDecimal multiplier, String componentType, String componentId) {
        snapshotRow(invoiceItemId, ctx, productId, r, fallbackQty, multiplier, componentType, componentId, null);
    }

    /** {@code variantId} (W3, V863): the variant a recipe ingredient or combo component was issued from. */
    private void snapshotRow(String invoiceItemId, Ctx ctx, String productId, StockMove.Issued r, BigDecimal fallbackQty,
            BigDecimal multiplier, String componentType, String componentId, String variantId) {
        db.insert(InvoiceItemRecipeIngredient.class, Obj.of("organizationId", org(), "invoiceItemId", invoiceItemId,
                "invoiceId", ctx.invoiceId(), "productId", productId, "variantId", variantId,
                "quantity", r != null && r.baseQuantity() != null ? r.baseQuantity() : fallbackQty,
                "baseQuantity", r == null ? null : r.baseQuantity(), "baseUomId", r == null ? null : r.baseUomId(),
                "unitCost", r == null || r.unitCost() == null ? BigDecimal.ZERO : r.unitCost(),
                "totalValue", r == null || r.totalValue() == null ? BigDecimal.ZERO : r.totalValue(),
                "variantMultiplier", multiplier, "componentType", componentType, "componentId", componentId));
    }

    /** All ingredients or none; any failure throws (caller's savepoint rolls back). */
    private void issueMenuItemRecipe(String menuItemId, Object lineQty, String warehouse, Ctx ctx, String ref,
            String variantId, String invoiceItemId, Map<String, Object> snapshot, String orderItemId) {
        String orgId = org();
        Map<String, Object> menuItem = SqlRows.one(jdbc.sql("SELECT \"isInventoryTracked\", name FROM \"MenuItem\" WHERE id = ?"
                + " AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(menuItemId, orgId));
        boolean isSnap = snapshot != null && "menu".equals(snapshot.get("kind"));
        boolean tracked = isSnap ? Boolean.TRUE.equals(snapshot.get("tracked"))
                : menuItem != null && Boolean.TRUE.equals(menuItem.get("isInventoryTracked"));
        if (!tracked) {
            return;
        }
        double multiplier = isSnap ? (snapshot.get("multiplier") == null ? 1 : num(snapshot.get("multiplier"))) : 1;
        if (!isSnap && variantId != null) {
            Object m = jdbc.sql("SELECT \"qtyMultiplier\" FROM \"MenuItemVariant\" WHERE id = ? AND \"menuItemId\" = ?"
                    + " AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(variantId, menuItemId, orgId)
                    .query(PosSql.SCALAR).optional().orElse(null);
            double mv = m == null ? 1 : num(m);
            if (Double.isFinite(mv) && mv > 0) {
                multiplier = mv;
            }
        }
        BigDecimal effective = Money.qtyMul(lineQty, multiplier);
        List<Object> recipe = new ArrayList<>();
        if (isSnap) {
            recipe.addAll(PosSql.list(snapshot.get("ingredients")));
        } else {
            recipe.addAll(SqlRows.list(jdbc.sql("SELECT \"productId\", \"variantId\", quantity, \"uomId\" FROM"
                    + " \"MenuProduct\" WHERE \"menuItemId\" = ? AND \"organizationId\" = ?").params(menuItemId, orgId)));
        }
        if (recipe.isEmpty()) {
            log.warn("[stock] menu item {} is inventory-tracked but has no recipe on {} — no COGS relieved (sale kept)",
                    menuItemId, ctx.invoiceNumber());
            throw new IllegalStateException("Menu item is inventory-tracked but has no recipe (BOM); COGS was not relieved."
                    + " Add a recipe or turn off inventory tracking for this item.");
        }
        String name = menuItem == null || menuItem.get("name") == null ? "menu item" : (String) menuItem.get("name");
        // 2026-12-08 (inventory readiness, deviation from Nest): an ingredient whose product is not stock-tracked is
        // not issued, the rule product lines and kitchen waste already follow. Issuing it drove the untracked
        // product's quant negative on every sale (DEMO: five pastry products).
        Set<String> stocked = trackedProducts(orgId, recipe.stream().map(r -> (String) PosSql.map(r).get("productId"))
                .toList());
        // Audit S-2: ingredients in the engine's lock order (one transaction per line issues them all).
        for (Object o : StockMove.inLockOrder(recipe, r -> (String) PosSql.map(r).get("productId"),
                r -> (String) PosSql.map(r).get("variantId"))) {
            Map<String, Object> ing = PosSql.map(o);
            if (!stocked.contains((String) ing.get("productId"))) {
                continue;
            }
            BigDecimal qty = Money.qtyMul(ing.get("quantity"), effective);
            if (qty.signum() <= 0) {
                continue;
            }
            StockMove mv = StockMove.of((String) ing.get("productId"), warehouse, qty);
            mv.variantId = (String) ing.get("variantId"); // W3 (V863): an ingredient kept per variant
            mv.uomId = (String) ing.get("uomId");
            mv.uomFactor = factorOf(ing); // U-4: the factor frozen at checkout
            mv.reference = ref;
            mv.sourceType = "menu_recipe";
            mv.sourceId = ctx.invoiceId() != null ? ctx.invoiceId() : ctx.orderId();
            mv.sourceLineId = orderItemId; // R4: the order line it was issued for
            mv.notes = name + " → " + ref;
            mv.honourSalesReservations = true; // IPR E-1a: refused only as a block-policy sale
            mv.reservationHolderIds = holders(ctx); // K-review (R2): the bill's own reservation
            dated(mv, ctx);
            StockMove.Issued r = stock.issue(mv);
            if (invoiceItemId != null) {
                snapshotRow(invoiceItemId, ctx, (String) ing.get("productId"), r, qty, PosSql.decOf(multiplier), "recipe",
                        null, (String) ing.get("variantId"));
            }
        }
    }

    /** The ids among {@code productIds} whose product is stock-tracked, in one query. */
    private Set<String> trackedProducts(String orgId, java.util.Collection<String> productIds) {
        List<String> ids = productIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(jdbc.sql("SELECT id FROM \"Product\" WHERE id IN (:ids) AND \"organizationId\" = :org"
                + " AND \"trackInventory\" = true").param("ids", ids).param("org", orgId).query(String.class).list());
    }

    /** Paid modifiers + accompaniments; returns {componentId, componentType, productId, error} per failure. */
    private List<Object[]> moveLineExtras(String jobId, Map<String, Object> item, BigDecimal lineQty, String warehouse,
            String reference, Ctx ctx, String invoiceItemId, Set<String> posted, Map<String, Object> snapshot) {
        List<Object[]> failures = new ArrayList<>();
        if (lineQty == null || lineQty.signum() <= 0) {
            return failures;
        }
        if (snapshot != null && snapshot.containsKey("extras")) {
            // U-4: components frozen at checkout (jobs enqueued before Phase I2 read the configuration below).
            for (Object o : PosSql.list(snapshot.get("extras"))) {
                Map<String, Object> e = PosSql.map(o);
                try {
                    moveExtra(jobId, item, (String) e.get("productId"), (String) e.get("componentId"),
                            e.get("quantity") == null ? null : Money.dec(e.get("quantity")), (String) e.get("uomId"),
                            factorOf(e), (String) e.get("componentType"), lineQty, warehouse, reference, ctx,
                            invoiceItemId, posted);
                } catch (RuntimeException ex) {
                    log.error("[stock] {} extra issue failed ({}) on {} (kept): {}", e.get("componentType"),
                            e.get("componentId"), reference, ex.getMessage());
                    failures.add(new Object[] {e.get("componentId"), "accompaniment".equals(e.get("componentType"))
                            ? "accompaniment_option" : "modifier", e.get("productId"), ex});
                }
            }
            return failures;
        }
        for (Object o : PosSql.list(item.get("modifiers"))) {
            Map<String, Object> m = PosSql.map(o);
            String modifierId = (String) m.get("modifierId");
            if (modifierId == null) {
                continue;
            }
            try {
                Map<String, Object> mod = SqlRows.one(jdbc.sql("SELECT \"inventoryItemId\", \"consumptionQty\", \"consumptionUomId\""
                        + " FROM \"Modifier\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL")
                        .params(modifierId, org()));
                if (mod != null && mod.get("inventoryItemId") != null) {
                    moveExtra(jobId, item, (String) mod.get("inventoryItemId"), modifierId,
                            mod.get("consumptionQty") == null ? null : Money.dec(mod.get("consumptionQty")),
                            (String) mod.get("consumptionUomId"), null, "modifier", lineQty, warehouse, reference, ctx,
                            invoiceItemId, posted);
                }
            } catch (RuntimeException e) {
                log.error("[stock] modifier extra issue failed ({}) on {} (kept): {}", modifierId, reference, e.getMessage());
                failures.add(new Object[] {modifierId, "modifier", null, e});
            }
        }
        List<String> accIds = PosSql.strings(item.get("accompanimentOptionIds"));
        if (!accIds.isEmpty()) {
            try {
                List<Object> params = new ArrayList<>(accIds);
                params.add(org());
                for (Map<String, Object> opt : SqlRows.list(jdbc.sql("SELECT id, \"inventoryItemId\", \"consumptionQty\","
                        + " \"consumptionUomId\" FROM \"AccompanimentOption\" WHERE id IN (" + PosSql.marks(accIds.size())
                        + ") AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(params))) {
                    if (opt.get("inventoryItemId") == null) {
                        continue;
                    }
                    try {
                        moveExtra(jobId, item, (String) opt.get("inventoryItemId"), (String) opt.get("id"),
                                opt.get("consumptionQty") == null ? null : Money.dec(opt.get("consumptionQty")),
                                (String) opt.get("consumptionUomId"), null, "accompaniment", lineQty, warehouse, reference,
                                ctx, invoiceItemId, posted);
                    } catch (RuntimeException e) {
                        log.error("[stock] accompaniment extra issue failed on {} (kept): {}", reference, e.getMessage());
                        failures.add(new Object[] {opt.get("id"), "accompaniment_option", opt.get("inventoryItemId"), e});
                    }
                }
            } catch (RuntimeException e) {
                log.error("[stock] accompaniment lookup failed on {} (kept): {}", reference, e.getMessage());
                failures.add(new Object[] {String.join(",", accIds), "accompaniment_option", null, e});
            }
        }
        return failures;
    }

    private void moveExtra(String jobId, Map<String, Object> item, String productId, String componentId,
            BigDecimal consumptionQty, String uomId, BigDecimal uomFactor, String componentType, BigDecimal lineQty,
            String warehouse, String reference, Ctx ctx, String invoiceItemId, Set<String> posted) {
        String componentKey = item.get("id") + ":" + componentId;
        if (posted.contains(componentKey)) {
            return;
        }
        postOnce(jobId, componentKey, () -> {
            BigDecimal nowQty = freshQty(item.get("id")); // R4: the line as it is now (null = voided since)
            if (nowQty == null || nowQty.signum() <= 0) {
                return;
            }
            // Decimal maths (audit U-4: was double); a missing or non-positive consumption counts as 1.
            BigDecimal qty = Money.qtyMul(nowQty, consumptionQty != null && consumptionQty.signum() > 0 ? consumptionQty
                    : BigDecimal.ONE);
            StockMove mv = StockMove.of(productId, warehouse, qty);
            mv.reference = reference;
            mv.uomId = uomId;
            mv.uomFactor = uomId == null ? null : uomFactor;
            mv.sourceType = "pos_invoice_extra";
            mv.sourceId = componentKey;
            mv.sourceLineId = (String) item.get("id"); // R4: the order line it was issued for
            mv.honourSalesReservations = true; // IPR E-1a: refused only as a block-policy sale
            mv.reservationHolderIds = holders(ctx); // K-review (R2): the bill's own reservation
            dated(mv, ctx);
            StockMove.Issued r = stock.issue(mv);
            if (invoiceItemId != null) {
                snapshotRow(invoiceItemId, ctx, productId, r, qty, BigDecimal.ONE, componentType, componentId);
            }
        });
        posted.add(componentKey);
    }

    private void recordInventoryException(Ctx ctx, String kind, String productId, String menuItemId, String description,
            double quantity, String locationId, String reason, String stackTrace, Map<String, Object> payload) {
        try {
            String r = reason == null ? "" : reason;
            db.insert(InventoryException.class, Obj.of("organizationId", org(), "invoiceId", ctx.invoiceId(),
                    "invoiceNumber", ctx.invoiceNumber(), "locationId", locationId, "productId", productId,
                    "menuItemId", menuItemId, "description", description, "quantity", PosSql.decOf(quantity), "kind", kind,
                    "reason", r.length() > 1000 ? r.substring(0, 1000) : r, "stackTrace", stackTrace,
                    "payload", payload == null ? null : PosDb.json(payload), "status", "open"));
        } catch (RuntimeException e) {
            log.error("[stock] failed to record InventoryException for {}: {}", ctx.invoiceNumber(), e.toString());
        }
    }

    /** Queue-health alert (tenant scope set by the caller). */
    public void raiseStockPostingHealthAlert(long failed, long lagging) {
        List<String> parts = new ArrayList<>();
        if (failed > 0) {
            parts.add(failed + " failed job(s)");
        }
        if (lagging > 0) {
            parts.add(lagging + " job(s) unposted for over 15 minutes");
        }
        alertStockPostingFailure(new Ctx(null, null, null), "Stock posting queue unhealthy: " + String.join(" and ", parts),
                (int) (failed + lagging));
    }

    private void alertStockPostingFailure(Ctx ctx, String reason, int lines) {
        String orgId = org();
        try {
            long recent = jdbc.sql("SELECT count(*) FROM \"Notification\" WHERE \"organizationId\" = ? AND category = 'inventory'"
                    + " AND \"createdAt\" >= ? AND title LIKE 'Stock posting%'").params(orgId,
                    SqlRows.ts(Instant.now().minusSeconds(3600))).query(Long.class).single();
            if (recent > 0) {
                return;
            }
            long open = jdbc.sql("SELECT count(*) FROM \"InventoryException\" WHERE \"organizationId\" = ? AND status = 'open'")
                    .param(orgId).query(Long.class).single();
            // IPR T08: one bell per Posting Monitor user (pos:reports); a row without a user reached no inbox.
            notifications.sendToPermission(orgId, Permissions.POS__REPORTS, "inventory",
                    "Stock posting needs review", reason + (ctx.invoiceNumber() != null ? " on " + ctx.invoiceNumber() : "")
                            + ". On-hand is behind actual sales until this is resolved — " + open
                            + " open exception(s) in the Posting Monitor.",
                    Obj.of("kind", "stock_posting_failed", "invoiceId", ctx.invoiceId(), "invoiceNumber", ctx.invoiceNumber(),
                            "orderId", ctx.orderId(), "lines", lines, "openExceptions", open, "href",
                            "/inventory/posting-monitor"),
                    "stock_posting_failed:" + Instant.now().getEpochSecond() / 3600);
        } catch (RuntimeException e) {
            log.error("[stock] failed to raise a posting-failure alert: {}", e.toString());
        }
    }
}
