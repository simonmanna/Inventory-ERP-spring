package com.inventoryerp.accounting.application;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.notifications.NotificationsService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.settings.SettingsService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ADR-S106: the rates a till uses for a currency other than the company's own (extension; no Nest counterpart).
 *
 * <p>A till currency has a rate for taking payment ({@code till_buy}) and, unless the company uses one rate for both
 * directions, a rate for giving it out as change or a refund ({@code till_sell}). Both are functional units per 1
 * unit of the currency, entered together and decided together.
 *
 * <p>A till rate is never overwritten: every change is a new row that keeps the rate it replaced, who entered it and
 * why. {@link CurrencyService#upsertRate}, which replaces a row with the same pair, time and type, refuses these types.
 *
 * <p>One rate per currency is active: the one entered last, once it has started. Every rate entered before it is out of
 * use for good, also one that was to start later ({@link #NEWEST}).
 *
 * <p>A rate far from the one it replaces is most often a typing error (37,500 for 3,750), and the first note taken at it
 * is lost money: such an entry is refused until it is confirmed ({@link #largeChangePct()}).
 */
@Service
public class TillRateService {

    /** Rate type of the rate for taking payment. */
    public static final String BUY = "till_buy";

    /** Rate type of the rate for giving change or a refund. */
    public static final String SELL = "till_sell";

    /** The order in which the first rate that has started is the one in force: the last one entered. */
    static final String NEWEST = " ORDER BY \"createdAt\" DESC, \"asOf\" DESC LIMIT 1";

    /** Rate policy context of the till. */
    public static final String CONTEXT = "pos";

    /** How far a new rate may be from the one it replaces before it has to be confirmed, unless the company says else. */
    public static final BigDecimal LARGE_CHANGE_PCT = BigDecimal.TEN;

    private static final int MAX_DECIMALS = 8;
    private static final BigDecimal MAX_RATE = new BigDecimal("10000000000");
    private static final BigDecimal HUNDRED = new BigDecimal(100);

    /** One side's rate in force: its row, the rate and since when it applies. */
    public record InForce(String rateId, BigDecimal rate, Instant since) {}

    /** The two rates in force for a currency; with one rate for both directions {@code sell} is the buy rate. */
    public record Pair(InForce buy, InForce sell) {}

    /**
     * A new rate as entered; {@code sellRate} is left out by a company that uses one rate. {@code confirmLargeChange}:
     * whoever enters it was told that it is far from the rate in force, and it is right.
     */
    public record Entry(String currencyCode, BigDecimal buyRate, BigDecimal sellRate, Instant effectiveAt,
            String reason, boolean confirmLargeChange) {}

    private final JdbcClient jdbc;
    private AuditService audit;
    private NotificationsService notifications;
    private CurrencyService currencies;
    private SettingsService settings;

    public TillRateService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Autowired(required = false)
    void setAudit(AuditService audit) {
        this.audit = audit;
    }

    /** Tells who may approve that a rate waits (setter: the constructor stays as tests build it). */
    @Autowired(required = false)
    void setNotifications(NotificationsService notifications) {
        this.notifications = notifications;
    }

    /** The exchange rates of the rest of the system, for a company that lets its tills set them (section 25). */
    @Autowired(required = false)
    void setBooks(CurrencyService currencies, SettingsService settings) {
        this.currencies = currencies;
        this.settings = settings;
    }

    static boolean isTillType(Object rateType) {
        return BUY.equals(rateType) || SELL.equals(rateType);
    }

    /** Whether a till rate waits for a second person. On unless the company switched it off. */
    public boolean approvalRequired() {
        return jdbc.sql("SELECT \"requireApprovedRate\" FROM \"FxRatePolicy\" WHERE \"organizationId\" = ? AND"
                + " context = ?").params(org(), CONTEXT).query(Boolean.class).optional().orElse(true);
    }

    /** By how many percent a new rate may differ from the one in force without being confirmed. */
    public BigDecimal largeChangePct() {
        return jdbc.sql("SELECT coalesce(\"statedRateTolerancePct\", ?) FROM \"FxRatePolicy\" WHERE \"organizationId\" = ?"
                + " AND context = ?").params(LARGE_CHANGE_PCT, org(), CONTEXT).query(BigDecimal.class).optional()
                .orElse(LARGE_CHANGE_PCT);
    }

    /** The company's till-rate policy. */
    @Transactional(readOnly = true)
    public Map<String, Object> policy() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("context", CONTEXT);
        out.put("requireApproval", approvalRequired());
        out.put("largeChangePct", num(largeChangePct()));
        out.put("applyToBooks", currencies != null && currencies.tillRateForBooks());
        return out;
    }

    /**
     * Store whether a till rate needs a second person, and from which change on it has to be confirmed
     * ({@code largeChangePct}), and whether it is the exchange rate of the whole system ({@code applyToBooks}); {@code null}
     * keeps what is stored. Switched on, the rates in force are taken over at once.
     */
    @Transactional
    public Map<String, Object> savePolicy(boolean requireApproval, BigDecimal largeChangePct, Boolean applyToBooks) {
        jdbc.sql("INSERT INTO \"FxRatePolicy\" (id, \"organizationId\", context, \"rateType\", \"requireApprovedRate\","
                        + " \"statedRateTolerancePct\", \"allowStatedRate\", \"updatedBy\") VALUES (?, ?, ?, ?, ?, ?, false, ?)"
                        + " ON CONFLICT (\"organizationId\", context) DO UPDATE SET \"requireApprovedRate\" ="
                        + " EXCLUDED.\"requireApprovedRate\", \"statedRateTolerancePct\" ="
                        + " coalesce(EXCLUDED.\"statedRateTolerancePct\", \"FxRatePolicy\".\"statedRateTolerancePct\"),"
                        + " \"updatedBy\" = EXCLUDED.\"updatedBy\", \"updatedAt\" = ?")
                .params(UUID.randomUUID().toString(), org(), CONTEXT, BUY, requireApproval, largeChangePct,
                        TenantContext.userId(), ts(Instant.now()))
                .update();
        if (applyToBooks != null && applyToBooks != currencies.tillRateForBooks()) {
            settings.set(CurrencyService.TILL_RATE_FOR_BOOKS, applyToBooks ? "apply" : "off", null, null);
            if (applyToBooks) {
                Instant now = Instant.now();
                String base = ForeignCash.functional(jdbc, org());
                for (String code : jdbc.sql("SELECT \"currencyCode\" FROM \"PosTillCurrency\" WHERE \"organizationId\" = ?"
                        + " AND \"isActive\" ORDER BY \"currencyCode\"").param(org()).query(String.class).list()) {
                    currencies.takeOverTillRate(code, base, now);
                }
            }
        }
        Map<String, Object> out = policy();
        audited("FxRatePolicy", CONTEXT, "update", new LinkedHashMap<>(out));
        return out;
    }

    /**
     * Enter a new rate for {@code e.currencyCode()}. The rows before it stay as they were, and none of them is used again
     * once this one has started. The rate waits as {@code pending} when the company's policy asks for a second person,
     * who is told so, and is in force from its stated time or its approval, whichever is later. A rate far from the one
     * in force has to be confirmed.
     */
    @Transactional
    public Map<String, Object> enter(Entry e, boolean singleRate) {
        String org = org();
        String base = ForeignCash.functional(jdbc, org);
        String code = e.currencyCode() == null ? "" : e.currencyCode().trim().toUpperCase();
        if (code.isEmpty()) {
            throw ApiException.badRequest("currencyCode should not be empty");
        }
        if (code.equalsIgnoreCase(base)) {
            throw ApiException.badRequest(code + " is the company's own currency; it has no till rate");
        }
        String reason = e.reason() == null ? "" : e.reason().trim();
        if (reason.length() < 3) {
            throw ApiException.badRequest("Give the reason for the new rate");
        }
        BigDecimal buy = checked("buyRate", e.buyRate());
        BigDecimal sell = null;
        if (singleRate) {
            if (e.sellRate() != null && e.sellRate().compareTo(buy) != 0) {
                throw ApiException.badRequest(code + " uses one rate for both directions; leave sellRate out, or switch "
                        + code + " to two rates");
            }
        } else {
            if (e.sellRate() == null) {
                throw ApiException.badRequest("Give the rate for giving change (sellRate), or switch " + code
                        + " to one rate");
            }
            sell = checked("sellRate", e.sellRate());
            if (sell.compareTo(buy) < 0) {
                throw ApiException.badRequest("The rate for giving change (" + plain(sell) + ") cannot be lower than the"
                        + " rate for taking payment (" + plain(buy) + ")");
            }
        }
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        Instant from = e.effectiveAt() == null ? now : e.effectiveAt().truncatedTo(ChronoUnit.MILLIS);
        if (from.isBefore(now.minusSeconds(60))) {
            throw ApiException.badRequest("A till rate cannot start in the past");
        }
        if (from.isBefore(now)) {
            from = now;
        }
        // One entry at a time per currency: the rate replaced and the free moment are read under this lock.
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext(?))::text").param("till-rate:" + org + ":" + code)
                .query(String.class).list();
        while (taken(org, code, base, from)) {
            from = from.plusMillis(1);
        }
        Pair before = inForce(code, now, singleRate);
        if (!e.confirmLargeChange()) {
            assertSmallChange(code, buy, sell, before);
        }
        boolean pending = approvalRequired();
        String status = pending ? "pending" : "approved";
        String buyId = insert(org, code, base, from, now, buy, BUY, status, reason,
                before == null ? null : before.buy().rate());
        String sellId = sell == null ? null : insert(org, code, base, from, now, sell, SELL, status, reason,
                before == null ? null : before.sell().rate());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("currencyCode", code);
        out.put("baseCurrency", base);
        out.put("effectiveAt", from);
        out.put("status", status);
        out.put("reason", reason);
        out.put("buy", side(buyId, buy, before == null ? null : before.buy().rate()));
        out.put("sell", sell == null ? null : side(sellId, sell, before == null ? null : before.sell().rate()));
        if (pending) {
            tellApprovers(org, code, base, buyId, buy, sell, before, reason);
        } else if (currencies != null) {
            currencies.takeOverTillRate(code, base, from);
        }
        return out;
    }

    /**
     * Refuses a rate further from the one in force than {@link #largeChangePct()}, naming both, so that the person who
     * enters it can look again. The first rate of a currency replaces none; its two sides are held against each other.
     */
    private void assertSmallChange(String code, BigDecimal buy, BigDecimal sell, Pair before) {
        BigDecimal limit = largeChangePct();
        List<Map<String, Object>> large = new ArrayList<>();
        List<String> said = new ArrayList<>();
        if (before != null && change(before.buy().rate(), buy).abs().compareTo(limit) > 0) {
            large.add(largeChange("buy", buy, "inForce", before.buy().rate()));
            said.add("The new " + code + " rate " + plain(buy) + " is " + apart(before.buy().rate(), buy) + " the one in"
                    + " force (" + plain(before.buy().rate()) + ")");
        }
        if (sell != null) {
            BigDecimal other = before != null ? before.sell().rate() : buy;
            if (change(other, sell).abs().compareTo(limit) > 0) {
                large.add(largeChange("sell", sell, before != null ? "inForce" : "buyRate", other));
                said.add("The new " + code + " rate for giving change " + plain(sell) + " is " + apart(other, sell)
                        + (before != null ? " the one in force (" : " the rate for taking payment (") + plain(other) + ")");
            }
        }
        if (!large.isEmpty()) {
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("code", "TILL_RATE_LARGE_CHANGE");
            extra.put("limitPct", num(limit));
            extra.put("changes", large);
            throw new ApiException(HttpStatus.CONFLICT, String.join(". ", said) + ". Check it, and confirm it if it is"
                    + " right", extra);
        }
    }

    private static Map<String, Object> largeChange(String side, BigDecimal rate, String against, BigDecimal other) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("side", side);
        m.put("rate", num(rate));
        m.put("comparedWith", against);
        m.put("other", num(other));
        m.put("changePct", num(change(other, rate).setScale(1, RoundingMode.HALF_UP)));
        return m;
    }

    /** From {@code old} to {@code now} in percent of {@code old}. */
    private static BigDecimal change(BigDecimal old, BigDecimal now) {
        return now.subtract(old).multiply(HUNDRED).divide(old, 6, RoundingMode.HALF_UP);
    }

    private static String apart(BigDecimal old, BigDecimal now) {
        BigDecimal pct = change(old, now).setScale(1, RoundingMode.HALF_UP);
        return plain(pct.abs()) + (pct.signum() < 0 ? " % below" : " % above");
    }

    /** A notice to everybody who may approve the rate; who entered it cannot, and gets none. */
    private void tellApprovers(String org, String code, String base, String rateId, BigDecimal buy, BigDecimal sell,
            Pair before, String reason) {
        if (notifications == null) {
            return;
        }
        StringBuilder body = new StringBuilder("1 " + code + " = " + plain(buy) + " " + base);
        if (sell != null) {
            body.append(", for change ").append(plain(sell));
        }
        if (before != null) {
            body.append(". Now in force: ").append(plain(before.buy().rate()));
            if (sell != null) {
                body.append(", for change ").append(plain(before.sell().rate()));
            }
        }
        body.append(". Reason: ").append(reason);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("kind", "till_rate_pending");
        payload.put("rateId", rateId);
        payload.put("currencyCode", code);
        payload.put("href", "/currency");
        notifications.sendToOthersWith(org, Permissions.CURRENCY__APPROVE, TenantContext.userId(), "accounting",
                "The new " + code + " rate of the tills waits for approval", body.toString(), payload);
    }

    /**
     * The rates in force for {@code currencyCode} at {@code at}, or {@code null} when the company has no approved rate
     * yet: of the rates that had started by then, the one entered last. The sell rate is the one entered with the buy
     * rate in force; without one, or with {@code singleRate}, the buy rate serves both directions. Opens no transaction
     * of its own.
     */
    public Pair inForce(String currencyCode, Instant at, boolean singleRate) {
        String org = org();
        String base = ForeignCash.functional(jdbc, org);
        record Row(String id, BigDecimal rate, Timestamp asOf, Instant since) {}
        Row buy = jdbc.sql("SELECT id, rate, \"asOf\", greatest(\"asOf\", coalesce(\"approvedAt\", \"asOf\")) AS since"
                        + " FROM \"CurrencyRate\" WHERE \"organizationId\" = ? AND \"fromCode\" = ? AND \"toCode\" = ? AND"
                        + " \"rateType\" = ? AND status = 'approved' AND greatest(\"asOf\", coalesce(\"approvedAt\","
                        + " \"asOf\")) <= ?" + NEWEST)
                .params(org, currencyCode, base, BUY, ts(at))
                .query((rs, n) -> new Row(rs.getString("id"), rs.getBigDecimal("rate"), rs.getTimestamp("asOf"),
                        instant(rs.getTimestamp("since"))))
                .optional().orElse(null);
        if (buy == null) {
            return null;
        }
        InForce buySide = new InForce(buy.id(), buy.rate(), buy.since());
        if (singleRate) {
            return new Pair(buySide, buySide);
        }
        InForce sellSide = jdbc.sql("SELECT id, rate FROM \"CurrencyRate\" WHERE \"organizationId\" = ? AND"
                        + " \"fromCode\" = ? AND \"toCode\" = ? AND \"rateType\" = ? AND status = 'approved' AND"
                        + " \"asOf\" = ?")
                .params(org, currencyCode, base, SELL, buy.asOf())
                .query((rs, n) -> new InForce(rs.getString("id"), rs.getBigDecimal("rate"), buy.since()))
                .optional().orElse(buySide);
        return new Pair(buySide, sellSide);
    }

    /**
     * Every till rate the company entered, newest first; for one currency when {@code currencyCode} is given. Each row
     * says which rate it replaced, who entered and who approved it, when, and why; and, for an approved one, its
     * {@code use}: {@code active}, {@code planned} (it starts later) or {@code inactive} (a rate entered after it applies).
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> history(String currencyCode, int limit) {
        StringBuilder sql = new StringBuilder("SELECT r.id, r.\"fromCode\", r.\"rateType\", r.rate, r.\"previousRate\","
                + " r.\"asOf\", r.status, r.reason, r.\"createdBy\", r.\"createdAt\", r.\"approvedBy\", r.\"approvedAt\","
                + " nullif(btrim(concat_ws(' ', cu.\"firstName\", cu.\"lastName\")), '') AS \"createdByName\","
                + " nullif(btrim(concat_ws(' ', au.\"firstName\", au.\"lastName\")), '') AS \"approvedByName\","
                + " CASE WHEN r.status <> 'approved' THEN NULL WHEN r.\"toCode\" <> ? OR EXISTS (SELECT 1 FROM"
                + " \"CurrencyRate\" x WHERE x.\"organizationId\" = r.\"organizationId\" AND x.\"fromCode\" = r.\"fromCode\""
                + " AND x.\"toCode\" = r.\"toCode\" AND x.\"rateType\" = ? AND x.status = 'approved' AND"
                + " greatest(x.\"asOf\", coalesce(x.\"approvedAt\", x.\"asOf\")) <= ? AND (x.\"createdAt\", x.\"asOf\") >"
                + " (r.\"createdAt\", r.\"asOf\")) THEN 'inactive' WHEN greatest(r.\"asOf\", coalesce(r.\"approvedAt\","
                + " r.\"asOf\")) <= ? THEN 'active' ELSE 'planned' END AS use"
                + " FROM \"CurrencyRate\" r LEFT JOIN \"User\" cu ON cu.id = r.\"createdBy\""
                + " LEFT JOIN \"User\" au ON au.id = r.\"approvedBy\""
                + " WHERE r.\"organizationId\" = ? AND r.\"rateType\" IN (?, ?)");
        Timestamp now = ts(Instant.now());
        List<Object> params = new ArrayList<>(List.of(ForeignCash.functional(jdbc, org()), BUY, now, now, org(), BUY, SELL));
        if (currencyCode != null && !currencyCode.isBlank()) {
            sql.append(" AND r.\"fromCode\" = ?");
            params.add(currencyCode.trim().toUpperCase());
        }
        sql.append(" ORDER BY r.\"createdAt\" DESC, r.\"asOf\" DESC, r.\"rateType\" ASC LIMIT ?");
        params.add(Math.max(1, Math.min(limit, 500)));
        return jdbc.sql(sql.toString()).params(params).query((rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            Instant asOf = instant(rs.getTimestamp("asOf"));
            Instant approvedAt = instant(rs.getTimestamp("approvedAt"));
            String status = rs.getString("status");
            m.put("id", rs.getString("id"));
            m.put("currencyCode", rs.getString("fromCode"));
            m.put("side", BUY.equals(rs.getString("rateType")) ? "buy" : "sell");
            m.put("rate", num(rs.getBigDecimal("rate")));
            m.put("previousRate", num(rs.getBigDecimal("previousRate")));
            m.put("effectiveAt", asOf);
            m.put("inForceSince", !"approved".equals(status) ? null
                    : approvedAt != null && approvedAt.isAfter(asOf) ? approvedAt : asOf);
            m.put("status", status);
            m.put("use", rs.getString("use"));
            m.put("reason", rs.getString("reason"));
            m.put("enteredBy", rs.getString("createdBy"));
            m.put("enteredByName", rs.getString("createdByName"));
            m.put("enteredAt", instant(rs.getTimestamp("createdAt")));
            m.put("approvedBy", rs.getString("approvedBy"));
            m.put("approvedByName", rs.getString("approvedByName"));
            m.put("approvedAt", approvedAt);
            return m;
        }).list();
    }

    /**
     * The decision on a pending till rate ({@link CurrencyService#decideRate} has already checked that it is pending
     * and that the caller did not enter it). The rate entered with it, the other direction of the same moment, gets
     * the same decision, so the two rates of a currency never come from different entries. An approval is refused
     * while a rate entered later is already approved: the older one would never be used. Returns the ids of the
     * rows decided.
     */
    static List<String> decide(JdbcClient jdbc, String org, Map<String, Object> row, boolean approve, String me) {
        Object from = row.get("fromCode");
        Object to = row.get("toCode");
        Object asOf = row.get("asOf");
        if (approve) {
            boolean newer = jdbc.sql("SELECT EXISTS (SELECT 1 FROM \"CurrencyRate\" WHERE \"organizationId\" = ? AND"
                            + " \"fromCode\" = ? AND \"toCode\" = ? AND \"rateType\" IN (?, ?) AND status = 'approved'"
                            + " AND \"createdAt\" > (SELECT \"createdAt\" FROM \"CurrencyRate\" WHERE id = ?))")
                    .params(org, from, to, BUY, SELL, row.get("id")).query(Boolean.class).single();
            if (newer) {
                throw ApiException.conflict("A newer rate for " + from + " is already approved; reject this one");
            }
        }
        return jdbc.sql("UPDATE \"CurrencyRate\" SET status = ?, \"approvedBy\" = ?, \"approvedAt\" = ? WHERE"
                        + " \"organizationId\" = ? AND \"fromCode\" = ? AND \"toCode\" = ? AND \"asOf\" = ? AND"
                        + " \"rateType\" IN (?, ?) AND status = 'pending' RETURNING id")
                .params(approve ? "approved" : "rejected", me, ts(Instant.now().truncatedTo(ChronoUnit.MILLIS)), org,
                        from, to, asOf, BUY, SELL)
                .query(String.class).list();
    }

    private boolean taken(String org, String code, String base, Instant asOf) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM \"CurrencyRate\" WHERE \"organizationId\" = ? AND \"fromCode\" = ?"
                        + " AND \"toCode\" = ? AND \"asOf\" = ? AND \"rateType\" IN (?, ?))")
                .params(org, code, base, ts(asOf), BUY, SELL).query(Boolean.class).single();
    }

    private String insert(String org, String code, String base, Instant asOf, Instant now, BigDecimal rate,
            String type, String status, String reason, BigDecimal previous) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"CurrencyRate\" (id, \"organizationId\", \"fromCode\", \"toCode\", \"asOf\", rate, source,"
                        + " \"createdBy\", \"rateType\", status, reason, \"previousRate\", \"createdAt\") VALUES (?, ?, ?,"
                        + " ?, ?, ?, 'till', ?, ?, ?, ?, ?, ?)")
                .params(id, org, code, base, ts(asOf), rate, TenantContext.userId(), type, status, reason, previous,
                        ts(now))
                .update();
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("fromCode", code);
        values.put("toCode", base);
        values.put("rateType", type);
        values.put("rate", plain(rate));
        values.put("previousRate", previous == null ? null : plain(previous));
        values.put("effectiveAt", asOf.toString());
        values.put("status", status);
        values.put("reason", reason);
        audited("CurrencyRate", id, "create", values);
        return id;
    }

    private static Map<String, Object> side(String id, BigDecimal rate, BigDecimal previous) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("rate", num(rate));
        m.put("previousRate", num(previous));
        return m;
    }

    private static BigDecimal checked(String field, BigDecimal rate) {
        if (rate == null || rate.signum() <= 0) {
            throw ApiException.badRequest(field + " must be greater than zero");
        }
        BigDecimal r = rate.stripTrailingZeros();
        if (r.scale() > MAX_DECIMALS) {
            throw ApiException.badRequest(field + " takes at most " + MAX_DECIMALS + " decimals");
        }
        if (r.compareTo(MAX_RATE) >= 0) {
            throw ApiException.badRequest(field + " is too large");
        }
        return r.scale() < 0 ? r.setScale(0) : r;
    }

    private void audited(String entity, String entityId, String action, Map<String, Object> values) {
        if (audit != null && TenantContext.optionalOrganizationId() != null) {
            audit.recordWithCommand(AuditInput.of(entity, entityId, action, null, values));
        }
    }

    static String plain(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }

    /** A rate as a plain JSON number: no trailing zeros, never in exponent form. */
    public static BigDecimal num(BigDecimal v) {
        if (v == null) {
            return null;
        }
        BigDecimal r = v.stripTrailingZeros();
        return r.scale() < 0 ? r.setScale(0) : r;
    }

    private static Timestamp ts(Instant i) {
        return Timestamp.valueOf(i.atOffset(ZoneOffset.UTC).toLocalDateTime());
    }

    static Instant instant(Timestamp t) {
        return t == null ? null : t.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    private static String org() {
        return TenantContext.organizationId();
    }
}
