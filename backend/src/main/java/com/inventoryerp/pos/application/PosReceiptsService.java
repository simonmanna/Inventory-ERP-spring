package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.JsFormat.padStart;
import static com.inventoryerp.pos.application.JsFormat.slice;
import static com.inventoryerp.pos.application.PosSql.num;
import static com.inventoryerp.pos.application.PosSql.org;
import static com.inventoryerp.pos.application.PosSql.user;

import com.inventoryerp.accounting.application.TillCashBook;
import com.inventoryerp.core.domain.Partner;
import com.inventoryerp.core.domain.Product;
import com.inventoryerp.invoicing.domain.Invoice;
import com.inventoryerp.invoicing.domain.InvoiceItem;
import com.inventoryerp.invoicing.domain.InvoiceItemModifier;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.notifications.NotificationsService;
import com.inventoryerp.kernel.settings.SettingsService;
import com.inventoryerp.pos.domain.Order;
import com.inventoryerp.pos.domain.OrderItem;
import com.inventoryerp.pos.domain.OrderItemModifier;
import com.inventoryerp.pos.domain.PosTable;
import com.inventoryerp.shared.web.ApiException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.openpdf.text.Document;
import org.openpdf.text.Font;
import org.openpdf.text.FontFactory;
import org.openpdf.text.Paragraph;
import org.openpdf.text.Rectangle;
import org.openpdf.text.pdf.PdfWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Receipts, bills, KOTs and their printing (port of {@code pos-receipts.service.ts}). Text layouts are reproduced
 * column for column; ESC/POS output is the CP437-safe ASCII text + {@code ESC d n} feed + {@code GS V 0} cut, sent
 * over TCP 9100 or the Windows spooler (RAW). The PDF receipt is rendered with OpenPDF (Nest: pdfkit).
 */
@Service
public class PosReceiptsService {

    private static final Logger log = LoggerFactory.getLogger(PosReceiptsService.class);
    private static final int TICKET_W = 48;
    private static final int PDF_W = 42;
    private static final ReceiptLayout.Columns TICKET_COLUMNS = new ReceiptLayout.Columns(1, 3, 22, 8, 10);
    static final List<String> RECEIPT_PAYMENT_MODES = List.of("cash", "card", "mobile_money", "mixed", "credit");
    static final List<String> RECEIPT_SETTLEMENT_STATUSES = List.of("unsettled", "partially_settled", "settled",
            "written_off");
    private static final Map<String, String> ORDER_TYPE_LABELS = Map.of("dine_in", "Dine In", "takeaway", "Take Away",
            "delivery", "Delivery");

    /** Printer target ({@code kind}: tcp | windows | none). */
    public record Target(String kind, String host, int port, String printerName, String backend) {}

    /** How long sales leave a printer alone that did not answer: each of them waited five seconds for it. */
    private static final Duration LEAVE_ALONE = Duration.ofMinutes(1);
    private final Map<Target, Instant> silentSince = new ConcurrentHashMap<>();

    private final PosDb db;
    private final JdbcClient jdbc;
    private final AuditService audit;
    private final NotificationsService notifications;
    private final SettingsService settings;
    private final PosPrintLifecycleService printLifecycle;
    private final TransactionTemplate tx;
    private final KitchenStationResolver stations;
    private final PosPrintJobService printJobs;

    public PosReceiptsService(PosDb db, AuditService audit, NotificationsService notifications, SettingsService settings,
            PosPrintLifecycleService printLifecycle, PlatformTransactionManager txm, KitchenStationResolver stations,
            PosPrintJobService printJobs) {
        this.stations = stations;
        this.printJobs = printJobs;
        this.db = db;
        this.jdbc = db.jdbc();
        this.audit = audit;
        this.notifications = notifications;
        this.settings = settings;
        this.printLifecycle = printLifecycle;
        this.tx = new TransactionTemplate(txm);
    }

    private PosServiceCharge serviceCharge;

    /** ADR-S099. */
    @org.springframework.beans.factory.annotation.Autowired
    void setServiceCharge(PosServiceCharge serviceCharge) {
        this.serviceCharge = serviceCharge;
    }

    private PosRounding rounding;

    /** R-series: the bill's rounding line (setter: keeps the constructor unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setRounding(PosRounding rounding) {
        this.rounding = rounding;
    }

    public PosPrintLifecycleService lifecycle() {
        return printLifecycle;
    }

    /** ESC/POS printers speak CP437: map common Unicode to ASCII. */
    public static String toPrinterAscii(String s) {
        return s.replaceAll("[—–]", "-").replaceAll("[’‘]", "'").replaceAll("[“”]", "\"").replace("…", "...")
                .replace("×", "x").replaceAll("[^\\x00-\\x7F]", "?");
    }

    /** Invoice.subtotal is after discount: reconstruct the pre-discount subtotal (without charge and rounding rows). */
    private static BigDecimal receiptSubtotal(Map<String, Object> inv) {
        return PosSql.dec(inv.get("subtotal")).add(PosSql.dec(inv.get("discountTotal")))
                .subtract(PosSql.dec(inv.get("rounding"))).subtract(serviceChargeAmount(inv));
    }

    /** ADR-S099: the bill's service charge (net of tax), shown as its own total row; 0 when none. */
    private static BigDecimal serviceChargeAmount(Map<String, Object> inv) {
        Map<String, Object> sc = PosSql.map(inv.get("serviceCharge"));
        return sc == null ? BigDecimal.ZERO : PosSql.dec(sc.get("amount"));
    }

    private static String serviceChargeLabel(Map<String, Object> inv) {
        Map<String, Object> sc = PosSql.map(inv.get("serviceCharge"));
        return (sc == null || sc.get("label") == null ? "Service charge" : sc.get("label").toString()) + ":";
    }

    /**
     * The lines of an invoice that are no goods get rows of their own: the service charge (ADR-S099, {@code
     * inv.serviceCharge}) and the rounding to whole currency units ({@code inv.rounding}).
     */
    private static void separateNonItemLines(Map<String, Object> inv, List<Map<String, Object>> lines) {
        Map<String, Object> service = ReceiptLayout.takeOut(lines, PosServiceCharge.LINE_KIND);
        if (service != null) {
            inv.put("serviceCharge", service);
        }
        Map<String, Object> rounded = ReceiptLayout.takeOut(lines, PosRounding.LINE_KIND);
        if (rounded != null) {
            inv.put("rounding", rounded.get("amount"));
        }
    }

    // ─────────────────────────── resolution ───────────────────────────

    /** Invoice (with items, modifiers, order type, partner, cashier, table) or the open-tab Order fallback. */
    /**
     * ADR-S106: an amount in the company's own currency. The Nest receipt printed {@code UGX} for every company; a
     * receipt that also shows other currencies must name the right one. Unchanged for a company that keeps UGX books.
     */
    private String ugx(Object n) {
        return JsFormat.money(com.inventoryerp.accounting.application.ForeignCash.functional(jdbc, org()), n);
    }

    /**
     * ADR-S106: what a receipt adds for a sale with money in another currency. {@code tenderLines}: one line per tender
     * taken in a till currency (currency, amount, rate, value); {@code changeLines}: the change per currency, when any
     * of it was given in another currency; {@code changeGiven}: what the change was worth, with {@code changeRounding}
     * when its part in the company's currency was rounded (more than was due, or less). The last two also for a bill
     * sold on credit that was closed with cash in whole steps. All absent for every other sale, whose receipt is
     * unchanged.
     */
    private void attachCurrencyLines(Map<String, Object> inv, String invoiceId, String orgId) {
        List<Map<String, Object>> tenders = new ArrayList<>();
        jdbc.sql("SELECT p.\"paymentMethod\"::text AS method, p.\"tenderCurrencyId\", p.\"tenderAmount\","
                        + " p.\"tenderRate\" FROM \"Payment\" p WHERE p.\"organizationId\" = ? AND p.direction ="
                        + " 'inbound' AND p.\"tenderCurrencyId\" IS NOT NULL AND p.status <> 'cancelled' AND EXISTS"
                        + " (SELECT 1 FROM \"PaymentAllocation\" a WHERE a.\"paymentId\" = p.id AND a.\"invoiceId\" = ?)"
                        + " ORDER BY p.\"createdAt\", p.id")
                .params(orgId, invoiceId)
                .query((rs, n) -> tenders.add(Obj.of("method", rs.getString("method"), "currency",
                        rs.getString("tenderCurrencyId"), "amount", PosSql.js(rs.getBigDecimal("tenderAmount")), "rate",
                        PosSql.js(rs.getBigDecimal("tenderRate")), "value", PosSql.js(rs.getBigDecimal("tenderAmount")
                                .multiply(rs.getBigDecimal("tenderRate")).setScale(posScale(), RoundingMode.HALF_UP)))))
                .list();
        List<Map<String, Object>> change = new ArrayList<>();
        BigDecimal[] given = {BigDecimal.ZERO};
        boolean[] foreign = {false};
        jdbc.sql("SELECT \"currencyCode\", sum(amount) AS amount, max(rate) AS rate, sum(\"baseAmount\") AS value,"
                        + " bool_or(\"rateId\" IS NOT NULL) AS foreign FROM \"PosCashOutLine\" WHERE"
                        + " \"organizationId\" = ? AND \"invoiceId\" = ? AND kind = 'change' GROUP BY \"currencyCode\""
                        + " ORDER BY bool_or(\"rateId\" IS NOT NULL) DESC, \"currencyCode\"")
                .params(orgId, invoiceId)
                .query((rs, n) -> {
                    Map<String, Object> line = Obj.of("currency", rs.getString("currencyCode"), "amount",
                            PosSql.js(rs.getBigDecimal("amount")), "value", PosSql.js(rs.getBigDecimal("value")));
                    given[0] = given[0].add(rs.getBigDecimal("value"));
                    if (rs.getBoolean("foreign")) {
                        line.put("rate", PosSql.js(rs.getBigDecimal("rate")));
                        foreign[0] = true;
                    }
                    return change.add(line);
                }).list();
        if (!tenders.isEmpty()) {
            inv.put("tenderLines", tenders);
        }
        if (foreign[0]) {
            inv.put("changeLines", change);
        }
        BigDecimal rounded = jdbc.sql("SELECT coalesce(sum(l.debit - l.credit), 0) FROM \"Payment\" p JOIN"
                        + " \"JournalLine\" l ON l.\"journalEntryId\" = p.\"journalEntryId\" WHERE p.\"organizationId\""
                        + " = ? AND p.direction = 'inbound' AND p.status <> 'cancelled' AND l.description = ? AND"
                        + " EXISTS (SELECT 1 FROM \"PaymentAllocation\" a WHERE a.\"paymentId\" = p.id AND"
                        + " a.\"invoiceId\" = ?)")
                .params(orgId, com.inventoryerp.accounting.application.TillTenderService.ROUNDING_LINE, invoiceId)
                .query(BigDecimal.class).single();
        if (!change.isEmpty()) {
            inv.put("changeGiven", PosSql.js(given[0]));
        } else if (!tenders.isEmpty() || rounded.signum() != 0) {
            // a bill sold on credit and closed with the company's own cash has no line of its change
            inv.put("changeGiven", inv.get("amountTendered") == null ? 0
                    : PosSql.js(PosSql.dec(inv.get("amountTendered")).subtract(PosSql.dec(inv.get("amountPaid")))
                            .add(rounded).subtract(cashTip(inv)).max(BigDecimal.ZERO)));
        }
        if (rounded.signum() != 0) {
            inv.put("changeRounding", PosSql.js(rounded));
        }
    }

    /**
     * The tip that came with the payment ({@code tip}: amount and method, ADR-S100). It is no part of the bill, and a
     * cash tip without a row of its own reads as change the customer never got. Absent on a bill without one.
     */
    private void attachTip(Map<String, Object> inv, String invoiceId, String orgId) {
        jdbc.sql("SELECT amount, \"paymentMethod\"::text AS method FROM \"PosTip\" WHERE \"organizationId\" = ? AND"
                        + " \"invoiceId\" = ? AND kind = 'tip' ORDER BY \"createdAt\", id LIMIT 1")
                .params(orgId, invoiceId)
                .query((rs, n) -> Obj.of("amount", PosSql.js(rs.getBigDecimal("amount")), "method",
                        rs.getString("method")))
                .optional().ifPresent(tip -> inv.put("tip", tip));
    }

    /** The tip that came out of the cash that was handed over. */
    static BigDecimal cashTip(Map<String, Object> inv) {
        Map<String, Object> tip = PosSql.map(inv.get("tip"));
        return tip != null && "cash".equals(tip.get("method")) ? PosSql.dec(tip.get("amount")) : BigDecimal.ZERO;
    }

    /**
     * What a sale paid in several ways was paid with ({@code payments}: label and amount). The receipt said only
     * "MIXED". Tenders in another currency have their own rows ({@link #attachCurrencyLines}); absent for a sale paid
     * in one way. {@code cashTendered} is the cash part of {@code amountTendered}, which counts every tender: 50,000 by
     * mobile money and a note of 50,000 read "Cash tendered 100,000".
     */
    private void attachPayments(Map<String, Object> inv, String invoiceId, String orgId) {
        if (!"mixed".equals(String.valueOf(inv.get("paymentMode")).toLowerCase())) {
            return;
        }
        List<Map<String, Object>> payments = new ArrayList<>();
        BigDecimal[] byOtherMeans = {BigDecimal.ZERO};
        jdbc.sql("SELECT p.\"paymentMethod\"::text AS method, coalesce((SELECT m.label FROM \"PosPaymentMethod\" m WHERE"
                        + " m.\"organizationId\" = p.\"organizationId\" AND m.\"accountId\" = p.\"accountId\" AND"
                        + " m.\"deletedAt\" IS NULL ORDER BY m.\"isActive\" DESC, m.\"sortOrder\", m.id LIMIT 1), c.name) AS"
                        + " name, x.amount FROM \"PaymentAllocation\" x JOIN \"Payment\" p ON p.id = x.\"paymentId\" LEFT JOIN"
                        + " \"Account\" c ON c.id = p.\"accountId\" WHERE x.\"organizationId\" = ? AND x.\"invoiceId\" = ? AND"
                        + " p.direction = 'inbound' AND p.\"tenderCurrencyId\" IS NULL AND p.status <> 'cancelled'"
                        + " ORDER BY p.\"createdAt\", p.id")
                .params(orgId, invoiceId)
                .query((rs, n) -> {
                    if (!"cash".equals(rs.getString("method"))) {
                        byOtherMeans[0] = byOtherMeans[0].add(rs.getBigDecimal("amount"));
                    }
                    return payments.add(Obj.of("label",
                            TillCashBook.label(rs.getString("method"), rs.getString("name")),
                            "amount", PosSql.js(rs.getBigDecimal("amount"))));
                })
                .list();
        if (!payments.isEmpty()) {
            inv.put("payments", payments);
        }
        if (inv.get("amountTendered") != null && byOtherMeans[0].signum() > 0) {
            inv.put("cashTendered", PosSql.js(PosSql.dec(inv.get("amountTendered")).subtract(byOtherMeans[0])));
        }
    }

    private int posScale() {
        return jdbc.sql("SELECT coalesce((SELECT c.\"decimalPlaces\" FROM \"Currency\" c WHERE upper(c.code) ="
                + " upper(?)), 2)").param(com.inventoryerp.accounting.application.ForeignCash.functional(jdbc, org()))
                .query(Integer.class).single();
    }

    /** ADR-S106: the receipt lines of the tenders taken in another currency: label and value in the company's money. */
    private List<String[]> tenderLines(Map<String, Object> inv) {
        List<String[]> out = new ArrayList<>();
        for (Object o : PosSql.list(inv.get("tenderLines"))) {
            Map<String, Object> t = PosSql.map(o);
            out.add(new String[] {t.get("currency") + " " + JsFormat.locale(num(t.get("amount"))) + " @ "
                    + JsFormat.locale(num(t.get("rate"))) + ":", ugx(t.get("value"))});
        }
        return out;
    }

    /** ADR-S106: the receipt lines of the change per currency (empty unless some change left in another currency). */
    private static List<String> changeLines(Map<String, Object> inv) {
        List<String> out = new ArrayList<>();
        for (Object o : PosSql.list(inv.get("changeLines"))) {
            Map<String, Object> c = PosSql.map(o);
            out.add("  " + c.get("currency") + " " + JsFormat.locale(num(c.get("amount")))
                    + (c.get("rate") == null ? "" : " @ " + JsFormat.locale(num(c.get("rate")))));
        }
        return out;
    }

    public Map<String, Object> resolveInvoice(String invoiceId) {
        String orgId = org();
        Map<String, Object> inv = db.first(Invoice.class, "id = ? AND \"organizationId\" = ?", invoiceId, orgId);
        if (inv != null) {
            List<Map<String, Object>> items = db.list(InvoiceItem.class, "\"invoiceId\" = ? ORDER BY \"lineNumber\" ASC",
                    invoiceId);
            PosModifiers.attach(jdbc, items, InvoiceItemModifier.class, "InvoiceItemModifier", "invoiceItemId");
            inv.put("items", items);
            String orderType = jdbc.sql("SELECT \"orderType\"::text FROM \"Order\" WHERE \"invoiceId\" = ? LIMIT 1")
                    .param(invoiceId).query(String.class).optional().orElse(null);
            boolean hasOrder = jdbc.sql("SELECT count(*) FROM \"Order\" WHERE \"invoiceId\" = ?").param(invoiceId)
                    .query(Long.class).single() > 0;
            inv.put("order", hasOrder ? Obj.of("orderType", orderType) : null);
            Map<String, Object> partner = db.first(Partner.class, "id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL",
                    inv.get("partnerId"), orgId);
            Map<String, Map<String, Object>> products = productsFor(items);
            Object createdBy = inv.get("createdBy") != null ? inv.get("createdBy") : inv.get("postedBy");
            String cashierName = resolveUserName((String) createdBy);
            Map<String, Object> table = inv.get("tableId") == null ? null
                    : db.first(PosTable.class, "id = ? AND \"organizationId\" = ?", inv.get("tableId"), orgId);
            List<Map<String, Object>> lines = new ArrayList<>();
            for (Map<String, Object> ln : items) {
                Map<String, Object> l = new LinkedHashMap<>(ln);
                l.put("product", ln.get("productId") == null ? null : products.get((String) ln.get("productId")));
                lines.add(l);
            }
            inv.put("documentNumber", inv.get("invoiceNumber"));
            inv.put("partner", partner);
            inv.put("cashierName", cashierName);
            separateNonItemLines(inv, lines);
            inv.put("lines", lines);
            inv.put("orderType", orderType);
            inv.put("tableName", table == null ? null : table.get("name"));
            attachTip(inv, invoiceId, orgId);
            attachCurrencyLines(inv, invoiceId, orgId);
            attachPayments(inv, invoiceId, orgId);
            return inv;
        }
        Map<String, Object> order = db.first(Order.class, "id = ? AND \"organizationId\" = ?", invoiceId, orgId);
        if (order == null) {
            throw ApiException.notFound("Invoice not found");
        }
        List<Map<String, Object>> items = db.list(OrderItem.class, "\"orderId\" = ? AND cancelled = false"
                + " ORDER BY \"lineNumber\" ASC", invoiceId);
        PosModifiers.attach(jdbc, items, OrderItemModifier.class, "OrderItemModifier", "orderItemId");
        order.put("items", items);
        // Prisma drops an undefined id filter: with no partner the first partner of the org answers.
        Map<String, Object> partner = order.get("partnerId") == null
                ? db.first(Partner.class, "\"organizationId\" = ? AND \"deletedAt\" IS NULL", orgId)
                : db.first(Partner.class, "id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL",
                        order.get("partnerId"), orgId);
        Map<String, Map<String, Object>> products = productsFor(items);
        Map<String, Object> table = order.get("tableId") == null ? null
                : db.first(PosTable.class, "id = ? AND \"organizationId\" = ?", order.get("tableId"), orgId);
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Map<String, Object> ln : items) {
            Map<String, Object> l = new LinkedHashMap<>(ln);
            double qty = num(ln.get("quantity"));
            double unit = num(ln.get("unitPrice"));
            double disc = num(ln.get("discountPercent"));
            l.put("total", PosSql.js(qty * unit * (1 - disc / 100)));
            l.put("product", ln.get("productId") == null ? null : products.get((String) ln.get("productId")));
            lines.add(l);
        }
        Object createdBy = order.get("createdBy") != null ? order.get("createdBy") : order.get("waiterId");
        String cashierName = resolveUserName((String) createdBy);
        Map<String, Object> out = new LinkedHashMap<>(order);
        out.put("documentNumber", order.get("orderNumber"));
        out.put("issueDate", order.get("openedAt") != null ? order.get("openedAt") : order.get("createdAt"));
        out.put("amountPaid", 0);
        out.put("amountResidual", PosSql.js(order.get("totalAmount")));
        out.put("partner", partner);
        out.put("cashierName", cashierName);
        out.put("lines", lines);
        out.put("orderType", order.get("orderType"));
        // ADR-S099: the pre-bill of an open order shows the service charge the settle will take.
        PosServiceCharge.Priced priced = serviceCharge == null ? null : serviceCharge.savedOrder(order, items, Map.of());
        PosServiceCharge.Charge charge = priced == null ? null : priced.charge();
        // R-series: the pre-bill shows the bill in whole currency units, as the settle will invoice it.
        PosRounding.Rounded rounded = priced == null || rounding == null ? null
                : rounding.apply(priced.chargedInputs(), priced.withCharge(), PosRounding.Paid.NO_CASH, false);
        if (charge != null || rounded != null && rounded.hasLine()) {
            com.inventoryerp.invoicing.application.DocumentBuilderService.Totals t = rounded != null ? rounded.totals()
                    : charge.totals();
            out.put("subtotal", t.subtotal());
            out.put("taxAmount", t.taxAmount());
            out.put("totalAmount", t.total());
            out.put("amountResidual", PosSql.js(t.total()));
        }
        if (charge != null) {
            out.put("serviceCharge", Obj.of("label", charge.line().description(), "amount",
                    PosSql.js(charge.line().subtotal())));
        }
        if (rounded != null && rounded.hasLine()) {
            out.put("rounding", PosSql.js(rounded.amount()));
        }
        out.put("tableName", table == null ? null : table.get("name"));
        return out;
    }

    private String resolveUserName(String userId) {
        if (userId == null) {
            return null;
        }
        Map<String, Object> u = SqlRows.one(jdbc.sql("SELECT \"firstName\", \"lastName\", email FROM \"User\" WHERE id = ?"
                + " AND \"organizationId\" = ? AND \"deletedAt\" IS NULL LIMIT 1").params(userId, org()));
        if (u == null) {
            return null;
        }
        String name = ((u.get("firstName") == null ? "" : u.get("firstName")) + " "
                + (u.get("lastName") == null ? "" : u.get("lastName"))).trim();
        return !name.isEmpty() ? name : (String) u.get("email");
    }

    private Map<String, Map<String, Object>> productsFor(List<Map<String, Object>> items) {
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (Map<String, Object> it : items) {
            if (it.get("productId") != null) {
                ids.add((String) it.get("productId"));
            }
        }
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (String id : ids) {
            Map<String, Object> p = db.first(Product.class, "id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL",
                    id, org());
            if (p != null) {
                out.put(id, p);
            }
        }
        return out;
    }

    private PosSettingsService posSettings;

    /** What kind of tills print these receipts (setter: keeps the constructor unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setPosSettings(PosSettingsService posSettings) {
        this.posSettings = posSettings;
    }

    private ReceiptHeader receiptHeader;

    /** Head and foot of a receipt (setter: keeps the constructor unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setReceiptHeader(ReceiptHeader receiptHeader) {
        this.receiptHeader = receiptHeader;
    }

    private ReceiptEquivalent equivalent;

    /** The total in a second currency (setter: keeps the constructor unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setEquivalent(ReceiptEquivalent equivalent) {
        this.equivalent = equivalent;
    }

    private Object settingValue(String key) {
        return receiptHeader.settingValue(key);
    }

    private Map<String, Object> header() {
        return receiptHeader.header();
    }

    private Map<String, Object> footer() {
        return receiptHeader.footer();
    }

    /**
     * POS readiness W5: the address and phone lines of a receipt header that have something to print. A company
     * without an address or a phone gets no empty line and no bare "Tel:" under its name.
     */
    public static List<String> contactLines(Map<String, Object> header, String phoneLabel) {
        List<String> out = new ArrayList<>();
        for (String key : List.of("addressLine1", "addressLine2")) {
            String value = h(header, key, "").trim();
            if (!value.isEmpty()) {
                out.add(value);
            }
        }
        String phone = h(header, "phone", "").trim();
        if (!phone.isEmpty()) {
            out.add(phoneLabel + phone);
        }
        return out;
    }

    private static String h(Map<String, Object> m, String key, String fallback) {
        Object v = m == null ? null : m.get(key);
        return v == null ? fallback : v.toString();
    }

    /** Save the per-organization receipt customization. */
    public Map<String, Object> saveReceiptSettings(Map<String, Object> dto) {
        Map<String, Object> headerValue = Obj.of(
                "businessName", h(dto, "businessName", ""), "addressLine1", h(dto, "addressLine1", ""),
                "addressLine2", h(dto, "addressLine2", ""), "phone", h(dto, "phone", ""), "taxId", h(dto, "taxId", ""));
        Map<String, Object> footerValue = Obj.of("message", h(dto, "footerMessage", ""));
        tx.executeWithoutResult(st -> {
            settings.set("receipt.header", headerValue, null, null);
            settings.set("receipt.footer", footerValue, null, null);
        });
        return Obj.of("ok", true);
    }

    // ─────────────────────────── text builders ───────────────────────────

    private static Instant instant(Object v) {
        return v instanceof Instant i ? i : PosSql.date(String.valueOf(v));
    }

    private static String mode(Map<String, Object> inv) {
        Object m = inv.get("paymentMode");
        return (PosSql.truthy(m) ? m.toString() : "CASH").toUpperCase().replace('_', ' ');
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> lines(Map<String, Object> inv) {
        return (List<Map<String, Object>>) inv.get("lines");
    }

    /**
     * R-series: output tax per tax (e.g. "VAT 18%"), from the invoice's lines; a single "Tax" line when the bill is not
     * an invoice yet (pre-bill) or its lines carry no tax id.
     */
    private Map<String, Object> taxLines(Map<String, Object> inv) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        Object id = inv.get("id");
        if (id != null) {
            try {
                for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT t.name, t.rate, sum(ii.\"taxAmount\") AS amount"
                        + " FROM \"InvoiceItem\" ii JOIN \"Tax\" t ON t.id = ii.\"taxId\" WHERE ii.\"invoiceId\" = ?"
                        + " AND ii.\"organizationId\" = ? GROUP BY t.name, t.rate HAVING sum(ii.\"taxAmount\") <> 0"
                        + " ORDER BY t.name").params(id, org()))) {
                    String rate = r.get("rate") == null ? "" : " " + new java.math.BigDecimal(r.get("rate").toString())
                            .stripTrailingZeros().toPlainString() + "%";
                    String name = r.get("name") == null ? "Tax" : r.get("name").toString();
                    out.put(name.contains("%") ? name : name + rate, r.get("amount"));
                }
            } catch (RuntimeException e) {
                out.clear();
            }
        }
        java.math.BigDecimal listed = out.values().stream().map(v -> new java.math.BigDecimal(v.toString()))
                .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);
        if (out.isEmpty() || listed.subtract(PosSql.dec(inv.get("taxAmount"))).abs()
                .compareTo(new java.math.BigDecimal("0.01")) > 0) {
            out.clear();
            out.put("Tax", inv.get("taxAmount"));
        }
        return out;
    }

    /**
     * R-series (EFRIS): the fiscal lines of a signed invoice — FDN, verification code and the QR link — none while it is
     * not signed (no fiscal provider, or still pending).
     */
    private List<String> fiscalLines(Map<String, Object> inv) {
        if (inv.get("fiscalCode") == null) {
            return List.of();
        }
        List<String> out = new java.util.ArrayList<>();
        out.add("FDN: " + inv.get("fiscalCode"));
        try {
            jdbc.sql("SELECT \"responsePayload\"->>'verificationCode' FROM \"FiscalDocument\" WHERE \"invoiceId\" = ?"
                    + " AND \"organizationId\" = ? AND \"ownerKind\" = 'pos' AND operation = 'issue' AND status = 'succeeded'"
                    + " ORDER BY \"createdAt\" DESC LIMIT 1").params(inv.get("id"), org()).query(String.class).optional()
                    .ifPresent(code -> out.add("Verification code: " + code));
        } catch (RuntimeException e) {
            // the FDN alone still identifies the fiscal document
        }
        if (inv.get("fiscalQr") != null) {
            out.add("Verify: " + inv.get("fiscalQr"));
        }
        return out;
    }

    /** A user's display name (R-series: the receipt printed the approver's raw id). */
    private String userName(Object userId) {
        if (userId == null) {
            return "-";
        }
        try {
            return jdbc.sql("SELECT coalesce(nullif(trim(coalesce(\"firstName\", '') || ' ' || coalesce(\"lastName\", '')),"
                    + " ''), email) FROM \"User\" WHERE id = ?").param(userId.toString()).query(String.class).optional()
                    .orElse(userId.toString());
        } catch (RuntimeException e) {
            return userId.toString();
        }
    }

    private static String customerName(Map<String, Object> inv) {
        Map<String, Object> p = PosSql.map(inv.get("partner"));
        return p == null ? null : (String) p.get("name");
    }

    /** The item rows of a receipt or bill, each with its additions, its discount and its note. */
    private List<String> itemBlock(List<Map<String, Object>> items, ReceiptLayout.Columns columns, int w) {
        List<String> out = new ArrayList<>();
        String pad = " ".repeat(columns.indent() + columns.qty() + 2);
        int scale = posScale();
        for (Map<String, Object> ln : items) {
            out.addAll(ReceiptLayout.itemRows(ln, columns));
            for (Object o : PosSql.list(ln.get("modifiers"))) {
                Map<String, Object> m = PosSql.map(o);
                out.add(pad + "+ " + slice(m.get("name") == null ? "" : m.get("name").toString(), w - pad.length() - 2));
            }
            for (Object a : PosSql.list(ln.get("accompanimentNames"))) {
                out.add(pad + "+ " + slice(String.valueOf(a), w - pad.length() - 2));
            }
            String off = ReceiptLayout.discountNote(ln, scale);
            if (off != null) {
                out.add(pad + off);
            }
            if (PosSql.truthy(ln.get("note"))) {
                out.add(pad + slice(ln.get("note").toString(), w - pad.length()));
            }
        }
        return out;
    }

    /**
     * The total row, and under it the total in the company's second currency when one is chosen. A sale keeps the rate
     * of its own time, so a reprint shows the same figure; an order that is still open uses the rate of now.
     */
    private List<String> totalRows(Map<String, Object> inv, Object total, int w, String totalLabel) {
        List<String> out = new ArrayList<>(List.of(two(totalLabel, ugx(total), w)));
        ReceiptEquivalent.Rate second = equivalent == null ? null
                : equivalent.at(inv.get("invoiceNumber") == null ? Instant.now() : instant(inv.get("issueDate")));
        String value = second == null ? null : second.text(PosSql.dec(total));
        if (value != null) {
            out.add(two(second.label(), value, w));
        }
        return out;
    }

    /** From the subtotal to the total: the rows of every receipt and bill, so that they cannot differ. */
    private List<String> amountBlock(Map<String, Object> inv, int w, String totalLabel) {
        List<String> out = new ArrayList<>();
        BigDecimal rounding = PosSql.dec(inv.get("rounding"));
        BigDecimal gross = ReceiptLayout.discountedGross(inv, lines(inv));
        if (gross != null) {
            // The rows are prices with tax: from what they add up to, less the discount, to the total. A rounding below
            // one unit of the currency is part of the discount.
            BigDecimal total = PosSql.dec(inv.get("totalAmount"));
            boolean ownRow = rounding.abs().compareTo(BigDecimal.ONE.movePointLeft(posScale())) >= 0;
            BigDecimal off = gross.subtract(total).add(ownRow ? rounding : BigDecimal.ZERO);
            out.add(two("Subtotal (incl. tax):", ugx(gross), w));
            out.addAll(discountRows(inv, off, w));
            if (ownRow) {
                out.add(two("Rounding:", signed(rounding), w));
            }
            out.addAll(totalRows(inv, total, w, totalLabel));
            if (num(inv.get("taxAmount")) > 0) {
                out.add(two("  Before tax:", ugx(inv.get("subtotal")), w));
                taxLines(inv).forEach((name, amount) -> out.add(two("  " + name + ":", ugx(amount), w)));
            }
            return out;
        }
        out.add(two("Subtotal:", ugx(receiptSubtotal(inv)), w));
        if (num(inv.get("discountTotal")) > 0) {
            out.addAll(discountRows(inv, PosSql.dec(inv.get("discountTotal")), w));
        }
        if (serviceChargeAmount(inv).signum() > 0) {
            out.add(two(serviceChargeLabel(inv), ugx(serviceChargeAmount(inv)), w));
        }
        if (num(inv.get("taxAmount")) > 0) {
            taxLines(inv).forEach((name, amount) -> out.add(two(name + ":", ugx(amount), w)));
        }
        if (rounding.signum() != 0) {
            out.add(two("Rounding:", signed(rounding), w));
        }
        out.addAll(totalRows(inv, inv.get("totalAmount"), w, totalLabel));
        return out;
    }

    private String signed(BigDecimal amount) {
        return (amount.signum() < 0 ? "-" : "") + ugx(amount.abs());
    }

    /** The discount with its reason and approver. The rate is named only when every line got exactly that rate. */
    private List<String> discountRows(Map<String, Object> inv, BigDecimal amount, int w) {
        double rate = num(inv.get("discountValue"));
        String tag = "fixed_amount".equals(inv.get("discountType")) ? " (fixed)"
                : rate > 0 && lines(inv).stream().allMatch(l -> Math.abs(num(l.get("discountPercent")) - rate) < 0.0001)
                        ? " (" + JsFormat.locale(rate) + "%)" : "";
        List<String> out = new ArrayList<>(List.of(two("Discount" + tag + ":", "-" + ugx(amount), w)));
        if (PosSql.truthy(inv.get("discountReason"))) {
            // the till stores a listed reason as its code ("loyalty")
            String why = inv.get("discountReason").toString().trim();
            out.add("  Why: " + slice(why.isEmpty() ? why : Character.toUpperCase(why.charAt(0)) + why.substring(1), w - 7));
        }
        if (PosSql.truthy(inv.get("discountApprovedBy"))) {
            out.add("  Approved: " + userName(inv.get("discountApprovedBy")));
        }
        return out;
    }

    /** What was paid and how, and the change. */
    private List<String> paidBlock(Map<String, Object> inv, int w) {
        List<String> out = new ArrayList<>();
        out.add(two("Paid:", ugx(inv.get("amountPaid")), w));
        for (Object o : PosSql.list(inv.get("payments"))) {
            Map<String, Object> p = PosSql.map(o);
            out.add(two("  " + p.get("label") + ":", ugx(p.get("amount")), w));
        }
        for (String[] t : tenderLines(inv)) {
            out.add(two("  " + t[0], t[1], w));
        }
        double tendered = num(inv.get("amountTendered") != null ? inv.get("amountTendered") : inv.get("amountPaid"));
        double change = inv.get("changeGiven") != null ? num(inv.get("changeGiven"))
                : Math.max(0, tendered - num(inv.get("totalAmount")) - cashTip(inv).doubleValue());
        BigDecimal rounded = PosSql.dec(inv.get("changeRounding"));
        double paid = num(inv.get("amountPaid"));
        // also when less was handed over and the rest rounded off; not for the last part of a bill paid in several
        if (tendered > paid + 0.001 || (rounded.signum() != 0 && tendered + rounded.doubleValue() > paid - 0.001)) {
            out.add(two("Cash tendered:", ugx(inv.get("cashTendered") != null ? num(inv.get("cashTendered")) : tendered),
                    w));
        }
        if (rounded.signum() != 0) {
            out.add(two("Rounding:", signed(rounded), w));
        }
        Map<String, Object> tip = PosSql.map(inv.get("tip"));
        if (tip != null) {
            String by = String.valueOf(tip.get("method")).replace('_', ' ');
            out.add(two("cash".equals(by) ? "Tip:" : "Tip (" + by + "):", ugx(tip.get("amount")), w));
        }
        if (change > 0 || rounded.signum() != 0) {
            out.add(two("Change:", ugx(change), w));
            out.addAll(changeLines(inv));
        }
        // sold on account, or paid in part: the customer's paper says in one figure what is still owed
        BigDecimal owed = PosSql.dec(inv.get("amountResidual"));
        if (owed.signum() > 0 && "posted".equals(String.valueOf(inv.get("status")))) {
            out.add(two("Balance due:", ugx(owed), w));
        }
        return out;
    }

    /** Plain-text 48-column receipt. */
    public String buildTextReceipt(String invoiceId, boolean isReprint, String copyLabel) {
        return buildTextReceipt(resolveInvoice(invoiceId), isReprint, copyLabel);
    }

    /** Plain-text receipt from an already {@link #resolveInvoice resolved} invoice (read only). */
    public String buildTextReceipt(Map<String, Object> inv, boolean isReprint, String copyLabel) {
        Map<String, Object> header = header();
        Map<String, Object> footer = footer();
        List<String> lines = new ArrayList<>();
        boolean isMerchant = copyLabel != null && !copyLabel.isEmpty()
                && copyLabel.toUpperCase().matches(".*(CASHIER|MERCHANT).*");
        if (isReprint) {
            lines.add("*** REPRINT COPY ***");
        }
        if (copyLabel != null && !copyLabel.isEmpty()) {
            lines.add("*** " + copyLabel + " ***");
        }
        int r = 48;
        String rule = "=".repeat(r);
        lines.add(rule);
        lines.add(h(header, "businessName", "").toUpperCase());
        lines.add("");
        contactLines(header, "Telephone: ").forEach(row -> lines.addAll(ReceiptLayout.wrap(row, r)));
        if (header != null && PosSql.truthy(header.get("taxId"))) {
            lines.add("TIN/VAT: " + header.get("taxId"));
        }
        lines.add("");
        lines.add("Receipt: #" + inv.get("documentNumber"));
        Instant d = instant(inv.get("issueDate"));
        lines.add("Date " + JsFormat.gbDate(d) + "   " + JsFormat.hhmm(d));
        lines.add("Mode: " + mode(inv));
        lines.add("Cashier: " + (inv.get("cashierName") == null ? "-" : inv.get("cashierName")));
        String cust = customerName(inv);
        if (cust != null && !cust.isEmpty() && !"Walk-in Customer".equals(cust)) {
            lines.add("Customer: " + cust);
        }
        lines.add("");
        ReceiptLayout.Columns columns = TICKET_COLUMNS.fitting(lines(inv));
        lines.add(columns.header());
        lines.add("-".repeat(r));
        lines.addAll(itemBlock(lines(inv), columns, r));
        lines.add("");
        lines.add("");
        lines.add("-".repeat(r));
        lines.addAll(amountBlock(inv, r, "TOTAL:"));
        lines.addAll(paidBlock(inv, r));
        lines.add("-".repeat(r));
        for (String f : fiscalLines(inv)) {
            lines.add(f);
        }
        lines.add("");
        lines.add("");
        if (isMerchant) {
            lines.add(padStart("CASHIER COPY — keep for records", r));
            lines.add("");
            lines.add(padStart("Signature: ____________________", r));
        } else {
            ReceiptLayout.wrap(h(footer, "message", ReceiptHeader.THANKS), r).forEach(row -> lines.add(padStart(row, r)));
        }
        return String.join("\n", lines);
    }

    public String buildTextReceipt(String invoiceId) {
        return buildTextReceipt(invoiceId, false, null);
    }

    /** HTML receipt (46 columns, opens the browser print dialog). */
    public String buildHtmlReceipt(String invoiceId, boolean isReprint, String copyLabel) {
        return buildHtmlReceipt(resolveInvoice(invoiceId), isReprint, copyLabel);
    }

    /** HTML receipt from an already {@link #resolveInvoice resolved} invoice (read only). */
    public String buildHtmlReceipt(Map<String, Object> inv, boolean isReprint, String copyLabel) {
        Map<String, Object> header = header();
        Map<String, Object> footer = footer();
        List<String> lines = new ArrayList<>();
        boolean isMerchant = copyLabel != null && !copyLabel.isEmpty()
                && copyLabel.toUpperCase().matches(".*(CASHIER|MERCHANT).*");
        if (isReprint) {
            lines.add("*** REPRINT COPY ***");
        }
        if (copyLabel != null && !copyLabel.isEmpty()) {
            lines.add("*** " + copyLabel + " ***");
        }
        int w = 46;
        String bizName = h(header, "businessName", "").toUpperCase();
        lines.add("=".repeat(w));
        lines.addAll(centered(bizName, w));
        for (String contact : contactLines(header, "Tel: ")) {
            lines.addAll(centered(contact, w));
        }
        if (header != null && PosSql.truthy(header.get("taxId"))) {
            lines.add(center("TIN/VAT: " + header.get("taxId"), w));
        }
        lines.add("-".repeat(w));
        lines.add("Receipt #" + inv.get("documentNumber"));
        Instant d = instant(inv.get("issueDate"));
        lines.add(JsFormat.gbDate(d) + "  " + JsFormat.hhmm(d));
        lines.add("Mode: " + mode(inv));
        lines.add("Cashier: " + (inv.get("cashierName") == null ? "-" : inv.get("cashierName")));
        String cust = customerName(inv);
        if (cust != null && !cust.isEmpty() && !"Walk-in Customer".equals(cust)) {
            lines.add("Customer: " + cust);
        }
        lines.add("-".repeat(w));
        ReceiptLayout.Columns columns = new ReceiptLayout.Columns(0, 3, 26, 8, 6).fitting(lines(inv));
        lines.add(columns.header());
        lines.add("-".repeat(w));
        lines.addAll(itemBlock(lines(inv), columns, w));
        lines.add("-".repeat(w));
        lines.addAll(amountBlock(inv, w, "TOTAL:"));
        lines.addAll(paidBlock(inv, w));
        lines.add("-".repeat(w));
        for (String f : fiscalLines(inv)) {
            lines.add(f);
        }
        if (isMerchant) {
            lines.add(center("CASHIER COPY — keep for records", w));
            lines.add("");
            lines.add(center("Signature: ____________________", w));
        } else {
            lines.addAll(centered(h(footer, "message", ReceiptHeader.THANKS), w));
        }
        String text = String.join("\n", lines);
        String escaped = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
        // In a shop the customer's copy can be scanned when goods come back
        String barcode = !isMerchant && posSettings.counterShop(org())
                ? ReceiptBarcode.svg((String) inv.get("documentNumber")) : "";
        return "<!DOCTYPE html>\n<html><head><meta charset=\"utf-8\"><title>Receipt</title>\n<style>\n"
                + "  * { margin:0; padding:0; box-sizing:border-box; }\n"
                + "  html,body { margin:0; padding:0; width:72mm; height:auto; }\n"
                + "  body { font-family:'Courier New',Courier,monospace; font-size:9.5px; line-height:1.25; white-space:pre;"
                + " padding:1mm; }\n"
                + "  @media print {\n"
                + "    @page { margin:0; size:72mm 297mm; }\n"
                + "    html,body { width:72mm; height:auto; }\n"
                + "    /* 14mm bottom padding feeds the last lines past the tear bar/cutter —\n"
                + "       a print concern only; on screen it rendered as a blank band. */\n"
                + "    body { padding:1mm 1mm 14mm; }\n"
                + "  }\n"
                + "</style></head>\n"
                + "<body>" + escaped.replace("\n", "<br>") + barcode + "<script>\n"
                + "  // \"size:80mm auto\" is invalid CSS (dropped by browsers), which left the page\n"
                + "  // size to the driver's custom thermal paper — that broke print preview and\n"
                + "  // paginated long receipts so the cutter fired mid-receipt. Size the page to\n"
                + "  // the exact content height instead: one continuous page, one cut at the end.\n"
                + "  // The 14mm bottom padding feeds the last lines past the tear bar/cutter.\n"
                + "  window.onload=function(){\n"
                + "      var mm=Math.max(40,Math.ceil(document.body.scrollHeight*25.4/96)+4);\n"
                + "      var s=document.createElement('style');\n"
                + "      s.textContent='@page { size:72mm '+mm+'mm; margin:0; }';\n"
                + "      document.head.appendChild(s);\n"
                + "    };\n"
                + "</script></body></html>";
    }

    public String buildHtmlReceipt(String invoiceId) {
        return buildHtmlReceipt(invoiceId, false, null);
    }

    /** In the middle of the paper, on as many rows as it needs: a long address went over the edge. */
    private static List<String> centered(String s, int w) {
        return ReceiptLayout.wrap(s, w).stream().map(row -> center(row, w)).toList();
    }

    private static String center(String s, int w) {
        int pad = Math.max(0, (int) Math.floor((w - s.length()) / 2.0));
        return " ".repeat(pad) + s;
    }

    private static String two(String l, String r, int w) {
        int gap = Math.max(1, w - l.length() - r.length());
        return l + " ".repeat(gap) + r;
    }

    /** PDF receipt (customer copy + cashier copy unless {@code pos.printCashierCopy} is "false"). */
    public byte[] buildPdfReceipt(String invoiceId, boolean isReprint) {
        Map<String, Object> inv = resolveInvoice(invoiceId);
        Map<String, Object> header = header();
        Map<String, Object> footer = footer();
        boolean includeCashier = !"false".equals(settingValue("pos.printCashierCopy"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Document doc = new Document(new Rectangle(226, 600), 8, 8, 8, 8);
        PdfWriter.getInstance(doc, out);
        doc.open();
        Font bold10 = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 10);
        Font bold20 = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 20);
        Font helv9 = FontFactory.getFont(FontFactory.HELVETICA, 9);
        Font courier8 = FontFactory.getFont(FontFactory.COURIER, 8);
        Font courierBold8 = FontFactory.getFont(FontFactory.COURIER_BOLD, 8);
        List<String> labels = includeCashier ? List.of("CUSTOMER COPY", "CASHIER COPY") : List.of("CUSTOMER COPY");
        boolean first = true;
        for (String copyLabel : labels) {
            if (!first) {
                doc.newPage();
            }
            first = false;
            if (isReprint) {
                doc.add(new Paragraph("*** REPRINT COPY ***", bold10));
            }
            doc.add(new Paragraph("*** " + copyLabel + " ***", bold10));
            doc.add(new Paragraph(h(header, "businessName", "").toUpperCase(), bold20));
            doc.add(new Paragraph("=".repeat(42), courierBold8));
            for (String contact : contactLines(header, "Telephone: ")) {
                doc.add(new Paragraph(contact, helv9));
            }
            if (header != null && PosSql.truthy(header.get("taxId"))) {
                doc.add(new Paragraph("TIN/VAT: " + header.get("taxId"), helv9));
            }
            doc.add(new Paragraph("Receipt #" + inv.get("documentNumber"), helv9));
            Instant d = instant(inv.get("issueDate"));
            doc.add(new Paragraph(JsFormat.gbDate(d) + "     " + JsFormat.hhmm(d), helv9));
            doc.add(new Paragraph("Cashier: " + (inv.get("cashierName") == null ? "-" : inv.get("cashierName")), helv9));
            ReceiptLayout.Columns columns = new ReceiptLayout.Columns(0, 3, 21, 8, 8).fitting(lines(inv));
            doc.add(new Paragraph(columns.header(), courierBold8));
            doc.add(new Paragraph("-".repeat(PDF_W), courier8));
            List<String> body = new ArrayList<>(itemBlock(lines(inv), columns, PDF_W));
            body.add("-".repeat(PDF_W));
            body.addAll(amountBlock(inv, PDF_W, "Total:"));
            body.addAll(paidBlock(inv, PDF_W));
            for (String row : body) {
                doc.add(new Paragraph(row, courier8));
            }
            doc.add(new Paragraph(two("Mode:", mode(inv), PDF_W), courier8));
            doc.add(new Paragraph("-".repeat(42), courier8));
            for (String f : fiscalLines(inv)) {
                doc.add(new Paragraph(f, courier8));
            }
            doc.add(new Paragraph(h(footer, "message", ReceiptHeader.THANKS), helv9));
        }
        doc.close();
        return out.toByteArray();
    }

    /** Email the PDF receipt to the customer. */
    public Map<String, Object> emailReceipt(String invoiceId) {
        Map<String, Object> inv = resolveInvoice(invoiceId);
        Map<String, Object> partner = PosSql.map(inv.get("partner"));
        Object customerEmail = partner == null ? null : partner.get("email");
        if (!PosSql.truthy(customerEmail)) {
            return Obj.of("ok", false, "message", "Customer has no email on file. Add one in Partners.");
        }
        String orgId = org();
        byte[] pdf = buildPdfReceipt(invoiceId, false);
        String text = buildTextReceipt(invoiceId);
        notifications.send(new NotificationsService.SendInput(orgId, null, "email", "transactional",
                "Receipt " + inv.get("documentNumber"), text, Obj.of("kind", "pos_receipt", "invoiceId", invoiceId,
                        "invoiceNumber", inv.get("documentNumber"), "attachment", Obj.of(
                                "filename", "receipt-" + inv.get("documentNumber") + ".pdf",
                                "contentType", "application/pdf", "data", Base64.getEncoder().encodeToString(pdf)))));
        printLifecycle.markReceiptPrinted(invoiceId, user());
        printLifecycle.recordPrintLog(orgId, invoiceId, "RECEIPT", user(), "PRINT", null, null, null, null, null);
        audit.record(AuditInput.of("Document", invoiceId, "update", null, Obj.of("receiptEmailedTo", customerEmail)));
        return Obj.of("ok", true, "sentTo", customerEmail);
    }

    // ─────────────────────────── 48-column ticket frame ───────────────────────────

    private static List<String> ticketHeader(Map<String, Object> header) {
        List<String> out = new ArrayList<>(List.of("=".repeat(TICKET_W)));
        out.addAll(ReceiptLayout.wrap(h(header, "businessName", "").toUpperCase(), TICKET_W));
        out.add("");
        contactLines(header, "Telephone: ").forEach(row -> out.addAll(ReceiptLayout.wrap(row, TICKET_W)));
        if (header != null && PosSql.truthy(header.get("taxId"))) {
            out.add("TIN/VAT: " + header.get("taxId"));
        }
        out.add("");
        return out;
    }

    private static String ticketDate(Instant d) {
        return "Date " + JsFormat.gbDate(d) + "   " + JsFormat.hhmm(d);
    }

    /** Pre-payment bill. */
    public String buildTextBill(String invoiceId, boolean isReprint) {
        Map<String, Object> inv = resolveInvoice(invoiceId);
        Map<String, Object> header = header();
        List<String> lines = new ArrayList<>();
        if (isReprint) {
            lines.add("*** REPRINT COPY ***");
        }
        lines.add("*** BILL ***");
        lines.addAll(ticketHeader(header));
        lines.add("Bill: #" + inv.get("documentNumber"));
        lines.add(ticketDate(instant(inv.get("issueDate"))));
        if (PosSql.truthy(inv.get("orderType"))) {
            lines.add("Order: " + ORDER_TYPE_LABELS.getOrDefault(inv.get("orderType").toString(), inv.get("orderType").toString()));
        }
        if (PosSql.truthy(inv.get("tableName"))) {
            lines.add("Table: " + inv.get("tableName"));
        }
        lines.add("");
        ReceiptLayout.Columns columns = TICKET_COLUMNS.fitting(lines(inv));
        lines.add(columns.header());
        lines.add("-".repeat(TICKET_W));
        lines.addAll(itemBlock(lines(inv), columns, TICKET_W));
        lines.add("");
        lines.add("");
        lines.add("-".repeat(TICKET_W));
        lines.addAll(amountBlock(inv, TICKET_W, "TOTAL DUE:"));
        lines.add("-".repeat(TICKET_W));
        lines.add("");
        lines.add("");
        lines.add(padStart("Thank you for your patience!", TICKET_W));
        return String.join("\n", lines);
    }

    /** Only Admin/Manager role names may reprint. */
    public void assertCanReprint(String userId) {
        if (userId == null) {
            throw ApiException.forbidden("Authentication required for reprint");
        }
        Long users = jdbc.sql("SELECT count(*) FROM \"User\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL")
                .params(userId, org()).query(Long.class).single();
        if (users == 0) {
            throw ApiException.forbidden("User not found");
        }
        List<String> roles = jdbc.sql("SELECT r.name FROM \"_UserRoles\" ur JOIN \"Role\" r ON r.id = ur.\"A\" WHERE ur.\"B\" = ?")
                .param(userId).query(String.class).list();
        boolean ok = roles.stream().map(n -> n == null ? "" : n.toLowerCase())
                .anyMatch(n -> n.contains("admin") || n.contains("manager"));
        if (!ok) {
            throw ApiException.forbidden("Only Admin/Manager can reprint bills and receipts. Record a reason in the audit log.");
        }
    }

    // ─────────────────────────── transport ───────────────────────────

    private String settingString(String key) {
        Object v = settingValue(key);
        return v == null || "".equals(v) ? null : String.valueOf(v instanceof Number n ? JsFormat.str(n.doubleValue()) : v);
    }

    /** TCP printer ({@code pos.printerHost}/{@code pos.printerPort}), Windows spooler, or none. */
    public Target resolvePrintTarget() {
        String host = settingString("pos.printerHost");
        if (host != null) {
            Object port = settingValue("pos.printerPort");
            return new Target("tcp", host, PosSql.truthy(port) ? (int) num(port) : 9100, null, "escpos");
        }
        String win = settingString("pos.printerWindowsName");
        if (win != null) {
            if (!System.getProperty("os.name", "").toLowerCase().contains("win")) {
                log.warn("[POS] pos.printerWindowsName is set but the API host is not Windows; falling back to console.");
                return new Target("none", null, 0, null, "console");
            }
            return new Target("windows", null, 0, win, "windows-raw");
        }
        return new Target("none", null, 0, null, "console");
    }

    /** Send raw ESC/POS bytes. Throws on failure. */
    public void sendRaw(Target target, byte[] payload) throws IOException {
        if ("none".equals(target.kind())) {
            throw new IOException("No printer configured");
        }
        if ("tcp".equals(target.kind())) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(target.host(), target.port()), 5000);
                s.setSoTimeout(5000);
                OutputStream os = s.getOutputStream();
                os.write(payload);
                os.flush();
            } catch (java.net.SocketTimeoutException e) {
                throw new IOException("printer timeout");
            }
            return;
        }
        sendWindowsRaw(target.printerName(), payload);
    }

    private static final String WINDOWS_RAW_SCRIPT = """
            $ErrorActionPreference='Stop'
            Add-Type -TypeDefinition @'
            using System;
            using System.Runtime.InteropServices;
            public class RawPrint {
              [StructLayout(LayoutKind.Sequential, CharSet=CharSet.Ansi)]
              public class DOCINFOA { [MarshalAs(UnmanagedType.LPStr)] public string pDocName; [MarshalAs(UnmanagedType.LPStr)] public string pOutputFile; [MarshalAs(UnmanagedType.LPStr)] public string pDataType; }
              [DllImport("winspool.Drv", EntryPoint="OpenPrinterA", SetLastError=true, CharSet=CharSet.Ansi)] public static extern bool OpenPrinter(string szPrinter, out IntPtr hPrinter, IntPtr pd);
              [DllImport("winspool.Drv", SetLastError=true)] public static extern bool ClosePrinter(IntPtr hPrinter);
              [DllImport("winspool.Drv", EntryPoint="StartDocPrinterA", SetLastError=true, CharSet=CharSet.Ansi)] public static extern bool StartDocPrinter(IntPtr hPrinter, int level, [In] DOCINFOA di);
              [DllImport("winspool.Drv", SetLastError=true)] public static extern bool EndDocPrinter(IntPtr hPrinter);
              [DllImport("winspool.Drv", SetLastError=true)] public static extern bool StartPagePrinter(IntPtr hPrinter);
              [DllImport("winspool.Drv", SetLastError=true)] public static extern bool EndPagePrinter(IntPtr hPrinter);
              [DllImport("winspool.Drv", SetLastError=true)] public static extern bool WritePrinter(IntPtr hPrinter, byte[] pBytes, int dwCount, out int dwWritten);
              public static string Send(string printer, byte[] bytes) {
                IntPtr h; if (!OpenPrinter(printer, out h, IntPtr.Zero)) return "OpenPrinter failed: " + Marshal.GetLastWin32Error();
                var di = new DOCINFOA(); di.pDocName = "POS ticket"; di.pDataType = "RAW";
                if (!StartDocPrinter(h, 1, di)) { ClosePrinter(h); return "StartDocPrinter failed: " + Marshal.GetLastWin32Error(); }
                StartPagePrinter(h); int written;
                bool ok = WritePrinter(h, bytes, bytes.Length, out written);
                EndPagePrinter(h); EndDocPrinter(h); ClosePrinter(h);
                return ok ? ("OK " + written) : ("WritePrinter failed: " + Marshal.GetLastWin32Error());
              }
            }
            '@
            $bytes = [System.IO.File]::ReadAllBytes($env:ESCPOS_FILE)
            $r = [RawPrint]::Send($env:ESCPOS_PRINTER, $bytes)
            if ($r -like 'OK*') { Write-Output $r; exit 0 } else { [Console]::Error.WriteLine($r); exit 1 }
            """;

    /** Spool raw bytes to a local Windows printer (datatype RAW) through an inline PowerShell winspool helper. */
    private void sendWindowsRaw(String printerName, byte[] payload) throws IOException {
        Path tmp = Files.createTempFile("escpos-", ".bin");
        Files.write(tmp, payload);
        try {
            String root = System.getenv().getOrDefault("SystemRoot", "C:\\Windows");
            Path ps = Path.of(root, "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
            String exe = Files.exists(ps) ? ps.toString() : "powershell.exe";
            String encoded = Base64.getEncoder().encodeToString(WINDOWS_RAW_SCRIPT.getBytes(StandardCharsets.UTF_16LE));
            ProcessBuilder pb = new ProcessBuilder(exe, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                    "-EncodedCommand", encoded);
            pb.environment().put("ESCPOS_FILE", tmp.toString());
            pb.environment().put("ESCPOS_PRINTER", printerName);
            Process p = pb.start();
            if (!p.waitFor(20, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IOException("printer timeout");
            }
            if (p.exitValue() != 0) {
                String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                throw new IOException(err.isEmpty() ? "spooler error" : err);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e.getMessage());
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // best-effort
            }
        }
    }

    /** {@code ESC d n}: feed {@code pos.cutFeedLines} (default 6, clamped 0–16) before the cut. */
    byte[] feedBuffer() {
        Object v = settingValue("pos.cutFeedLines");
        double parsed = v == null ? Double.NaN : num(v);
        int lines = Double.isFinite(parsed) ? (int) Math.min(16, Math.max(0, (long) parsed)) : 6;
        return new byte[] {0x1b, 0x64, (byte) lines};
    }

    private static final byte[] CUT = {0x1d, 0x56, 0x00};

    /** Text ticket bytes: ASCII text + newline + feed + cut. */
    byte[] ticketBytes(String text) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes((toPrinterAscii(text) + "\n").getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(feedBuffer());
        out.writeBytes(CUT);
        return out.toByteArray();
    }

    // ─────────────────────────── KOT ───────────────────────────

    /**
     * Paper KOT for everything not yet on paper (or a cancel slip). Never throws on printer errors.
     *
     * <p>ADR-S096: the claim and one print job per routed printer commit together, so a claimed ticket can no longer be
     * lost; server printers are tried at once after the commit, relays pull theirs, and a failed send stays queued for
     * the worker. With no printer anywhere the job is recorded {@code unrouted} and the answer stays ok / console.
     */
    public Map<String, Object> printKotDelta(String recordId, String userId) {
        return printKotDelta(recordId, userId, null);
    }

    /** ADR-S098: as above, limited to one course ({@code null} = every course); cancel slips always print. */
    public Map<String, Object> printKotDelta(String recordId, String userId, Double course) {
        String orgId = org();
        String orderId = jdbc.sql("SELECT \"orderId\" FROM \"Invoice\" WHERE id = ? AND \"organizationId\" = ?")
                .params(recordId, orgId).query(String.class).optional().orElse(null);
        if (orderId == null) {
            orderId = jdbc.sql("SELECT id FROM \"Order\" WHERE id = ? AND \"organizationId\" = ?").params(recordId, orgId)
                    .query(String.class).optional().orElse(null);
        }
        if (orderId == null) {
            return Obj.of("ok", false, "backend", "none", "message", "Invoice has no linked order");
        }
        String oid = orderId;
        record Claim(int kotNumber, int printedCount, List<String> jobIds, List<String> texts, boolean cancelOnly) {}
        Claim claim = tx.execute(st -> {
            jdbc.sql("SELECT id FROM \"Order\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(oid, orgId)
                    .query().listOfRows();
            PosPrintLifecycleService.KitchenDelta delta = printLifecycle.getKitchenDeltas(oid);
            List<PosPrintLifecycleService.Delta> adds = delta.addLines().stream().filter(d -> kotEligible(d.line()))
                    .filter(d -> course == null || d.line().get("course") == null
                            || num(d.line().get("course")) == course)
                    .toList();
            List<PosPrintLifecycleService.Delta> removes = delta.removeLines().stream().filter(d -> kotEligible(d.line()))
                    .toList();
            if (adds.isEmpty() && removes.isEmpty()) {
                return null;
            }
            List<PosPrintLifecycleService.Delta> changed = new ArrayList<>(adds);
            changed.addAll(removes);
            Map<String, Double> qty = new LinkedHashMap<>();
            for (PosPrintLifecycleService.Delta d : changed) {
                qty.put((String) d.line().get("id"), num(d.line().get("quantity")));
            }
            printLifecycle.markKitchenPrinted(changed.stream().map(d -> (String) d.line().get("id")).toList(), qty, userId);
            int kotNumber = printLifecycle.getKotCopyNumber(oid);
            printLifecycle.markKotPrinted(oid, userId);
            String branchId = jdbc.sql("SELECT coalesce(o.\"branchId\", cs.\"branchId\") FROM \"Order\" o LEFT JOIN"
                    + " \"CashSession\" cs ON cs.id = o.\"cashSessionId\" WHERE o.id = ? AND o.\"organizationId\" = ?")
                    .params(oid, orgId).query(String.class).optional().orElse(null);
            // Group the delta by the printer its station routes to (legacy organisation printer when none).
            Map<String, String> stationCache = new HashMap<>();
            Map<String, PosPrintJobService.Route> routeCache = new HashMap<>();
            Map<String, Object[]> groups = new LinkedHashMap<>();
            for (int pass = 0; pass < 2; pass++) {
                for (PosPrintLifecycleService.Delta d : pass == 0 ? adds : removes) {
                    String station = stations.stationForOrderItem(d.line(), stationCache);
                    PosPrintJobService.Route route = printJobs.routeForStation(station, routeCache);
                    String key = route.printerId() == null ? "" : route.printerId();
                    Object[] g = groups.computeIfAbsent(key, k -> new Object[] {route, station, new ArrayList<>(),
                            new ArrayList<>()});
                    @SuppressWarnings("unchecked")
                    List<PosPrintLifecycleService.Delta> bucket = (List<PosPrintLifecycleService.Delta>) g[2 + pass];
                    bucket.add(d);
                }
            }
            List<String> jobIds = new ArrayList<>();
            List<String> texts = new ArrayList<>();
            for (Object[] g : groups.values()) {
                PosPrintJobService.Route route = (PosPrintJobService.Route) g[0];
                @SuppressWarnings("unchecked")
                List<PosPrintLifecycleService.Delta> ga = (List<PosPrintLifecycleService.Delta>) g[2];
                @SuppressWarnings("unchecked")
                List<PosPrintLifecycleService.Delta> gr = (List<PosPrintLifecycleService.Delta>) g[3];
                String text = !ga.isEmpty() ? buildTextKot(oid, kotNumber, ga, gr) : buildTextCancelKot(oid, kotNumber, gr);
                if (route.printerId() != null && route.name() != null) {
                    text = "STATION: " + route.name() + "\n" + text;
                }
                texts.add(text);
                jobIds.add(printJobs.enqueue(oid, branchId, (String) g[1], route, ga.isEmpty() ? "kot_cancel" : "kot",
                        kotNumber, text, userId));
            }
            return new Claim(kotNumber, changed.size(), jobIds, texts, adds.isEmpty());
        });
        if (claim == null) {
            return Obj.of("ok", true, "backend", "none", "message", "No new kitchen items to print", "printedCount", 0);
        }
        String text = String.join("\n\n", claim.texts());
        List<Map<String, Object>> rows = printJobs.deliverNow(claim.jobIds());
        List<String> statuses = rows.stream().map(r -> (String) r.get("status")).toList();
        boolean allUnrouted = statuses.stream().allMatch("unrouted"::equals);
        boolean done = statuses.stream().allMatch(st -> "printed".equals(st) || "unrouted".equals(st));
        String printStatus = allUnrouted ? "unrouted" : done ? "printed"
                : statuses.contains("failed") ? "failed" : "queued";
        // Review #109: a delivered job writes its print log when it reaches printed (here, on a later retry, or on a
        // relay ack); only a console-only KOT is logged here, as before.
        if (allUnrouted) {
            printLifecycle.recordPrintLog(orgId, oid, claim.cancelOnly() ? "CANCEL" : "KOT", userId);
        }
        Map<String, Object> out;
        if (allUnrouted) {
            log.warn("[POS] No printer configured; KOT #{}:\n{}", claim.kotNumber(), text);
            out = Obj.of("ok", true, "backend", "console", "message", "No printer; KOT logged to server console.");
        } else {
            boolean relay = rows.stream().anyMatch(r -> "relay".equals(r.get("deliveryMode")));
            String backend = relay ? "relay" : rows.stream().anyMatch(r -> r.get("printerId") == null
                    && !"none".equals(r.get("deliveryMode"))) ? resolvePrintTarget().backend() : "escpos";
            String error = rows.stream().map(r -> (String) r.get("lastError")).filter(e -> e != null && !e.isBlank())
                    .findFirst().orElse(null);
            // Review #109: a ticket queued for its relay, with no error, is the normal outcome, so it answers ok and
            // older clients do not report an error. A failure or a server printer that missed stays ok:false.
            boolean relayQueued = !done && error == null && rows.stream().allMatch(r -> "printed".equals(r.get("status"))
                    || "unrouted".equals(r.get("status")) || ("queued".equals(r.get("status"))
                            && "relay".equals(r.get("deliveryMode"))));
            out = Obj.of("ok", done || relayQueued, "backend", backend);
            if (relayQueued) {
                out.put("message", "Kitchen ticket sent to its relay printer");
            } else if (!done) {
                out.put("message", error != null ? "Kitchen ticket queued, not printed yet: " + error
                        : "Kitchen ticket queued for its printer");
            }
        }
        out.put("kotNumber", claim.kotNumber());
        out.put("text", text);
        out.put("printedCount", claim.printedCount());
        out.put("printJobIds", claim.jobIds());
        out.put("printStatus", printStatus);
        return out;
    }

    private static boolean kotEligible(Map<String, Object> l) {
        return PosSql.truthy(l.get("productId")) || PosSql.truthy(l.get("menuItemId")) || PosSql.truthy(l.get("comboId"));
    }

    public String buildTextKot(String invoiceId, int kotNumber, List<PosPrintLifecycleService.Delta> addLines,
            List<PosPrintLifecycleService.Delta> removeLines) {
        Map<String, Object> inv = resolveInvoice(invoiceId);
        Map<String, Object> header = header();
        int r = TICKET_W;
        List<String> lines = new ArrayList<>();
        boolean isInitial = kotNumber <= 1 && removeLines.isEmpty();
        lines.add("=".repeat(r));
        lines.add(h(header, "businessName", "").toUpperCase());
        lines.add("");
        lines.add(isInitial ? "*** KITCHEN ORDER TICKET ***" : "*** ADDITIONAL KOT ***");
        lines.add("KOT: #" + padStart(String.valueOf(kotNumber), 3, '0'));
        lines.add("Order: #" + inv.get("documentNumber"));
        lines.add(ticketDate(Instant.now()));
        if (PosSql.truthy(inv.get("orderType"))) {
            lines.add("Type: " + ORDER_TYPE_LABELS.getOrDefault(inv.get("orderType").toString(), inv.get("orderType").toString()));
        }
        if (PosSql.truthy(inv.get("tableName"))) {
            lines.add("Table: " + inv.get("tableName"));
        }
        lines.add("");
        lines.add(" " + padStart("Qty", 3) + "  Item");
        lines.add("-".repeat(r));
        for (PosPrintLifecycleService.Delta d : addLines) {
            Map<String, Object> line = d.line();
            double qty = num(line.get("quantity"));
            String mark = d.delta() >= qty ? "x" + JsFormat.str(qty) : "+" + JsFormat.str(d.delta());
            lines.add(" " + padStart(mark, 3) + "  " + slice(str(line.get("description")), r - 7));
            if (PosSql.truthy(line.get("variantName"))) {
                lines.add("        " + slice(line.get("variantName").toString(), r - 9));
            }
            for (Object a : PosSql.list(line.get("accompanimentNames"))) {
                lines.add("        + " + slice(String.valueOf(a), r - 11));
            }
            for (Object o : PosSql.list(line.get("modifiers"))) {
                Map<String, Object> m = PosSql.map(o);
                Object name = m.get("kitchenPrintName") != null ? m.get("kitchenPrintName") : m.get("name");
                lines.add("        " + slice(str(name), r - 9));
            }
            if (PosSql.truthy(line.get("note"))) {
                lines.add("        ! " + slice(line.get("note").toString(), r - 11));
            }
        }
        if (!removeLines.isEmpty()) {
            lines.add("-".repeat(r));
            lines.add("CANCELLED:");
            for (PosPrintLifecycleService.Delta d : removeLines) {
                lines.add(" " + padStart("-" + JsFormat.str(d.delta()), 3) + "  " + slice(str(d.line().get("description")), r - 7));
            }
        }
        if (addLines.isEmpty() && removeLines.isEmpty()) {
            lines.add("  (no changes)");
        }
        lines.add("-".repeat(r));
        lines.add("");
        lines.add(padStart("Prepare and serve with care", r));
        return String.join("\n", lines);
    }

    private static String str(Object v) {
        return v == null ? "" : v.toString();
    }

    public String buildTextCancelKot(String invoiceId, int kotNumber, List<PosPrintLifecycleService.Delta> removeLines) {
        Map<String, Object> inv = resolveInvoice(invoiceId);
        Map<String, Object> header = header();
        int r = TICKET_W;
        List<String> lines = new ArrayList<>();
        lines.add("=".repeat(r));
        lines.add(h(header, "businessName", "").toUpperCase());
        lines.add("");
        lines.add("*** CANCEL KOT ***");
        lines.add("KOT: #" + padStart(String.valueOf(kotNumber), 3, '0'));
        lines.add("Order: #" + inv.get("documentNumber"));
        lines.add(ticketDate(Instant.now()));
        if (PosSql.truthy(inv.get("tableName"))) {
            lines.add("Table: " + inv.get("tableName"));
        }
        lines.add("");
        lines.add(" " + padStart("Qty", 3) + "  Item");
        lines.add("-".repeat(r));
        for (PosPrintLifecycleService.Delta d : removeLines) {
            lines.add(" " + padStart("-" + JsFormat.str(d.delta()), 3) + "  " + slice(str(d.line().get("description")), r - 7));
            if (PosSql.truthy(d.line().get("variantName"))) {
                lines.add("        " + slice(d.line().get("variantName").toString(), r - 9));
            }
        }
        lines.add("-".repeat(r));
        lines.add("");
        lines.add(padStart("VOID / REDUCE", r));
        return String.join("\n", lines);
    }

    // ─────────────────────────── bills ───────────────────────────

    private int billPrintCount(String id) {
        Integer inv = jdbc.sql("SELECT \"billPrintCount\" FROM \"Invoice\" WHERE id = ? AND \"organizationId\" = ?")
                .params(id, org()).query(Integer.class).optional().orElse(null);
        if (inv != null) {
            return inv;
        }
        return jdbc.sql("SELECT \"billPrintCount\" FROM \"Order\" WHERE id = ? AND \"organizationId\" = ?")
                .params(id, org()).query(Integer.class).optional().orElse(0);
    }

    /** Closing statement on demand (session must be closed). */
    public Map<String, Object> printClosingStatement(String sessionId, String text) {
        String status = jdbc.sql("SELECT status::text FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ?")
                .params(sessionId, org()).query(String.class).optional().orElse(null);
        if (status == null) {
            throw ApiException.notFound("Cash session not found");
        }
        if ("open".equals(status)) {
            throw ApiException.badRequest("The shift is still open; close it before printing the closing statement.");
        }
        Target target = resolvePrintTarget();
        if ("none".equals(target.kind())) {
            log.warn("[POS] No printer configured; closing statement:\n{}", text);
            return Obj.of("ok", true, "backend", "console", "message",
                    "No printer configured; closing statement logged to server console.");
        }
        try {
            sendRaw(target, ticketBytes(text));
            return Obj.of("ok", true, "backend", target.backend());
        } catch (IOException | RuntimeException e) {
            log.warn("[POS] Printer unreachable; closing statement not printed: {}", e.getMessage());
            return Obj.of("ok", false, "backend", target.backend(), "message",
                    e.getMessage() == null ? "printer error" : e.getMessage());
        }
    }

    public Map<String, Object> printBill(String invoiceId, String userId, boolean isReprint) {
        if (!isReprint && billPrintCount(invoiceId) > 0) {
            throw ApiException.forbidden("Bill already printed. Use the reprint endpoint (Admin/Manager only, with a reason).");
        }
        String text = buildTextBill(invoiceId, isReprint);
        String orgId = org();
        printLifecycle.markBillPrinted(invoiceId, userId);
        printLifecycle.markLinesBilled(invoiceId, userId);
        Target target = resolvePrintTarget();
        if ("none".equals(target.kind())) {
            log.warn("[POS] No printer configured; bill:\n{}", text);
            printLifecycle.recordPrintLog(orgId, invoiceId, "BILL", userId);
            return Obj.of("ok", true, "backend", "console", "message", "No printer configured; bill logged to server console.");
        }
        try {
            sendRaw(target, ticketBytes(text));
            printLifecycle.recordPrintLog(orgId, invoiceId, "BILL", userId);
            return Obj.of("ok", true, "backend", target.backend());
        } catch (IOException | RuntimeException e) {
            log.warn("[POS] Printer unreachable; bill fallback: {}", e.getMessage());
            return Obj.of("ok", false, "backend", "escpos", "message",
                    e.getMessage() == null ? "printer error; bill fallback" : e.getMessage());
        }
    }

    /** Quantities that have not appeared on a previous bill. */
    private List<Map<String, Object>> getUnbilledLines(String recordId) {
        String orgId = org();
        if (jdbc.sql("SELECT count(*) FROM \"Document\" WHERE id = ? AND \"organizationId\" = ?").params(recordId, orgId)
                .query(Long.class).single() > 0) {
            return SqlRows.list(com.inventoryerp.documents.domain.DocumentLine.class, jdbc.sql("SELECT * FROM \"DocumentLine\""
                    + " WHERE \"documentId\" = ? AND \"organizationId\" = ? AND \"billPrintedAt\" IS NULL"
                    + " ORDER BY \"lineNumber\" ASC").params(recordId, orgId));
        }
        if (jdbc.sql("SELECT count(*) FROM \"Order\" WHERE id = ? AND \"organizationId\" = ?").params(recordId, orgId)
                .query(Long.class).single() == 0) {
            return new ArrayList<>();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> line : db.list(OrderItem.class, "\"orderId\" = ? AND cancelled = false"
                + " ORDER BY \"lineNumber\" ASC", recordId)) {
            double q = Math.max(0, num(line.get("quantity")) - num(line.get("billPrintedQty")));
            if (q > 0.000001) {
                Map<String, Object> l = new LinkedHashMap<>(line);
                l.put("quantity", q);
                out.add(l);
            }
        }
        return out;
    }

    public Map<String, Object> printAdditionalBill(String invoiceId, String userId) {
        String orgId = org();
        int copyNumber = billPrintCount(invoiceId) + 1;
        List<Map<String, Object>> unbilled = tx.execute(st -> {
            if (jdbc.sql("SELECT count(*) FROM \"Order\" WHERE id = ? AND \"organizationId\" = ?").params(invoiceId, orgId)
                    .query(Long.class).single() > 0) {
                jdbc.sql("SELECT id FROM \"Order\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(invoiceId, orgId)
                        .query().listOfRows();
            }
            List<Map<String, Object>> delta = getUnbilledLines(invoiceId);
            if (delta.isEmpty()) {
                throw ApiException.badRequest(
                        "No additional items to bill. All items have already appeared on a previous bill.");
            }
            printLifecycle.markBillPrinted(invoiceId, userId);
            printLifecycle.markLinesBilled(invoiceId, userId);
            return delta;
        });
        Map<String, Object> inv = resolveInvoice(invoiceId);
        Map<String, Object> header = header();
        List<String> lines = new ArrayList<>();
        lines.add("*** ADDITIONAL BILL ***");
        lines.addAll(ticketHeader(header));
        lines.add("Bill: #" + inv.get("documentNumber"));
        if (copyNumber > 1) {
            lines.add("Copy: #" + copyNumber);
        }
        lines.add(ticketDate(instant(inv.get("issueDate"))));
        if (PosSql.truthy(inv.get("orderType"))) {
            lines.add("Order: " + ORDER_TYPE_LABELS.getOrDefault(inv.get("orderType").toString(), inv.get("orderType").toString()));
        }
        if (PosSql.truthy(inv.get("tableName"))) {
            lines.add("Table: " + inv.get("tableName"));
        }
        lines.add("");
        ReceiptLayout.Columns columns = TICKET_COLUMNS.fitting(unbilled);
        lines.add(columns.header());
        lines.add("-".repeat(TICKET_W));
        double additionalSubtotal = 0;
        for (Map<String, Object> ln : unbilled) {
            additionalSubtotal += num(ln.get("quantity")) * num(ln.get("unitPrice")) * (1 - num(ln.get("discountPercent")) / 100);
        }
        lines.addAll(itemBlock(unbilled, columns, TICKET_W));
        if (unbilled.isEmpty()) {
            lines.add("  (no additional items)");
        }
        double previousSubtotal = Math.max(0, num(inv.get("subtotal")) - additionalSubtotal);
        double grandTotal = num(inv.get("totalAmount"));
        lines.add("");
        lines.add("");
        lines.add("-".repeat(TICKET_W));
        lines.add(two("Additional Total:", ugx(additionalSubtotal), TICKET_W));
        lines.add(two("Previous Total:", ugx(previousSubtotal), TICKET_W));
        lines.add("=".repeat(TICKET_W));
        lines.addAll(totalRows(inv, PosSql.js(grandTotal), TICKET_W, "GRAND TOTAL DUE:"));
        lines.add("-".repeat(TICKET_W));
        lines.add("");
        lines.add("");
        lines.add(padStart("Thank you for your patience!", TICKET_W));
        String text = String.join("\n", lines);
        Map<String, Object> totals = Obj.of("copyNumber", copyNumber, "grandTotal", PosSql.js(grandTotal),
                "additionalSubtotal", PosSql.js(additionalSubtotal), "previousSubtotal", PosSql.js(previousSubtotal));
        Target target = resolvePrintTarget();
        if ("none".equals(target.kind())) {
            log.warn("[POS] No printer configured; additional bill:\n{}", text);
            printLifecycle.recordPrintLog(orgId, invoiceId, "BILL", userId, "PRINT", 1, null, null, null, null);
            return Obj.merge(Obj.of("ok", true, "backend", "console", "message",
                    "No printer configured; additional bill logged to server console."), totals);
        }
        try {
            sendRaw(target, ticketBytes(text));
            printLifecycle.recordPrintLog(orgId, invoiceId, "BILL", userId, "PRINT", 1, null, null, null, null);
            return Obj.merge(Obj.of("ok", true, "backend", target.backend()), totals);
        } catch (IOException | RuntimeException e) {
            log.warn("[POS] Printer unreachable; additional bill fallback: {}", e.getMessage());
            return Obj.merge(Obj.of("ok", false, "backend", "escpos", "message",
                    e.getMessage() == null ? "printer error" : e.getMessage()), totals);
        }
    }

    // ─────────────────────────── receipts ───────────────────────────

    public Map<String, Object> printReceipt(String invoiceId, String userId, boolean isReprint) {
        String orgId = org();
        if (!isReprint) {
            Integer count = jdbc.sql("SELECT \"receiptPrintCount\" FROM \"Invoice\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(invoiceId, orgId).query(Integer.class).optional().orElse(0);
            if (count > 0) {
                throw ApiException.forbidden(
                        "Receipt already printed. Use the reprint endpoint (Admin/Manager only, with a reason).");
            }
        }
        // Both copies render the same resolution: marking the receipt printed only bumps its print counters.
        Map<String, Object> inv = resolveInvoice(invoiceId);
        String customerText = buildTextReceipt(inv, isReprint, "CUSTOMER COPY");
        if (isReprint) {
            printLifecycle.markReceiptPrinted(invoiceId, userId);
        } else if (!printLifecycle.claimOriginalReceipt(invoiceId, userId)) {
            throw ApiException.forbidden(
                    "Receipt already printed. Use the reprint endpoint (Admin/Manager only, with a reason).");
        }
        boolean printCashierCopy = !"false".equals(settingValue("pos.printCashierCopy"));
        String merchantText = printCashierCopy ? buildTextReceipt(inv, isReprint, "CASHIER COPY") : null;
        int copies = merchantText != null ? 2 : 1;
        Target target = resolvePrintTarget();
        if ("none".equals(target.kind())) {
            log.debug("[POS] No printer configured; the till prints receipt {}", inv.get("documentNumber"));
            printLifecycle.recordPrintLog(orgId, invoiceId, "RECEIPT", userId, null, copies, null, null, null, null);
            return Obj.of("ok", true, "backend", "console", "message", "No printer configured; " + copies + " receipt cop"
                    + (copies > 1 ? "ies" : "y") + " logged to server console.",
                    "html", buildHtmlReceipt(inv, isReprint, null)); // the till prints it on its own printer
        }
        try {
            boolean shouldKick = !"false".equals(settingValue("pos.kickDrawerOnPrint"));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] feed = feedBuffer();
            out.writeBytes(toPrinterAscii(customerText).getBytes(StandardCharsets.US_ASCII));
            out.writeBytes(feed);
            out.writeBytes(CUT);
            if (merchantText != null) {
                out.writeBytes(toPrinterAscii(merchantText).getBytes(StandardCharsets.US_ASCII));
                out.writeBytes(feed);
                out.writeBytes(CUT);
            }
            if (shouldKick) {
                out.writeBytes(new byte[] {0x1B, 0x70, 0x00, 0x19, (byte) 0xFA});
            }
            sendRaw(target, out.toByteArray());
            silentSince.remove(target);
            printLifecycle.recordPrintLog(orgId, invoiceId, "RECEIPT", userId, null, copies, null, null, null, null);
            Map<String, Object> res = Obj.of("ok", true, "backend", target.backend());
            if (merchantText != null) {
                res.put("message", "Customer + cashier copies printed");
            }
            return res;
        } catch (IOException | RuntimeException e) {
            log.warn("[POS] Printer unreachable; receipt fallback: {}", e.getMessage());
            return Obj.of("ok", false, "backend", "escpos", "message", e.getMessage() == null ? "printer error"
                    : e.getMessage(), "html", buildHtmlReceipt(inv, isReprint, null));
        }
    }

    /**
     * The receipt as its sale is paid, on the shop's network printer. Nest counted it as printed even when the server
     * had no printer, or could not reach it: the till was then refused the one original ("Receipt already printed"),
     * and with a server in the cloud no cashier ever got a receipt on paper. Now it counts only once it is printed.
     *
     * <p>After a printer did not answer, the sales of the next minute do not wait for it: the till prints them itself or
     * the cashier presses Print, which always tries the printer.
     */
    public void printWithSale(String invoiceId, String userId) {
        Target printer = resolvePrintTarget();
        Instant silent = silentSince.get(printer);
        if ("none".equals(printer.kind()) || (silent != null && silent.plus(LEAVE_ALONE).isAfter(Instant.now()))) {
            return;
        }
        if (Boolean.FALSE.equals(printReceipt(invoiceId, userId, false).get("ok"))) {
            silentSince.put(printer, Instant.now());
            printLifecycle.releaseOriginalReceipt(invoiceId);
        }
    }

    /**
     * {@code POST :id/reprint} / {@code :id/reprint-bill}: Admin/Manager only, then a REPRINT print log with the
     * reason and an audit row ({@code kind} = {@code RECEIPT} or {@code BILL}).
     */
    public Map<String, Object> reprint(String invoiceId, String kind, String reason) {
        String userId = user();
        assertCanReprint(userId);
        Map<String, Object> r = "BILL".equals(kind) ? printBill(invoiceId, userId, true)
                : printReceipt(invoiceId, userId, true);
        printLifecycle.recordPrintLog(org(), invoiceId, kind, userId, "REPRINT", null, reason, null, null, null);
        Map<String, Object> newValues = new LinkedHashMap<>();
        newValues.put("kind", kind);
        newValues.put("reason", reason);
        newValues.put("printedById", userId);
        audit.record(AuditInput.of("Document", invoiceId, "reprint", null, newValues));
        return r;
    }

    public Map<String, Object> listReceipts(int page, int pageSize, String search, String paymentMode,
            String settlementStatus, String dateFrom, String dateTo, String kind) {
        if ("all".equals(kind) || "payment".equals(kind)) {
            return listWithPayments(page, pageSize, search, paymentMode, settlementStatus, dateFrom, dateTo,
                    "all".equals(kind));
        }
        List<Object> params = new ArrayList<>();
        String where = salesWhere(params, search, paymentMode, settlementStatus, dateFrom, dateTo);
        List<Object> pp = new ArrayList<>(params);
        pp.add(pageSize);
        pp.add((page - 1) * pageSize);
        List<Map<String, Object>> data = saleRows("WHERE " + where + " ORDER BY i.\"createdAt\" DESC LIMIT ? OFFSET ?", pp);
        long total = jdbc.sql("SELECT count(*) FROM \"Invoice\" i WHERE " + where).params(params).query(Long.class).single();
        return Obj.of("data", data, "meta", meta(page, pageSize, total));
    }

    private static Map<String, Object> meta(int page, int pageSize, long total) {
        return Obj.of("page", page, "pageSize", pageSize, "total", total,
                "totalPages", Math.max(1, (long) Math.ceil(total / (double) pageSize)));
    }

    /** The sales the filters of the receipts page leave; adds what they ask for to {@code params}. */
    private String salesWhere(List<Object> params, String search, String paymentMode, String settlementStatus,
            String dateFrom, String dateTo) {
        String orgId = org();
        StringBuilder where = new StringBuilder("i.\"organizationId\" = ?");
        params.add(orgId);
        if (search != null && !search.trim().isEmpty()) {
            String q = search.trim();
            List<String> partnerIds = jdbc.sql("SELECT id FROM \"Partner\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL"
                    + " AND name ILIKE ? LIMIT 500").params(orgId, PosSql.contains(q)).query(String.class).list();
            where.append(" AND (i.\"invoiceNumber\" ILIKE ?");
            params.add(PosSql.contains(q));
            if (!partnerIds.isEmpty()) {
                where.append(" OR i.\"partnerId\" IN (").append(PosSql.marks(partnerIds.size())).append(")");
                params.addAll(partnerIds);
            }
            where.append(")");
        }
        if (paymentMode != null && RECEIPT_PAYMENT_MODES.contains(paymentMode)) {
            where.append(" AND i.\"paymentMode\" = ?::\"InvoicePaymentMode\"");
            params.add(paymentMode);
        }
        if (settlementStatus != null && RECEIPT_SETTLEMENT_STATUSES.contains(settlementStatus)) {
            where.append(" AND i.\"settlementStatus\" = ?::\"InvoiceSettlementStatus\"");
            params.add(settlementStatus);
        }
        Instant from = validDate(dateFrom);
        Instant to = validDate(dateTo);
        if (from != null) {
            where.append(" AND i.\"issueDate\" >= ?");
            params.add(SqlRows.ts(BusinessZone.from(from)));
        }
        if (to != null) {
            where.append(" AND i.\"issueDate\" < ?");
            params.add(SqlRows.ts(BusinessZone.end(BusinessZone.day(BusinessZone.until(to)))));
        }
        return where.toString();
    }

    /** The rows of the sales {@code tail} (its WHERE, order and page) names. */
    private List<Map<String, Object>> saleRows(String tail, List<Object> params) {
        String orgId = org();
        List<Map<String, Object>> items = SqlRows.list(jdbc.sql("SELECT i.id, i.\"invoiceNumber\", i.\"issueDate\","
                + " i.\"totalAmount\", i.\"amountPaid\", i.\"amountResidual\", i.subtotal, i.\"discountTotal\","
                + " i.\"paymentStatus\"::text AS \"paymentStatus\", i.\"paymentMode\"::text AS \"paymentMode\","
                + " i.\"settlementStatus\"::text AS \"settlementStatus\", i.status::text AS status, i.\"partnerId\","
                + " (SELECT o.\"orderType\"::text FROM \"Order\" o WHERE o.\"invoiceId\" = i.id LIMIT 1) AS \"orderType\","
                // what was sold: the rows of a service charge and of a cash rounding are no items
                + " (SELECT count(*) FROM \"InvoiceItem\" ii WHERE ii.\"invoiceId\" = i.id AND ii.\"lineKind\" IS NULL)"
                + " AS \"itemCount\""
                + " FROM \"Invoice\" i " + tail).params(params));
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> i : items) {
            Map<String, Object> partner = i.get("partnerId") == null ? null : SqlRows.one(jdbc.sql("SELECT id, name FROM"
                    + " \"Partner\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(i.get("partnerId"), orgId));
            data.add(Obj.of("id", i.get("id"), "documentNumber", i.get("invoiceNumber"), "issueDate", i.get("issueDate"),
                    "totalAmount", i.get("totalAmount"), "amountPaid", i.get("amountPaid"),
                    "amountResidual", i.get("amountResidual"), "subtotal", i.get("subtotal"),
                    "discountTotal", i.get("discountTotal"), "paymentStatus", i.get("paymentStatus"),
                    "paymentMode", i.get("paymentMode"), "settlementStatus", i.get("settlementStatus"),
                    "status", i.get("status"), "partnerId", i.get("partnerId"), "partner", partner,
                    "orderType", i.get("orderType"), "itemCount", i.get("itemCount")));
        }
        return data;
    }

    /**
     * Receipts with the payments taken later on a sale on account, newest first ({@code kind=all}), or those payments
     * alone ({@code kind=payment}). A credit sale is listed on the day it was sold; what the customer pays on it is a
     * receipt of its own, with its own number, day, method and amount. Not in Nest: without {@code kind} the answer is
     * the list of sales, as before.
     */
    private Map<String, Object> listWithPayments(int page, int pageSize, String search, String paymentMode,
            String settlementStatus, String dateFrom, String dateTo, boolean withSales) {
        List<Object> params = new ArrayList<>();
        String rows = "SELECT a.id, 'payment' AS kind, p.\"createdAt\" AS at " + PAYMENTS_ON_ACCOUNT + " WHERE "
                + paymentsWhere(params, search, paymentMode, settlementStatus, dateFrom, dateTo);
        if (withSales) {
            List<Object> own = new ArrayList<>();
            rows = "SELECT i.id, 'sale' AS kind, i.\"createdAt\" AS at FROM \"Invoice\" i WHERE "
                    + salesWhere(own, search, paymentMode, settlementStatus, dateFrom, dateTo) + " UNION ALL " + rows;
            params.addAll(0, own);
        }
        long total = jdbc.sql("SELECT count(*) FROM (" + rows + ") r").params(params).query(Long.class).single();
        params.add(pageSize);
        params.add((page - 1) * pageSize);
        List<String> order = new ArrayList<>();
        List<Object> sales = new ArrayList<>();
        List<Object> payments = new ArrayList<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT id, kind FROM (" + rows
                + ") r ORDER BY at DESC, id LIMIT ? OFFSET ?").params(params))) {
            order.add((String) r.get("id"));
            ("sale".equals(r.get("kind")) ? sales : payments).add(r.get("id"));
        }
        Map<Object, Map<String, Object>> byId = new HashMap<>();
        if (!sales.isEmpty()) {
            for (Map<String, Object> m : saleRows("WHERE i.id IN (" + PosSql.marks(sales.size()) + ")", sales)) {
                m.put("kind", "sale");
                byId.put(m.get("id"), m);
            }
        }
        if (!payments.isEmpty()) {
            paymentRows(payments).forEach(m -> byId.put(m.get("id"), m));
        }
        return Obj.of("data", order.stream().map(byId::get).toList(), "meta", meta(page, pageSize, total));
    }

    private static final String PAYMENTS_ON_ACCOUNT = "FROM \"PaymentAllocation\" a JOIN \"Payment\" p ON p.id ="
            + " a.\"paymentId\" JOIN \"Invoice\" i ON i.id = a.\"invoiceId\"";

    /** Where the bill stands: a payment recorded in the back office leaves its own status behind, so by what is open. */
    private static final String BILL_STANDS = "CASE WHEN i.\"settlementStatus\" = 'written_off' THEN 'written_off'"
            + " WHEN i.\"amountResidual\" <= 0 THEN 'settled' ELSE 'partially_settled' END";

    private String paymentsWhere(List<Object> params, String search, String paymentMode, String settlementStatus,
            String dateFrom, String dateTo) {
        StringBuilder where = new StringBuilder("a.\"organizationId\" = ? AND p.\"organizationId\" = a.\"organizationId\""
                + " AND i.\"organizationId\" = a.\"organizationId\" AND p.direction = 'inbound' AND p.status <> 'cancelled'"
                + " AND i.\"paymentMode\" = 'credit'");
        params.add(org());
        if (search != null && !search.trim().isEmpty()) {
            String q = PosSql.contains(search.trim());
            where.append(" AND (p.\"paymentNumber\" ILIKE ? OR i.\"invoiceNumber\" ILIKE ? OR EXISTS (SELECT 1 FROM"
                    + " \"Partner\" c WHERE c.id = i.\"partnerId\" AND c.\"deletedAt\" IS NULL AND c.name ILIKE ?))");
            params.addAll(List.of(q, q, q));
        }
        if (paymentMode != null && RECEIPT_PAYMENT_MODES.contains(paymentMode)) {
            where.append(" AND p.\"paymentMethod\" = ?");
            params.add(paymentMode);
        }
        if (settlementStatus != null && RECEIPT_SETTLEMENT_STATUSES.contains(settlementStatus)) {
            where.append(" AND ").append(BILL_STANDS).append(" = ?");
            params.add(settlementStatus);
        }
        Instant from = validDate(dateFrom);
        Instant to = validDate(dateTo);
        if (from != null) {
            where.append(" AND p.\"paymentDate\" >= ?");
            params.add(SqlRows.ts(BusinessZone.from(from)));
        }
        if (to != null) {
            where.append(" AND p.\"paymentDate\" < ?");
            params.add(SqlRows.ts(BusinessZone.end(BusinessZone.day(BusinessZone.until(to)))));
        }
        return where.toString();
    }

    private List<Map<String, Object>> paymentRows(List<Object> ids) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT a.id, i.id AS \"invoiceId\", i.\"invoiceNumber\","
                + " p.\"paymentNumber\", p.\"paymentDate\", p.\"paymentMethod\", a.amount, i.\"amountResidual\","
                + " i.\"paymentStatus\"::text AS \"paymentStatus\", " + BILL_STANDS + " AS stands, i.status::text AS status,"
                + " i.\"partnerId\", c.name AS \"partnerName\", p.\"tenderCurrencyId\", p.\"tenderAmount\","
                + " p.amount AS \"paymentAmount\" " + PAYMENTS_ON_ACCOUNT + " LEFT JOIN \"Partner\" c ON c.id ="
                + " i.\"partnerId\" AND c.\"deletedAt\" IS NULL WHERE a.id IN (" + PosSql.marks(ids.size()) + ")").params(ids))) {
            Map<String, Object> m = Obj.of("id", r.get("id"), "kind", "payment", "documentNumber", r.get("paymentNumber"),
                    "invoiceId", r.get("invoiceId"), "invoiceNumber", r.get("invoiceNumber"),
                    "issueDate", r.get("paymentDate"), "totalAmount", r.get("amount"), "amountPaid", r.get("amount"),
                    "amountResidual", r.get("amountResidual"), "paymentStatus", r.get("paymentStatus"),
                    "paymentMode", r.get("paymentMethod"), "settlementStatus", r.get("stands"),
                    "status", r.get("status"), "partnerId", r.get("partnerId"),
                    "partner", r.get("partnerName") == null ? null
                            : Obj.of("id", r.get("partnerId"), "name", r.get("partnerName")));
            // ADR-S106: what was handed over, when it was another currency and all of it went to this bill
            if (r.get("tenderCurrencyId") != null && PosSql.dec(r.get("amount")).compareTo(PosSql.dec(r.get("paymentAmount"))) == 0) {
                m.put("tenderCurrency", r.get("tenderCurrencyId"));
                m.put("tenderAmount", r.get("tenderAmount"));
            }
            out.add(m);
        }
        return out;
    }

    private static Instant validDate(String v) {
        if (v == null || v.isEmpty()) {
            return null;
        }
        try {
            return PosSql.date(v);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private TillCashBook cashBook;

    /** ADR-S106 section 20 (setter: keeps the constructor unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setCashBook(TillCashBook cashBook) {
        this.cashBook = cashBook;
    }

    /**
     * The receipt as its page shows it. For a till that takes more than one currency it also names all money that
     * changed hands for the bill, per currency ({@link TillCashBook#bill}); the printed receipt is unchanged.
     */
    public Map<String, Object> getReceiptDetail(String invoiceId) {
        Map<String, Object> receipt = resolveInvoice(invoiceId);
        receipt.putAll(cashBook.bill(org(), invoiceId));
        return receipt;
    }
}
