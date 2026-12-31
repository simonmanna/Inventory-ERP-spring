package com.inventoryerp.accounting.application;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ADR-S106: the set-up a till needs to take payment in currencies other than the company's own (extension; no Nest
 * counterpart): which currencies the tills accept, the drawer account of each register for each of them, and the notes
 * and coins of a currency. The rates themselves are {@link TillRateService}'s.
 *
 * <p>Nothing here moves money. Taking a tender in a till currency and counting it at shift close are later phases of
 * the ADR; until then this is configuration that no sale reads.
 */
@Service
public class TillCurrencyService {

    /** Rate modes of a till currency. */
    public static final List<String> RATE_MODES = List.of("single", "buy_sell");

    /** What the caller sent for a till currency; a field left out keeps its stored value (or its default). */
    public record Setting(Boolean isActive, Integer sortOrder, String rateMode, Boolean allowChange) {}

    /** One note or coin of a currency. */
    public record Denomination(BigDecimal faceValue, String kind, Boolean isActive) {}

    private record Ccy(String code, String symbol, String name, int decimals, boolean active) {}

    private record Row(String id, String code, boolean active, int sortOrder, String rateMode, boolean allowChange) {}

    private final JdbcClient jdbc;
    private final TillRateService rates;
    private final TillCurrencySwitch gate;
    private AuditService audit;

    public TillCurrencyService(JdbcClient jdbc, TillRateService rates, TillCurrencySwitch gate) {
        this.jdbc = jdbc;
        this.rates = rates;
        this.gate = gate;
    }

    @Autowired(required = false)
    void setAudit(AuditService audit) {
        this.audit = audit;
    }

    private CashSessionService sessions;

    /** MC-3: what a shift's drawers hold (setter: the constructor stays as tests build it). */
    @org.springframework.beans.factory.annotation.Autowired
    void setSessions(CashSessionService sessions) {
        this.sessions = sessions;
    }

    // ------------------------------------------------------------------ what a till sees

    /**
     * What a till needs to take payment in other currencies: the company's own currency with its notes, and every
     * active till currency that has a rate in force, with both rates, their row ids and its notes. With
     * {@code cashRegisterId}, each currency also says whether that register has a drawer for it. The list is empty
     * while the installation has the feature off.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> forTill(String cashRegisterId) {
        return forTill(cashRegisterId, null);
    }

    /**
     * {@link #forTill(String)} for a shift: each currency (the company's too) also says what the shift's drawer of it
     * should hold ({@code drawerHolds}), so the till suggests only change the drawer can give. A cashier who closes
     * blind is not told ({@code blind: true}).
     */
    @Transactional(readOnly = true)
    public Map<String, Object> forTill(String cashRegisterId, String cashSessionId) {
        Map<String, Object> out = forTill0(cashRegisterId);
        if (cashSessionId == null || cashSessionId.isBlank() || !gate.isOn()) {
            return out;
        }
        Map<String, String> holds = sessions.visibleDrawerHoldings(cashSessionId);
        out.put("blind", holds == null);
        if (holds != null) {
            @SuppressWarnings("unchecked")
            Map<String, Object> base = (Map<String, Object>) out.get("baseCurrency");
            base.put("drawerHolds", holds.getOrDefault(String.valueOf(base.get("currencyCode")), "0"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> currencies = (List<Map<String, Object>>) out.get("currencies");
            for (Map<String, Object> m : currencies) {
                m.put("drawerHolds", holds.getOrDefault(String.valueOf(m.get("currencyCode")), "0"));
            }
        }
        return out;
    }

    /**
     * What a till that sells from its own queue (Android, sync scope {@code settings}) needs to take other currencies:
     * the list of {@link #forTill(String)}, and under {@code drawers} every register's drawer of another currency that
     * a shift opening on it would keep ({@link CashSessionCurrencies#registerDrawers}: offered at the tills, or still
     * holding cash), with what the books hold in it ({@code balance}, in that currency). The till picks its register
     * when it opens a shift, and like the balance of its own drawer the app keeps the figure from a cashier who closes
     * blind.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> forDevice() {
        Map<String, Object> out = forTill0(null);
        List<Map<String, Object>> held = new ArrayList<>();
        if (gate.isOn()) {
            String org = org();
            Set<String> offered = new HashSet<>();
            rows(org).stream().filter(Row::active).forEach(r -> offered.add(r.code()));
            for (Map<String, Object> d : drawers(null)) {
                String code = (String) d.get("currencyCode");
                BigDecimal balance = ForeignCash.balance(jdbc, org, (String) d.get("accountId"), code).foreign();
                if (!offered.contains(code) && balance.signum() == 0) {
                    continue;
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("cashRegisterId", d.get("cashRegisterId"));
                m.put("currencyCode", code);
                m.put("decimals", catalogue(code).decimals());
                m.put("accountId", d.get("accountId"));
                m.put("balance", TillRateService.num(balance));
                held.add(m);
            }
        }
        out.put("drawers", held);
        return out;
    }

    /**
     * The rate at which the tills take {@code code} at {@code at}, or {@code null} when they do not take it (or have no
     * rate for it yet). Opens no transaction of its own.
     */
    public BigDecimal takingRate(String code, Instant at) {
        if (!gate.isOn()) {
            return null;
        }
        Row row = rows(org()).stream().filter(r -> r.active() && r.code().equals(code)).findFirst().orElse(null);
        TillRateService.Pair pair = row == null ? null : rates.inForce(code, at, single(row));
        return pair == null ? null : pair.buy().rate();
    }

    private Map<String, Object> forTill0(String cashRegisterId) {
        String org = org();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", gate.isOn());
        out.put("baseCurrency", currencyView(catalogue(ForeignCash.functional(jdbc, org))));
        List<Map<String, Object>> currencies = new ArrayList<>();
        if (gate.isOn()) {
            Set<String> drawers = cashRegisterId == null || cashRegisterId.isBlank() ? null
                    : new HashSet<>(jdbc.sql("SELECT \"currencyCode\" FROM \"CashRegisterCurrencyAccount\" WHERE"
                            + " \"organizationId\" = ? AND \"cashRegisterId\" = ?").params(org, cashRegisterId)
                            .query(String.class).list());
            Instant now = Instant.now();
            for (Row r : rows(org)) {
                TillRateService.Pair pair = r.active() ? rates.inForce(r.code(), now, single(r)) : null;
                if (pair == null) {
                    continue;
                }
                Map<String, Object> m = currencyView(catalogue(r.code()));
                m.put("rateMode", r.rateMode());
                m.put("allowChange", r.allowChange());
                m.put("buy", rateView(pair.buy()));
                m.put("sell", rateView(pair.sell()));
                if (drawers != null) {
                    m.put("hasDrawer", drawers.contains(r.code()));
                }
                currencies.add(m);
            }
        }
        out.put("currencies", currencies);
        return out;
    }

    /** The set-up screen's view: every till currency, active or not, with its rates, pending entries and drawers. */
    @Transactional(readOnly = true)
    public Map<String, Object> setup() {
        String org = org();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", gate.isOn());
        out.put("baseCurrency", currencyView(catalogue(ForeignCash.functional(jdbc, org))));
        Map<String, Object> policy = rates.policy();
        out.put("requireRateApproval", policy.get("requireApproval"));
        out.put("largeChangePct", policy.get("largeChangePct"));
        out.put("applyToBooks", policy.get("applyToBooks"));
        List<Map<String, Object>> currencies = new ArrayList<>();
        Instant now = Instant.now();
        for (Row r : rows(org)) {
            currencies.add(setupView(org, r, now));
        }
        out.put("currencies", currencies);
        return out;
    }

    // ------------------------------------------------------------------ till currencies

    /**
     * Add {@code code} to the currencies the company's tills accept, or change how it is used. A currency that is new
     * to the company gets its starter notes and coins, and so does the company's own currency when it has none yet.
     */
    @Transactional
    public Map<String, Object> save(String code, Setting s) {
        gate.requireOn();
        String org = org();
        Ccy ccy = required(code);
        String base = ForeignCash.functional(jdbc, org);
        if (ccy.code().equalsIgnoreCase(base)) {
            throw ApiException.badRequest(ccy.code() + " is the company's own currency; a till currency is another"
                    + " currency");
        }
        if (s.rateMode() != null && !RATE_MODES.contains(s.rateMode())) {
            throw ApiException.badRequest("rateMode must be one of the following values: single, buy_sell");
        }
        if (s.sortOrder() != null && s.sortOrder() < 0) {
            throw ApiException.badRequest("sortOrder must not be less than 0");
        }
        Row old = row(org, ccy.code());
        Timestamp now = ts(Instant.now());
        if (old == null) {
            if (!ccy.active()) {
                throw ApiException.badRequest("Currency " + ccy.code() + " is not active");
            }
            int next = jdbc.sql("SELECT coalesce(max(\"sortOrder\"), -1) + 1 FROM \"PosTillCurrency\" WHERE"
                    + " \"organizationId\" = ?").param(org).query(Integer.class).single();
            jdbc.sql("INSERT INTO \"PosTillCurrency\" (id, \"organizationId\", \"currencyCode\", \"isActive\","
                            + " \"sortOrder\", \"rateMode\", \"allowChange\", \"createdBy\", \"updatedBy\", \"createdAt\","
                            + " \"updatedAt\") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                    .params(UUID.randomUUID().toString(), org, ccy.code(), s.isActive() == null || s.isActive(),
                            s.sortOrder() == null ? next : s.sortOrder(), s.rateMode() == null ? "buy_sell" : s.rateMode(),
                            s.allowChange() == null || s.allowChange(), TenantContext.userId(), TenantContext.userId(),
                            now, now)
                    .update();
            seedDenominations(org, ccy);
            seedDenominations(org, catalogue(base));
        } else {
            jdbc.sql("UPDATE \"PosTillCurrency\" SET \"isActive\" = ?, \"sortOrder\" = ?, \"rateMode\" = ?,"
                            + " \"allowChange\" = ?, \"updatedBy\" = ?, \"updatedAt\" = ? WHERE id = ?")
                    .params(s.isActive() == null ? old.active() : s.isActive(),
                            s.sortOrder() == null ? old.sortOrder() : s.sortOrder(),
                            s.rateMode() == null ? old.rateMode() : s.rateMode(),
                            s.allowChange() == null ? old.allowChange() : s.allowChange(), TenantContext.userId(), now,
                            old.id())
                    .update();
        }
        Row saved = row(org, ccy.code());
        Map<String, Object> view = setupView(org, saved, Instant.now());
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("currencyCode", saved.code());
        values.put("isActive", saved.active());
        values.put("sortOrder", saved.sortOrder());
        values.put("rateMode", saved.rateMode());
        values.put("allowChange", saved.allowChange());
        audited("PosTillCurrency", saved.id(), old == null ? "create" : "update", values);
        return view;
    }

    /** Enter a new rate for one of the company's till currencies ({@link TillRateService#enter}). */
    @Transactional
    public Map<String, Object> enterRate(TillRateService.Entry e) {
        gate.requireOn();
        String code = e.currencyCode() == null ? "" : e.currencyCode().trim().toUpperCase();
        Row r = row(org(), code);
        if (r == null) {
            throw ApiException.badRequest(code + " is not one of the company's till currencies; add it first");
        }
        return rates.enter(e, single(r));
    }

    // ------------------------------------------------------------------ drawer accounts

    /** The drawer accounts of the company's registers per till currency; of one register when it is named. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> drawers(String cashRegisterId) {
        StringBuilder sql = new StringBuilder("SELECT m.id, m.\"cashRegisterId\", r.code AS \"registerCode\","
                + " r.name AS \"registerName\", m.\"currencyCode\", m.\"accountId\", a.code AS \"accountCode\","
                + " a.name AS \"accountName\" FROM \"CashRegisterCurrencyAccount\" m"
                + " JOIN \"CashRegister\" r ON r.id = m.\"cashRegisterId\" JOIN \"Account\" a ON a.id = m.\"accountId\""
                + " WHERE m.\"organizationId\" = ? AND r.\"deletedAt\" IS NULL");
        List<Object> params = new ArrayList<>(List.of(org()));
        if (cashRegisterId != null && !cashRegisterId.isBlank()) {
            sql.append(" AND m.\"cashRegisterId\" = ?");
            params.add(cashRegisterId);
        }
        sql.append(" ORDER BY r.code, m.\"currencyCode\"");
        return jdbc.sql(sql.toString()).params(params).query((rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("cashRegisterId", rs.getString("cashRegisterId"));
            m.put("registerCode", rs.getString("registerCode"));
            m.put("registerName", rs.getString("registerName"));
            m.put("currencyCode", rs.getString("currencyCode"));
            m.put("accountId", rs.getString("accountId"));
            m.put("accountCode", rs.getString("accountCode"));
            m.put("accountName", rs.getString("accountName"));
            return m;
        }).list();
    }

    /**
     * Name the account that holds a register's cash of one till currency. It must be a cash account held in that
     * currency (ADR-S076). The account of a drawer that still holds money of the currency cannot be swapped: the money
     * is banked first.
     */
    @Transactional
    public Map<String, Object> setDrawer(String code, String cashRegisterId, String accountId) {
        gate.requireOn();
        String org = org();
        Ccy ccy = required(code);
        if (row(org, ccy.code()) == null) {
            throw ApiException.badRequest(ccy.code() + " is not one of the company's till currencies; add it first");
        }
        boolean register = jdbc.sql("SELECT EXISTS (SELECT 1 FROM \"CashRegister\" WHERE id = ? AND"
                + " \"organizationId\" = ? AND \"deletedAt\" IS NULL)").params(cashRegisterId, org)
                .query(Boolean.class).single();
        if (!register) {
            throw ApiException.notFound("Cash register not found");
        }
        record Acct(String code, String category, boolean active) {}
        Acct acct = jdbc.sql("SELECT a.code, c.key AS category, a.\"isActive\" FROM \"Account\" a"
                        + " LEFT JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\" WHERE a.id = ? AND"
                        + " a.\"organizationId\" = ? AND a.\"deletedAt\" IS NULL")
                .params(accountId, org)
                .query((rs, n) -> new Acct(rs.getString("code"), rs.getString("category"), rs.getBoolean("isActive")))
                .optional().orElseThrow(() -> ApiException.notFound("Account not found"));
        if (!acct.active()) {
            throw ApiException.badRequest("Account " + acct.code() + " is not active");
        }
        if (!TenderAccount.ALLOWED_CATEGORIES_BY_METHOD.get("cash").contains(acct.category())) {
            throw ApiException.badRequest("A drawer account must be a cash account; " + acct.code() + " is not");
        }
        ForeignCash.Denomination held = ForeignCash.of(jdbc, org, accountId);
        if (held == null || !held.currency().equalsIgnoreCase(ccy.code())) {
            throw ApiException.badRequest("Account " + acct.code() + " is not held in " + ccy.code() + "; a "
                    + ccy.code() + " drawer needs a cash account held in " + ccy.code());
        }
        ForeignCash.requireDesignated(held);
        // MC-3: a shift counts each drawer, so two registers cannot keep their money in one account
        jdbc.sql("SELECT r.code FROM \"CashRegisterCurrencyAccount\" m JOIN \"CashRegister\" r ON r.id ="
                        + " m.\"cashRegisterId\" WHERE m.\"organizationId\" = ? AND m.\"accountId\" = ? AND"
                        + " m.\"cashRegisterId\" <> ? AND r.\"deletedAt\" IS NULL LIMIT 1")
                .params(org, accountId, cashRegisterId).query(String.class).optional()
                .ifPresent(other -> {
                    throw ApiException.badRequest("Account " + acct.code() + " is already the drawer of register "
                            + other + "; each register needs its own drawer account");
                });

        record Mapping(String id, String accountId, String accountCode) {}
        Mapping old = jdbc.sql("SELECT m.id, m.\"accountId\", a.code FROM \"CashRegisterCurrencyAccount\" m"
                        + " JOIN \"Account\" a ON a.id = m.\"accountId\" WHERE m.\"organizationId\" = ? AND"
                        + " m.\"cashRegisterId\" = ? AND m.\"currencyCode\" = ? FOR UPDATE OF m")
                .params(org, cashRegisterId, ccy.code())
                .query((rs, n) -> new Mapping(rs.getString(1), rs.getString(2), rs.getString(3)))
                .optional().orElse(null);
        Timestamp now = ts(Instant.now());
        String id;
        if (old == null) {
            id = UUID.randomUUID().toString();
            jdbc.sql("INSERT INTO \"CashRegisterCurrencyAccount\" (id, \"organizationId\", \"cashRegisterId\","
                            + " \"currencyCode\", \"accountId\", \"createdBy\", \"updatedBy\", \"createdAt\", \"updatedAt\")"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")
                    .params(id, org, cashRegisterId, ccy.code(), accountId, TenantContext.userId(),
                            TenantContext.userId(), now, now)
                    .update();
        } else {
            id = old.id();
            if (!old.accountId().equals(accountId)) {
                BigDecimal left = ForeignCash.balance(jdbc, org, old.accountId(), ccy.code()).foreign();
                if (left.signum() != 0) {
                    throw ApiException.badRequest("Drawer account " + old.accountCode() + " still holds " + ccy.code()
                            + " " + TillRateService.plain(left) + "; bank it before changing the account");
                }
                jdbc.sql("UPDATE \"CashRegisterCurrencyAccount\" SET \"accountId\" = ?, \"updatedBy\" = ?,"
                        + " \"updatedAt\" = ? WHERE id = ?").params(accountId, TenantContext.userId(), now, id).update();
            }
        }
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("cashRegisterId", cashRegisterId);
        values.put("currencyCode", ccy.code());
        values.put("accountId", accountId);
        audited("CashRegisterCurrencyAccount", id, old == null ? "create" : "update", values);
        return drawers(cashRegisterId).stream().filter(m -> ccy.code().equals(m.get("currencyCode"))).findFirst()
                .orElseThrow();
    }

    // ------------------------------------------------------------------ notes and coins

    /**
     * The notes and coins the company counts for {@code code}, largest first. A currency the company never set up
     * answers with the starter list, marked {@code starter}; nothing is stored until it is saved.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> denominations(String code) {
        Ccy ccy = required(code);
        List<Map<String, Object>> stored = storedDenominations(org(), ccy.code(), false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("currencyCode", ccy.code());
        out.put("decimals", ccy.decimals());
        out.put("starter", stored.isEmpty());
        if (stored.isEmpty()) {
            for (BigDecimal face : StarterDenominations.of(ccy.code(), ccy.decimals())) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("faceValue", TillRateService.num(face));
                m.put("kind", null);
                m.put("isActive", true);
                stored.add(m);
            }
        }
        out.put("denominations", stored);
        return out;
    }

    /** Replace the company's notes and coins of {@code code} with {@code list}. */
    @Transactional
    public Map<String, Object> saveDenominations(String code, List<Denomination> list) {
        String org = org();
        Ccy ccy = required(code);
        if (list == null || list.isEmpty()) {
            throw ApiException.badRequest("denominations should not be empty");
        }
        Set<BigDecimal> seen = new HashSet<>();
        boolean anyActive = false;
        for (Denomination d : list) {
            if (d.faceValue() == null || d.faceValue().signum() <= 0) {
                throw ApiException.badRequest("faceValue must be greater than zero");
            }
            BigDecimal face = d.faceValue().stripTrailingZeros();
            if (face.scale() > ccy.decimals()) {
                throw ApiException.badRequest(ccy.code() + " amounts take at most " + ccy.decimals() + " decimals");
            }
            if (!seen.add(face)) {
                throw ApiException.badRequest("Face value " + face.toPlainString() + " is listed twice");
            }
            if (d.kind() != null && !List.of("note", "coin").contains(d.kind())) {
                throw ApiException.badRequest("kind must be one of the following values: note, coin");
            }
            anyActive |= d.isActive() == null || d.isActive();
        }
        if (!anyActive) {
            throw ApiException.badRequest("Keep at least one note or coin of " + ccy.code() + " active");
        }
        Timestamp now = ts(Instant.now());
        List<BigDecimal> kept = jdbc.sql("SELECT \"faceValue\" FROM \"CurrencyDenomination\" WHERE"
                + " \"organizationId\" = ? AND \"currencyCode\" = ?").params(org, ccy.code()).query(BigDecimal.class).list();
        for (BigDecimal face : kept) {
            if (!seen.contains(face.stripTrailingZeros())) {
                jdbc.sql("DELETE FROM \"CurrencyDenomination\" WHERE \"organizationId\" = ? AND \"currencyCode\" = ?"
                        + " AND \"faceValue\" = ?").params(org, ccy.code(), face).update();
            }
        }
        for (Denomination d : list) {
            upsertDenomination(org, ccy.code(), d.faceValue(), d.kind(), d.isActive() == null || d.isActive(), now);
        }
        Map<String, Object> out = denominations(ccy.code());
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("currencyCode", ccy.code());
        values.put("denominations", out.get("denominations"));
        audited("CurrencyDenomination", ccy.code(), "update", values);
        return out;
    }

    // ------------------------------------------------------------------ helpers

    private void seedDenominations(String org, Ccy ccy) {
        boolean any = jdbc.sql("SELECT EXISTS (SELECT 1 FROM \"CurrencyDenomination\" WHERE \"organizationId\" = ? AND"
                + " \"currencyCode\" = ?)").params(org, ccy.code()).query(Boolean.class).single();
        if (any) {
            return;
        }
        Timestamp now = ts(Instant.now());
        for (BigDecimal face : StarterDenominations.of(ccy.code(), ccy.decimals())) {
            upsertDenomination(org, ccy.code(), face, null, true, now);
        }
    }

    private void upsertDenomination(String org, String code, BigDecimal face, String kind, boolean active,
            Timestamp now) {
        jdbc.sql("INSERT INTO \"CurrencyDenomination\" (id, \"organizationId\", \"currencyCode\", \"faceValue\", kind,"
                        + " \"isActive\", \"createdBy\", \"updatedBy\", \"createdAt\", \"updatedAt\") VALUES (?, ?, ?, ?, ?,"
                        + " ?, ?, ?, ?, ?) ON CONFLICT (\"organizationId\", \"currencyCode\", \"faceValue\") DO UPDATE SET"
                        + " kind = EXCLUDED.kind, \"isActive\" = EXCLUDED.\"isActive\", \"updatedBy\" ="
                        + " EXCLUDED.\"updatedBy\", \"updatedAt\" = EXCLUDED.\"updatedAt\"")
                .params(UUID.randomUUID().toString(), org, code, face, kind, active, TenantContext.userId(),
                        TenantContext.userId(), now, now)
                .update();
    }

    private List<Map<String, Object>> storedDenominations(String org, String code, boolean activeOnly) {
        return new ArrayList<>(jdbc.sql("SELECT \"faceValue\", kind, \"isActive\" FROM \"CurrencyDenomination\" WHERE"
                        + " \"organizationId\" = ? AND \"currencyCode\" = ?" + (activeOnly ? " AND \"isActive\"" : "")
                        + " ORDER BY \"faceValue\" DESC")
                .params(org, code)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("faceValue", TillRateService.num(rs.getBigDecimal("faceValue")));
                    m.put("kind", rs.getString("kind"));
                    m.put("isActive", rs.getBoolean("isActive"));
                    return m;
                }).list());
    }

    /** Active face values of {@code ccy}, largest first: the company's rows, else the starter list. */
    private List<BigDecimal> activeFaces(String org, Ccy ccy) {
        List<Map<String, Object>> stored = storedDenominations(org, ccy.code(), false);
        if (stored.isEmpty()) {
            return StarterDenominations.of(ccy.code(), ccy.decimals()).stream().map(TillRateService::num).toList();
        }
        return stored.stream().filter(m -> Boolean.TRUE.equals(m.get("isActive")))
                .map(m -> (BigDecimal) m.get("faceValue")).toList();
    }

    private Map<String, Object> setupView(String org, Row r, Instant now) {
        Map<String, Object> m = currencyView(catalogue(r.code()));
        TillRateService.Pair pair = rates.inForce(r.code(), now, single(r));
        m.put("id", r.id());
        m.put("isActive", r.active());
        m.put("sortOrder", r.sortOrder());
        m.put("rateMode", r.rateMode());
        m.put("allowChange", r.allowChange());
        m.put("buy", pair == null ? null : rateView(pair.buy()));
        m.put("sell", pair == null ? null : rateView(pair.sell()));
        m.put("pendingRates", jdbc.sql("SELECT count(DISTINCT \"asOf\") FROM \"CurrencyRate\" WHERE"
                        + " \"organizationId\" = ? AND \"fromCode\" = ? AND \"rateType\" IN (?, ?) AND status = 'pending'")
                .params(org, r.code(), TillRateService.BUY, TillRateService.SELL).query(Integer.class).single());
        m.put("drawerAccounts", jdbc.sql("SELECT count(*) FROM \"CashRegisterCurrencyAccount\" m JOIN \"CashRegister\" r"
                        + " ON r.id = m.\"cashRegisterId\" WHERE m.\"organizationId\" = ? AND m.\"currencyCode\" = ? AND"
                        + " r.\"deletedAt\" IS NULL")
                .params(org, r.code()).query(Integer.class).single());
        m.put("ready", r.active() && pair != null);
        return m;
    }

    private Map<String, Object> currencyView(Ccy ccy) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("currencyCode", ccy.code());
        m.put("name", ccy.name());
        m.put("symbol", ccy.symbol());
        m.put("decimals", ccy.decimals());
        m.put("denominations", activeFaces(org(), ccy));
        return m;
    }

    private static Map<String, Object> rateView(TillRateService.InForce r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rateId", r.rateId());
        m.put("rate", TillRateService.num(r.rate()));
        m.put("inForceSince", r.since());
        return m;
    }

    private static boolean single(Row r) {
        return "single".equals(r.rateMode());
    }

    private List<Row> rows(String org) {
        return jdbc.sql("SELECT id, \"currencyCode\", \"isActive\", \"sortOrder\", \"rateMode\", \"allowChange\" FROM"
                        + " \"PosTillCurrency\" WHERE \"organizationId\" = ? ORDER BY \"sortOrder\", \"currencyCode\"")
                .param(org).query((rs, n) -> new Row(rs.getString(1), rs.getString(2), rs.getBoolean(3), rs.getInt(4),
                        rs.getString(5), rs.getBoolean(6)))
                .list();
    }

    private Row row(String org, String code) {
        return rows(org).stream().filter(r -> r.code().equalsIgnoreCase(code)).findFirst().orElse(null);
    }

    /** The currency of the catalogue, or a row made of its code when the catalogue does not know it. */
    private Ccy catalogue(String code) {
        Ccy found = find(code);
        return found != null ? found : new Ccy(code, code, code, 2, true);
    }

    private Ccy required(String code) {
        Ccy found = find(code == null ? "" : code.trim().toUpperCase());
        if (found == null) {
            throw ApiException.notFound("Currency " + (code == null ? "" : code.trim().toUpperCase())
                    + " is not in the currency list");
        }
        return found;
    }

    private Ccy find(String code) {
        return jdbc.sql("SELECT code, symbol, name, \"decimalPlaces\", \"isActive\" FROM \"Currency\" WHERE code = ?")
                .param(code)
                .query((rs, n) -> new Ccy(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4),
                        rs.getBoolean(5)))
                .optional().orElse(null);
    }

    private void audited(String entity, String entityId, String action, Map<String, Object> values) {
        if (audit != null && TenantContext.optionalOrganizationId() != null) {
            audit.recordWithCommand(AuditInput.of(entity, entityId, action, null, values));
        }
    }

    private static Timestamp ts(Instant i) {
        return Timestamp.valueOf(i.truncatedTo(ChronoUnit.MILLIS).atOffset(ZoneOffset.UTC).toLocalDateTime());
    }

    private static String org() {
        return TenantContext.organizationId();
    }
}
