package com.inventoryerp.invoicing.application;

import com.inventoryerp.accounting.application.AccountingDay;
import com.inventoryerp.accounting.application.ForeignCash;
import com.inventoryerp.accounting.application.OpeningEntries;
import com.inventoryerp.accounting.application.OpeningMigration;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.core.application.BranchScopeService;
import com.inventoryerp.core.application.BranchScopeService.DataScope;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.persistence.OpeningDocument;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ADR-S108, steps 3 and 6a: old balances at a glance, for the whole company and for one customer or supplier. Reads
 * only.
 *
 * <p>What became of an old balance is read from where it is recorded anyway: the open amount of its document with the
 * payments and credit or debit notes on it, and the uses of its advance. Nothing is kept twice. Totals are in the
 * company's currency at the rate of the old balance, so what was owed less what was settled is always what is left; a
 * line keeps its own currency.
 *
 * <p>A user who is limited to branches sees the old balances of those branches, and nobody sees figures of an area that
 * is not open to them ({@link OpeningArea#openTo}), as in the list of entries.
 */
@Service
public class OpeningBalanceOverviewService {

    private static final String POSTED = "posted";
    private static final String OPENED = "opened";
    /** The steps that count as paid (a debt) or used (an advance); the rest is credited, paid back or added. */
    private static final Set<String> PAID_OR_USED = Set.of("payment", "advance", "used", "given_back");

    private final JdbcClient jdbc;
    private final OpeningEntries openings;
    private final PostingService posting;
    private final BranchScopeService scopes;
    private final OpeningAccounts accounts;

    public OpeningBalanceOverviewService(JdbcClient jdbc, OpeningEntries openings, PostingService posting,
            BranchScopeService scopes, OpeningAccounts accounts) {
        this.jdbc = jdbc;
        this.openings = openings;
        this.posting = posting;
        this.scopes = scopes;
        this.accounts = accounts;
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    // ------------------------------------------------------------------ the whole company

    /**
     * Customers with a posted old balance, what they owed and had paid in advance; the same for suppliers; what was in
     * the bank and in cash; what stands on the other accounts, by side; and what waits for somebody: entries to approve
     * or to correct, and advances nobody has decided the VAT of. The figures of suppliers and of accounts are only there
     * for a user who may see them.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> summary() {
        DataScope scope = scopes.scope();
        List<String> permissions = TenantContext.permissions();
        Map<String, Object> s = SqlRows.one(jdbc.sql("""
                WITH RECURSIVE posted AS (
                    SELECT l."partnerId", l.area IN ('supplier_debt', 'supplier_advance') AS supplier
                      FROM "OpeningBalanceLine" l JOIN "OpeningBalanceBatch" b ON b.id = l."batchId"
                     WHERE l."organizationId" = :org AND l.status = 'posted' AND l."partnerId" IS NOT NULL
                       AND (NOT :limited OR b."branchId" = ANY(:branches::text[]))),
                -- a record that was merged counts as the one it belongs to now, however often that happened
                kept (id, "mergedIntoPartnerId", supplier) AS (
                    SELECT p.id, p."mergedIntoPartnerId", posted.supplier
                      FROM "Partner" p JOIN posted ON posted."partnerId" = p.id
                     WHERE p."organizationId" = :org
                     UNION
                    SELECT p.id, p."mergedIntoPartnerId", k.supplier
                      FROM kept k JOIN "Partner" p ON p.id = k."mergedIntoPartnerId"
                     WHERE p."organizationId" = :org),
                -- the entries that are not in the user's list either
                hidden AS (
                    SELECT DISTINCT "batchId" FROM "OpeningBalanceLine"
                     WHERE "organizationId" = :org AND area = ANY(:hidden::text[]))
                SELECT (SELECT count(*) FROM kept WHERE "mergedIntoPartnerId" IS NULL AND NOT supplier) AS customers,
                       coalesce(sum(l."baseAmount") FILTER (WHERE l.status = 'posted' AND l.area = 'customer_debt'), 0)
                           AS receivables,
                       coalesce(sum(l."baseAmount") FILTER (WHERE l.status = 'posted' AND l.area = 'customer_advance'),
                           0) AS advances,
                       (SELECT count(*) FROM kept WHERE "mergedIntoPartnerId" IS NULL AND supplier) AS suppliers,
                       coalesce(sum(l."baseAmount") FILTER (WHERE l.status = 'posted' AND l.area = 'supplier_debt'), 0)
                           AS payables,
                       coalesce(sum(l."baseAmount") FILTER (WHERE l.status = 'posted' AND l.area = 'supplier_advance'),
                           0) AS "supplierAdvances",
                       count(DISTINCT l."accountId") FILTER (WHERE l.status = 'posted') AS accounts,
                       coalesce(sum(CASE l.side WHEN 'debit' THEN l."baseAmount" ELSE -l."baseAmount" END)
                           FILTER (WHERE l.status = 'posted' AND l.area IN ('bank', 'cash')), 0) AS money,
                       coalesce(sum(l."baseAmount") FILTER (WHERE l.status = 'posted' AND l.area IN ('tax', 'account')
                           AND l.side = 'debit'), 0) AS "otherAssets",
                       coalesce(sum(l."baseAmount") FILTER (WHERE l.status = 'posted' AND l.area IN ('tax', 'account')
                           AND l.side = 'credit'), 0) AS "otherLiabilities",
                       count(DISTINCT b.id) FILTER (WHERE b.status = 'waiting_approval' AND h."batchId" IS NULL)
                           AS waiting,
                       coalesce(sum(l."baseAmount") FILTER (WHERE b.status = 'waiting_approval' AND h."batchId" IS NULL),
                           0) AS "waitingAmount",
                       count(DISTINCT b.id) FILTER (WHERE b.status = 'returned' AND h."batchId" IS NULL) AS returned,
                       count(*) FILTER (WHERE l.status = 'posted' AND l."vatStatus" = 'unknown'
                           AND h."batchId" IS NULL) AS "vatToDecide"
                  FROM "OpeningBalanceLine" l JOIN "OpeningBalanceBatch" b ON b.id = l."batchId"
                  LEFT JOIN hidden h ON h."batchId" = b.id
                 WHERE l."organizationId" = :org AND (NOT :limited OR b."branchId" = ANY(:branches::text[]))""")
                .param("org", org()).param("limited", scope.restricted()).param("branches", scope.branchArray())
                .param("hidden", OpeningArea.hiddenFrom(permissions)));
        if (!OpeningArea.SUPPLIER_DEBT.openTo(permissions)) {
            List.of("suppliers", "payables", "supplierAdvances").forEach(s::remove);
        }
        if (!OpeningArea.ACCOUNT.openTo(permissions)) {
            List.of("accounts", "money", "otherAssets", "otherLiabilities").forEach(s::remove);
        }
        s.put("currencyCode", posting.baseCurrency());
        return s;
    }

    /**
     * The accounts that take an old balance of their own: what each is entered as, the side it usually stands on, and
     * for money the one currency it is kept in.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> accounts() {
        String base = posting.baseCurrency();
        OpeningAccounts.Uses uses = accounts.uses();
        return accounts.open(uses).stream().map(a -> {
            ForeignCash.Denomination held = accounts.heldIn(a);
            return Obj.of("id", a.id(), "code", a.code(), "name", a.name(), "area", OpeningAccounts.area(a, uses)
                    .value(), "side", OpeningArea.CREDIT.equals(a.normalBalance()) ? OpeningArea.CREDIT
                            : OpeningArea.DEBIT, "currencyCode", held != null ? held.currency()
                                    : a.isCashEquivalent() ? base : null);
        }).toList();
    }

    // ------------------------------------------------------------------ one customer or supplier

    /** Whose old balances are asked for. */
    private enum Of {
        CUSTOMER("sales_invoice", OpeningArea.CUSTOMER_DEBT, OpeningArea.CUSTOMER_ADVANCE),
        SUPPLIER("vendor_bill", OpeningArea.SUPPLIER_DEBT, OpeningArea.SUPPLIER_ADVANCE);

        private final String documentType;
        private final OpeningArea debt;
        private final OpeningArea advance;

        Of(String documentType, OpeningArea debt, OpeningArea advance) {
            this.documentType = documentType;
            this.debt = debt;
            this.advance = advance;
        }
    }

    /**
     * What a customer brought along from the old books, what became of it, and the steps in between in the order they
     * happened. Balances of a record that was merged into this customer belong to it, and so do those that were entered
     * directly, before the cut-off date was set.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> customer(String partnerId) {
        return partner(partnerId, Of.CUSTOMER, "Customer not found");
    }

    /** As {@link #customer} for what the company owed a supplier and had paid them in advance. */
    @Transactional(readOnly = true)
    public Map<String, Object> supplier(String partnerId) {
        return partner(partnerId, Of.SUPPLIER, "Supplier not found");
    }

    private Map<String, Object> partner(String partnerId, Of of, String unknown) {
        if (jdbc.sql("SELECT count(*) FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ?").params(partnerId,
                org()).query(Long.class).single() == 0) {
            throw ApiException.notFound(unknown);
        }
        OpeningMigration m = openings.migration().orElse(null);
        ZoneId zone = AccountingDay.zone(jdbc);
        List<Map<String, Object>> rows = new ArrayList<>(entered(partnerId, of));
        rows.addAll(direct(partnerId, of));
        Side debt = new Side();
        Side advance = new Side();
        List<Event> events = new ArrayList<>();
        Map<String, List<Map<String, Object>>> settled = settlements(ids(rows, "documentId"), of);
        Map<String, List<Map<String, Object>>> used = uses(ids(rows, "advanceId"), of);
        LocalDate today = AccountingDay.of(Instant.now(), zone);
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            boolean owed = of.debt.value().equals(r.get("area"));
            lines.add(owed ? debt(r, settled.getOrDefault((String) r.get("documentId"), List.of()), debt, events, today)
                    : advance(r, used.getOrDefault((String) r.get("advanceId"), List.of()), advance, events));
        }
        events.sort(Comparator.comparing(Event::place).thenComparing(e -> !OPENED.equals(e.kind())));
        return Obj.of("partnerId", partnerId, "cutOffDate", m == null ? null : m.cutOffDate().toString(), "status",
                m == null ? null : m.status(), "currencyCode", posting.baseCurrency(), "debt", debt.json("paid",
                        "credited"), "advance", advance.json("used", "refunded"), "entries", entries(rows), "lines",
                lines, "history", events.stream().map(Event::json).toList());
    }

    /**
     * The totals of the posted balances of one side.
     *
     * <p>{@code first} and {@code second} are the two ways they went down: paid or credited, used or refunded. A bill
     * that was written off is credited too. A debit note to a customer, or from a supplier, adds to a debt. What none
     * of them explains is {@code other}, so the figures always add up.
     */
    private static final class Side {
        private int count;
        private BigDecimal total = BigDecimal.ZERO;
        private BigDecimal first = BigDecimal.ZERO;
        private BigDecimal second = BigDecimal.ZERO;
        private BigDecimal added = BigDecimal.ZERO;
        private BigDecimal left = BigDecimal.ZERO;
        private BigDecimal overdue = BigDecimal.ZERO;
        private long overdueDays;
        private BigDecimal waiting = BigDecimal.ZERO;

        /** Counts a step; {@code change} is negative when the balance went down. */
        void changed(String kind, BigDecimal change) {
            if (PAID_OR_USED.contains(kind)) {
                first = first.subtract(change);
            } else if (change.signum() < 0) {
                second = second.subtract(change);
            } else {
                added = added.add(change);
            }
        }

        Map<String, Object> json(String firstName, String secondName) {
            if (count == 0 && waiting.signum() == 0) {
                return null;
            }
            Map<String, Object> out = Obj.of("count", count, "total", total, firstName, first, secondName, second,
                    "left", left, "waiting", waiting);
            if (added.signum() != 0) {
                out.put("added", added);
            }
            BigDecimal other = total.add(added).subtract(first).subtract(second).subtract(left);
            if (other.signum() != 0) {
                out.put("other", other);
            }
            if (overdue.signum() > 0) {
                out.put("overdue", Obj.of("amount", overdue, "days", overdueDays));
            }
            return out;
        }
    }

    /** What changed a balance, in its own currency: down is negative. */
    private record Change(Instant at, String kind, String reference, BigDecimal amount) {}

    /**
     * One step in the life of an old balance.
     *
     * @param since when the balance began: a payment that is dated earlier still comes after it
     * @param amount what it changed, in the company's currency: up is positive
     * @param reference the document behind it, such as the payment
     * @param oldNumber the old invoice it is about, or null
     */
    private record Event(Instant at, Instant since, String kind, String area, String reference, String oldNumber,
            BigDecimal amount, String reason) {

        Instant place() {
            return at.isBefore(since) ? since : at;
        }

        Map<String, Object> json() {
            Map<String, Object> out = Obj.of("at", at, "kind", kind, "area", area, "reference", reference, "oldNumber",
                    oldNumber, "amount", amount);
            if (reason != null) {
                out.put("reason", reason);
            }
            return out;
        }
    }

    private Map<String, Object> debt(Map<String, Object> r, List<Map<String, Object>> settled, Side side,
            List<Event> events, LocalDate today) {
        Map<String, Object> out = line(r);
        if (!opened(r, side, events)) {
            return out;
        }
        BigDecimal left = left(r, settled.stream().map(s -> new Change((Instant) s.get("at"), (String) s.get("kind"),
                (String) s.get("number"), SqlRows.dec(s, "amount").negate())).toList(), side, events);
        LocalDate due = (LocalDate) r.get("dueDate");
        long days = due == null || left.signum() <= 0 ? 0 : Math.max(0, ChronoUnit.DAYS.between(due, today));
        if (days > 0) {
            side.overdue = side.overdue.add(worth(left, SqlRows.dec(r, "exchangeRate")));
            side.overdueDays = Math.max(side.overdueDays, days);
        }
        out.put("left", left);
        out.put("daysOverdue", days);
        return out;
    }

    private Map<String, Object> advance(Map<String, Object> r, List<Map<String, Object>> uses, Side side,
            List<Event> events) {
        Map<String, Object> out = line(r);
        out.put("vatStatus", r.get("vatStatus"));
        if (!opened(r, side, events)) {
            return out;
        }
        List<Change> changes = new ArrayList<>();
        for (Map<String, Object> u : uses) {
            BigDecimal amount = SqlRows.dec(u, "amount");
            String number = (String) u.get("documentNumber");
            changes.add(new Change((Instant) u.get("createdAt"), "refund".equals(u.get("kind")) ? "refunded" : "used",
                    number, amount.negate()));
            if (u.get("reversedAt") instanceof Instant back) {
                changes.add(new Change(back, "given_back", number, amount));
            }
        }
        changes.sort(Comparator.comparing(Change::at));
        out.put("left", left(r, changes, side, events));
        return out;
    }

    /**
     * What is left of a posted balance in its own currency, after noting the steps that led there. A step is worth the
     * difference between what was open before and after it at the rate of the balance. So the steps add up to what is
     * left to the cent, in a foreign currency too.
     */
    private static BigDecimal left(Map<String, Object> r, List<Change> changes, Side side, List<Event> events) {
        BigDecimal rate = SqlRows.dec(r, "exchangeRate");
        BigDecimal open = SqlRows.dec(r, "postedAmount");
        BigDecimal before = money(SqlRows.dec(r, "baseAmount"));
        for (Change c : changes) {
            open = open.add(c.amount());
            BigDecimal after = worth(open, rate);
            BigDecimal change = after.subtract(before);
            before = after;
            side.changed(c.kind(), change);
            events.add(new Event(c.at(), (Instant) r.get("since"), c.kind(), (String) r.get("area"), c.reference(),
                    (String) r.get("reference"), change, null));
        }
        BigDecimal left = SqlRows.dec(r, "openAmount");
        side.left = side.left.add(worth(left, rate));
        return left;
    }

    /** Counts a line that was posted, and notes how it came and went. False: nothing of it stands. */
    private static boolean opened(Map<String, Object> r, Side side, List<Event> events) {
        BigDecimal value = money(SqlRows.dec(r, "baseAmount"));
        String status = (String) r.get("status");
        String area = (String) r.get("area");
        String old = (String) r.get("reference");
        if ("waiting".equals(status)) {
            side.waiting = side.waiting.add(value);
            return false;
        }
        if (!(r.get("since") instanceof Instant since)) {
            return false;
        }
        events.add(new Event(since, since, OPENED, area, (String) r.get("number"), old, value, null));
        if (!POSTED.equals(status)) {
            events.add(new Event((Instant) r.get("reversedAt"), since, "reversed", area, (String) r.get("number"), old,
                    value.negate(), (String) r.get("reversalReason")));
            return false;
        }
        side.count++;
        side.total = side.total.add(value);
        return true;
    }

    private static Map<String, Object> line(Map<String, Object> r) {
        Map<String, Object> out = Obj.of("id", r.get("id"), "area", r.get("area"), "status", r.get("status"), "entryId",
                r.get("entryId"), "number", r.get("number"), "reference", r.get("reference"), "oldDate",
                day(r.get("oldDate")), "dueDate", day(r.get("dueDate")), "description", r.get("description"), "amount",
                r.get("amount"), "currencyCode", r.get("currencyCode"));
        out.put("documentId", r.get("documentId"));
        out.put("depositId", r.get("depositId"));
        if (r.get("paymentId") != null) {
            out.put("paymentId", r.get("paymentId"));
        }
        if (r.get("reversalReason") != null) {
            out.put("reversalReason", r.get("reversalReason"));
        }
        return out;
    }

    private static String day(Object v) {
        return v == null ? null : v.toString();
    }

    private static BigDecimal money(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }

    /** An amount in the company's currency, rounded as the balance was when it was entered. */
    private static BigDecimal worth(BigDecimal amount, BigDecimal rate) {
        return money(amount.multiply(rate).setScale(6, RoundingMode.HALF_UP));
    }

    /** The entries the lines came in with, and who entered and posted them. */
    private static List<Map<String, Object>> entries(List<Map<String, Object>> rows) {
        Map<Object, Map<String, Object>> out = new LinkedHashMap<>();
        rows.stream().filter(r -> r.get("entryId") != null).forEach(r -> out.computeIfAbsent(r.get("entryId"), k ->
                Obj.of("id", k, "number", r.get("entryNumber"), "status", r.get("entryStatus"), "createdAt",
                        r.get("createdAt"), "createdByName", r.get("createdByName"), "approvedAt", r.get("approvedAt"),
                        "approvedByName", r.get("approvedByName"))));
        return List.copyOf(out.values());
    }

    private static String[] ids(List<Map<String, Object>> rows, String key) {
        return rows.stream().map(r -> (String) r.get(key)).filter(Objects::nonNull).toArray(String[]::new);
    }

    // ------------------------------------------------------------------ reading

    /** Their lines in opening balance entries, except cancelled ones. */
    private List<Map<String, Object>> entered(String partnerId, Of of) {
        DataScope scope = scopes.scope();
        return SqlRows.list(jdbc.sql(OpeningBalanceChecks.RECORDS + "SELECT l.id, l.area, l.status, l.\"partnerId\","
                        + " l.amount, l.\"currencyCode\", l.\"exchangeRate\", l.\"baseAmount\", l.reference,"
                        + " l.\"oldDate\", l.\"dueDate\", l.description, l.\"vatStatus\", l.\"reversedAt\","
                        + " l.\"reversalReason\", l.\"documentId\", l.\"depositId\", l.\"paymentId\","
                        + " coalesce(l.\"depositId\", l.\"paymentId\") AS \"advanceId\", b.number || '-' ||"
                        + " l.\"lineNumber\" AS number, b.id AS \"entryId\", b.number AS \"entryNumber\", b.status AS"
                        + " \"entryStatus\", b.\"createdAt\", b.\"approvedAt\", "
                        + OpeningBalanceEntryService.person("createdById") + " AS \"createdByName\", "
                        + OpeningBalanceEntryService.person("approvedById") + " AS \"approvedByName\","
                        + " e.\"balanceDate\" AS since, coalesce(d.\"totalAmount\", c.amount, y.amount) AS"
                        + " \"postedAmount\", coalesce(d.\"amountResidual\", c.amount - c.\"appliedAmount\" -"
                        + " c.\"refundedAmount\", y.\"unallocatedAmount\") AS \"openAmount\""
                        + " FROM records r JOIN \"OpeningBalanceLine\" l ON l.\"partnerId\" = r.record"
                        + " JOIN \"OpeningBalanceBatch\" b ON b.id = l.\"batchId\""
                        + " LEFT JOIN \"JournalEntry\" e ON e.id = l.\"journalEntryId\""
                        + " LEFT JOIN \"Document\" d ON d.id = l.\"documentId\""
                        + " LEFT JOIN \"CustomerDeposit\" c ON c.id = l.\"depositId\""
                        + " LEFT JOIN \"Payment\" y ON y.id = l.\"paymentId\""
                        + " WHERE l.\"organizationId\" = :org AND l.status <> 'cancelled'"
                        + " AND l.area IN (:debt, :advance)"
                        + " AND (NOT :limited OR b.\"branchId\" = ANY(:branches::text[]))"
                        + " ORDER BY b.\"createdAt\", b.number, l.\"lineNumber\"")
                .param("org", org()).param("ids", new String[] {partnerId}).param("limited", scope.restricted())
                .param("debt", of.debt.value()).param("advance", of.advance.value())
                .param("branches", scope.branchArray()));
    }

    /** Old invoices or bills that were entered directly (`POST /opening-balances`), before the cut-off date was set. */
    private List<Map<String, Object>> direct(String partnerId, Of of) {
        DataScope scope = scopes.scope();
        return SqlRows.list(jdbc.sql(OpeningBalanceChecks.RECORDS + "SELECT d.id, :area AS area, 'posted' AS"
                        + " status, d.\"partnerId\", d.\"totalAmount\" AS amount, coalesce(d.\"currencyId\", :base) AS"
                        + " \"currencyCode\", d.\"exchangeRate\", round(d.\"totalAmount\" * d.\"exchangeRate\", 6) AS"
                        + " \"baseAmount\", " + OpeningDocument.oldNumber("d") + " AS reference,"
                        + " company_day(d.\"dueDate\") AS \"dueDate\", d.id AS \"documentId\","
                        + " d.\"documentNumber\" AS number, d.\"issueDate\" AS since, d.\"totalAmount\" AS"
                        + " \"postedAmount\", d.\"amountResidual\" AS \"openAmount\" FROM records r JOIN"
                        + " \"Document\" d ON d.\"partnerId\" = r.record WHERE d.\"organizationId\" = :org AND "
                        + OpeningDocument.is("d") + " AND d.\"documentType\"::text = :type"
                        + " AND d.status::text IN ('posted', 'paid')"
                        + " AND NOT EXISTS (SELECT 1 FROM \"OpeningBalanceLine\" l WHERE l.\"documentId\" = d.id)"
                        + " AND (NOT :limited OR d.\"branchId\" = ANY(:branches::text[]))"
                        + " ORDER BY d.\"issueDate\", d.\"documentNumber\"")
                .param("org", org()).param("ids", new String[] {partnerId}).param("base", posting.baseCurrency())
                .param("area", of.debt.value()).param("type", of.documentType)
                .param("limited", scope.restricted()).param("branches", scope.branchArray()));
    }

    /**
     * What changed these invoices: money that came in, advances that were used on them, credit notes, and debit notes
     * to the customer, which add to a debt.
     */
    private static final String INVOICES_SETTLED = """
            SELECT a."documentId", CASE WHEN p."paymentMethod"::text = 'customer_deposit' THEN 'advance'
                       ELSE 'payment' END AS kind, p."paymentDate" AS at, p."paymentNumber" AS number,
                   a.amount - a."refundedAmount" AS amount
              FROM "PaymentAllocation" a JOIN "Payment" p ON p.id = a."paymentId"
             WHERE a."organizationId" = :org AND a."documentId" = ANY(:ids::text[]) AND a.amount <> a."refundedAmount"
             UNION ALL
            SELECT c."documentId", 'credit_note', n."issueDate", n."documentNumber", c.amount
              FROM "CreditAllocation" c JOIN "Document" n ON n.id = c."creditDocumentId"
             WHERE c."organizationId" = :org AND c."documentId" = ANY(:ids::text[])
             UNION ALL
            SELECT n."documentId", 'debit_note', n."issueDate", n."noteNumber", -n."documentAdjustment"
              FROM "DebitNote" n
             WHERE n."organizationId" = :org AND n."documentId" = ANY(:ids::text[]) AND n.status = 'posted'
               AND n."documentAdjustment" <> 0
             ORDER BY 3, 4""";

    /**
     * The same for bills: here an advance is a payment that was made earlier, so what counts is when it was used. A
     * debit note of the supplier adds to a debt, or takes from it for goods that were sent back. A bill can also be
     * written off; that entry has the amount in the bill's currency.
     */
    private static final String BILLS_SETTLED = """
            SELECT a."documentId", CASE WHEN %1$s THEN 'payment' ELSE 'advance' END AS kind,
                   CASE WHEN %1$s THEN p."paymentDate" ELSE a."createdAt" END AS at, p."paymentNumber" AS number,
                   a.amount - a."refundedAmount" AS amount
              FROM "PaymentAllocation" a JOIN "Payment" p ON p.id = a."paymentId"
             WHERE a."organizationId" = :org AND a."documentId" = ANY(:ids::text[]) AND a.amount <> a."refundedAmount"
             UNION ALL
            SELECT n."documentId", 'debit_note', n."issueDate", n."noteNumber", -n."documentAdjustment"
              FROM "DebitNote" n
             WHERE n."organizationId" = :org AND n."documentId" = ANY(:ids::text[]) AND n.status = 'posted'
               AND n."documentAdjustment" <> 0
             UNION ALL
            SELECT e."sourceId", 'write_off', e."postingDate", e."entryNumber", l.debit
              FROM "JournalEntry" e JOIN "JournalLine" l ON l."journalEntryId" = e.id AND l."partnerId" IS NOT NULL
             WHERE e."organizationId" = :org AND e."sourceType" = 'vendor_bill_writeoff'
               AND e."sourceId" = ANY(:ids::text[]) AND e.status::text = 'posted' AND l.debit > 0
             ORDER BY 3, 4""".formatted(OpeningDocument.paid("p"));

    private Map<String, List<Map<String, Object>>> settlements(String[] documents, Of of) {
        return grouped(documents, "documentId", of == Of.CUSTOMER ? INVOICES_SETTLED : BILLS_SETTLED);
    }

    /** What these advances were used for: a deposit keeps its uses itself, a payment is allocated to bills. */
    private Map<String, List<Map<String, Object>>> uses(String[] advances, Of of) {
        return grouped(advances, "advanceId", of == Of.CUSTOMER ? """
                SELECT a."depositId" AS "advanceId", a.kind, a.amount, a."createdAt", a."reversedAt",
                       d."documentNumber"
                  FROM "DepositApplication" a LEFT JOIN "Document" d ON d.id = a."documentId"
                 WHERE a."organizationId" = :org AND a."depositId" = ANY(:ids::text[]) ORDER BY a."createdAt", a.id"""
                : """
                SELECT a."paymentId" AS "advanceId", 'use' AS kind, a.amount, a."createdAt",
                       NULL::timestamp AS "reversedAt", d."documentNumber"
                  FROM "PaymentAllocation" a JOIN "Document" d ON d.id = a."documentId"
                 WHERE a."organizationId" = :org AND a."paymentId" = ANY(:ids::text[]) ORDER BY a."createdAt", a.id""");
    }

    private Map<String, List<Map<String, Object>>> grouped(String[] ids, String key, String sql) {
        Map<String, List<Map<String, Object>>> out = new LinkedHashMap<>();
        if (ids.length > 0) {
            SqlRows.list(jdbc.sql(sql).param("org", org()).param("ids", ids)).forEach(r -> out.computeIfAbsent(
                    (String) r.get(key), k -> new ArrayList<>()).add(r));
        }
        return out;
    }
}
