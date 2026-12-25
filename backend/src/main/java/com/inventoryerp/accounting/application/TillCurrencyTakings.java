package com.inventoryerp.accounting.application;

import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.web.JsonConfig;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ADR-S106 section 17: the money a company's tills take in other currencies, day by day. One row per day, till and
 * currency: what was taken, given as change, refunded, put in, taken out and banked, what a count found missing or
 * over, and what the drawer held when the day ended. Read only.
 *
 * <p>A day is the one of the shift, as on its X and Z report: what it sells, counts and banks after midnight belongs to
 * the evening it was opened on. What has no shift counts on the trading day, which starts at 06:00, as in the other
 * reports of the POS. (The journal dates a sale after midnight on the new day and the count and the deposits of the same
 * shift on the old one, so rows by the date of the entry would show a drawer below zero every such night.) The figures
 * are those of the ledger all the same, and the rows of a till follow from each other: what it held before, plus and
 * minus the row, is what it holds after, and the last one is the balance of the drawer's account. {@code matches}
 * compares the two records of the same money, the drawer movements the till wrote and the journal lines on the drawer's
 * account. The checks behind it, shift by shift and payment by payment, are in {@link TillCurrencyReconciliation}.
 *
 * <p>A caller who closes blind ({@link CashSessionService#blindRegisters}) gets neither the takings of an open shift
 * nor what its drawer holds: {@code null}, and {@code blind: true} on the row.
 */
@Service
public class TillCurrencyTakings {

    /** The movements and the ledger differ. */
    static final String MOVEMENTS_DIFFER = "movements_differ";
    /** The ledger moved the drawer's account without a till: a journal entry made by hand, or a reversal. */
    static final String ENTRY_WITHOUT_TILL = "entry_without_till";
    /** The drawer holds less than nothing. */
    static final String BELOW_ZERO = "below_zero";

    private static final String BEFORE = "before";
    private static final String AFTER = "after";

    /** What a row says of the cash of an open shift; with the rest of the row it tells what the drawer holds. */
    private static final List<String> TOLD_AFTER_THE_COUNT = List.of("taken", "takenValue", "changeGiven", "refunded",
            "closing", "closingValue");

    private final JdbcClient jdbc;
    private final PostingService posting;
    private final TillRateService rates;
    private final CashSessionService sessions;

    public TillCurrencyTakings(JdbcClient jdbc, PostingService posting, TillRateService rates,
            CashSessionService sessions) {
        this.jdbc = jdbc;
        this.posting = posting;
        this.rates = rates;
        this.sessions = sessions;
    }

    /** One till and one currency; a payment recorded without a shift has no till. */
    private record Key(String registerId, String registerName, String currency, int decimals) {}

    /** The figures of one day; the first two groups are in the currency, {@code *Value} in the company's. */
    private static final class Day {
        private BigDecimal taken = BigDecimal.ZERO;
        private BigDecimal takenValue = BigDecimal.ZERO;
        private BigDecimal change = BigDecimal.ZERO;
        private BigDecimal refunded = BigDecimal.ZERO;
        private BigDecimal cashIn = BigDecimal.ZERO;
        private BigDecimal cashOut = BigDecimal.ZERO;
        private BigDecimal banked = BigDecimal.ZERO;
        private BigDecimal difference = BigDecimal.ZERO;
        private BigDecimal other = BigDecimal.ZERO;
        private BigDecimal otherValue = BigDecimal.ZERO;
        /** Money of the old books that was entered for this day (ADR-S108): there when the day began, no movement. */
        private BigDecimal broughtOver = BigDecimal.ZERO;
        private BigDecimal otherwise = BigDecimal.ZERO;
        private BigDecimal otherwiseValue = BigDecimal.ZERO;
        /** What the till wrote down and what the ledger has for it. */
        private BigDecimal recorded = BigDecimal.ZERO;
        private BigDecimal recordedValue = BigDecimal.ZERO;
        private BigDecimal booked = BigDecimal.ZERO;
        private BigDecimal bookedValue = BigDecimal.ZERO;
        /** Everything the ledger moved on the drawer's account. */
        private BigDecimal ledger = BigDecimal.ZERO;
        private BigDecimal ledgerValue = BigDecimal.ZERO;
    }

    /** A till's drawer of one currency over the time asked for. */
    private static final class Drawer {
        private BigDecimal before = BigDecimal.ZERO;
        private BigDecimal beforeValue = BigDecimal.ZERO;
        private BigDecimal now = BigDecimal.ZERO;
        private BigDecimal nowValue = BigDecimal.ZERO;
        private boolean kept;
        private final TreeMap<LocalDate, Day> days = new TreeMap<>();

        private Day day(LocalDate d) {
            return days.computeIfAbsent(d, k -> new Day());
        }
    }

    /**
     * The days {@code from} to {@code to} (inclusive) on which money in another currency moved, newest first; what each
     * drawer holds now; and the sales an offline till made at a rate that was no longer in force.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> report(LocalDate from, LocalDate to, String cashRegisterId) {
        String org = TenantContext.organizationId();
        String register = cashRegisterId == null || cashRegisterId.isBlank() ? null : cashRegisterId;
        Map<String, Key> accounts = accounts(org, register);
        Map<Key, Drawer> drawers = new LinkedHashMap<>();
        accounts.values().forEach(k -> drawers.computeIfAbsent(k, x -> new Drawer()).kept = true);
        if (!accounts.isEmpty()) {
            ledger(org, from, to, accounts, drawers);
            movements(org, from, to, accounts, drawers);
        }
        otherwise(org, register, from, to, drawers);

        Map<String, LocalDate> blind = sessions.blindRegisters();
        List<Map<String, Object>> rows = new ArrayList<>();
        List<Map<String, Object>> held = new ArrayList<>();
        drawers.forEach((key, drawer) -> {
            LocalDate blindFrom = blind.get(key.registerId());
            BigDecimal closing = drawer.before;
            BigDecimal closingValue = drawer.beforeValue;
            for (Map.Entry<LocalDate, Day> e : drawer.days.entrySet()) {
                BigDecimal opening = closing.add(e.getValue().broughtOver);
                closing = closing.add(e.getValue().ledger);
                closingValue = closingValue.add(e.getValue().ledgerValue);
                Map<String, Object> row = row(key, e.getKey(), e.getValue(), opening, closing, closingValue);
                if (blindFrom != null && !e.getKey().isBefore(blindFrom)) {
                    hide(row, TOLD_AFTER_THE_COUNT);
                    if (e.getKey().isAfter(blindFrom)) {
                        hide(row, List.of("opening"));
                    }
                }
                rows.add(row);
            }
            if (drawer.kept) {
                Map<String, Object> m = head(key);
                m.put("holds", plain(drawer.now));
                m.put("value", plain(drawer.nowValue));
                if (blindFrom != null) {
                    hide(m, List.of("holds", "value"));
                }
                held.add(m);
            }
        });
        Comparator<Map<String, Object>> byTill = Comparator.comparing((Map<String, Object> m) -> String.valueOf(
                m.get("registerName"))).thenComparing(m -> (String) m.get("currency"));
        rows.sort(Comparator.comparing((Map<String, Object> m) -> (String) m.get("date")).reversed()
                .thenComparing(byTill));
        held.sort(byTill);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("baseCurrency", posting.baseCurrency());
        out.put("rows", rows);
        out.put("drawers", held);
        out.put("oldRates", oldRates(org, register, from, to));
        return out;
    }

    /**
     * Whose drawer each account is, by {@code account|currency}: the till it is named for now, else the till whose
     * shifts used it last.
     */
    private Map<String, Key> accounts(String org, String register) {
        Map<String, Key> out = new HashMap<>();
        jdbc.sql("SELECT d.\"accountId\", d.currency, d.\"cashRegisterId\", r.code || ' - ' || r.name,"
                        + " c.\"decimalPlaces\" FROM (SELECT DISTINCT ON (x.\"accountId\", x.currency) x.* FROM"
                        + " (SELECT m.\"accountId\", m.\"currencyCode\" AS currency, m.\"cashRegisterId\", 0 AS past,"
                        + " m.\"createdAt\" AS at FROM \"CashRegisterCurrencyAccount\" m WHERE m.\"organizationId\" ="
                        + " :org UNION ALL SELECT c.\"accountId\", c.\"currencyCode\", s.\"cashRegisterId\", 1,"
                        + " s.\"openedAt\" FROM \"CashSessionCurrency\" c JOIN \"CashSession\" s ON s.id ="
                        + " c.\"cashSessionId\" WHERE c.\"organizationId\" = :org) x ORDER BY x.\"accountId\","
                        + " x.currency, x.past, x.at DESC) d JOIN \"CashRegister\" r ON r.id = d.\"cashRegisterId\""
                        + " JOIN \"Currency\" c ON c.code = d.currency WHERE (:register::text IS NULL OR"
                        + " d.\"cashRegisterId\" = :register) ORDER BY r.code, d.currency")
                .param("org", org).param("register", register)
                .query((rs, n) -> out.put(rs.getString(1) + "|" + rs.getString(2).toUpperCase(),
                        new Key(rs.getString(3), rs.getString(4), rs.getString(2), rs.getInt(5)))).list();
        return out;
    }

    /**
     * SQL for the day something belongs to: the one of its shift ({@code shift}, the alias of a {@code CashSession} that
     * may be missing), else the trading day of the moment {@code at} ({@link OrgDates#tradingDate}). Exactly midnight is
     * a date that was typed without a time and stays that date ({@code company_day}).
     */
    private static String day(String shift, String at) {
        return "coalesce(" + shift + ".\"businessDate\", company_day(CASE WHEN " + at + " = date_trunc('day', " + at
                + ") THEN " + at + " ELSE " + at + " - interval '" + OrgDates.TRADING_DAY_START_HOUR + " hours' END))";
    }

    /**
     * What the ledger moved on the drawers' accounts, per day and by what it says of the reason. The shift of an entry is
     * that of the drawer movement it belongs to, or the one it opens or counts; a deposit after the close is a matter of
     * the day it was made.
     */
    private void ledger(String org, LocalDate from, LocalDate to, Map<String, Key> accounts,
            Map<Key, Drawer> drawers) {
        List<String> ids = accounts.keySet().stream().map(k -> k.substring(0, k.indexOf('|'))).distinct().toList();
        jdbc.sql("SELECT l.\"accountId\", upper(l.\"currencyId\"), CASE WHEN e.day < :from THEN '" + BEFORE
                        + "' WHEN e.day > :to THEN '" + AFTER + "' ELSE e.day::text END AS day, CASE WHEN"
                        + " e.recorded THEN 'movements' WHEN e.brought THEN 'broughtOver' WHEN e.\"sourceType\" ="
                        // A float brought from a safe is put in: its entry has a second line in the currency. A drawer
                        // that opens with more or less than the ledger has is a difference found by a count.
                        + " 'cash_session_opening' AND EXISTS (SELECT 1 FROM \"JournalLine\" o WHERE"
                        + " o.\"journalEntryId\" = e.id AND o.id <> l.id AND upper(o.\"currencyId\") ="
                        + " upper(l.\"currencyId\")) THEN 'float' WHEN e.\"sourceType\" IN ('cash_session_opening',"
                        + " 'cash_session_variance') THEN 'difference' WHEN e.\"sourceType\" ="
                        + " 'cash_session_banking' THEN 'banked' ELSE 'other' END AS source, sum(l.debit - l.credit),"
                        + " sum(l.\"baseDebit\" - l.\"baseCredit\") FROM \"JournalLine\" l JOIN (SELECT j.id,"
                        + " j.\"sourceType\", m.shift IS NOT NULL AS recorded, j.\"balanceDate\" IS NOT NULL AS"
                        // the old books end at 00:00, not at the hour the day of a till starts
                        + " brought, CASE WHEN j.\"balanceDate\" IS NOT NULL THEN company_day(j.\"postingDate\")"
                        + " ELSE " + day("s", "j.\"postingDate\"") + " END"
                        + " AS day FROM \"JournalEntry\" j LEFT JOIN (SELECT \"journalEntryId\","
                        + " min(\"cashSessionId\") AS shift FROM \"CashCurrencyMovement\" WHERE \"organizationId\" ="
                        + " :org AND \"journalEntryId\" IS NOT NULL GROUP BY 1) m ON m.\"journalEntryId\" = j.id LEFT"
                        + " JOIN \"CashSession\" s ON s.id = coalesce(m.shift, CASE WHEN j.\"sourceType\" IN"
                        + " ('cash_session_opening', 'cash_session_variance') THEN j.\"sourceId\" END) WHERE"
                        + " j.\"organizationId\" = :org AND j.status::text IN ('posted', 'reversed')) e ON e.id ="
                        + " l.\"journalEntryId\" WHERE l.\"organizationId\" = :org AND l.\"accountId\" IN (:accounts)"
                        + " GROUP BY 1, 2, 3, 4")
                .param("org", org).param("from", from).param("to", to)
                .param("accounts", ids)
                .query(rs -> {
                    Key key = accounts.get(rs.getString(1) + "|" + rs.getString(2));
                    if (key == null) {
                        return; // a line in another currency than the drawer's
                    }
                    Drawer drawer = drawers.get(key);
                    BigDecimal amount = rs.getBigDecimal(5);
                    BigDecimal value = rs.getBigDecimal(6);
                    drawer.now = drawer.now.add(amount);
                    drawer.nowValue = drawer.nowValue.add(value);
                    String day = rs.getString(3);
                    if (BEFORE.equals(day)) {
                        drawer.before = drawer.before.add(amount);
                        drawer.beforeValue = drawer.beforeValue.add(value);
                    }
                    if (BEFORE.equals(day) || AFTER.equals(day)) {
                        return;
                    }
                    Day d = drawer.day(LocalDate.parse(day));
                    d.ledger = d.ledger.add(amount);
                    d.ledgerValue = d.ledgerValue.add(value);
                    switch (rs.getString(4)) {
                        case "movements" -> {
                            d.booked = d.booked.add(amount);
                            d.bookedValue = d.bookedValue.add(value);
                        }
                        case "float" -> d.cashIn = d.cashIn.add(amount);
                        case "difference" -> d.difference = d.difference.add(amount);
                        case "banked" -> d.banked = d.banked.subtract(amount);
                        case "broughtOver" -> d.broughtOver = d.broughtOver.add(amount);
                        default -> {
                            d.other = d.other.add(amount);
                            d.otherValue = d.otherValue.add(value);
                        }
                    }
                });
    }

    /** What the tills wrote down, on the day of the shift. */
    private void movements(String org, LocalDate from, LocalDate to, Map<String, Key> accounts,
            Map<Key, Drawer> drawers) {
        String day = day("s", "coalesce(e.\"postingDate\", m.\"createdAt\")");
        jdbc.sql("SELECT m.\"accountId\", upper(m.\"currencyCode\"), " + day + ", m.\"movementType\", coalesce(j.code ="
                        + " 'BANK', false), sum(m.amount), sum(m.\"baseAmount\") FROM \"CashCurrencyMovement\" m LEFT"
                        + " JOIN \"CashSession\" s ON s.id = m.\"cashSessionId\" LEFT JOIN \"JournalEntry\" e ON"
                        + " e.id = m.\"journalEntryId\" LEFT JOIN \"Journal\" j ON j.id = e.\"journalId\" WHERE"
                        + " m.\"organizationId\" = :org AND " + day + " BETWEEN :from AND :to GROUP BY 1, 2, 3, 4, 5")
                .param("org", org).param("from", from).param("to", to)
                .query(rs -> {
                    Key key = accounts.get(rs.getString(1) + "|" + rs.getString(2));
                    if (key == null) {
                        return; // another till than the one asked for
                    }
                    Day d = drawers.get(key).day(rs.getObject(3, LocalDate.class));
                    String type = rs.getString(4);
                    BigDecimal amount = rs.getBigDecimal(6);
                    BigDecimal value = rs.getBigDecimal(7);
                    boolean in = CashCurrencyMovements.INFLOWS.contains(type);
                    d.recorded = in ? d.recorded.add(amount) : d.recorded.subtract(amount);
                    d.recordedValue = in ? d.recordedValue.add(value) : d.recordedValue.subtract(value);
                    switch (type) {
                        case "sale" -> {
                            d.taken = d.taken.add(amount);
                            d.takenValue = d.takenValue.add(value);
                        }
                        case "change" -> d.change = d.change.add(amount);
                        case "refund" -> d.refunded = d.refunded.add(amount);
                        case "pay_in" -> d.cashIn = d.cashIn.add(amount);
                        case "pay_out" -> {
                            if (rs.getBoolean(5)) {
                                d.banked = d.banked.add(amount);
                            } else {
                                d.cashOut = d.cashOut.add(amount);
                            }
                        }
                        default -> d.difference = d.difference.add(amount); // a correction of the count, signed
                    }
                });
    }

    /** What went to a bank, card or mobile-money account in another currency, less what was refunded from it. */
    private void otherwise(String org, String register, LocalDate from, LocalDate to, Map<Key, Drawer> drawers) {
        String day = day("s", "coalesce(e.\"postingDate\", p.\"paymentDate\")");
        jdbc.sql("SELECT s.\"cashRegisterId\", r.code || ' - ' || r.name, p.\"tenderCurrencyId\", c.\"decimalPlaces\", "
                        + day + ", sum(CASE WHEN p.direction::text = 'inbound' THEN p.\"tenderAmount\" ELSE"
                        + " -p.\"tenderAmount\" END),"
                        + " sum((CASE WHEN p.direction::text = 'inbound' THEN 1 ELSE -1 END) *"
                        + " round(p.\"tenderAmount\" * p.\"tenderRate\", :scale))"
                        + " FROM \"Payment\" p JOIN \"Currency\" c ON c.code = p.\"tenderCurrencyId\" LEFT JOIN"
                        + " \"JournalEntry\" e ON e.id = p.\"journalEntryId\" LEFT JOIN \"CashSession\" s ON s.id ="
                        + " p.\"cashSessionId\" LEFT JOIN \"CashRegister\" r ON r.id = s.\"cashRegisterId\" WHERE"
                        + " p.\"organizationId\" = :org AND p.\"tenderCurrencyId\" IS NOT NULL AND"
                        + " p.\"paymentMethod\"::text <> 'cash' AND p.status::text <> 'cancelled' AND"
                        + " (:register::text IS NULL OR s.\"cashRegisterId\" = :register) AND " + day
                        + " BETWEEN :from AND :to GROUP BY 1, 2, 3, 4, 5")
                .param("org", org).param("register", register).param("from", from).param("to", to)
                .param("scale", baseScale())
                .query(rs -> {
                    Key key = new Key(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4));
                    Day d = drawers.computeIfAbsent(key, k -> new Drawer()).day(rs.getObject(5, LocalDate.class));
                    d.otherwise = d.otherwise.add(rs.getBigDecimal(6));
                    d.otherwiseValue = d.otherwiseValue.add(rs.getBigDecimal(7));
                });
    }

    private Map<String, Object> row(Key key, LocalDate date, Day d, BigDecimal opening, BigDecimal closing,
            BigDecimal closingValue) {
        List<String> problems = new ArrayList<>();
        if (!same(d.recorded, d.booked) || !same(d.recordedValue, d.bookedValue)) {
            problems.add(MOVEMENTS_DIFFER);
        }
        if (!same(d.other, BigDecimal.ZERO) || !same(d.otherValue, BigDecimal.ZERO)) {
            problems.add(ENTRY_WITHOUT_TILL);
        }
        if (closing.compareTo(TillCurrencyReconciliation.TOLERANCE.negate()) < 0) {
            problems.add(BELOW_ZERO);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("date", date.toString());
        m.putAll(head(key));
        m.put("opening", plain(opening));
        m.put("taken", plain(d.taken));
        m.put("takenValue", plain(d.takenValue));
        m.put("changeGiven", plain(d.change));
        m.put("refunded", plain(d.refunded));
        m.put("cashIn", plain(d.cashIn));
        m.put("cashOut", plain(d.cashOut));
        m.put("banked", plain(d.banked));
        m.put("countDifference", plain(d.difference));
        m.put("other", plain(d.other));
        m.put("closing", plain(closing));
        m.put("closingValue", plain(closingValue));
        m.put("otherwise", plain(d.otherwise));
        m.put("otherwiseValue", plain(d.otherwiseValue));
        m.put("matches", problems.isEmpty());
        m.put("problems", problems);
        return m;
    }

    private static void hide(Map<String, Object> row, List<String> figures) {
        figures.forEach(f -> row.put(f, null));
        row.put("blind", true);
    }

    private static Map<String, Object> head(Key key) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("registerId", key.registerId());
        m.put("registerName", key.registerName());
        m.put("currency", key.currency());
        m.put("decimals", key.decimals());
        return m;
    }

    /**
     * The payments an offline till took at a rate that was not the one in force at that moment
     * ({@code Payment.tenderRateReview}), newest first, with the rate that was. {@code difference} is what the money
     * would have been worth more (or less, when negative) at that rate.
     */
    private List<Map<String, Object>> oldRates(String org, String register, LocalDate from, LocalDate to) {
        record Row(String id, String invoiceId, String invoiceNumber, String registerName, Instant at, String currency,
                int decimals, BigDecimal amount, BigDecimal rate, boolean single) {}
        List<Row> rows = jdbc.sql("SELECT p.id, i.id, i.\"invoiceNumber\", r.code || ' - ' || r.name,"
                        + " p.\"paymentDate\", p.\"tenderCurrencyId\", c.\"decimalPlaces\", p.\"tenderAmount\","
                        + " p.\"tenderRate\", coalesce(t.\"rateMode\" = 'single', false) FROM \"Payment\" p JOIN"
                        + " \"Currency\" c ON c.code = p.\"tenderCurrencyId\" LEFT JOIN \"CashSession\" s ON s.id ="
                        + " p.\"cashSessionId\" LEFT JOIN \"CashRegister\" r ON r.id = s.\"cashRegisterId\" LEFT JOIN"
                        + " \"PosTillCurrency\" t ON t.\"organizationId\" = p.\"organizationId\" AND"
                        + " t.\"currencyCode\" = p.\"tenderCurrencyId\" LEFT JOIN LATERAL (SELECT v.id,"
                        + " v.\"invoiceNumber\" FROM \"PaymentAllocation\" a JOIN \"Invoice\" v ON v.id ="
                        + " a.\"invoiceId\" WHERE a.\"paymentId\" = p.id LIMIT 1) i ON true WHERE p.\"organizationId\""
                        + " = :org AND p.\"tenderRateReview\" AND p.status::text <> 'cancelled' AND (:register::text"
                        + " IS NULL OR s.\"cashRegisterId\" = :register) AND " + day("s", "p.\"paymentDate\"")
                        + " BETWEEN :from AND :to ORDER BY p.\"paymentDate\" DESC, p.id")
                .param("org", org).param("register", register).param("from", from).param("to", to)
                .query((rs, n) -> new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getTimestamp(5).toInstant(), rs.getString(6), rs.getInt(7), rs.getBigDecimal(8),
                        rs.getBigDecimal(9), rs.getBoolean(10))).list();
        List<Map<String, Object>> out = new ArrayList<>();
        int scale = rows.isEmpty() ? 0 : baseScale();
        for (Row r : rows) {
            TillRateService.Pair then = rates.inForce(r.currency(), r.at(), r.single());
            BigDecimal inForce = then == null ? null : then.buy().rate();
            BigDecimal more = inForce == null ? null
                    : r.amount().multiply(inForce).setScale(scale, RoundingMode.HALF_UP)
                            .subtract(r.amount().multiply(r.rate()).setScale(scale, RoundingMode.HALF_UP));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("paymentId", r.id());
            m.put("invoiceId", r.invoiceId());
            m.put("invoiceNumber", r.invoiceNumber());
            m.put("registerName", r.registerName());
            m.put("paidAt", JsonConfig.toJsIso(r.at()));
            m.put("currency", r.currency());
            m.put("decimals", r.decimals());
            m.put("amount", plain(r.amount()));
            m.put("rate", plain(r.rate()));
            m.put("rateInForce", plain(inForce));
            m.put("difference", plain(more));
            out.add(m);
        }
        return out;
    }

    /** The decimals of the company's currency: what a tender is worth is rounded to them. */
    private int baseScale() {
        return jdbc.sql("SELECT \"decimalPlaces\" FROM \"Currency\" WHERE upper(code) = upper(?)")
                .param(posting.baseCurrency()).query(Integer.class).optional().orElse(2);
    }

    private static boolean same(BigDecimal a, BigDecimal b) {
        return a.subtract(b).abs().compareTo(TillCurrencyReconciliation.TOLERANCE) <= 0;
    }

    private static String plain(BigDecimal v) {
        return v == null ? null : PostingService.plain(v);
    }
}
