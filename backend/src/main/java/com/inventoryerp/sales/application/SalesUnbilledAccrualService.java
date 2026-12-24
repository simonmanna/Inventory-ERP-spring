package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;

import com.inventoryerp.accounting.application.AccountDeterminationService;
import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.AccountingDay;
import com.inventoryerp.accounting.application.CurrencyService;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.sequence.SequenceService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ADR-S094 C7b (AD-3 = period-end accrual): revenue of goods that left by a period end without being invoiced by then.
 *
 * <p>Per sale line, with every figure taken as of the end of the period-end day (organization time zone), so the run
 * can be made days later and still describe that day:
 * <pre>
 *   A = max(D − R − W − N, 0)
 * </pre>
 * {@code D} = net dispatched (trip loads dispatched by then, less what came back on them by then), {@code R} = goods
 * received back on returns by then (received − rejected), {@code W} = quantities credited without a return (claims
 * closed by then) and {@code N} = net invoiced (regular invoice links less credit-note links of documents whose journal
 * was posted by then and not reversed by then). It is the mirror of the C2b deferral ({@code T}): a line is either
 * invoiced ahead of its deliveries (deferred) or delivered ahead of its invoices (accrued), never both. Deliveries that
 * a historical Fleet goods invoice bills outside the sale's invoice links are left out.
 *
 * <p>{@code D} is never more than can be invoiced, as {@link SalesFulfilmentService#rebuild} bills: once the proof of
 * delivery is in, what the customer accepted (units damaged, missing or refused are never invoiced); a sale billed as
 * ordered up to its order; an excess over the order only where it is billed; and what was decided by hand.
 *
 * <p>The amount is {@code A} × the line's net unit price ({@code lineSubtotal ÷ quantity}, after line and order
 * discounts, without tax) at the sale's rate. The accrual entry (Dr {@code unbilled_receivable} per customer / Cr the
 * revenue account the invoice will use, no VAT) is dated the period end; its mirror is dated the day after; both are
 * posted in one transaction. One posted accrual per organization and period end; cancelling reverses both entries.
 * Services and lines without a product never accrue (no delivery evidence).
 */
@Service
public class SalesUnbilledAccrualService {

    static final String SOURCE = SalesLedgerReconciliationReports.UNBILLED_ACCRUAL;
    static final String REVERSAL_SOURCE = SalesLedgerReconciliationReports.UNBILLED_ACCRUAL_REVERSAL;

    /** Account of the accrued, not yet invoiced receivable (the code and role the legacy cash-sale accrual uses). */
    static final String UNBILLED_CODE = "1215";

    static final String UNBILLED_KEY = "unbilled_receivable";

    private static final String FIGURES = """
            WITH disp AS (
                   SELECT dl."sourceLineId" AS lid, sum(x.net) AS qty,
                          sum(CASE WHEN t.status IN ('delivered', 'closed') AND COALESCE(t."deliveredAt", t."dispatchedAt") < ?
                                   THEN LEAST(COALESCE(ll."billableQty", ll."deliveredQty", 0), x.net)
                                   ELSE x.net END) AS accepted
                     FROM "FleetLoadLine" ll
                     JOIN "FleetLoad" t ON t.id = ll."loadId"
                     JOIN "FleetDeliveryOrderLine" dl ON dl.id = ll."deliveryOrderLineId"
                     JOIN "FleetDeliveryOrder" fd ON fd.id = dl."deliveryOrderId"
                    CROSS JOIN LATERAL (SELECT COALESCE(ll."dispatchedQty", 0) - CASE WHEN COALESCE(t."returnedAt",
                               t."deliveredAt", t."dispatchedAt") < ? THEN COALESCE(ll."returnedQty", 0) ELSE 0 END AS net) x
                    WHERE fd."organizationId" = ? AND fd."sourceType" = 'sales_order' AND fd.status <> 'cancelled'
                      AND t.status IN ('dispatched', 'in_transit', 'delivered', 'closed', 'returned')
                      AND t."dispatchedAt" < ?
                      AND NOT EXISTS (SELECT 1 FROM "Document" g
                                       WHERE g.id = fd."goodsInvoiceId"
                                         AND g.status::text NOT IN ('draft', 'cancelled', 'rejected')
                                         AND NOT EXISTS (SELECT 1 FROM "SalesInvoiceLink" k
                                                          WHERE k."orderId" = fd."sourceId" AND k."documentId" = g.id))
                    GROUP BY 1),
                 ret AS (
                   SELECT rl."orderLineId" AS lid,
                          sum(CASE WHEN r."physicalReturn" AND r."receivedAt" < ?
                                        AND NOT (r.status = 'closed' AND r.outcome IN ('replacement', 'none')
                                                 AND r."closedAt" < ?)
                                   THEN rl."receivedQty" - COALESCE(rl."rejectedQty", 0) ELSE 0 END) AS returned,
                          sum(CASE WHEN NOT r."physicalReturn" AND r.status = 'closed'
                                        AND r.outcome IN ('credit_note', 'refund') AND r."closedAt" < ?
                                   THEN rl.quantity ELSE 0 END) AS written
                     FROM "SalesReturnLine" rl JOIN "SalesReturn" r ON r.id = rl."returnId"
                    WHERE r."organizationId" = ? AND r.status IN ('received', 'inspected', 'closed')
                    GROUP BY 1),
                 inv AS (
                   SELECT k."orderLineId" AS lid,
                          sum(CASE WHEN k.kind = 'regular' THEN k.quantity ELSE -k.quantity END) AS qty
                     FROM "SalesInvoiceLink" k
                     JOIN "Document" d ON d.id = k."documentId"
                     LEFT JOIN "JournalEntry" e ON e.id = d."journalEntryId"
                     LEFT JOIN "JournalEntry" x ON x.id = e."reversedEntryId"
                    WHERE k."organizationId" = ? AND k.kind IN ('regular', 'credit_note') AND k."orderLineId" IS NOT NULL
                      AND CASE WHEN e.id IS NOT NULL
                               THEN e."postingDate" < ? AND (x.id IS NULL OR x."postingDate" >= ?)
                               ELSE d.status::text IN ('posted', 'paid') AND d."issueDate" < ? END
                    GROUP BY 1)
            SELECT l.id, l."orderId", o.number, o."saleType", o."partnerId", p.name AS "partnerName",
                   o."branchId", br.name AS "branchName", l."productId", pr.name AS "productName", l.description, l.quantity, l."lineSubtotal",
                   o."currencyCode", o."exchangeRate", c."incomeAccountId", disp.qty AS dispatched,
                   CASE WHEN pr."billingBasis" = 'ordered' OR COALESCE(o."billingPolicy", pr."invoicePolicy") = 'ordered'
                             THEN LEAST(disp.qty, l.quantity - l."qtyCancelled")
                        WHEN st."overOrderExcess" = 'absorb' THEN LEAST(disp.accepted, l.quantity - l."qtyCancelled")
                        ELSE disp.accepted END AS billable, own.quantity AS decided,
                   COALESCE(ret.returned, 0) AS returned, COALESCE(ret.written, 0) AS written,
                   COALESCE(inv.qty, 0) AS invoiced
              FROM disp
              JOIN "SalesOrderLine" l ON l.id = disp.lid
              JOIN "SalesOrder" o ON o.id = l."orderId"
              LEFT JOIN ret ON ret.lid = l.id
              LEFT JOIN inv ON inv.lid = l.id
              LEFT JOIN "Partner" p ON p.id = o."partnerId"
              LEFT JOIN "Branch" br ON br.id = o."branchId"
              LEFT JOIN "Product" pr ON pr.id = l."productId"
              LEFT JOIN "ProductCategory" c ON c.id = pr."categoryId"
              LEFT JOIN "SalesSettings" st ON st."organizationId" = o."organizationId"
              LEFT JOIN LATERAL (SELECT f.basis, f.quantity FROM "SalesFulfilmentDecision" f WHERE f."orderLineId" = l.id
                                    AND f."createdAt" < ? ORDER BY f."createdAt" DESC LIMIT 1) own ON own.basis = 'manual'
             WHERE l."organizationId" = ? AND o."deletedAt" IS NULL AND l."productId" IS NOT NULL
               AND l.quantity > 0 AND l."lineSubtotal" > 0
             ORDER BY o.number, l."sortOrder", l.id""";

    private final SalesDb db;
    private final PostingService posting;
    private final AccountResolverService accounts;
    private final AccountDeterminationService determination;
    private final CurrencyService currency;
    private final SequenceService sequence;
    private final AuditService audit;

    public SalesUnbilledAccrualService(SalesDb db, PostingService posting, AccountResolverService accounts,
            AccountDeterminationService determination, CurrencyService currency, SequenceService sequence,
            AuditService audit) {
        this.db = db;
        this.posting = posting;
        this.accounts = accounts;
        this.determination = determination;
        this.currency = currency;
        this.sequence = sequence;
        this.audit = audit;
    }

    /** One sale line's figures as of the period end; {@code quantity} and {@code amount} are what is accrued. */
    record Figure(String orderId, String number, String saleType, String partnerId, String partnerName,
            String branchId, String branchName, String lineId, String productId, String description, String revenueAccountId,
            BigDecimal dispatched, BigDecimal returned, BigDecimal writtenOff, BigDecimal invoiced, BigDecimal quantity,
            String currencyCode, BigDecimal rate, BigDecimal unitAmount, BigDecimal amount) {

        Map<String, Object> json() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("orderId", orderId);
            m.put("number", number);
            m.put("saleType", saleType);
            m.put("partnerId", partnerId);
            m.put("partnerName", partnerName);
            m.put("branchId", branchId);
            m.put("branchName", branchName);
            m.put("orderLineId", lineId);
            m.put("productId", productId);
            m.put("description", description);
            m.put("revenueAccountId", revenueAccountId);
            m.put("qtyDispatched", JsNumbers.js(dispatched));
            m.put("qtyReturned", JsNumbers.js(returned));
            m.put("qtyWrittenOff", JsNumbers.js(writtenOff));
            m.put("qtyInvoiced", JsNumbers.js(invoiced));
            m.put("qtyNotBillable", JsNumbers.js(dispatched.subtract(returned).subtract(writtenOff).subtract(invoiced)
                    .subtract(quantity)));
            m.put("quantity", JsNumbers.js(quantity));
            m.put("currencyCode", currencyCode);
            m.put("exchangeRate", JsNumbers.js(rate));
            m.put("unitAmount", JsNumbers.js(unitAmount));
            m.put("amount", JsNumbers.js(amount));
            m.put("_route", "/sales/orders/" + orderId);
            return m;
        }
    }

    // ------------------------------------------------------------------ reads

    /** What an accrual for {@code periodEnd} would post now, with the accrual already posted for that day, if any. */
    @Transactional(readOnly = true)
    public Map<String, Object> preview(String periodEnd) {
        LocalDate day = periodEnd(periodEnd);
        Valuation v = valuation(day);
        List<Figure> figures = v.figures();
        BigDecimal total = figures.stream().map(Figure::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("periodEnd", day.toString());
        out.put("reverseOn", day.plusDays(1).toString());
        out.put("currencyCode", posting.baseCurrency());
        out.put("amount", JsNumbers.js(total));
        out.put("lineCount", figures.size());
        out.put("lines", figures.stream().map(Figure::json).toList());
        out.put("problems", v.problems());
        Map<String, Object> existing = db.row("SELECT id, number, amount FROM \"SalesUnbilledAccrual\" WHERE"
                + " \"organizationId\" = ? AND \"periodEnd\" = ? AND status = 'posted'", org(), day);
        out.put("existing", existing);
        return out;
    }

    /** Every accrual of the organization, newest period first. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        return db.rows("""
                SELECT a.id, a.number, a."periodEnd"::text AS "periodEnd", a."reverseOn"::text AS "reverseOn", a.status,
                       a."currencyCode", a.amount, a."lineCount", a."journalEntryId", e."entryNumber",
                       a."reversalEntryId", re."entryNumber" AS "reversalEntryNumber", a.notes, a."createdAt",
                       concat_ws(' ', u."firstName", u."lastName") AS "createdByName", a."cancelledAt", a."cancelReason"
                  FROM "SalesUnbilledAccrual" a
                  LEFT JOIN "JournalEntry" e ON e.id = a."journalEntryId"
                  LEFT JOIN "JournalEntry" re ON re.id = a."reversalEntryId"
                  LEFT JOIN "User" u ON u.id = a."createdById"
                 WHERE a."organizationId" = ?
                 ORDER BY a."periodEnd" DESC, a."createdAt" DESC""", org());
    }

    /** One accrual with the sale lines it accrued. */
    @Transactional(readOnly = true)
    public Map<String, Object> get(String id) {
        Map<String, Object> a = db.row("""
                SELECT a.id, a.number, a."periodEnd"::text AS "periodEnd", a."reverseOn"::text AS "reverseOn", a.status,
                       a."currencyCode", a.amount, a."lineCount", a."journalEntryId", e."entryNumber",
                       a."reversalEntryId", re."entryNumber" AS "reversalEntryNumber", a.notes, a."createdAt",
                       concat_ws(' ', u."firstName", u."lastName") AS "createdByName", a."cancelledAt", concat_ws(' ', cu."firstName", cu."lastName") AS "cancelledByName", a."cancelReason"
                  FROM "SalesUnbilledAccrual" a
                  LEFT JOIN "JournalEntry" e ON e.id = a."journalEntryId"
                  LEFT JOIN "JournalEntry" re ON re.id = a."reversalEntryId"
                  LEFT JOIN "User" u ON u.id = a."createdById"
                  LEFT JOIN "User" cu ON cu.id = a."cancelledById"
                 WHERE a.id = ? AND a."organizationId" = ?""", id, org());
        if (a == null) {
            throw ApiException.notFound("Unbilled revenue accrual not found");
        }
        a.put("lines", db.rows("""
                SELECT x."orderId", o.number, o."saleType", x."orderLineId", x."partnerId",
                       p.name AS "partnerName", x."branchId", br.name AS "branchName", x."productId", pr.name AS "productName",
                       l.description, x."revenueAccountId", ac.code AS "revenueAccountCode", x."qtyDispatched",
                       x."qtyReturned", x."qtyWrittenOff", x."qtyInvoiced", x."qtyDispatched" - x."qtyReturned"
                            - x."qtyWrittenOff" - x."qtyInvoiced" - x.quantity AS "qtyNotBillable", x.quantity, x."currencyCode",
                       x."exchangeRate", x."unitAmount", x.amount, '/sales/orders/' || x."orderId" AS "_route"
                  FROM "SalesUnbilledAccrualLine" x
                  JOIN "SalesOrder" o ON o.id = x."orderId"
                  JOIN "SalesOrderLine" l ON l.id = x."orderLineId"
                  LEFT JOIN "Partner" p ON p.id = x."partnerId"
                  LEFT JOIN "Branch" br ON br.id = x."branchId"
                  LEFT JOIN "Product" pr ON pr.id = x."productId"
                  LEFT JOIN "Account" ac ON ac.id = x."revenueAccountId"
                 WHERE x."accrualId" = ? AND x."organizationId" = ?
                 ORDER BY o.number, l."sortOrder", l.id""", id, org()));
        return a;
    }

    // ------------------------------------------------------------------ commands

    /**
     * Accrue the revenue of goods delivered but not invoiced by the end of {@code periodEnd}: the accrual dated that day
     * and its reversal dated {@code reverseOn} (default the next day), in one transaction. Refused when nothing is to
     * accrue or an accrual for that day is already posted.
     */
    @Transactional
    public Map<String, Object> accrue(String periodEnd, String reverseOn, String notes) {
        LocalDate day = periodEnd(periodEnd);
        LocalDate back = reverseOn == null || reverseOn.isBlank() ? day.plusDays(1) : date(reverseOn, "reverseOn");
        if (!back.isAfter(day)) {
            throw ApiException.badRequest("reverseOn must be after periodEnd");
        }
        // One run per organization and day at a time: the second waits here, then finds the first one's accrual.
        db.row("SELECT pg_advisory_xact_lock(hashtext(?))::text AS locked", "sales-unbilled-accrual:" + org() + ":" + day);
        Map<String, Object> existing = db.row("SELECT number FROM \"SalesUnbilledAccrual\" WHERE \"organizationId\" = ?"
                + " AND \"periodEnd\" = ? AND status = 'posted'", org(), day);
        if (existing != null) {
            throw ApiException.conflict("Revenue delivered but not invoiced by " + day + " is already accrued ("
                    + existing.get("number") + "); cancel that accrual first");
        }
        Valuation v = valuation(day);
        if (!v.problems().isEmpty()) {
            throw ApiException.badRequest("Cannot value " + v.problems().size() + " sale line(s) delivered but not"
                    + " invoiced by " + day + ": " + v.problems().getFirst().get("message"));
        }
        List<Figure> figures = v.figures();
        if (figures.isEmpty()) {
            throw ApiException.badRequest("Nothing was delivered without an invoice by " + day);
        }
        String id = SalesDb.newId();
        String number = sequence.next("sales_unbilled_accrual:" + day.getYear(), "UBA-" + day.getYear() + "-", 4);
        String unbilled = accounts.ensureByCode(UNBILLED_CODE, "Unbilled Receivables", "current_asset", UNBILLED_KEY);
        BigDecimal total = BigDecimal.ZERO;
        // Dr per customer and branch, Cr per revenue account, customer and branch: the same rounded amounts on both sides.
        Map<List<String>, BigDecimal> debit = new LinkedHashMap<>();
        Map<List<String>, BigDecimal> credit = new LinkedHashMap<>();
        for (Figure f : figures) {
            total = total.add(f.amount());
            debit.merge(java.util.Arrays.asList(f.partnerId(), f.branchId()), f.amount(), BigDecimal::add);
            credit.merge(java.util.Arrays.asList(f.revenueAccountId(), f.partnerId(), f.branchId()), f.amount(),
                    BigDecimal::add);
        }
        String what = "Delivered, not invoiced at " + day;
        List<Line> accrual = new ArrayList<>();
        List<Line> mirror = new ArrayList<>();
        debit.forEach((k, amount) -> {
            accrual.add(new Line(unbilled, amount, null, k.get(0), what, k.get(1), null, null));
            mirror.add(new Line(unbilled, null, amount, k.get(0), what, k.get(1), null, null));
        });
        credit.forEach((k, amount) -> {
            accrual.add(new Line(k.get(0), null, amount, k.get(1), what, k.get(2), null, null));
            mirror.add(new Line(k.get(0), amount, null, k.get(1), what, k.get(2), null, null));
        });
        db.update("INSERT INTO \"SalesUnbilledAccrual\" (id, \"organizationId\", number, \"periodEnd\", \"reverseOn\","
                + " \"currencyCode\", amount, \"lineCount\", notes, \"createdById\") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, org(), number, day, back, posting.baseCurrency(), total, figures.size(), blank(notes),
                SalesDb.user());
        for (Figure f : figures) {
            db.update("INSERT INTO \"SalesUnbilledAccrualLine\" (id, \"organizationId\", \"accrualId\", \"orderId\","
                    + " \"orderLineId\", \"partnerId\", \"productId\", \"branchId\", \"revenueAccountId\","
                    + " \"qtyDispatched\", \"qtyReturned\", \"qtyWrittenOff\", \"qtyInvoiced\", quantity, \"currencyCode\","
                    + " \"exchangeRate\", \"unitAmount\", amount) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
                    + " ?)", SalesDb.newId(), org(), id, f.orderId(), f.lineId(), f.partnerId(), f.productId(),
                    f.branchId(), f.revenueAccountId(), f.dispatched(), f.returned(), f.writtenOff(), f.invoiced(),
                    f.quantity(), f.currencyCode(), f.rate(), f.unitAmount(), f.amount());
        }
        Map<String, Object> entry = posting.post(new PostingRequest("GEN", ledgerDay(day), "Revenue of goods delivered"
                + " but not invoiced at " + day + " (" + number + ")", null, null, SOURCE, id, null, SOURCE + ":" + id,
                null, null, null, accrual));
        Map<String, Object> reversal = posting.post(new PostingRequest("GEN", ledgerDay(back), "Reversal of the"
                + " unbilled revenue accrual of " + day + " (" + number + ")", null, null, REVERSAL_SOURCE, id, null,
                REVERSAL_SOURCE + ":" + id, null, null, null, mirror));
        db.update("UPDATE \"SalesUnbilledAccrual\" SET \"journalEntryId\" = ?, \"reversalEntryId\" = ? WHERE id = ? AND"
                + " \"organizationId\" = ?", str(entry.get("id")), str(reversal.get("id")), id, org());
        audit.recordInTx(AuditInput.of("SalesUnbilledAccrual", id, "create", null, Obj.of("number", number,
                "periodEnd", day.toString(), "amount", JsNumbers.js(total), "lines", figures.size())));
        return get(id);
    }

    /**
     * Cancel a posted accrual: both its entries are reversed (each on its own date while that period is open, else
     * today), so a new accrual for that day may be posted.
     */
    @Transactional
    public Map<String, Object> cancel(String id, String reason) {
        if (reason == null || reason.isBlank()) {
            throw ApiException.badRequest("A reason is required to cancel an accrual");
        }
        Map<String, Object> a = db.row("SELECT id, number, status, \"journalEntryId\", \"reversalEntryId\" FROM"
                + " \"SalesUnbilledAccrual\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE", id, org());
        if (a == null) {
            throw ApiException.notFound("Unbilled revenue accrual not found");
        }
        if (!"posted".equals(a.get("status"))) {
            throw ApiException.badRequest("Accrual " + a.get("number") + " is already cancelled");
        }
        String why = "Cancel " + a.get("number") + ": " + reason.trim();
        for (String entry : java.util.Arrays.asList(str(a.get("journalEntryId")), str(a.get("reversalEntryId")))) {
            if (entry != null) {
                posting.reverse(entry, null, why);
            }
        }
        db.update("UPDATE \"SalesUnbilledAccrual\" SET status = 'cancelled', \"cancelledAt\" = now(), \"cancelledById\" = ?,"
                + " \"cancelReason\" = ? WHERE id = ? AND \"organizationId\" = ?", SalesDb.user(), reason.trim(), id, org());
        audit.recordInTx(AuditInput.of("SalesUnbilledAccrual", id, "cancel", null, Obj.of("number", a.get("number"),
                "reason", reason.trim())));
        return get(id);
    }

    // ------------------------------------------------------------------ figures

    /** The valued sale lines, and those that cannot be valued (a foreign sale without a rate). */
    record Valuation(List<Figure> figures, List<Map<String, Object>> problems) {}

    /**
     * Every sale line with goods delivered and not invoiced by the end of {@code day}, valued. Only while revenue is
     * recognised at the invoice (the one policy that can be switched on today): under {@code at_ownership_transfer}
     * (P7) delivered goods already carry revenue, and accruing them again would count it twice.
     */
    Valuation valuation(LocalDate day) {
        String policy = db.jdbc().sql("SELECT \"revenueRecognition\" FROM \"SalesSettings\" WHERE \"organizationId\" = ?")
                .param(org()).query(String.class).optional().orElse("at_invoice");
        if (!"at_invoice".equals(policy)) {
            throw ApiException.badRequest("The period-end accrual applies only while revenue is recognised at the"
                    + " invoice");
        }
        ZoneId zone = AccountingDay.zone(db.jdbc(), org());
        Timestamp end = AccountingDay.endExclusiveTs(day, zone);
        int scale = baseScale();
        String base = posting.baseCurrency();
        Map<String, Object> rates = new HashMap<>();
        Map<String, String> revenueAccounts = new HashMap<>();
        List<Figure> out = new ArrayList<>();
        List<Map<String, Object>> problems = new ArrayList<>();
        for (Map<String, Object> r : raw(FIGURES, end, end, org(), end, end, end, end, org(), org(), end, end, end, end,
                org())) {
            BigDecimal dispatched = dec(r.get("dispatched"));
            BigDecimal returned = dec(r.get("returned"));
            BigDecimal written = dec(r.get("written"));
            BigDecimal invoiced = dec(r.get("invoiced"));
            boolean decided = r.get("decided") != null;
            BigDecimal due = (decided ? dispatched : dec(r.get("billable"))).subtract(returned).subtract(written);
            BigDecimal qty = (decided ? due.min(dec(r.get("decided"))) : due).subtract(invoiced);
            if (qty.signum() <= 0) {
                continue;
            }
            String ccy = str(r.get("currencyCode"));
            Object resolved = ccy == null || ccy.equalsIgnoreCase(base) ? BigDecimal.ONE
                    : rates.computeIfAbsent(str(r.get("orderId")), k -> saleRate(ccy, r.get("exchangeRate"), day, base,
                            str(r.get("number"))));
            if (!(resolved instanceof BigDecimal rate)) {
                problems.add(Obj.of("orderId", str(r.get("orderId")), "number", str(r.get("number")), "orderLineId",
                        str(r.get("id")), "quantity", JsNumbers.js(qty), "message", resolved));
                continue;
            }
            BigDecimal unit = dec(r.get("lineSubtotal")).multiply(rate).divide(dec(r.get("quantity")), 12,
                    RoundingMode.HALF_UP);
            BigDecimal amount = qty.multiply(unit).setScale(scale, RoundingMode.HALF_UP);
            if (amount.signum() <= 0) {
                continue;
            }
            String category = str(r.get("incomeAccountId"));
            String revenue = revenueAccounts.computeIfAbsent(category == null ? "" : category,
                    k -> determination.incomeAccount(null, category));
            String description = str(r.get("description"));
            out.add(new Figure(str(r.get("orderId")), str(r.get("number")), str(r.get("saleType")),
                    str(r.get("partnerId")), str(r.get("partnerName")), str(r.get("branchId")), str(r.get("branchName")),
                    str(r.get("id")),
                    str(r.get("productId")), description == null ? str(r.get("productName")) : description, revenue,
                    dispatched, returned, written, invoiced, qty, ccy == null ? base : ccy, rate, unit, amount));
        }
        return new Valuation(out, problems);
    }

    /**
     * The rate a sale in {@code ccy} is valued at on {@code day}: its stated rate, else the rate table; the reason as
     * text when there is none.
     */
    private Object saleRate(String ccy, Object stated, LocalDate day, String base, String number) {
        try {
            return currency.resolve(ccy, base, stated, ledgerDay(day), "sales").rate();
        } catch (ApiException e) {
            return "Sale " + number + " is in " + ccy + ": " + e.getMessage();
        }
    }

    // ------------------------------------------------------------------ helpers

    /** {@code periodEnd} parsed; it may not be after today (organization time zone). */
    private LocalDate periodEnd(String value) {
        if (value == null || value.isBlank()) {
            throw ApiException.badRequest("periodEnd is required");
        }
        LocalDate day = date(value, "periodEnd");
        LocalDate today = AccountingDay.of(Instant.now(), AccountingDay.zone(db.jdbc(), org()));
        if (day.isAfter(today)) {
            throw ApiException.badRequest("periodEnd cannot be after today (" + today + ")");
        }
        return day;
    }

    private static LocalDate date(String value, String field) {
        try {
            return BusinessZone.date(value.trim());
        } catch (DateTimeParseException e) {
            throw ApiException.badRequest(field + " must be a date (YYYY-MM-DD)");
        }
    }

    /** A date-only posting date (the ledger books it on that local day). */
    private static Instant ledgerDay(LocalDate day) {
        return day.atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private int baseScale() {
        List<Map<String, Object>> c = raw("SELECT \"decimalPlaces\" FROM \"Currency\" WHERE code = ?",
                posting.baseCurrency());
        return c.isEmpty() || c.getFirst().get("decimalPlaces") == null ? 2
                : ((Number) c.getFirst().get("decimalPlaces")).intValue();
    }

    /** Rows with exact numbers (the shared helpers turn decimals into JS numbers). */
    private List<Map<String, Object>> raw(String sql, Object... params) {
        return db.jdbc().sql(sql).params(java.util.Arrays.stream(params).map(SalesDb::param).toList()).query()
                .listOfRows();
    }
}
