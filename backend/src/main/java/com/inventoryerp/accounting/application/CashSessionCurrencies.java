package com.inventoryerp.accounting.application;

import com.inventoryerp.kernel.common.OfflineReplay;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.EntityJson;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * ADR-S106 (MC-3, rule 11): the drawers of other currencies in a shift. The functional drawer stays in
 * {@link CashSessionService} with its columns and movements; this class holds everything a shift does per other
 * currency: the float it opens with, pay-ins and pay-outs, banking, what the drawer should hold, the count at close
 * and the over or short, posted at the drawer's carrying value.
 *
 * <p>A shift has one {@code CashSessionCurrency} row per drawer it counts: every drawer of its register whose currency
 * is offered to tills, or that holds money. A drawer named after the shift opened gets its row with its first movement.
 * All methods run inside the caller's transaction, with the shift row locked.
 */
@Service
public class CashSessionCurrencies {

    /** A drawer of another currency at opening: its ledger balance and what the cashier counted. */
    public record Opening(String currency, String accountId, BigDecimal ledger, BigDecimal amount,
            String sourceAccountId, String denomination) {

        /** Counted less ledger: cash to add to the ledger (positive) or to take off it. */
        public BigDecimal funding() {
            return amount.subtract(ledger);
        }
    }

    /** A drawer of another currency at close. {@code differenceBase} is the difference at its carrying value. */
    public record Close(String rowId, String currency, String accountId, BigDecimal expected, BigDecimal counted,
            BigDecimal difference, BigDecimal differenceBase, String denomination) {}

    private record Drawer(String currency, String accountId, boolean offered, boolean single, int decimals) {}

    /**
     * The figures of {@link #block} that give away what a drawer should hold (hidden from a blind close). What it
     * opened with is not one of them, as on the company's own drawer: the cashier counted it in.
     */
    static final List<String> BLIND_KEYS = List.of("cashCollected", "changeGiven", "cashRefunds", "payInsTotal",
            "payOutsTotal", "adjustments", "expectedCash", "ledgerBalance", "carryingValue");

    /** The kinds of movement that are the shift's takings: with their amounts the cash in the drawer can be added up. */
    private static final Set<String> TAKINGS = Set.of("sale", "refund", "change");

    /**
     * Blank what the movements of an open shift tell about its cash: the amounts of the takings and every running total.
     * What the cashier moved by hand (cash in and out, banking, adjustments) stays.
     */
    static void blindMovements(List<Map<String, Object>> movements) {
        for (Map<String, Object> m : movements) {
            boolean takings = TAKINGS.contains(String.valueOf(m.get("movementType")));
            m.replaceAll((k, v) -> "runningTotal".equals(k) || takings && ("amount".equals(k) || "baseAmount".equals(k))
                    ? null : v);
        }
    }

    /** Blank what a row of {@link #block} tells about the cash its drawer should hold. */
    static void blind(Map<String, Object> row) {
        for (String k : BLIND_KEYS) {
            if (row.containsKey(k)) {
                row.put(k, null);
            }
        }
    }

    /**
     * The movements of a shift's drawers of other currencies, oldest first, each with the running total of its
     * currency (from the float the shift opened with).
     */
    public List<Map<String, Object>> movements(String organizationId, String sessionId) {
        Map<String, BigDecimal> running = new LinkedHashMap<>();
        jdbc.sql("SELECT \"currencyCode\", \"openingFloat\" FROM \"CashSessionCurrency\" WHERE \"organizationId\" = ?"
                        + " AND \"cashSessionId\" = ?").params(organizationId, sessionId)
                .query((rs, n) -> running.put(rs.getString(1), rs.getBigDecimal(2))).list();
        List<Map<String, Object>> out = new ArrayList<>();
        jdbc.sql("SELECT m.*, p.\"paymentMethod\"::text AS p_method, p.reference AS p_ref FROM"
                        + " \"CashCurrencyMovement\" m LEFT JOIN \"Payment\" p ON p.id = m.\"paymentId\" WHERE"
                        // a sale and its change carry one time: what came in is listed before what went out
                        + " m.\"organizationId\" = ? AND m.\"cashSessionId\" = ? ORDER BY m.\"createdAt\","
                        + " (m.\"movementType\"::text IN ('sale', 'pay_in')) DESC, m.id")
                .params(organizationId, sessionId)
                .query((rs, n) -> {
                    String currency = rs.getString("currencyCode");
                    String type = rs.getString("movementType");
                    BigDecimal amount = rs.getBigDecimal("amount");
                    BigDecimal total = running.getOrDefault(currency, BigDecimal.ZERO);
                    total = CashCurrencyMovements.INFLOWS.contains(type) ? total.add(amount) : total.subtract(amount);
                    running.put(currency, total);
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString("id"));
                    m.put("currency", currency);
                    m.put("movementType", type);
                    m.put("amount", plain(amount));
                    m.put("baseAmount", plain(rs.getBigDecimal("baseAmount")));
                    m.put("reason", rs.getString("reason"));
                    m.put("paymentMethod", rs.getString("p_method"));
                    m.put("paymentReference", rs.getString("p_ref"));
                    m.put("performedBy", rs.getString("performedBy"));
                    m.put("createdAt", rs.getTimestamp("createdAt").toInstant());
                    m.put("runningTotal", plain(total));
                    return out.add(m);
                }).list();
        return out;
    }

    private final JdbcClient jdbc;
    private final PostingService posting;
    private final AccountDeterminationService determination;
    private final TillRateService rates;
    private final TillCurrencySwitch gate;
    private final CurrencyService currencies;

    public CashSessionCurrencies(JdbcClient jdbc, PostingService posting, AccountDeterminationService determination,
            TillRateService rates, TillCurrencySwitch gate, CurrencyService currencies) {
        this.jdbc = jdbc;
        this.posting = posting;
        this.determination = determination;
        this.rates = rates;
        this.gate = gate;
        this.currencies = currencies;
    }

    // ------------------------------------------------------------------ before a shift

    /**
     * The drawers of other currencies a shift on {@code registerId} would open with, and what the ledger says each
     * holds: the ones {@link #planOpening} would write a row for (offered at the tills, or still holding cash). Read
     * only; empty for a register without such a drawer, so the answer of an ordinary register does not change.
     */
    public List<Map<String, Object>> registerDrawers(String registerId) {
        String org = org();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Drawer drawer : drawers(org, registerId)) {
            BigDecimal ledger = ForeignCash.balance(jdbc, org, drawer.accountId(), drawer.currency()).foreign();
            if (!drawer.offered() && ledger.signum() == 0) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("currencyCode", drawer.currency());
            row.put("decimals", drawer.decimals());
            row.put("accountId", drawer.accountId());
            row.put("ledger", plain(ledger));
            out.add(row);
        }
        return out;
    }

    /** The currencies a shift keeps a drawer in, with their decimals: what a cash dialog offers. Empty without one. */
    public List<Map<String, Object>> shiftCurrencies(String sessionId) {
        return jdbc.sql("SELECT s.\"currencyCode\", c.\"decimalPlaces\" FROM \"CashSessionCurrency\" s JOIN \"Currency\" c"
                        + " ON c.code = s.\"currencyCode\" LEFT JOIN \"PosTillCurrency\" t ON t.\"organizationId\" ="
                        + " s.\"organizationId\" AND t.\"currencyCode\" = s.\"currencyCode\" WHERE s.\"organizationId\" = ?"
                        + " AND s.\"cashSessionId\" = ? ORDER BY coalesce(t.\"sortOrder\", 0), s.\"currencyCode\"")
                .params(org(), sessionId).query((rs, n) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("currency", rs.getString(1));
                    row.put("decimals", rs.getInt(2));
                    return row;
                }).list();
    }

    // ------------------------------------------------------------------ open

    /**
     * What a shift opening on {@code registerId} does per other currency: nothing is written. A drawer the request does
     * not name opens with its ledger balance, so a till that knows nothing of other currencies opens as before. A count
     * above the ledger needs the account the cash came from, or {@code autoAdjust}; a count below it needs
     * {@code autoAdjust} (and, at the caller, a reason and an approver, as for the functional drawer).
     */
    public List<Opening> planOpening(String registerId, String registerCode, List<Map<String, Object>> declared,
            boolean autoAdjust) {
        String org = org();
        Map<String, Map<String, Object>> named = new LinkedHashMap<>();
        for (Map<String, Object> d : declared == null ? List.<Map<String, Object>>of() : declared) {
            String code = code(d.get("currency"));
            if (named.put(code, d) != null) {
                throw ApiException.badRequest("The opening float names " + code + " twice");
            }
        }
        List<Opening> out = new ArrayList<>();
        for (Drawer drawer : drawers(org, registerId)) {
            Map<String, Object> d = named.remove(drawer.currency());
            TreasuryGuards.lockAccounts(jdbc, org, List.of(drawer.accountId()));
            BigDecimal ledger = ForeignCash.balance(jdbc, org, drawer.accountId(), drawer.currency()).foreign();
            if (d == null && !drawer.offered() && ledger.signum() == 0) {
                continue;
            }
            BigDecimal amount = d == null || d.get("amount") == null ? ledger : dec(d.get("amount"));
            if (d != null && d.get("amount") != null) {
                assertAmount(drawer, amount, "opening float");
            }
            String denomination = d == null ? null : denomination(d.get("denomination"), amount, drawer.currency()
                    + " opening float");
            String source = d == null ? null : (String) d.get("sourceAccountId");
            BigDecimal funding = amount.subtract(ledger);
            if (funding.signum() > 0 && source == null && !autoAdjust) {
                throw ApiException.badRequest("The " + drawer.currency() + " count is above the drawer ledger ("
                        + plain(ledger) + "). Choose the account the added " + drawer.currency() + " came from");
            }
            if (funding.signum() < 0 && !autoAdjust) {
                throw ApiException.badRequest("The " + drawer.currency() + " count is below the drawer ledger ("
                        + plain(ledger) + "). Reconcile the prior count or record the removal before opening");
            }
            out.add(new Opening(drawer.currency(), drawer.accountId(), ledger, amount, source, denomination));
        }
        if (!named.isEmpty()) {
            String code = named.keySet().iterator().next();
            throw ApiException.badRequest("Register " + registerCode + " has no " + code + " drawer. Name its " + code
                    + " drawer account under till currencies");
        }
        return out;
    }

    /**
     * Write the rows of a shift that opens, and post what the counts changed: added cash from its source account (a
     * move within the currency, at the source's carrying value), or against the cash clearing account at the buy rate
     * in force; missing cash to the clearing account at the drawer's carrying value.
     */
    public void open(String sessionId, String branchId, List<Opening> plan, String clearingAccountId, Instant at,
            String reason) {
        String org = org();
        String base = posting.baseCurrency();
        for (Opening o : plan) {
            insertRow(org, sessionId, o.currency(), o.accountId(), o.amount(), o.denomination());
            BigDecimal funding = o.funding();
            if (funding.signum() == 0) {
                continue;
            }
            String label = o.currency() + " " + plain(funding.abs());
            List<PostingRequest.Line> lines;
            String description;
            CurrencyService.Resolution rate = null;
            if (funding.signum() > 0 && o.sourceAccountId() != null) {
                ForeignCash.Balance held = sourceBalance(org, o.sourceAccountId(), o.accountId(), o.currency());
                ForeignCash.assertFunds(held, funding, "The funding account", o.currency());
                String value = plain(ForeignCash.relieve(held, funding, BigDecimal.ONE));
                description = "Opening float: " + label + " from the safe";
                lines = List.of(PostingRequest.Line.debit(o.accountId(), value, null).inCurrency(o.currency(),
                        plain(funding)), PostingRequest.Line.credit(o.sourceAccountId(), value, null)
                                .inCurrency(o.currency(), plain(funding)));
            } else if (funding.signum() > 0) {
                TillRateService.InForce buy = buyRate(org, o.currency(), at);
                String value = plain(round(funding.multiply(buy.rate()), base));
                rate = new CurrencyService.Resolution(o.currency(), base, buy.rate(), "table", at, TillRateService.BUY,
                        TillRateService.CONTEXT, null, null);
                description = "Opening adjustment: " + label + " added to the drawer to match the opening count";
                lines = List.of(PostingRequest.Line.debit(o.accountId(), value, null).inCurrency(o.currency(),
                        plain(funding)), PostingRequest.Line.credit(clearingAccountId, value, null));
            } else {
                ForeignCash.Balance held = ForeignCash.balance(jdbc, org, o.accountId(), o.currency());
                String value = plain(ForeignCash.relieve(held, funding.abs(), carryingOrBuy(org, held, o.currency(),
                        at)));
                description = "Opening adjustment: " + label + " missing from the drawer at the opening count"
                        + (reason == null ? "" : " — " + reason);
                lines = List.of(PostingRequest.Line.debit(clearingAccountId, value, null),
                        PostingRequest.Line.credit(o.accountId(), value, null).inCurrency(o.currency(),
                                plain(funding.abs())));
            }
            PostingRequest req = new PostingRequest("CASH", at, description, null, null, "cash_session_opening",
                    sessionId, null, "cash_session_opening:" + sessionId + ":" + o.currency(), branchId, null, null,
                    lines);
            if (rate == null) {
                posting.post(req);
            } else {
                posting.post(req, List.of(rate));
            }
        }
    }

    /** The rows of a shift opened by handover: each drawer carries what the outgoing cashier counted. */
    public void carry(String incomingSessionId, List<Close> counted) {
        for (Close c : counted) {
            insertRow(org(), incomingSessionId, c.currency(), c.accountId(), c.counted(), c.denomination());
        }
    }

    // ------------------------------------------------------------------ what a drawer should hold

    /** What the shift's drawer of {@code currency} should hold now: its float and its movements. */
    public BigDecimal expected(String sessionId, String currency) {
        return jdbc.sql("SELECT coalesce((SELECT \"openingFloat\" FROM \"CashSessionCurrency\" WHERE"
                        + " \"organizationId\" = ? AND \"cashSessionId\" = ? AND \"currencyCode\" = ?), 0)"
                        + " + coalesce((SELECT sum(CASE WHEN \"movementType\" IN ('sale', 'pay_in', 'adjustment')"
                        + " THEN amount ELSE -amount END) FROM \"CashCurrencyMovement\" WHERE \"organizationId\" = ?"
                        + " AND \"cashSessionId\" = ? AND \"currencyCode\" = ?), 0)")
                .params(org(), sessionId, currency, org(), sessionId, currency).query(BigDecimal.class).single();
    }

    /**
     * The shift's drawers of other currencies as a report shows them: float, each kind of movement, what the drawer
     * should hold, what its ledger holds, and the count once the shift is closed. Empty for a shift without them.
     */
    public List<Map<String, Object>> block(String organizationId, String sessionId) {
        List<Map<String, Object>> out = new ArrayList<>();
        jdbc.sql("SELECT c.*, a.code AS account_code, a.name AS account_name, cur.\"decimalPlaces\" AS decimals FROM"
                        + " \"CashSessionCurrency\" c JOIN \"Account\" a ON a.id = c.\"accountId\" JOIN \"Currency\""
                        + " cur ON cur.code = c.\"currencyCode\" WHERE c.\"organizationId\" = ? AND"
                        + " c.\"cashSessionId\" = ? ORDER BY c.\"currencyCode\"")
                .params(organizationId, sessionId)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    String currency = rs.getString("currencyCode");
                    m.put("currency", currency);
                    m.put("decimals", rs.getInt("decimals"));
                    m.put("accountId", rs.getString("accountId"));
                    m.put("accountCode", rs.getString("account_code"));
                    m.put("accountName", rs.getString("account_name"));
                    m.put("openingFloat", plain(rs.getBigDecimal("openingFloat")));
                    m.put("closingCounted", plainOrNull(rs.getBigDecimal("closingCounted")));
                    m.put("closingExpected", plainOrNull(rs.getBigDecimal("closingExpected")));
                    m.put("closingDifference", plainOrNull(rs.getBigDecimal("closingDifference")));
                    m.put("closingDifferenceBase", plainOrNull(rs.getBigDecimal("closingDifferenceBase")));
                    return out.add(m);
                }).list();
        for (Map<String, Object> m : out) {
            String currency = (String) m.get("currency");
            Map<String, BigDecimal> byType = new LinkedHashMap<>();
            jdbc.sql("SELECT \"movementType\", sum(amount) FROM \"CashCurrencyMovement\" WHERE \"organizationId\" = ?"
                            + " AND \"cashSessionId\" = ? AND \"currencyCode\" = ? GROUP BY \"movementType\"")
                    .params(organizationId, sessionId, currency)
                    .query((rs, n) -> byType.put(rs.getString(1), rs.getBigDecimal(2))).list();
            BigDecimal expected = new BigDecimal((String) m.get("openingFloat"));
            for (Map.Entry<String, BigDecimal> e : byType.entrySet()) {
                expected = CashCurrencyMovements.INFLOWS.contains(e.getKey()) ? expected.add(e.getValue())
                        : expected.subtract(e.getValue());
            }
            m.put("cashCollected", plain(byType.getOrDefault("sale", BigDecimal.ZERO)));
            m.put("changeGiven", plain(byType.getOrDefault("change", BigDecimal.ZERO)));
            m.put("cashRefunds", plain(byType.getOrDefault("refund", BigDecimal.ZERO)));
            m.put("payInsTotal", plain(byType.getOrDefault("pay_in", BigDecimal.ZERO)));
            m.put("payOutsTotal", plain(byType.getOrDefault("pay_out", BigDecimal.ZERO)));
            m.put("adjustments", plain(byType.getOrDefault("adjustment", BigDecimal.ZERO)));
            m.put("expectedCash", plain(expected));
            ForeignCash.Balance held = ForeignCash.balance(jdbc, organizationId, (String) m.get("accountId"), currency);
            m.put("ledgerBalance", plain(held.foreign()));
            m.put("carryingValue", plain(held.base()));
        }
        return out;
    }

    /**
     * What a drawer of another currency began a shift with, took, gave and was counted at, in its currency. Sales are
     * less the change given, as in the figures of the company's own drawer.
     */
    public record Figures(String currency, int decimals, BigDecimal opening, BigDecimal sales, BigDecimal payIns,
            BigDecimal payOuts, BigDecimal refunds, BigDecimal banked, BigDecimal adjustments,
            BigDecimal closingExpected, BigDecimal counted, BigDecimal difference) {

        /** What the movements say the drawer holds. */
        public BigDecimal expected() {
            return opening.add(sales).add(payIns).add(adjustments).subtract(payOuts).subtract(refunds)
                    .subtract(banked);
        }
    }

    /** {@link Figures} of several shifts, by shift; one without a drawer in another currency is not in the answer. */
    public Map<String, List<Figures>> figures(String organizationId, List<String> sessionIds) {
        Map<String, List<Figures>> out = new LinkedHashMap<>();
        if (sessionIds.isEmpty()) {
            return out;
        }
        jdbc.sql("""
                SELECT c."cashSessionId", c."currencyCode", cur."decimalPlaces", c."openingFloat", m.*,
                       c."closingExpected", c."closingCounted", c."closingDifference"
                FROM "CashSessionCurrency" c JOIN "Currency" cur ON cur.code = c."currencyCode"
                LEFT JOIN "PosTillCurrency" t ON t."organizationId" = c."organizationId"
                     AND t."currencyCode" = c."currencyCode"
                CROSS JOIN LATERAL (
                    SELECT coalesce(sum(x.amount) FILTER (WHERE x.kind = 'sale'), 0)
                               - coalesce(sum(x.amount) FILTER (WHERE x.kind = 'change'), 0) AS sales,
                           coalesce(sum(x.amount) FILTER (WHERE x.kind = 'pay_in'), 0) AS "payIns",
                           coalesce(sum(x.amount) FILTER (WHERE x.kind = 'pay_out' AND NOT x.bank), 0) AS "payOuts",
                           coalesce(sum(x.amount) FILTER (WHERE x.kind = 'refund'), 0) AS refunds,
                           coalesce(sum(x.amount) FILTER (WHERE x.kind = 'pay_out' AND x.bank), 0) AS banked,
                           coalesce(sum(x.amount) FILTER (WHERE x.kind = 'adjustment'), 0) AS adjustments
                    FROM (SELECT v."movementType" AS kind, v.amount,
                                 starts_with(coalesce(v.reason, ''), 'Bank deposit:') AS bank
                          FROM "CashCurrencyMovement" v WHERE v."organizationId" = c."organizationId"
                          AND v."cashSessionId" = c."cashSessionId" AND v."currencyCode" = c."currencyCode") x) m
                WHERE c."organizationId" = :org AND c."cashSessionId" IN (:shifts)
                ORDER BY coalesce(t."sortOrder", 0), c."currencyCode\"""")
                .param("org", organizationId).param("shifts", sessionIds)
                .query((rs, n) -> out.computeIfAbsent(rs.getString("cashSessionId"), k -> new ArrayList<>())
                        .add(new Figures(rs.getString("currencyCode"), rs.getInt("decimalPlaces"),
                                rs.getBigDecimal("openingFloat"), rs.getBigDecimal("sales"),
                                rs.getBigDecimal("payIns"), rs.getBigDecimal("payOuts"), rs.getBigDecimal("refunds"),
                                rs.getBigDecimal("banked"), rs.getBigDecimal("adjustments"),
                                rs.getBigDecimal("closingExpected"), rs.getBigDecimal("closingCounted"),
                                rs.getBigDecimal("closingDifference")))).list();
        return out;
    }

    // ------------------------------------------------------------------ close

    /**
     * The count of each drawer of another currency at close. Every drawer that holds, or should hold, money must be
     * counted; a drawer that is empty and stayed empty counts as zero. Nothing is written.
     */
    public List<Close> planClosing(Map<String, Object> session, List<Map<String, Object>> counts) {
        String org = org();
        String sessionId = (String) session.get("id");
        Map<String, Map<String, Object>> named = new LinkedHashMap<>();
        for (Map<String, Object> c : counts == null ? List.<Map<String, Object>>of() : counts) {
            String code = code(c.get("currency"));
            if (named.put(code, c) != null) {
                throw ApiException.badRequest("The closing count names " + code + " twice");
            }
        }
        List<Close> out = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        record Row(String id, String currency, String accountId, int decimals) {}
        List<Row> rows = jdbc.sql("SELECT c.id, c.\"currencyCode\", c.\"accountId\", cur.\"decimalPlaces\" FROM"
                        + " \"CashSessionCurrency\" c JOIN \"Currency\" cur ON cur.code = c.\"currencyCode\" WHERE"
                        + " c.\"organizationId\" = ? AND c.\"cashSessionId\" = ? ORDER BY c.\"currencyCode\"")
                .params(org, sessionId)
                .query((rs, n) -> new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4))).list();
        for (Row row : rows) {
            Map<String, Object> c = named.remove(row.currency());
            BigDecimal expected = expected(sessionId, row.currency());
            if (c == null || c.get("counted") == null) {
                if (expected.signum() != 0) {
                    // A close made offline by a till that counts no other currency is not refused when it arrives: the
                    // drawer stays uncounted, its money stays on the ledger and the next shift opens with it.
                    if (!OfflineReplay.active()) {
                        missing.add(row.currency());
                    }
                    continue;
                }
                out.add(new Close(row.id(), row.currency(), row.accountId(), expected, BigDecimal.ZERO,
                        BigDecimal.ZERO, BigDecimal.ZERO, null));
                continue;
            }
            BigDecimal counted = dec(c.get("counted"));
            assertAmount(new Drawer(row.currency(), row.accountId(), true, false, row.decimals()), counted,
                    "closing count");
            String denomination = denomination(c.get("denomination"), counted, row.currency() + " closing count");
            BigDecimal difference = counted.subtract(expected);
            BigDecimal differenceBase = BigDecimal.ZERO;
            if (difference.signum() != 0) {
                TreasuryGuards.lockAccounts(jdbc, org, List.of(row.accountId()));
                ForeignCash.Balance held = ForeignCash.balance(jdbc, org, row.accountId(), row.currency());
                BigDecimal spot = carryingOrBuy(org, held, row.currency(), Instant.now());
                differenceBase = difference.signum() < 0
                        ? ForeignCash.relieve(held, difference.abs(), spot).negate()
                        : round(difference.multiply(spot), posting.baseCurrency());
            }
            out.add(new Close(row.id(), row.currency(), row.accountId(), expected, counted, difference, differenceBase,
                    denomination));
        }
        if (!named.isEmpty()) {
            throw ApiException.badRequest("This shift has no " + named.keySet().iterator().next() + " drawer");
        }
        if (!missing.isEmpty()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("code", "CURRENCY_NOT_COUNTED");
            body.put("message", "Count the " + String.join(", ", missing) + " drawer before closing");
            body.put("currencies", missing);
            throw ApiException.withBody(HttpStatus.BAD_REQUEST, body);
        }
        return out;
    }

    /**
     * Freeze the counts of a closing shift and post each over or short against the cash short/over account: an over
     * comes in at the drawer's carrying rate (the buy rate when the drawer is empty), a short leaves at its carrying
     * value.
     */
    public void finish(Map<String, Object> session, List<Close> closes, Instant postingDate) {
        String org = org();
        String sessionId = (String) session.get("id");
        for (Close c : closes) {
            String entryId = null;
            if (c.difference().signum() != 0) {
                String shortOver = determination.mapped("cash_short_over");
                String value = plain(c.differenceBase().abs());
                String units = plain(c.difference().abs());
                List<PostingRequest.Line> lines = c.difference().signum() < 0
                        ? List.of(PostingRequest.Line.debit(shortOver, value, null),
                                PostingRequest.Line.credit(c.accountId(), value, null).inCurrency(c.currency(), units))
                        : List.of(PostingRequest.Line.debit(c.accountId(), value, null).inCurrency(c.currency(), units),
                                PostingRequest.Line.credit(shortOver, value, null));
                entryId = (String) posting.post(new PostingRequest("CASH", postingDate, "Cash over/short "
                        + c.currency() + " — session " + sessionId, null, null, "cash_session_variance", sessionId,
                        null, "cash_session_variance:" + sessionId + ":" + c.currency(),
                        (String) session.get("branchId"), null, null, lines)).get("id");
            }
            int updated = jdbc.sql("UPDATE \"CashSessionCurrency\" SET \"closingExpected\" = ?, \"closingCounted\" = ?,"
                            + " \"closingDifference\" = ?, \"closingDifferenceBase\" = ?, \"closingDenomination\" ="
                            + " ?::jsonb, \"varianceJournalEntryId\" = ?, \"updatedAt\" = now() WHERE id = ? AND"
                            + " \"organizationId\" = ? AND \"closingCounted\" IS NULL")
                    .params(c.expected(), c.counted(), c.difference(), c.differenceBase(), c.denomination(), entryId,
                            c.rowId(), org).update();
            if (updated == 0) {
                throw ApiException.badRequest("The " + c.currency() + " drawer of this shift is already counted");
            }
        }
    }

    /** A closing as reports and the audit trail keep it. */
    public static List<Map<String, Object>> views(List<Close> closes) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Close c : closes) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("currency", c.currency());
            m.put("expected", plain(c.expected()));
            m.put("counted", plain(c.counted()));
            m.put("difference", plain(c.difference()));
            m.put("differenceBase", plain(c.differenceBase()));
            out.add(m);
        }
        return out;
    }

    // ------------------------------------------------------------------ pay-in, pay-out, adjustment

    /**
     * A manual movement of a drawer of another currency. The counterpart is an account held in the same currency (a
     * safe or bank: the money moves at its carrying value, no exchange difference) or a functional account: a pay-in
     * then comes in at the buy rate in force, a pay-out or a negative adjustment leaves at the drawer's carrying value.
     * The caller has checked the shift, its owner, the reason, the counterpart's kind and the approval.
     */
    public Map<String, Object> movement(Map<String, Object> session, String movementType, String currencyIn,
            BigDecimal amount, String reason, String counterpartAccountId, Instant postingDate) {
        String org = org();
        String sessionId = (String) session.get("id");
        String currency = code(currencyIn);
        Drawer drawer = sessionDrawer(org, session, currency);
        assertAmount(drawer, amount.abs(), "movement");
        boolean in = "pay_in".equals(movementType) || ("adjustment".equals(movementType) && amount.signum() > 0);
        BigDecimal units = amount.abs();
        TreasuryGuards.lockAccounts(jdbc, org, List.of(drawer.accountId(), counterpartAccountId));
        if (counterpartAccountId.equals(drawer.accountId())) {
            throw ApiException.badRequest("The counterpart must differ from the drawer account");
        }
        if (!in && units.compareTo(expected(sessionId, currency)) > 0) {
            throw ApiException.badRequest("The " + currency + " drawer does not contain enough cash for this movement");
        }
        if ("adjustment".equals(movementType)
                && !determination.mapped("cash_short_over").equals(counterpartAccountId)) {
            throw ApiException.badRequest("Cash adjustments must use the configured cash short/over account");
        }
        ForeignCash.Denomination other = ForeignCash.of(jdbc, org, counterpartAccountId);
        TreasuryGuards.AccountRow counterpart = TreasuryGuards.requireAccount(jdbc, org, counterpartAccountId,
                "Counterpart account");
        if (other == null ? counterpart.isCashEquivalent() : !other.currency().equalsIgnoreCase(currency)) {
            // money of one currency against a cash or bank account of another is an exchange, not a drawer movement
            throw ApiException.badRequest("Account " + counterpart.code() + " is not held in " + currency + "; a "
                    + currency + " drawer movement goes to or comes from a cash or bank account held in " + currency);
        }
        ForeignCash.requireDesignated(other);
        String base = posting.baseCurrency();
        Instant now = Instant.now();
        CurrencyService.Resolution rate = null;
        BigDecimal value;
        if (in && other != null) {
            ForeignCash.Balance held = ForeignCash.balance(jdbc, org, counterpartAccountId, currency);
            ForeignCash.assertFunds(held, units, "Account " + other.code(), currency);
            value = ForeignCash.relieve(held, units, BigDecimal.ONE);
        } else if (in) {
            ForeignCash.Balance held = ForeignCash.balance(jdbc, org, drawer.accountId(), currency);
            BigDecimal spot;
            if ("adjustment".equals(movementType) && held.carryingRate() != null) {
                spot = held.carryingRate();
            } else {
                TillRateService.InForce buy = buyRate(org, currency, now);
                spot = buy.rate();
                rate = new CurrencyService.Resolution(currency, base, buy.rate(), "table", now, TillRateService.BUY,
                        TillRateService.CONTEXT, null, null);
            }
            value = round(units.multiply(spot), base);
        } else {
            ForeignCash.Balance held = ForeignCash.balance(jdbc, org, drawer.accountId(), currency);
            value = ForeignCash.relieve(held, units, carryingOrBuy(org, held, currency, now));
        }
        PostingRequest.Line drawerLine = (in ? PostingRequest.Line.debit(drawer.accountId(), plain(value), null)
                : PostingRequest.Line.credit(drawer.accountId(), plain(value), null)).inCurrency(currency, plain(units));
        PostingRequest.Line counterLine = in ? PostingRequest.Line.credit(counterpartAccountId, plain(value), null)
                : PostingRequest.Line.debit(counterpartAccountId, plain(value), null);
        if (other != null) {
            counterLine = counterLine.inCurrency(currency, plain(units));
        }
        String movementId = UUID.randomUUID().toString();
        String description = reason != null ? reason : in ? "Cash pay-in" : "Cash pay-out";
        PostingRequest req = new PostingRequest("CASH", postingDate, description + " (" + currency + " " + plain(units)
                + ")", null, null, "cash_currency_movement", movementId, null, "cash_currency_movement:" + movementId,
                (String) session.get("branchId"), null, null, in ? List.of(drawerLine, counterLine)
                        : List.of(counterLine, drawerLine));
        String entryId = (String) (rate == null ? posting.post(req) : posting.post(req, List.of(rate))).get("id");
        CashCurrencyMovements.record(jdbc, movementId, new CashCurrencyMovements.Movement(sessionId, currency,
                drawer.accountId(), movementType, amount, amount.signum() < 0 ? value.negate() : value, null, entryId,
                reason, counterpartAccountId));
        return movementRow(movementId);
    }

    /** Cash of another currency that leaves a shift's drawer; {@code value} is what it was carried at in the books. */
    public record PayOut(String currency, String accountId, BigDecimal amount, BigDecimal value) {}

    /**
     * What {@code amount} of {@code currencyIn} takes out of the shift's drawer when it pays a document whose journal
     * entry another module posts: the drawer's account, locked, and what the cash is carried at. Refused when the
     * drawer holds less; the refusal does not say how much it holds. Nothing is written ({@link #recordPayOut} does).
     */
    PayOut planPayOut(Map<String, Object> session, String currencyIn, BigDecimal amount) {
        String org = org();
        String currency = code(currencyIn);
        Drawer drawer = sessionDrawer(org, session, currency);
        assertAmount(drawer, amount, "payment");
        TreasuryGuards.lockAccounts(jdbc, org, List.of(drawer.accountId()));
        if (amount.compareTo(expected((String) session.get("id"), currency)) > 0) {
            throw ApiException.badRequest("The " + currency + " drawer does not contain enough cash for this payment");
        }
        ForeignCash.Balance held = ForeignCash.balance(jdbc, org, drawer.accountId(), currency);
        return new PayOut(currency, drawer.accountId(), amount, ForeignCash.relieve(held, amount,
                carryingOrBuy(org, held, currency, Instant.now())));
    }

    /** The movement of a {@link #planPayOut planned} pay-out, once its journal entry is posted. */
    void recordPayOut(String sessionId, PayOut out, String reason, String journalEntryId) {
        CashCurrencyMovements.record(jdbc, new CashCurrencyMovements.Movement(sessionId, out.currency(),
                out.accountId(), "pay_out", out.amount(), out.value(), null, journalEntryId, reason, null));
    }

    /**
     * The rate at which the shop gives {@code currency} out now, company currency per 1 unit, or {@code null} when it
     * has none: the rate for giving change, which is the only rate where a company uses one for both directions.
     */
    BigDecimal givingRate(String currency) {
        TillRateService.Pair pair = rates.inForce(currency, Instant.now(), single(org(), currency));
        return pair == null ? null : pair.sell().rate();
    }

    /**
     * The rate at which {@code out} pays {@code value} of the company's currency. It is the till rate for giving cash
     * out when that comes to the same value, to the smallest coin. Any other is one the two sides agreed on: the
     * company's policy for outgoing payments has to allow it, and it may be no further from the till rate (without one:
     * from what the cash cost) than a new till rate may be without being confirmed. Further off is most often a typing
     * error.
     */
    CurrencyService.Resolution payOutRate(PayOut out, BigDecimal value, Instant at) {
        String base = posting.baseCurrency();
        BigDecimal till = givingRate(out.currency());
        BigDecimal coin = BigDecimal.ONE.movePointLeft(scale(base));
        if (till != null && TillTenderService.valueAt(out.amount(), till, scale(base)).subtract(value).abs()
                .compareTo(coin) < 0) {
            return new CurrencyService.Resolution(out.currency(), base, till, "table", at,
                    single(org(), out.currency()) ? TillRateService.BUY : TillRateService.SELL, TillRateService.CONTEXT,
                    null, null);
        }
        BigDecimal rate = value.divide(out.amount(), 8, RoundingMode.HALF_UP);
        BigDecimal usual = till != null ? till : out.value().divide(out.amount(), 8, RoundingMode.HALF_UP);
        BigDecimal limit = rates.largeChangePct();
        if (rate.subtract(usual).abs().multiply(BigDecimal.valueOf(100)).compareTo(usual.multiply(limit)) > 0) {
            throw ApiException.badRequest("These amounts make 1 " + out.currency() + " " + plain(rate) + " " + base
                    + ", more than " + plain(limit) + "% away from " + (till != null ? "the till rate"
                            : "what the " + out.currency() + " in the drawer cost") + " (" + plain(usual)
                    + "). Check the amounts. If the rate has moved, enter the new till rate first");
        }
        return currencies.resolveStated(out.currency(), base, rate, at, "payment_out");
    }

    /** One movement of a drawer of another currency, as the API returns it. */
    public Map<String, Object> movementRow(String id) {
        return jdbc.sql("SELECT * FROM \"CashCurrencyMovement\" WHERE id = ? AND \"organizationId\" = ?")
                .params(id, org()).query().singleRow();
    }

    // ------------------------------------------------------------------ banking

    /**
     * Bank money out of a drawer of another currency. Into a bank held in the same currency it is a plain move at the
     * drawer's carrying value. Into a bank in the company's currency it is an exchange: the bank states what it
     * credited ({@code receivedAmount}), and the difference to the carrying value is realised exchange gain or loss.
     * {@code open}: the shift is open and the deposit is a movement of it; otherwise it is banked after the close.
     * {@code blind}: a refusal does not tell the caller what the drawer holds.
     */
    public Map<String, Object> bank(Map<String, Object> session, boolean open, boolean blind, String currencyIn,
            BigDecimal amount, String destinationAccountId, BigDecimal receivedAmount, String reason, Instant postingDate) {
        String org = org();
        String sessionId = (String) session.get("id");
        String currency = code(currencyIn);
        Drawer drawer = sessionDrawer(org, session, currency);
        assertAmount(drawer, amount, "deposit");
        TreasuryGuards.lockAccounts(jdbc, org, List.of(drawer.accountId(), destinationAccountId));
        ForeignCash.Balance held = ForeignCash.balance(jdbc, org, drawer.accountId(), currency);
        BigDecimal onHand = open ? expected(sessionId, currency) : held.foreign();
        if (amount.compareTo(onHand) > 0) {
            throw ApiException.badRequest("Deposit " + currency + " " + plain(amount) + " exceeds the " + currency
                    + " on hand" + (blind ? "" : " " + plain(onHand)));
        }
        ForeignCash.Denomination bank = ForeignCash.of(jdbc, org, destinationAccountId);
        if (bank != null && !bank.currency().equalsIgnoreCase(currency)) {
            throw ApiException.badRequest("Bank " + currency + " into an account held in " + currency + " or in the"
                    + " company's currency; account " + bank.code() + " is held in " + bank.currency());
        }
        ForeignCash.requireDesignated(bank);
        String base = posting.baseCurrency();
        BigDecimal carrying = ForeignCash.relieve(held, amount, carryingOrBuy(org, held, currency, Instant.now()));
        List<PostingRequest.Line> lines = new ArrayList<>();
        BigDecimal fx = BigDecimal.ZERO;
        if (bank != null) {
            lines.add(PostingRequest.Line.debit(destinationAccountId, plain(carrying), null).inCurrency(currency,
                    plain(amount)));
        } else {
            if (receivedAmount == null || receivedAmount.signum() <= 0) {
                throw ApiException.badRequest("State what the bank credited in " + base + " for the " + currency + " "
                        + plain(amount) + " (receivedAmount)");
            }
            if (receivedAmount.stripTrailingZeros().scale() > scale(base)) {
                throw ApiException.badRequest(base + " amounts take at most " + scale(base) + " decimals");
            }
            lines.add(PostingRequest.Line.debit(destinationAccountId, plain(receivedAmount), null));
            fx = receivedAmount.subtract(carrying);
        }
        lines.add(PostingRequest.Line.credit(drawer.accountId(), plain(carrying), null).inCurrency(currency,
                plain(amount)));
        if (fx.signum() > 0) {
            lines.add(PostingRequest.Line.credit(determination.mapped("fx_gain"), plain(fx), "Realised FX · banking"));
        } else if (fx.signum() < 0) {
            lines.add(PostingRequest.Line.debit(determination.mapped("fx_loss"), plain(fx.negate()),
                    "Realised FX · banking"));
        }
        String movementId = UUID.randomUUID().toString();
        PostingRequest req = open
                ? new PostingRequest("BANK", postingDate, reason + " (" + currency + " " + plain(amount) + ")", null,
                        null, "cash_currency_movement", movementId, null, "cash_currency_movement:" + movementId,
                        (String) session.get("branchId"), null, null, lines)
                : new PostingRequest("BANK", Instant.now(), reason + " (" + currency + " " + plain(amount)
                        + ", after close of shift " + sessionId + ")", null, null, "cash_session_banking", sessionId,
                        null, "cash_session_banking:" + movementId, (String) session.get("branchId"), null, null, lines);
        String entryId = (String) posting.post(req).get("id");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sessionId", sessionId);
        out.put("currency", currency);
        out.put("amount", plain(amount));
        out.put("carryingValue", plain(carrying));
        if (bank == null) {
            out.put("receivedAmount", plain(receivedAmount));
            out.put("fxAmount", plain(fx));
        }
        out.put("journalEntryId", entryId);
        if (open) {
            CashCurrencyMovements.record(jdbc, movementId, new CashCurrencyMovements.Movement(sessionId, currency,
                    drawer.accountId(), "pay_out", amount, carrying, null, entryId, reason, destinationAccountId));
            out.put("movement", movementRow(movementId));
        }
        return out;
    }

    // ------------------------------------------------------------------ helpers

    /** Whether the shift counts any drawer of another currency. */
    public boolean any(String sessionId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM \"CashSessionCurrency\" WHERE \"organizationId\" = ? AND"
                + " \"cashSessionId\" = ?)").params(org(), sessionId).query(Boolean.class).single();
    }

    private List<Drawer> drawers(String org, String registerId) {
        boolean on = gate.isOn();
        return jdbc.sql("SELECT m.\"currencyCode\", m.\"accountId\", coalesce(t.\"isActive\", false) AS active,"
                        + " coalesce(t.\"rateMode\", 'buy_sell') AS mode, c.\"decimalPlaces\" FROM"
                        + " \"CashRegisterCurrencyAccount\" m JOIN \"Currency\" c ON c.code = m.\"currencyCode\" LEFT"
                        + " JOIN \"PosTillCurrency\" t ON t.\"organizationId\" = m.\"organizationId\" AND"
                        + " t.\"currencyCode\" = m.\"currencyCode\" WHERE m.\"organizationId\" = ? AND"
                        + " m.\"cashRegisterId\" = ? ORDER BY coalesce(t.\"sortOrder\", 0), m.\"currencyCode\"")
                .params(org, registerId)
                .query((rs, n) -> new Drawer(rs.getString(1), rs.getString(2), on && rs.getBoolean(3),
                        "single".equals(rs.getString(4)), rs.getInt(5))).list();
    }

    /** The drawer a shift keeps for {@code currency}: its row, else the drawer its register names now. */
    private Drawer sessionDrawer(String org, Map<String, Object> session, String currency) {
        for (Drawer d : drawers(org, (String) session.get("cashRegisterId"))) {
            if (d.currency().equals(currency)) {
                String rowAccount = jdbc.sql("SELECT \"accountId\" FROM \"CashSessionCurrency\" WHERE"
                                + " \"organizationId\" = ? AND \"cashSessionId\" = ? AND \"currencyCode\" = ?")
                        .params(org, session.get("id"), currency).query(String.class).optional().orElse(null);
                return rowAccount == null || rowAccount.equals(d.accountId()) ? d
                        : new Drawer(d.currency(), rowAccount, d.offered(), d.single(), d.decimals());
            }
        }
        throw ApiException.badRequest("This register has no " + currency + " drawer. Name its " + currency
                + " drawer account under till currencies");
    }

    private ForeignCash.Balance sourceBalance(String org, String sourceAccountId, String drawerAccountId,
            String currency) {
        TreasuryGuards.AccountRow source = TreasuryGuards.requireAccount(jdbc, org, sourceAccountId, "Funding account");
        ForeignCash.Denomination held = ForeignCash.of(jdbc, org, sourceAccountId);
        if (sourceAccountId.equals(drawerAccountId) || held == null || !held.currency().equalsIgnoreCase(currency)
                || !List.of("cash", "petty_cash", "bank").contains(String.valueOf(source.categoryKey()))) {
            throw ApiException.badRequest("Choose a cash safe or bank account held in " + currency
                    + " as the source of the " + currency + " float");
        }
        ForeignCash.requireDesignated(held);
        TreasuryGuards.lockAccounts(jdbc, org, List.of(sourceAccountId));
        return ForeignCash.balance(jdbc, org, sourceAccountId, currency);
    }

    private void insertRow(String org, String sessionId, String currency, String accountId, BigDecimal openingFloat,
            String denomination) {
        jdbc.sql("INSERT INTO \"CashSessionCurrency\" (id, \"organizationId\", \"cashSessionId\", \"currencyCode\","
                        + " \"accountId\", \"openingFloat\", \"openingDenomination\") VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)")
                .params(UUID.randomUUID().toString(), org, sessionId, currency, accountId, openingFloat, denomination)
                .update();
    }

    /** Whether the company uses one till rate for both directions of {@code currency}. */
    private boolean single(String org, String currency) {
        return jdbc.sql("SELECT coalesce((SELECT \"rateMode\" = 'single' FROM \"PosTillCurrency\" WHERE"
                + " \"organizationId\" = ? AND \"currencyCode\" = ?), false)").params(org, currency)
                .query(Boolean.class).single();
    }

    private TillRateService.InForce buyRate(String org, String currency, Instant at) {
        TillRateService.Pair pair = rates.inForce(currency, at, single(org, currency));
        if (pair == null) {
            throw ApiException.badRequest(currency + " has no approved till rate to value this cash at");
        }
        return pair.buy();
    }

    /** The drawer's carrying rate; for an empty drawer the buy rate in force (one, when there is none either). */
    private BigDecimal carryingOrBuy(String org, ForeignCash.Balance held, String currency, Instant at) {
        if (held.carryingRate() != null) {
            return held.carryingRate();
        }
        TillRateService.Pair pair = rates.inForce(currency, at, single(org, currency));
        if (pair == null) {
            throw ApiException.badRequest(currency + " has no approved till rate to value this cash at");
        }
        return pair.buy().rate();
    }

    private static void assertAmount(Drawer drawer, BigDecimal amount, String label) {
        if (amount == null || amount.signum() < 0) {
            throw ApiException.badRequest("The " + drawer.currency() + " " + label + " cannot be negative");
        }
        if (amount.stripTrailingZeros().scale() > drawer.decimals()) {
            throw ApiException.badRequest(drawer.currency() + " amounts take at most " + drawer.decimals()
                    + " decimals");
        }
    }

    /** A note count as stored JSON; its total must be {@code total}. */
    @SuppressWarnings("unchecked")
    private static String denomination(Object raw, BigDecimal total, String label) {
        if (!(raw instanceof Map<?, ?> input) || input.isEmpty()) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        BigDecimal sum = BigDecimal.ZERO;
        for (Map.Entry<String, Object> e : ((Map<String, Object>) input).entrySet()) {
            BigDecimal face;
            BigDecimal count;
            try {
                face = new BigDecimal(e.getKey().trim());
                count = new BigDecimal(String.valueOf(e.getValue()).trim());
            } catch (NumberFormatException ex) {
                throw ApiException.badRequest("Denominations require positive face values and whole, non-negative"
                        + " counts");
            }
            if (face.signum() <= 0 || count.signum() < 0 || count.stripTrailingZeros().scale() > 0) {
                throw ApiException.badRequest("Denominations require positive face values and whole, non-negative"
                        + " counts");
            }
            out.put(face.stripTrailingZeros().toPlainString(), count.longValueExact());
            sum = sum.add(face.multiply(count));
        }
        if (sum.compareTo(total) != 0) {
            throw ApiException.badRequest("Denomination total must equal the " + label);
        }
        return EntityJson.toJson(out);
    }

    private BigDecimal round(BigDecimal value, String currency) {
        return value.setScale(scale(currency), RoundingMode.HALF_UP);
    }

    int scale(String currency) {
        Integer dp = jdbc.sql("SELECT \"decimalPlaces\" FROM \"Currency\" WHERE upper(code) = upper(?)").param(currency)
                .query(Integer.class).optional().orElse(null);
        return dp == null ? 2 : dp;
    }

    private static String code(Object raw) {
        if (raw == null || raw.toString().isBlank()) {
            throw ApiException.badRequest("currency is required");
        }
        return raw.toString().trim().toUpperCase();
    }

    private static BigDecimal dec(Object v) {
        try {
            return v instanceof BigDecimal b ? b : new BigDecimal(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("Amounts must be numbers");
        }
    }

    private static String plain(BigDecimal v) {
        return PostingService.plain(v);
    }

    private static String plainOrNull(BigDecimal v) {
        return v == null ? null : PostingService.plain(v);
    }

    private static String org() {
        return TenantContext.organizationId();
    }
}
