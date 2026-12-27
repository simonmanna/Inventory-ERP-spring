package com.inventoryerp.accounting.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ADR-S106 section 20: the cash book of a till that keeps a drawer in more than one currency. One line per transaction,
 * with the money that came into and went out of the drawer of each currency as it changed hands: a bill of 8,200 paid
 * with 2 USD and 7,000 change is USD 2 in and 7,000 out; the same bill paid with a note of 10,000 is 10,000 in and
 * 1,800 out.
 *
 * <p>Read only, and nothing new is stored for it. Money in other currencies, and all change given for it, is on record
 * as it was handed over ({@code CashCurrencyMovement}, {@code PosCashOutLine}). A sale in the company's own cash is on
 * its drawer with what stayed there, and the bill says what was handed over ({@code Invoice.amountTendered}): the
 * change is the difference ({@link #ownChange}). In less out of a line is therefore always what the drawer's own record
 * moved, and the last balance is what the shift's drawer should hold.
 *
 * <p>Money paid in other ways (mobile money, card) is named on its line; it never reached a drawer.
 */
@Service
public class TillCashBook {

    /** How long a till takes at most to write the payments of one bill: they are one line. */
    private static final Duration ONE_SETTLE = Duration.ofSeconds(60);

    /** What money moved for. */
    private enum Why {
        RECEIVED("received", true), CASH_IN("cash_in", true), CHANGE("change", false), REFUND("refund", false),
        CASH_OUT("cash_out", false);

        private final String code;
        private final boolean in;

        Why(String code, boolean in) {
            this.code = code;
            this.in = in;
        }
    }

    /** A movement of a drawer, with its bill or document. {@code change} is what a sale gave back of its own cash. */
    private record Row(String id, String currency, String type, BigDecimal amount, BigDecimal change, BigDecimal rate,
            String reason, Instant at, Instant shown, String paymentId, String invoiceId, String number,
            String entryId) {

        private boolean out() {
            return "refund".equals(type) || "pay_out".equals(type);
        }

        /**
         * What makes rows one transaction. The movements one payment of a bill wrote carry one time, whichever drawer
         * they are of: the start of its transaction. Money without a bill is a transaction of its own; what one journal
         * entry moved is one, such as a supplier paid in another currency who gave change.
         */
        private String of() {
            return invoiceId != null ? invoiceId + (out() ? "|out|" : "|in|") + at : paymentId != null ? paymentId
                    : entryId != null ? entryId : id;
        }
    }

    /** Money of one currency; {@code label} names the way it was paid when it was not cash. */
    private record Money(Why why, String currency, BigDecimal amount, BigDecimal rate, String label) {}

    /** One transaction at the till. */
    private static final class Entry {
        private final String id;
        private final String kind;
        private final Instant at;
        private final Instant shown;
        private final String invoiceId;
        private final String number;
        private final String reason;
        private final List<Money> cash = new ArrayList<>();
        private final List<Money> other = new ArrayList<>();

        private Entry(String id, String kind, Instant at, Instant shown, String invoiceId, String number,
                String reason) {
            this.id = id;
            this.kind = kind;
            this.at = at;
            this.shown = shown;
            this.invoiceId = invoiceId;
            this.number = number;
            this.reason = reason;
        }

        /** Two notes of the same currency at the same rate are one amount. */
        private void add(Why why, String currency, BigDecimal amount, BigDecimal rate) {
            for (int i = 0; i < cash.size(); i++) {
                Money m = cash.get(i);
                if (m.why() == why && m.currency().equals(currency) && (m.rate() == null ? rate == null
                        : rate != null && m.rate().compareTo(rate) == 0)) {
                    cash.set(i, new Money(why, currency, m.amount().add(amount), rate, null));
                    return;
                }
            }
            cash.add(new Money(why, currency, amount, rate, null));
        }

        private boolean takings() {
            return "sale".equals(kind) || "refund".equals(kind);
        }
    }

    /** A drawer of the shift. */
    private record Drawer(String currency, int decimals, boolean own, String accountId, String accountCode,
            String accountName, BigDecimal opening, BigDecimal counted, BigDecimal expected, BigDecimal difference) {}

    /** The own cash a bill's last settle gave back; {@code at} is the time its drawer rows carry. */
    private record Given(Instant at, BigDecimal change) {}

    private final JdbcClient jdbc;

    public TillCashBook(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ a shift

    /**
     * The drawers of a shift ({@code drawers}, the company's own last) and its transactions, oldest first
     * ({@code transactions}); empty for a shift that has no drawer in another currency. {@code blind}: the caller must
     * not be told what the drawers should hold, so the takings, the balances and what adds up to them are {@code null};
     * the opening balance and what was put in or taken out by hand stay, as in the list of movements.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> shift(String org, String sessionId, boolean blind) {
        List<Drawer> drawers = drawers(org, sessionId);
        if (drawers.stream().allMatch(Drawer::own)) {
            return Map.of();
        }
        String own = drawers.stream().filter(Drawer::own).findFirst().orElseThrow().currency();
        String ofShift = "m.\"cashSessionId\" = :key";
        List<Entry> entries = entries(org, own, rows(org, own, ofShift, ofShift, sessionId),
                otherMeans(org, own, "p.\"cashSessionId\" = :key", sessionId));
        Map<String, BigDecimal> balance = new LinkedHashMap<>();
        Map<String, Map<Why, BigDecimal>> moved = new LinkedHashMap<>();
        for (Drawer d : drawers) {
            balance.put(d.currency(), d.opening());
            moved.put(d.currency(), new EnumMap<>(Why.class));
        }
        List<Map<String, Object>> transactions = new ArrayList<>();
        for (Entry e : entries) {
            Map<String, BigDecimal> in = new LinkedHashMap<>();
            Map<String, BigDecimal> out = new LinkedHashMap<>();
            for (Money m : e.cash) {
                (m.why().in ? in : out).merge(m.currency(), m.amount(), BigDecimal::add);
                balance.merge(m.currency(), m.why().in ? m.amount() : m.amount().negate(), BigDecimal::add);
                moved.computeIfAbsent(m.currency(), k -> new EnumMap<>(Why.class)).merge(m.why(), m.amount(),
                        BigDecimal::add);
            }
            boolean hidden = blind && e.takings();
            List<Map<String, Object>> amounts = new ArrayList<>();
            for (Drawer d : drawers) {
                BigDecimal came = in.getOrDefault(d.currency(), BigDecimal.ZERO);
                BigDecimal went = out.getOrDefault(d.currency(), BigDecimal.ZERO);
                if (came.signum() == 0 && went.signum() == 0) {
                    continue;
                }
                Map<String, Object> amount = new LinkedHashMap<>();
                amount.put("currency", d.currency());
                amount.put("in", hidden ? null : plain(came));
                amount.put("out", hidden ? null : plain(went));
                amount.put("balance", blind ? null : plain(balance.get(d.currency())));
                amounts.add(amount);
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", e.id);
            row.put("at", e.shown);
            row.put("kind", e.kind);
            row.put("invoiceId", e.invoiceId);
            row.put("number", e.number);
            row.put("reason", e.reason);
            row.put("amounts", amounts);
            row.put("other", e.other.stream().map(TillCashBook::otherView).toList());
            transactions.add(row);
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("drawers", drawers.stream().map(d -> drawerView(d, moved.get(d.currency()), balance.get(d.currency()),
                blind)).toList());
        view.put("transactions", transactions);
        return view;
    }

    private static Map<String, Object> drawerView(Drawer d, Map<Why, BigDecimal> moved, BigDecimal balance,
            boolean blind) {
        BigDecimal in = moved.entrySet().stream().filter(e -> e.getKey().in).map(Map.Entry::getValue)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal out = moved.entrySet().stream().filter(e -> !e.getKey().in).map(Map.Entry::getValue)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        Map<String, Object> m = drawer(d.currency(), d.decimals(), d.own(), d.accountId(), d.accountCode(),
                d.accountName());
        m.put("opening", plain(d.opening()));
        m.put("received", blind ? null : plain(moved.getOrDefault(Why.RECEIVED, BigDecimal.ZERO)));
        m.put("changeGiven", blind ? null : plain(moved.getOrDefault(Why.CHANGE, BigDecimal.ZERO)));
        m.put("refunded", blind ? null : plain(moved.getOrDefault(Why.REFUND, BigDecimal.ZERO)));
        m.put("cashIn", plain(moved.getOrDefault(Why.CASH_IN, BigDecimal.ZERO)));
        m.put("cashOut", plain(moved.getOrDefault(Why.CASH_OUT, BigDecimal.ZERO)));
        m.put("in", blind ? null : plain(in));
        m.put("out", blind ? null : plain(out));
        m.put("expected", blind ? null : plain(d.expected() == null ? balance : d.expected()));
        m.put("counted", d.counted() == null ? null : plain(d.counted()));
        m.put("difference", d.difference() == null ? null : plain(d.difference()));
        return m;
    }

    private static Map<String, Object> drawer(String currency, int decimals, boolean own, String accountId,
            String accountCode, String accountName) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("currency", currency);
        m.put("decimals", decimals);
        m.put("own", own);
        m.put("accountId", accountId);
        m.put("accountCode", accountCode);
        m.put("accountName", accountName);
        return m;
    }

    private static Map<String, Object> otherView(Money m) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("label", m.label());
        view.put("currency", m.currency());
        view.put("amount", plain(m.amount()));
        view.put("out", !m.why().in);
        return view;
    }

    private List<Drawer> drawers(String org, String sessionId) {
        return jdbc.sql("""
                SELECT o."currencyCode" AS currency, coalesce(cur."decimalPlaces", 2) AS decimals, true AS own,
                       a.id, a.code, a.name, s."openingFloat" AS opening, s."closingCounted" AS counted,
                       s."closingExpected" AS expected, s."closingDifference" AS difference, 0 AS sort
                FROM "CashSession" s JOIN "Organization" o ON o.id = s."organizationId"
                JOIN "CashRegister" r ON r.id = s."cashRegisterId"
                LEFT JOIN "Currency" cur ON cur.code = o."currencyCode"
                LEFT JOIN "Account" a ON a.id = coalesce(s."drawerAccountId", r."defaultAccountId")
                WHERE s."organizationId" = :org AND s.id = :session
                UNION ALL
                SELECT c."currencyCode", cur."decimalPlaces", false, a.id, a.code, a.name, c."openingFloat",
                       c."closingCounted", c."closingExpected", c."closingDifference", coalesce(t."sortOrder", 0)
                FROM "CashSessionCurrency" c JOIN "Currency" cur ON cur.code = c."currencyCode"
                JOIN "Account" a ON a.id = c."accountId"
                LEFT JOIN "PosTillCurrency" t ON t."organizationId" = c."organizationId"
                     AND t."currencyCode" = c."currencyCode"
                WHERE c."organizationId" = :org AND c."cashSessionId" = :session
                ORDER BY own, sort, currency""").param("org", org).param("session", sessionId)
                .query((rs, n) -> new Drawer(rs.getString("currency"), rs.getInt("decimals"), rs.getBoolean("own"),
                        rs.getString("id"), rs.getString("code"), rs.getString("name"), rs.getBigDecimal("opening"),
                        rs.getBigDecimal("counted"), rs.getBigDecimal("expected"), rs.getBigDecimal("difference")))
                .list();
    }

    // ------------------------------------------------------------------ a register

    /**
     * The drawers of a register with their names and what the ledger says each holds, the company's own last.
     * {@code others}: the rows of {@link CashSessionCurrencies#registerDrawers}.
     */
    List<Map<String, Object>> register(String org, String ownAccountId, Object ownLedger,
            List<Map<String, Object>> others) {
        Map<String, String[]> names = new LinkedHashMap<>();
        List<String> ids = new ArrayList<>(others.stream().map(o -> (String) o.get("accountId")).toList());
        ids.add(ownAccountId == null ? "" : ownAccountId);
        jdbc.sql("SELECT id, code, name FROM \"Account\" WHERE \"organizationId\" = :org AND id IN (:ids)")
                .param("org", org).param("ids", ids)
                .query((rs, n) -> names.put(rs.getString(1), new String[] {rs.getString(2), rs.getString(3)})).list();
        String own = ForeignCash.functional(jdbc, org);
        String[] none = {null, null};
        String[] ownName = names.getOrDefault(ownAccountId, none);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> o : others) {
            String[] name = names.getOrDefault((String) o.get("accountId"), none);
            Map<String, Object> m = drawer((String) o.get("currencyCode"), (Integer) o.get("decimals"), false,
                    (String) o.get("accountId"), name[0], name[1]);
            m.put("ledger", o.get("ledger"));
            out.add(m);
        }
        Map<String, Object> last = drawer(own, scale(own), true, ownAccountId, ownName[0], ownName[1]);
        last.put("ledger", ownLedger instanceof BigDecimal b ? plain(b) : ownLedger);
        out.add(last);
        return out;
    }

    // ------------------------------------------------------------------ a bill

    /**
     * The money of one bill, currency by currency as it changed hands ({@code cashLines}: received, change, refund,
     * with the rate and the value in the company's money for another currency), and what of it came into and went out
     * of the drawers ({@code cashTotals}). Empty for a bill of a till that knows one currency only.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> bill(String org, String invoiceId) {
        boolean severalCurrencies = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM "PaymentAllocation" a JOIN "Payment" p ON p.id = a."paymentId"
                WHERE a."organizationId" = :org AND a."invoiceId" = :invoice AND (p."tenderCurrencyId" IS NOT NULL
                OR EXISTS (SELECT 1 FROM "CashSessionCurrency" c WHERE c."cashSessionId" = p."cashSessionId")))""")
                .param("org", org).param("invoice", invoiceId).query(Boolean.class).single();
        if (!severalCurrencies) {
            return Map.of();
        }
        String own = ForeignCash.functional(jdbc, org);
        String payments = """
                IN (WITH paid AS (SELECT "paymentId" AS id FROM "PaymentAllocation" WHERE "organizationId" = :org
                    AND "invoiceId" = :key)
                SELECT id FROM paid UNION SELECT r.id FROM "Payment" r
                WHERE r."refundOfId" IN (SELECT id FROM paid))""";
        String ofBill = "m.\"paymentId\" " + payments;
        List<Entry> entries = entries(org, own, rows(org, own, "m.id IN (SELECT m.id FROM \"CashMovement\" m WHERE "
                + ofBill + " UNION SELECT \"cashMovementId\" FROM \"PosTip\" WHERE \"organizationId\" = :org AND"
                + " \"invoiceId\" = :key)", ofBill, invoiceId), otherMeans(org, own, "p.id " + payments, invoiceId));
        Map<String, BigDecimal> in = new LinkedHashMap<>();
        Map<String, BigDecimal> out = new LinkedHashMap<>();
        List<Map<String, Object>> lines = new ArrayList<>();
        int places = scale(own);
        for (Entry e : entries) {
            List<Money> all = new ArrayList<>(e.cash);
            all.addAll(e.other);
            // what came in, then what went out; the drawers first, the company's own currency last
            all.sort(Comparator.comparing((Money m) -> !m.why().in).thenComparing(m -> m.label() != null)
                    .thenComparing(m -> m.currency().equals(own)).thenComparing(Money::currency));
            for (Money m : all) {
                boolean drawer = m.label() == null;
                if (drawer) {
                    (m.why().in ? in : out).merge(m.currency(), m.amount(), BigDecimal::add);
                }
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("at", e.shown);
                line.put("kind", m.why().code);
                line.put("currency", m.currency());
                line.put("amount", plain(m.amount()));
                if (m.rate() != null) {
                    line.put("rate", plain(m.rate()));
                    line.put("value", plain(m.amount().multiply(m.rate()).setScale(places, RoundingMode.HALF_UP)));
                }
                line.put("drawer", drawer);
                if (!drawer) {
                    line.put("label", m.label());
                }
                lines.add(line);
            }
        }
        List<Map<String, Object>> totals = new ArrayList<>();
        List<String> currencies = new ArrayList<>(in.keySet());
        out.keySet().stream().filter(c -> !in.containsKey(c)).forEach(currencies::add);
        currencies.sort(Comparator.comparing((String c) -> c.equals(own)).thenComparing(c -> c));
        for (String c : currencies) {
            BigDecimal came = in.getOrDefault(c, BigDecimal.ZERO);
            BigDecimal went = out.getOrDefault(c, BigDecimal.ZERO);
            Map<String, Object> total = new LinkedHashMap<>();
            total.put("currency", c);
            total.put("decimals", scale(c));
            total.put("in", plain(came));
            total.put("out", plain(went));
            total.put("net", plain(came.subtract(went)));
            totals.add(total);
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("cashLines", lines);
        view.put("cashTotals", totals);
        return view;
    }

    // ------------------------------------------------------------------ what changed hands

    /** The movements and the payments by other means as transactions, in the order they happened. */
    private List<Entry> entries(String org, String own, List<Row> rows, List<OtherMeans> others) {
        Map<String, List<Row>> together = new LinkedHashMap<>();
        for (Row r : rows) {
            together.computeIfAbsent(r.of(), k -> new ArrayList<>()).add(r);
        }
        Map<String, Given> given = ownChange(org, rows.stream().filter(r -> r.invoiceId() != null && !r.out())
                .map(Row::invoiceId).distinct().toList());
        List<Entry> entries = new ArrayList<>();
        for (List<Row> group : together.values()) {
            // without a bill the money that went out says what it was for, not the change that came back for it
            Row first = group.stream().filter(r -> r.invoiceId() == null && "pay_out".equals(r.type())).findFirst()
                    .orElse(group.getFirst());
            boolean sale = group.stream().anyMatch(r -> List.of("sale", "change").contains(r.type()));
            boolean refund = group.stream().anyMatch(r -> "refund".equals(r.type()));
            Entry e = new Entry(first.id(), sale ? "sale" : refund ? "refund" : first.type(), first.at(),
                    first.shown(), first.invoiceId(), first.number(), sale || refund ? null
                            : first.reason() != null ? first.reason() : group.stream().map(Row::reason)
                                    .filter(java.util.Objects::nonNull).findFirst().orElse(null));
            for (Row r : group) {
                switch (r.type()) {
                    case "sale" -> {
                        e.add(Why.RECEIVED, r.currency(), r.amount().add(r.change()), r.rate());
                        if (r.change().signum() > 0) {
                            e.add(Why.CHANGE, r.currency(), r.change(), null);
                        }
                    }
                    case "change" -> e.add(Why.CHANGE, r.currency(), r.amount(), r.rate());
                    case "refund" -> e.add(Why.REFUND, r.currency(), r.amount(), r.rate());
                    // a tip that came with a payment is part of the cash that was handed over, and goes back with it
                    case "pay_in" -> e.add(sale ? Why.RECEIVED : Why.CASH_IN, r.currency(), r.amount(), null);
                    case "pay_out" -> e.add(refund ? Why.REFUND : Why.CASH_OUT, r.currency(), r.amount(), null);
                    case "adjustment" -> e.add(r.amount().signum() > 0 ? Why.CASH_IN : Why.CASH_OUT, r.currency(),
                            r.amount().abs(), null);
                    default -> e.add(Why.CASH_OUT, r.currency(), r.amount(), null);
                }
            }
            Given g = sale ? given.get(first.invoiceId()) : null;
            if (g != null && g.at().equals(first.at())) {
                e.add(Why.RECEIVED, own, g.change(), null);
                e.add(Why.CHANGE, own, g.change(), null);
            }
            entries.add(e);
        }
        for (OtherMeans o : others) {
            Entry of = entries.stream().filter(e -> o.invoiceId() != null && o.invoiceId().equals(e.invoiceId)
                            && o.kind().equals(e.kind) && !e.at.isAfter(o.at())
                            && !o.at().isAfter(e.at.plus(ONE_SETTLE)))
                    .max(Comparator.comparing(e -> e.at)).orElse(null);
            if (of == null) {
                of = new Entry(o.id(), o.kind(), o.at(), o.shown(), o.invoiceId(), o.number(), null);
                entries.add(of);
            }
            of.other.add(new Money("sale".equals(o.kind()) ? Why.RECEIVED : "refund".equals(o.kind()) ? Why.REFUND
                    : Why.CASH_OUT, o.currency(), o.amount(), o.rate(), o.label()));
        }
        entries.sort(Comparator.comparing((Entry e) -> e.shown).thenComparing(e -> e.at));
        return entries;
    }

    /** The bill or the document of payment {@code p}, or of the payment it gives back. */
    private static final String PAID_FOR = """
             LEFT JOIN LATERAL (SELECT a."invoiceId", a."documentId" FROM "PaymentAllocation" a
                  WHERE a."paymentId" = p.id ORDER BY a."createdAt", a.id LIMIT 1) paid ON true
             LEFT JOIN LATERAL (SELECT a."invoiceId", a."documentId" FROM "PaymentAllocation" a
                  WHERE a."paymentId" = p."refundOfId" ORDER BY a."createdAt", a.id LIMIT 1) back ON true
            """;

    /**
     * The movements of the company's own drawer that {@code ownWhich} names and those of the others that
     * {@code otherWhich} names (alias {@code m}, parameter {@code :key}), oldest first.
     */
    private List<Row> rows(String org, String own, String ownWhich, String otherWhich, String key) {
        return jdbc.sql("""
                WITH moved AS (
                    SELECT m.id, m."cashSessionId", :own::text AS currency, true AS own, m."movementType"::text AS type,
                           m.amount, m."paymentId", m.reason, m."createdAt", m."journalEntryId" AS entry
                    FROM "CashMovement" m WHERE m."organizationId" = :org AND %1$s
                    UNION ALL
                    SELECT m.id, m."cashSessionId", m."currencyCode", false, m."movementType", m.amount,
                           m."paymentId", m.reason, m."createdAt", m."journalEntryId"
                    FROM "CashCurrencyMovement" m WHERE m."organizationId" = :org AND %2$s),
                known AS (
                    SELECT m.*, coalesce(p."occurredAt", m."createdAt") AS shown,
                           coalesce(t."invoiceId", paid."invoiceId", back."invoiceId") AS invoice,
                           coalesce(paid."documentId", back."documentId",
                                    p."voidedAllocations"->0->>'documentId') AS document,
                           CASE WHEN m.own AND m.type = 'sale' THEN (SELECT sum(l.amount) FROM "PosCashOutLine" l
                                WHERE l."paymentId" = m."paymentId" AND l.kind = 'change'
                                AND l."currencyCode" = upper(:own)) END AS change,
                           CASE WHEN m.own THEN NULL WHEN m.type = 'sale' THEN p."tenderRate"
                                ELSE (SELECT max(l.rate) FROM "PosCashOutLine" l WHERE l."paymentId" = m."paymentId"
                                AND l.kind = m.type AND l."currencyCode" = m.currency) END AS rate
                    FROM moved m LEFT JOIN "Payment" p ON p.id = m."paymentId"
                    LEFT JOIN "PosTip" t ON m.own AND m."paymentId" IS NULL AND t."organizationId" = :org
                         AND t."cashSessionId" = m."cashSessionId" AND t."cashMovementId" = m.id
                    %3$s)
                SELECT k.*, coalesce(i."invoiceNumber", d."documentNumber") AS number FROM known k
                LEFT JOIN "Invoice" i ON i.id = k.invoice AND i."organizationId" = :org
                LEFT JOIN "Document" d ON d.id = k.document AND d."organizationId" = :org
                ORDER BY k."createdAt", (k.type IN ('sale', 'pay_in')) DESC, k.id"""
                .formatted(ownWhich, otherWhich, PAID_FOR))
                .param("own", own).param("org", org).param("key", key)
                .query((rs, n) -> new Row(rs.getString("id"), rs.getString("currency"), rs.getString("type"),
                        rs.getBigDecimal("amount"), rs.getBigDecimal("change") == null ? BigDecimal.ZERO
                                : rs.getBigDecimal("change"),
                        rs.getBigDecimal("rate"), rs.getString("reason"), instant(rs, "createdAt"),
                        instant(rs, "shown"), rs.getString("paymentId"), rs.getString("invoice"),
                        rs.getString("number"), rs.getString("entry"))).list();
    }

    /** A payment that never reached a drawer: mobile money, a card, a bank, a gift card. */
    private record OtherMeans(String id, String kind, String label, String currency, BigDecimal amount,
            BigDecimal rate, Instant at, Instant shown, String invoiceId, String number) {}

    private List<OtherMeans> otherMeans(String org, String own, String which, String key) {
        return jdbc.sql("""
                SELECT p.id, CASE WHEN p.direction::text = 'inbound' THEN 'sale' WHEN p."refundOfId" IS NOT NULL
                       THEN 'refund' ELSE 'supplier_payment' END AS kind, p."paymentMethod" AS method,
                       coalesce((SELECT m.label FROM "PosPaymentMethod" m WHERE m."organizationId" = :org
                            AND m."accountId" = p."accountId" AND m."deletedAt" IS NULL
                            ORDER BY m."isActive" DESC, m."sortOrder", m.id LIMIT 1), c.name) AS name,
                       upper(coalesce(p."tenderCurrencyId", p."currencyId", :own)) AS currency,
                       coalesce(p."tenderAmount", p.amount) AS amount, p."tenderRate" AS rate, p."createdAt",
                       coalesce(p."occurredAt", p."createdAt") AS shown, i.id AS invoice,
                       coalesce(i."invoiceNumber", d."documentNumber") AS number
                FROM "Payment" p LEFT JOIN "Account" c ON c.id = p."accountId"
                %2$s
                LEFT JOIN "Invoice" i ON i.id = coalesce(paid."invoiceId", back."invoiceId")
                     AND i."organizationId" = :org
                LEFT JOIN "Document" d ON d.id = coalesce(paid."documentId", back."documentId")
                     AND d."organizationId" = :org
                WHERE p."organizationId" = :org AND %1$s AND p."paymentMethod" <> 'cash'
                AND p.status::text <> 'cancelled' ORDER BY p."createdAt", p.id""".formatted(which, PAID_FOR))
                .param("own", own).param("org", org).param("key", key)
                .query((rs, n) -> new OtherMeans(rs.getString("id"), rs.getString("kind"),
                        label(rs.getString("method"), rs.getString("name")), rs.getString("currency"),
                        rs.getBigDecimal("amount"), rs.getBigDecimal("rate"), instant(rs, "createdAt"),
                        instant(rs, "shown"), rs.getString("invoice"), rs.getString("number"))).list();
    }

    /** What a customer calls a payment: the wallet or bank by name, everything else by its kind. */
    public static String label(String method, String name) {
        String kind = method == null ? "" : method.replace('_', ' ');
        boolean byName = List.of("mobile_money", "bank_transfer", "bank").contains(method) && name != null
                && !name.isBlank();
        return byName ? name : kind.isEmpty() ? "Other" : kind.substring(0, 1).toUpperCase() + kind.substring(1);
    }

    /**
     * The change of bills paid with the company's own cash only, by bill. A bill records what was handed over when it
     * is settled ({@code amountTendered}, every way of paying together; missing when it was the exact amount). Less
     * what the settle kept — the drawer's movements, the other payments of it and a tip — that is the change. The
     * settle is the bill's last one that touched a drawer: the payments whose movements carry its time, and those by
     * other means written after it began.
     *
     * <p>A settle with money or change in another currency is left out: its change is on record per currency.
     */
    private Map<String, Given> ownChange(String org, Collection<String> invoiceIds) {
        Map<String, Given> out = new LinkedHashMap<>();
        if (invoiceIds.isEmpty()) {
            return out;
        }
        record Paid(String invoiceId, BigDecimal handed, BigDecimal amount, Instant paidAt, BigDecimal kept,
                Instant drawerAt, boolean recorded, boolean rounded, BigDecimal tip, Instant tipAt) {}
        Map<String, List<Paid>> bills = new LinkedHashMap<>();
        jdbc.sql("""
                SELECT a."invoiceId", i."amountTendered", a.amount, p."createdAt", m.amount AS kept,
                       coalesce(m."createdAt", (SELECT max(c."createdAt") FROM "CashCurrencyMovement" c
                            WHERE c."paymentId" = p.id)) AS "drawerAt",
                       p."tenderCurrencyId" IS NOT NULL OR EXISTS (SELECT 1 FROM "PosCashOutLine" l
                            WHERE l."paymentId" = p.id AND l.kind = 'change') AS recorded,
                       EXISTS (SELECT 1 FROM "JournalLine" l WHERE l."journalEntryId" = p."journalEntryId"
                            AND l.description = :rounding) AS rounded,
                       t.amount AS tip, t."createdAt" AS "tipAt"
                FROM "PaymentAllocation" a JOIN "Invoice" i ON i.id = a."invoiceId"
                JOIN "Payment" p ON p.id = a."paymentId"
                LEFT JOIN "CashMovement" m ON m."paymentId" = p.id
                LEFT JOIN "PosTip" t ON t."organizationId" = :org AND t."invoiceId" = a."invoiceId" AND t.kind = 'tip'
                     AND t."paymentMethod" = 'cash'
                WHERE a."organizationId" = :org AND a."invoiceId" IN (:invoices) AND i."amountTendered" IS NOT NULL
                AND p.direction::text = 'inbound' AND p.status::text <> 'cancelled'""")
                .param("rounding", TillTenderService.ROUNDING_LINE).param("org", org).param("invoices", invoiceIds)
                .query((rs, n) -> new Paid(rs.getString("invoiceId"), rs.getBigDecimal("amountTendered"),
                        rs.getBigDecimal("amount"), instant(rs, "createdAt"), rs.getBigDecimal("kept"),
                        instant(rs, "drawerAt"), rs.getBoolean("recorded"), rs.getBoolean("rounded"),
                        rs.getBigDecimal("tip"), instant(rs, "tipAt")))
                .list().forEach(p -> bills.computeIfAbsent(p.invoiceId(), k -> new ArrayList<>()).add(p));
        bills.forEach((invoiceId, paid) -> {
            Instant settle = paid.stream().map(Paid::drawerAt).filter(x -> x != null).max(Comparator.naturalOrder())
                    .orElse(null);
            if (settle == null) {
                return;
            }
            Paid any = paid.getFirst();
            BigDecimal left = any.handed();
            BigDecimal before = BigDecimal.ZERO;
            boolean recorded = false;
            boolean rounded = false;
            for (Paid p : paid) {
                if (p.drawerAt() != null ? !p.drawerAt().equals(settle) : p.paidAt().isBefore(settle)) {
                    before = before.add(p.amount());
                    continue;
                }
                recorded |= p.recorded();
                rounded |= p.rounded();
                left = left.subtract(p.kept() == null ? p.amount() : p.kept());
            }
            if (any.tip() != null && settle.equals(any.tipAt())) {
                left = left.subtract(any.tip());
            }
            if (rounded) {
                // a bill sold on credit and closed in whole steps names what was handed over in all, earlier parts too
                left = left.subtract(before);
            }
            if (!recorded && left.signum() > 0) {
                out.put(invoiceId, new Given(settle, left));
            }
        });
        return out;
    }

    private int scale(String currency) {
        return jdbc.sql("SELECT coalesce((SELECT \"decimalPlaces\" FROM \"Currency\" WHERE upper(code) = upper(?)), 2)")
                .param(currency).query(Integer.class).single();
    }

    /** A time of the database: written without a zone, in UTC. */
    private static Instant instant(ResultSet rs, String column) throws SQLException {
        LocalDateTime at = rs.getObject(column, LocalDateTime.class);
        return at == null ? null : at.toInstant(ZoneOffset.UTC);
    }

    private static String plain(BigDecimal v) {
        return PostingService.plain(v);
    }
}
