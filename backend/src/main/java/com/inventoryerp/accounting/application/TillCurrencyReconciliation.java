package com.inventoryerp.accounting.application;

import com.inventoryerp.kernel.tenancy.TenantContext;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ADR-S106 (MC-3.5): the reconciliation of the money a company's tills hold in other currencies. Read-only. It answers
 * five questions, each with the rows that fail it:
 *
 * <ol>
 * <li><b>Drawers</b>: is what the ledger holds on each drawer account, in the drawer's currency, explained by shift
 * records (movements, opening floats, over / short, banking), and is no drawer below zero?
 * <li><b>Shifts</b>: does each shift's drawer hold what its float and movements say, and was each difference at the
 * count posted as counted?
 * <li><b>Payments</b>: does each cash tender in another currency, and each change or refund leg, have its drawer
 * movement?
 * <li><b>Refunds</b>: is what went back in a tender's currency what the original payment records, and never more than
 * was received?
 * <li><b>Exchange differences</b>: is the gain or loss recorded on till payments the value given less the carrying
 * value of the cash that left, and is that what the exchange accounts received?
 * </ol>
 *
 * The same checks as plain SQL are in {@code docs/audits/2026-12-22-pos-multi-currency-checks.sql}.
 *
 * <p>A caller who closes blind ({@link CashSessionService#blindRegisters}) is told whether an open shift's drawer
 * agrees, not what it holds: the amounts are {@code null}, with {@code blind: true}, and an issue says what differs
 * without them.
 */
@Service
public class TillCurrencyReconciliation {

    /** Amounts closer than this are equal (journal lines keep six decimals, rates ten). */
    static final BigDecimal TOLERANCE = new BigDecimal("0.01");

    /** Closed shifts are listed this many days back by default. */
    static final int DEFAULT_DAYS = 35;

    /** Most rows one section lists; {@code truncated} says when there were more. */
    static final int ROW_LIMIT = 500;

    private static final String POSTED = "e.status::text IN ('posted', 'reversed')";

    private static final String SIGNED_AMOUNT = "CASE WHEN m.\"movementType\" IN ('sale', 'pay_in', 'adjustment') THEN"
            + " m.amount ELSE -m.amount END";

    private static final String SIGNED_VALUE = "CASE WHEN m.\"movementType\" IN ('sale', 'pay_in', 'adjustment') THEN"
            + " m.\"baseAmount\" ELSE -m.\"baseAmount\" END";

    private record Pair(BigDecimal amount, BigDecimal value) {

        static final Pair ZERO = new Pair(BigDecimal.ZERO, BigDecimal.ZERO);

        Pair plus(Pair o) {
            return new Pair(amount.add(o.amount), value.add(o.value));
        }

        boolean equalTo(Pair o) {
            return same(amount, o.amount) && same(value, o.value);
        }

        Map<String, Object> view() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("amount", plain(amount));
            m.put("value", plain(value));
            return m;
        }
    }

    private final JdbcClient jdbc;
    private final PostingService posting;
    private final CashSessionService sessions;

    public TillCurrencyReconciliation(JdbcClient jdbc, PostingService posting, CashSessionService sessions) {
        this.jdbc = jdbc;
        this.posting = posting;
        this.sessions = sessions;
    }

    /**
     * The report. {@code cashRegisterId} limits drawers and shifts to one register; {@code days} is how far back closed
     * shifts are listed (open shifts always are). {@code ok} is true when no section found a difference.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> report(String cashRegisterId, Integer days) {
        String org = TenantContext.organizationId();
        String base = posting.baseCurrency();
        String register = cashRegisterId == null || cashRegisterId.isBlank() ? null : cashRegisterId;
        int back = days == null || days < 1 ? DEFAULT_DAYS : Math.min(days, 400);
        Set<String> blind = sessions.blindRegisters().keySet();
        List<String> issues = new ArrayList<>();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("asOf", Instant.now());
        out.put("baseCurrency", base);
        out.put("days", back);
        out.put("drawers", drawers(org, register, blind, issues));
        out.put("shifts", shifts(org, register, back, blind, issues));
        out.put("payments", payments(org, base, issues));
        out.put("refunds", refunds(org, issues));
        out.put("exchangeDifferences", exchangeDifferences(org, issues));
        out.put("issues", issues);
        out.put("ok", issues.isEmpty());
        return out;
    }

    // ------------------------------------------------------------------ 1. drawers

    private List<Map<String, Object>> drawers(String org, String register, Set<String> blind, List<String> issues) {
        record Drawer(String registerId, String registerCode, String currency, String accountId, String accountCode,
                String accountName) {}
        List<Drawer> drawers = jdbc.sql("SELECT d.\"cashRegisterId\", r.code, d.\"currencyCode\", d.\"accountId\","
                        + " a.code, a.name FROM (SELECT m.\"cashRegisterId\", m.\"currencyCode\", m.\"accountId\" FROM"
                        + " \"CashRegisterCurrencyAccount\" m WHERE m.\"organizationId\" = :org UNION SELECT"
                        + " s.\"cashRegisterId\", c.\"currencyCode\", c.\"accountId\" FROM \"CashSessionCurrency\" c"
                        + " JOIN \"CashSession\" s ON s.id = c.\"cashSessionId\" WHERE c.\"organizationId\" = :org) d"
                        + " JOIN \"CashRegister\" r ON r.id = d.\"cashRegisterId\" JOIN \"Account\" a ON a.id ="
                        + " d.\"accountId\" WHERE (:register::text IS NULL OR d.\"cashRegisterId\" = :register)"
                        + " ORDER BY r.code, d.\"currencyCode\", a.code")
                .param("org", org).param("register", register)
                .query((rs, n) -> new Drawer(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6))).list();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Drawer d : drawers) {
            Map<String, Pair> bySource = new LinkedHashMap<>();
            for (String k : List.of("movements", "opening", "variance", "banking", "other")) {
                bySource.put(k, Pair.ZERO);
            }
            jdbc.sql("SELECT CASE WHEN e.id IN (SELECT m.\"journalEntryId\" FROM \"CashCurrencyMovement\" m WHERE"
                            + " m.\"organizationId\" = :org AND m.\"accountId\" = :account AND m.\"currencyCode\" ="
                            + " :ccy AND m.\"journalEntryId\" IS NOT NULL) THEN 'movements' WHEN e.\"sourceType\" ="
                            + " 'cash_session_opening' THEN 'opening' WHEN e.\"sourceType\" = 'cash_session_variance'"
                            + " THEN 'variance' WHEN e.\"sourceType\" = 'cash_session_banking' THEN 'banking' ELSE"
                            + " 'other' END AS source, coalesce(sum(l.debit - l.credit), 0), coalesce(sum(l.\"baseDebit\""
                            + " - l.\"baseCredit\"), 0) FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON e.id ="
                            + " l.\"journalEntryId\" WHERE l.\"organizationId\" = :org AND l.\"accountId\" = :account"
                            + " AND upper(l.\"currencyId\") = upper(:ccy) AND " + POSTED + " GROUP BY 1")
                    .param("org", org).param("account", d.accountId()).param("ccy", d.currency())
                    .query((rs, n) -> bySource.put(rs.getString(1), new Pair(rs.getBigDecimal(2), rs.getBigDecimal(3))))
                    .list();
            Pair recorded = jdbc.sql("SELECT coalesce(sum(" + SIGNED_AMOUNT + "), 0), coalesce(sum(" + SIGNED_VALUE
                            + "), 0) FROM \"CashCurrencyMovement\" m WHERE m.\"organizationId\" = :org AND"
                            + " m.\"accountId\" = :account AND m.\"currencyCode\" = :ccy")
                    .param("org", org).param("account", d.accountId()).param("ccy", d.currency())
                    .query((rs, n) -> new Pair(rs.getBigDecimal(1), rs.getBigDecimal(2))).single();
            Pair ledger = bySource.values().stream().reduce(Pair.ZERO, Pair::plus);
            boolean tied = bySource.get("movements").equalTo(recorded);
            boolean negative = ledger.amount().compareTo(TOLERANCE.negate()) < 0;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("cashRegisterId", d.registerId());
            m.put("registerCode", d.registerCode());
            m.put("currency", d.currency());
            m.put("accountId", d.accountId());
            m.put("accountCode", d.accountCode());
            m.put("accountName", d.accountName());
            m.put("ledger", ledger.view());
            Map<String, Object> sources = new LinkedHashMap<>();
            bySource.forEach((k, v) -> sources.put(k, v.view()));
            m.put("ledgerBySource", sources);
            m.put("movementsRecorded", recorded.view());
            m.put("movementsTie", tied);
            m.put("negative", negative);
            m.put("ok", tied && !negative);
            boolean hidden = blind.contains(d.registerId());
            if (hidden) {
                m.put("blind", true);
                for (String k : List.of("ledger", "ledgerBySource", "movementsRecorded")) {
                    m.put(k, null);
                }
            }
            if (!tied) {
                issues.add("Drawer " + d.accountCode() + " (" + d.currency() + "): " + (hidden
                        ? "its shift movements are not what their journal entries say"
                        : "its shift movements add up to " + plain(recorded.amount()) + " (value "
                        + plain(recorded.value()) + "), their journal entries to "
                        + plain(bySource.get("movements").amount()) + " (value "
                        + plain(bySource.get("movements").value()) + ")"));
            }
            if (negative) {
                issues.add("Drawer " + d.accountCode() + " holds less than nothing: " + d.currency()
                        + (hidden ? "" : " " + plain(ledger.amount())));
            }
            out.add(m);
        }
        return out;
    }

    // ------------------------------------------------------------------ 2. shifts

    private Map<String, Object> shifts(String org, String register, int days, Set<String> blind,
            List<String> issues) {
        List<Map<String, Object>> rows = new ArrayList<>();
        int[] failed = {0};
        jdbc.sql("SELECT c.\"cashSessionId\", s.status::text AS status, s.\"openedAt\", s.\"closedAt\", r.code AS register,"
                        + " s.\"cashRegisterId\","
                        + " c.\"currencyCode\", c.\"accountId\", a.code AS account, c.\"openingFloat\","
                        + " c.\"closingExpected\", c.\"closingCounted\", c.\"closingDifference\","
                        + " c.\"closingDifferenceBase\", coalesce(mv.amount, 0) AS moved, coalesce(gl.amount, 0) AS ledger,"
                        + " coalesce(v.amount, 0) AS posted, coalesce(v.value, 0) AS posted_value, (SELECT count(*) FROM"
                        + " \"CashSessionCurrency\" o JOIN \"CashSession\" os ON os.id = o.\"cashSessionId\" WHERE"
                        + " o.\"accountId\" = c.\"accountId\" AND o.\"currencyCode\" = c.\"currencyCode\" AND os.status ="
                        + " 'open') AS open_on_account FROM \"CashSessionCurrency\" c JOIN \"CashSession\" s ON s.id ="
                        + " c.\"cashSessionId\" JOIN \"CashRegister\" r ON r.id = s.\"cashRegisterId\" JOIN \"Account\" a"
                        + " ON a.id = c.\"accountId\" LEFT JOIN LATERAL (SELECT sum(" + SIGNED_AMOUNT + ") AS amount FROM"
                        + " \"CashCurrencyMovement\" m WHERE m.\"cashSessionId\" = c.\"cashSessionId\" AND"
                        + " m.\"currencyCode\" = c.\"currencyCode\") mv ON true LEFT JOIN LATERAL (SELECT sum(l.debit -"
                        + " l.credit) AS amount FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON e.id ="
                        + " l.\"journalEntryId\" WHERE l.\"organizationId\" = c.\"organizationId\" AND l.\"accountId\" ="
                        + " c.\"accountId\" AND upper(l.\"currencyId\") = upper(c.\"currencyCode\") AND " + POSTED
                        + ") gl ON true LEFT JOIN LATERAL (SELECT sum(l.debit - l.credit) AS amount, sum(l.\"baseDebit\""
                        + " - l.\"baseCredit\") AS value FROM \"JournalLine\" l WHERE l.\"journalEntryId\" ="
                        + " c.\"varianceJournalEntryId\" AND l.\"accountId\" = c.\"accountId\") v ON true WHERE"
                        + " c.\"organizationId\" = :org AND (:register::text IS NULL OR s.\"cashRegisterId\" = :register)"
                        + " AND (s.status = 'open' OR s.\"closedAt\" >= now() - make_interval(days => :days)) ORDER BY"
                        + " s.\"openedAt\" DESC, c.\"currencyCode\"")
                .param("org", org).param("register", register).param("days", days)
                .query((rs, n) -> {
                    boolean open = "open".equals(rs.getString("status"));
                    BigDecimal opening = rs.getBigDecimal("openingFloat");
                    BigDecimal moved = rs.getBigDecimal("moved");
                    BigDecimal expected = opening.add(moved);
                    BigDecimal counted = rs.getBigDecimal("closingCounted");
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("cashSessionId", rs.getString("cashSessionId"));
                    m.put("status", rs.getString("status"));
                    m.put("registerCode", rs.getString("register"));
                    m.put("currency", rs.getString("currencyCode"));
                    m.put("accountCode", rs.getString("account"));
                    m.put("openedAt", rs.getTimestamp("openedAt").toInstant());
                    m.put("closedAt", rs.getTimestamp("closedAt") == null ? null
                            : rs.getTimestamp("closedAt").toInstant());
                    m.put("openingFloat", plain(opening));
                    m.put("movements", plain(moved));
                    m.put("expected", plain(expected));
                    boolean ok = true;
                    String problem = null;
                    if (open) {
                        BigDecimal ledger = rs.getBigDecimal("ledger");
                        m.put("ledger", plain(ledger));
                        boolean hidden = blind.contains(rs.getString("cashRegisterId"));
                        // two open shifts on one account cannot each be compared with the account
                        if (rs.getInt("open_on_account") == 1 && !same(ledger, expected)) {
                            ok = false;
                            problem = hidden ? "should hold another amount than the ledger holds"
                                    : "should hold " + plain(expected) + ", the ledger holds " + plain(ledger);
                        }
                        if (hidden) {
                            m.put("blind", true);
                            for (String k : List.of("movements", "expected", "ledger")) {
                                m.put(k, null);
                            }
                        }
                    } else if (counted == null) {
                        m.put("counted", null);
                        m.put("note", "not counted at the close; the next shift opens with the drawer's ledger balance");
                    } else {
                        BigDecimal difference = rs.getBigDecimal("closingDifference");
                        m.put("counted", plain(counted));
                        m.put("difference", plain(difference));
                        m.put("differenceValue", plain(rs.getBigDecimal("closingDifferenceBase")));
                        m.put("postedDifference", plain(rs.getBigDecimal("posted")));
                        m.put("postedDifferenceValue", plain(rs.getBigDecimal("posted_value")));
                        if (!same(rs.getBigDecimal("closingExpected"), expected)) {
                            ok = false;
                            problem = "was closed expecting " + plain(rs.getBigDecimal("closingExpected"))
                                    + "; its float and movements give " + plain(expected);
                        } else if (!same(difference, counted.subtract(expected))) {
                            ok = false;
                            problem = "difference " + plain(difference) + " is not counted less expected";
                        } else if (!same(rs.getBigDecimal("posted"), difference)
                                || !same(rs.getBigDecimal("posted_value"), rs.getBigDecimal("closingDifferenceBase"))) {
                            ok = false;
                            problem = "difference " + plain(difference) + " was posted as "
                                    + plain(rs.getBigDecimal("posted"));
                        }
                    }
                    m.put("ok", ok);
                    if (!ok) {
                        failed[0]++;
                        m.put("problem", problem);
                        if (failed[0] <= 20) {
                            issues.add("Shift " + rs.getString("cashSessionId") + " (" + rs.getString("register") + ", "
                                    + rs.getString("currencyCode") + "): " + problem);
                        }
                    }
                    return rows.add(m);
                }).list();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("checked", rows.size());
        out.put("failed", failed[0]);
        out.put("truncated", rows.size() > ROW_LIMIT);
        out.put("rows", rows.size() > ROW_LIMIT ? rows.subList(0, ROW_LIMIT) : rows);
        return out;
    }

    // ------------------------------------------------------------------ 3. payments

    private Map<String, Object> payments(String org, String base, List<String> issues) {
        List<Map<String, Object>> rows = new ArrayList<>();
        // a cash tender in another currency taken in a shift has one `sale` movement of what was handed over
        jdbc.sql("SELECT p.id, p.\"paymentNumber\", p.\"tenderCurrencyId\", p.\"tenderAmount\" FROM \"Payment\" p WHERE"
                        + " p.\"organizationId\" = :org AND p.direction = 'inbound' AND p.\"paymentMethod\" = 'cash' AND"
                        + " p.\"cashSessionId\" IS NOT NULL AND p.\"tenderCurrencyId\" IS NOT NULL AND"
                        + " upper(p.\"tenderCurrencyId\") <> upper(:base) AND (SELECT coalesce(sum(m.amount), 0) FROM"
                        + " \"CashCurrencyMovement\" m WHERE m.\"paymentId\" = p.id AND m.\"movementType\" = 'sale' AND"
                        + " m.\"currencyCode\" = p.\"tenderCurrencyId\") <> p.\"tenderAmount\" ORDER BY"
                        + " p.\"paymentNumber\" LIMIT " + (ROW_LIMIT + 1))
                .param("org", org).param("base", base)
                .query((rs, n) -> rows.add(row("paymentId", rs.getString(1), "paymentNumber", rs.getString(2),
                        "currency", rs.getString(3), "amount", plain(rs.getBigDecimal(4)), "problem",
                        "the tender has no drawer movement of its amount"))).list();
        // each change or refund leg in another currency that left a drawer has its movement
        jdbc.sql("SELECT p.id, p.\"paymentNumber\", o.kind, o.\"currencyCode\", sum(o.amount) FROM \"PosCashOutLine\" o"
                        + " JOIN \"Payment\" p ON p.id = o.\"paymentId\" WHERE o.\"organizationId\" = :org AND"
                        + " p.\"paymentMethod\" = 'cash' AND p.\"cashSessionId\" IS NOT NULL AND"
                        + " upper(o.\"currencyCode\") <> upper(:base) GROUP BY p.id, p.\"paymentNumber\", o.kind,"
                        + " o.\"currencyCode\" HAVING sum(o.amount) <> (SELECT coalesce(sum(m.amount), 0) FROM"
                        + " \"CashCurrencyMovement\" m WHERE m.\"paymentId\" = p.id AND m.\"movementType\" = o.kind AND"
                        + " m.\"currencyCode\" = o.\"currencyCode\") ORDER BY p.\"paymentNumber\" LIMIT "
                        + (ROW_LIMIT + 1))
                .param("org", org).param("base", base)
                .query((rs, n) -> rows.add(row("paymentId", rs.getString(1), "paymentNumber", rs.getString(2),
                        "currency", rs.getString(4), "amount", plain(rs.getBigDecimal(5)), "problem",
                        "the " + rs.getString(3) + " given has no drawer movement of its amount"))).list();
        long checked = jdbc.sql("SELECT (SELECT count(*) FROM \"Payment\" p WHERE p.\"organizationId\" = :org AND"
                        + " p.\"tenderCurrencyId\" IS NOT NULL) + (SELECT count(DISTINCT o.\"paymentId\") FROM"
                        + " \"PosCashOutLine\" o JOIN \"Payment\" p ON p.id = o.\"paymentId\" WHERE"
                        + " o.\"organizationId\" = :org AND p.\"tenderCurrencyId\" IS NULL)")
                .param("org", org).query(Long.class).single();
        return section(checked, rows, issues, "payment", "Payment ");
    }

    // ------------------------------------------------------------------ 4. refunds

    private Map<String, Object> refunds(String org, List<String> issues) {
        List<Map<String, Object>> rows = new ArrayList<>();
        // what an original records as gone back in its currency is what its refunds paid out in it, and no more than
        // it received; every refund names its original and has its journal entry
        jdbc.sql("SELECT p.id, p.\"paymentNumber\", p.\"tenderCurrencyId\", p.\"tenderAmount\","
                        + " coalesce(p.\"tenderRefundedAmount\", 0), coalesce(r.amount, 0) FROM \"Payment\" p LEFT JOIN"
                        + " LATERAL (SELECT sum(x.\"tenderAmount\") AS amount FROM \"Payment\" x WHERE x.\"refundOfId\" ="
                        + " p.id AND x.direction = 'outbound' AND"
                        + " x.\"tenderCurrencyId\" = p.\"tenderCurrencyId\") r ON true WHERE p.\"organizationId\" = :org"
                        + " AND p.direction = 'inbound' AND p.\"tenderCurrencyId\" IS NOT NULL AND"
                        + " (coalesce(p.\"tenderRefundedAmount\", 0) <> coalesce(r.amount, 0) OR"
                        + " coalesce(p.\"tenderRefundedAmount\", 0) > p.\"tenderAmount\") ORDER BY p.\"paymentNumber\""
                        + " LIMIT " + (ROW_LIMIT + 1))
                .param("org", org)
                .query((rs, n) -> rows.add(row("paymentId", rs.getString(1), "paymentNumber", rs.getString(2),
                        "currency", rs.getString(3), "received", plain(rs.getBigDecimal(4)), "recordedRefunded",
                        plain(rs.getBigDecimal(5)), "refundsPaidOut", plain(rs.getBigDecimal(6)), "problem",
                        "refunds in the tender's currency differ from what the payment records"))).list();
        jdbc.sql("SELECT x.id, x.\"paymentNumber\", x.\"tenderCurrencyId\" FROM \"Payment\" x WHERE"
                        + " x.\"organizationId\" = :org AND x.direction = 'outbound' AND EXISTS (SELECT 1 FROM"
                        + " \"PosCashOutLine\" o WHERE o.\"paymentId\" = x.id AND o.kind = 'refund') AND"
                        + " (x.\"refundOfId\" IS NULL OR x.\"journalEntryId\" IS NULL) ORDER BY x.\"paymentNumber\" LIMIT "
                        + (ROW_LIMIT + 1))
                .param("org", org)
                .query((rs, n) -> rows.add(row("paymentId", rs.getString(1), "paymentNumber", rs.getString(2),
                        "currency", rs.getString(3), "problem",
                        "the refund does not name its original payment or has no journal entry"))).list();
        long checked = jdbc.sql("SELECT count(*) FROM \"Payment\" x WHERE x.\"organizationId\" = :org AND x.direction ="
                        + " 'outbound' AND EXISTS (SELECT 1 FROM \"PosCashOutLine\" o WHERE o.\"paymentId\" = x.id AND"
                        + " o.kind = 'refund')")
                .param("org", org).query(Long.class).single();
        return section(checked, rows, issues, "refund", "Payment ");
    }

    // ------------------------------------------------------------------ 5. exchange differences

    private Map<String, Object> exchangeDifferences(String org, List<String> issues) {
        // expected: the value given for cash that left (change at the sell rate, a refund at its policy's rate) less
        // what that cash was carried at; a gain is positive
        BigDecimal expected = jdbc.sql("SELECT coalesce(sum(o.\"baseAmount\" - o.\"carryingAmount\"), 0) FROM"
                        + " \"PosCashOutLine\" o WHERE o.\"organizationId\" = :org AND o.\"carryingAmount\" IS NOT NULL")
                .param("org", org).query(BigDecimal.class).single();
        BigDecimal recorded = jdbc.sql("SELECT coalesce(sum(p.\"fxAmount\"), 0) FROM \"Payment\" p WHERE"
                        + " p.\"organizationId\" = :org AND EXISTS (SELECT 1 FROM \"PosCashOutLine\" o WHERE"
                        + " o.\"paymentId\" = p.id)")
                .param("org", org).query(BigDecimal.class).single();
        List<String> accounts = new ArrayList<>();
        for (String key : List.of("fx_gain", "fx_loss")) {
            String id = jdbc.sql("SELECT \"accountId\" FROM \"AccountMapping\" WHERE \"organizationId\" = ? AND key = ?"
                    + " AND \"deletedAt\" IS NULL").params(org, key).query(String.class).optional().orElse(null);
            if (id != null && !accounts.contains(id)) {
                accounts.add(id);
            }
        }
        BigDecimal posted = accounts.isEmpty() ? BigDecimal.ZERO
                : jdbc.sql("SELECT coalesce(sum(l.\"baseCredit\" - l.\"baseDebit\"), 0) FROM \"JournalLine\" l JOIN"
                                + " \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE l.\"organizationId\" = :org"
                                + " AND l.\"accountId\" IN (:accounts) AND " + POSTED + " AND e.id IN (SELECT"
                                + " p.\"journalEntryId\" FROM \"Payment\" p WHERE p.\"organizationId\" = :org AND EXISTS"
                                + " (SELECT 1 FROM \"PosCashOutLine\" o WHERE o.\"paymentId\" = p.id))")
                        .param("org", org).param("accounts", accounts).query(BigDecimal.class).single();
        boolean ok = same(expected, recorded) && same(expected, posted);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("expected", plain(expected));
        out.put("recordedOnPayments", plain(recorded));
        out.put("postedToExchangeAccounts", plain(posted));
        out.put("ok", ok);
        if (!ok) {
            issues.add("Exchange differences of till payments: expected " + plain(expected) + ", recorded on the"
                    + " payments " + plain(recorded) + ", posted " + plain(posted));
        }
        return out;
    }

    // ------------------------------------------------------------------ helpers

    private static Map<String, Object> section(long checked, List<Map<String, Object>> rows, List<String> issues,
            String noun, String label) {
        boolean truncated = rows.size() > ROW_LIMIT;
        List<Map<String, Object>> shown = truncated ? rows.subList(0, ROW_LIMIT) : rows;
        for (int i = 0; i < Math.min(shown.size(), 20); i++) {
            issues.add(label + shown.get(i).get("paymentNumber") + ": " + shown.get(i).get("problem"));
        }
        if (shown.size() > 20) {
            issues.add((shown.size() - 20) + " more " + noun + " rows differ");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("checked", checked);
        out.put("failed", shown.size());
        out.put("truncated", truncated);
        out.put("rows", shown);
        return out;
    }

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static boolean same(BigDecimal a, BigDecimal b) {
        return (a == null ? BigDecimal.ZERO : a).subtract(b == null ? BigDecimal.ZERO : b).abs()
                .compareTo(TOLERANCE) <= 0;
    }

    private static String plain(BigDecimal v) {
        return v == null ? null : PostingService.plain(v);
    }
}
