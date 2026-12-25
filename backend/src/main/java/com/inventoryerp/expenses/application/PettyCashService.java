package com.inventoryerp.expenses.application;

import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.AccountingDay;
import com.inventoryerp.accounting.application.LedgerQueries;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.accounting.application.ForeignCash;
import com.inventoryerp.accounting.application.TreasuryGuards;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Money;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.EntityPatch;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.EntityJson;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Petty cash (EX-4, ADR-S052): imprest funds on a cash-equivalent GL account with a custodian, a float and an optional
 * cap per payment; replenishment (Dr fund / Cr bank, default = float − balance); cash counts against the GL balance
 * with the difference posted to cash short &amp; over; the fund statement read from the ledger. Expenses are paid from
 * a fund by paying them from its account; only its custodian (or an expense approver) may, within the cap.
 */
@Service
public class PettyCashService {

    private static final String NOW = "date_trunc('milliseconds', clock_timestamp())::timestamp(3)";

    /** Create / update body. */
    public record FundInput(String name, String accountId, String custodianId, String branchId, BigDecimal floatAmount,
            BigDecimal maxPayment, Boolean isActive, String notes, BigDecimal countTolerance) {

        /** Without a count tolerance (EXP-R2). */
        public FundInput(String name, String accountId, String custodianId, String branchId, BigDecimal floatAmount,
                BigDecimal maxPayment, Boolean isActive, String notes) {
            this(name, accountId, custodianId, branchId, floatAmount, maxPayment, isActive, notes, null);
        }
    }

    /** Replenishment body; {@code amount} null = top up to the float. */
    public record ReplenishInput(String sourceAccountId, BigDecimal amount, String paymentMethod, String reference,
            BigDecimal exchangeRate) {

        /** Without a stated exchange rate. */
        public ReplenishInput(String sourceAccountId, BigDecimal amount, String paymentMethod, String reference) {
            this(sourceAccountId, amount, paymentMethod, reference, null);
        }
    }

    /** Cash count body. */
    public record CountInput(BigDecimal countedAmount, Map<String, Object> denominations, String notes) {}

    private final JdbcClient jdbc;
    private final PostingService posting;
    private final AccountResolverService accounts;
    private final AuditService audit;

    private final com.inventoryerp.accounting.application.CurrencyService currencies;

    public PettyCashService(JdbcClient jdbc, PostingService posting, AccountResolverService accounts,
            AuditService audit, com.inventoryerp.accounting.application.CurrencyService currencies) {
        this.currencies = currencies;
        this.jdbc = jdbc;
        this.posting = posting;
        this.accounts = accounts;
        this.audit = audit;
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    private static String actor() {
        String id = TenantContext.userId();
        if (id == null) {
            throw ApiException.forbidden("An authenticated user is required");
        }
        return id;
    }

    /** GL balance (base) of an account. */
    BigDecimal balance(String accountId) {
        // FX-4: a fund held in a foreign currency is counted and topped up in that currency
        ForeignCash.Denomination held = ForeignCash.of(jdbc, org(), accountId);
        if (held != null) {
            return ForeignCash.balance(jdbc, org(), accountId, held.currency()).foreign();
        }
        return jdbc.sql("SELECT COALESCE(SUM(l.\"baseDebit\" - l.\"baseCredit\"), 0) FROM \"JournalLine\" l JOIN"
                + " \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE l.\"organizationId\" = ? AND l.\"accountId\" = ?"
                + " AND e.status IN ('posted', 'reversed')").params(org(), accountId).query(BigDecimal.class).single();
    }

    // ------------------------------------------------------------------ reads

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        return SqlRows.list(jdbc.sql("SELECT * FROM \"PettyCashFund\" WHERE \"organizationId\" = ? ORDER BY name")
                .param(org())).stream().map(this::shape).toList();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> findOne(String id) {
        Map<String, Object> f = shape(require(id));
        f.put("counts", SqlRows.list(jdbc.sql("SELECT * FROM \"PettyCashCount\" WHERE \"fundId\" = ? AND"
                + " \"organizationId\" = ? ORDER BY \"countedAt\" DESC LIMIT 20").params(id, org())).stream().map(c -> {
                    Map<String, Object> m = new LinkedHashMap<>(c);
                    for (String k : List.of("expectedBalance", "countedAmount", "difference")) {
                        m.put(k, JsNumbers.js(Money.dec(c.get(k))));
                    }
                    return m;
                }).toList());
        return f;
    }

    private Map<String, Object> shape(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>(r);
        BigDecimal bal = balance((String) r.get("accountId"));
        BigDecimal flt = Money.dec(r.get("floatAmount"));
        m.put("floatAmount", JsNumbers.js(flt));
        m.put("maxPayment", r.get("maxPayment") == null ? null : JsNumbers.js(Money.dec(r.get("maxPayment"))));
        m.put("countTolerance", JsNumbers.js(r.get("countTolerance") == null ? BigDecimal.ZERO
                : Money.dec(r.get("countTolerance"))));
        m.put("balance", JsNumbers.js(bal));
        m.put("replenishmentDue", JsNumbers.js(flt.subtract(bal).max(BigDecimal.ZERO)));
        m.put("account", SqlRows.one(jdbc.sql("SELECT id, code, name FROM \"Account\" WHERE id = ?").param(r.get("accountId"))));
        m.put("custodian", r.get("custodianId") == null ? null : SqlRows.one(jdbc.sql("SELECT id, \"firstName\","
                + " \"lastName\", email FROM \"User\" WHERE id = ?").param(r.get("custodianId"))));
        m.put("lastCount", SqlRows.one(jdbc.sql("SELECT \"countedAt\", \"countedAmount\", difference, status FROM"
                + " \"PettyCashCount\" WHERE \"fundId\" = ? ORDER BY \"countedAt\" DESC LIMIT 1").param(r.get("id"))));
        m.put("pendingCountId", jdbc.sql("SELECT id FROM \"PettyCashCount\" WHERE \"fundId\" = ? AND status = 'pending'"
                + " LIMIT 1").param(r.get("id")).query(String.class).optional().orElse(null));
        return m;
    }

    private Map<String, Object> require(String id) {
        Map<String, Object> f = SqlRows.one(jdbc.sql("SELECT * FROM \"PettyCashFund\" WHERE id = ? AND \"organizationId\" = ?")
                .params(id, org()));
        if (f == null) {
            throw ApiException.notFound("Petty cash fund not found");
        }
        return f;
    }

    /**
     * Ledger statement of a fund between two dates (inclusive, default the current month): opening balance, one row
     * per journal line with its running balance, closing balance. What the fund held at the cut-off date (ADR-S108) is
     * part of the opening balance, also when it was entered in the period; {@code oldBalances} then says how much.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> statement(String id, String from, String to) {
        Map<String, Object> f = require(id);
        LocalDate start = from == null || from.isBlank() ? LocalDate.now(AccountingDay.zone(jdbc)).withDayOfMonth(1) : LocalDate.parse(from);
        LocalDate end = to == null || to.isBlank() ? LocalDate.now(AccountingDay.zone(jdbc)) : LocalDate.parse(to);
        Timestamp s = AccountingDay.startTs(start, AccountingDay.zone(jdbc));
        Timestamp e = AccountingDay.endExclusiveTs(end, AccountingDay.zone(jdbc));
        String acc = (String) f.get("accountId");
        // EXP-R6: a fund held in a foreign currency states its lines in that currency (as its balance and counts
        // are), with the functional value beside; a functional fund is unchanged. Base-only lines (revaluation)
        // move the base value only.
        ForeignCash.Denomination held = ForeignCash.of(jdbc, org(), acc);
        String ccy = held != null ? held.currency() : null;
        String units = ccy == null ? "l.\"baseDebit\" - l.\"baseCredit\""
                : "CASE WHEN upper(l.\"currencyId\") = :ccy THEN l.debit - l.credit ELSE 0 END";
        String sums = "SELECT COALESCE(SUM(" + units + "), 0) AS u, COALESCE(SUM(l.\"baseDebit\" -"
                + " l.\"baseCredit\"), 0) AS b FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON e.id = l.\"journalEntryId\""
                + " WHERE l.\"organizationId\" = :org AND l.\"accountId\" = :acc AND e.status IN ('posted', 'reversed') AND"
                + " e.\"postingDate\"";
        BigDecimal[] before = jdbc.sql(sums + " < :s").param("org", org()).param("acc", acc).param("s", s)
                .params(ccy == null ? Map.of() : Map.of("ccy", ccy))
                .query((rs, n) -> new BigDecimal[] {rs.getBigDecimal("u"), rs.getBigDecimal("b")}).single();
        BigDecimal[] old = jdbc.sql(sums + " >= :s AND e.\"postingDate\" < :e" + LedgerQueries.OLD_BALANCES)
                .param("org", org()).param("acc", acc).param("s", s).param("e", e)
                .params(ccy == null ? Map.of() : Map.of("ccy", ccy))
                .query((rs, n) -> new BigDecimal[] {rs.getBigDecimal("u"), rs.getBigDecimal("b")}).single();
        BigDecimal[] opening = {before[0].add(old[0]), before[1].add(old[1])};
        BigDecimal running = opening[0];
        BigDecimal runningBase = opening[1];
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> l : SqlRows.list(jdbc.sql("SELECT e.\"postingDate\", e.\"entryNumber\", e.description,"
                + " e.\"sourceType\", e.\"sourceId\", l.debit, l.credit, l.\"baseDebit\", l.\"baseCredit\","
                + " upper(l.\"currencyId\") AS ccy FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON e.id ="
                + " l.\"journalEntryId\" WHERE l.\"organizationId\" = :org AND l.\"accountId\" = :acc AND e.status IN"
                + " ('posted', 'reversed') AND e.\"postingDate\" >= :s AND e.\"postingDate\" < :e"
                + LedgerQueries.MOVEMENTS
                + " ORDER BY e.\"postingDate\", e.\"createdAt\", l.\"lineNumber\"").param("org", org())
                .param("acc", acc)
                .param("s", s).param("e", e))) {
            BigDecimal bd = Money.dec(l.get("baseDebit"));
            BigDecimal bc = Money.dec(l.get("baseCredit"));
            BigDecimal d;
            BigDecimal c;
            if (ccy == null) {
                d = bd;
                c = bc;
            } else if (ccy.equals(l.get("ccy"))) {
                d = Money.dec(l.get("debit"));
                c = Money.dec(l.get("credit"));
            } else {
                d = BigDecimal.ZERO;
                c = BigDecimal.ZERO;
            }
            running = running.add(d).subtract(c);
            runningBase = runningBase.add(bd).subtract(bc);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("postingDate", l.get("postingDate"));
            m.put("entryNumber", l.get("entryNumber"));
            m.put("description", l.get("description"));
            m.put("sourceType", l.get("sourceType"));
            m.put("sourceId", l.get("sourceId"));
            m.put("debit", JsNumbers.js(d));
            m.put("credit", JsNumbers.js(c));
            m.put("balance", JsNumbers.js(running));
            m.put("baseDebit", JsNumbers.js(bd));
            m.put("baseCredit", JsNumbers.js(bc));
            m.put("baseBalance", JsNumbers.js(runningBase));
            rows.add(m);
        }
        Map<String, Object> out = Obj.of("fundId", id, "name", f.get("name"), "from", start.toString(), "to",
                end.toString(), "currencyCode", ccy != null ? ccy : posting.baseCurrency(), "openingBalance",
                JsNumbers.js(opening[0]), "lines", rows, "closingBalance", JsNumbers.js(running));
        if (old[0].signum() != 0 || old[1].signum() != 0) {
            out.put("oldBalances", JsNumbers.js(old[0]));
        }
        out.put("openingBaseBalance", JsNumbers.js(opening[1]));
        out.put("closingBaseBalance", JsNumbers.js(runningBase));
        return out;
    }

    // ------------------------------------------------------------------ writes

    @Transactional
    public Map<String, Object> create(FundInput in) {
        if (in.name() == null || in.name().isBlank()) {
            throw ApiException.badRequest("Name is required");
        }
        if (in.floatAmount() == null || in.floatAmount().signum() <= 0) {
            throw ApiException.badRequest("floatAmount must be a positive number");
        }
        assertCashAccount(in.accountId());
        if (jdbc.sql("SELECT count(*) FROM \"PettyCashFund\" WHERE \"organizationId\" = ? AND \"accountId\" = ?")
                .params(org(), in.accountId()).query(Long.class).single() > 0) {
            throw ApiException.conflict("That account already backs a petty cash fund");
        }
        assertUser(in.custodianId());
        assertTolerance(in.countTolerance());
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"PettyCashFund\" (id, \"organizationId\", name, \"accountId\", \"custodianId\", \"branchId\","
                        + " \"floatAmount\", \"maxPayment\", notes, \"createdBy\", \"countTolerance\") VALUES (?, ?, ?, ?, ?, ?,"
                        + " ?, ?, ?, ?, ?)")
                .params(id, org(), in.name().trim(), in.accountId(), blank(in.custodianId()), blank(in.branchId()),
                        in.floatAmount(), in.maxPayment(), in.notes(), actor(),
                        in.countTolerance() == null ? BigDecimal.ZERO : in.countTolerance())
                .update();
        audit.recordInTx(AuditInput.of("PettyCashFund", id, "create", null, Obj.of("name", in.name(), "float",
                JsNumbers.js(in.floatAmount()))));
        return findOne(id);
    }

    @Transactional
    public Map<String, Object> update(String id, FundInput in) {
        Map<String, Object> before = require(id);
        assertUser(in.custodianId());
        assertTolerance(in.countTolerance());
        jdbc.sql("UPDATE \"PettyCashFund\" SET name = ?, \"custodianId\" = ?, \"branchId\" = ?, \"floatAmount\" = ?,"
                        + " \"maxPayment\" = ?, \"isActive\" = ?, notes = ?, \"countTolerance\" = ?, \"updatedAt\" = " + NOW
                        + " WHERE id = ? AND \"organizationId\" = ?")
                .params(in.name() == null ? before.get("name") : in.name().trim(),
                        EntityPatch.present("custodianId", in.custodianId()) ? blank(in.custodianId())
                                : before.get("custodianId"),
                        EntityPatch.present("branchId", in.branchId()) ? blank(in.branchId()) : before.get("branchId"),
                        in.floatAmount() == null ? before.get("floatAmount") : in.floatAmount(),
                        EntityPatch.present("maxPayment", in.maxPayment()) ? in.maxPayment() : before.get("maxPayment"),
                        in.isActive() == null ? before.get("isActive") : in.isActive(),
                        in.notes() == null ? before.get("notes") : in.notes(),
                        in.countTolerance() == null ? before.get("countTolerance") : in.countTolerance(), id, org())
                .update();
        audit.recordInTx(AuditInput.of("PettyCashFund", id, "update", before, null));
        return findOne(id);
    }

    /** Top the fund up from a bank / cash account: Dr fund account / Cr source. */
    @Transactional
    public Map<String, Object> replenish(String id, ReplenishInput in) {
        // EXP-R2: the fund row and both accounts are locked, so two top-ups cannot both see the fund short
        Map<String, Object> f = lockFund(id);
        if (!Boolean.TRUE.equals(f.get("isActive"))) {
            throw ApiException.badRequest("Petty cash fund is inactive");
        }
        String fundAcc = (String) f.get("accountId");
        assertCashAccount(in.sourceAccountId());
        if (fundAcc.equals(in.sourceAccountId())) {
            throw ApiException.badRequest("Replenish the fund from another account");
        }
        if (jdbc.sql("SELECT count(*) FROM \"PettyCashFund\" WHERE \"organizationId\" = ? AND \"accountId\" = ?")
                .params(org(), in.sourceAccountId()).query(Long.class).single() > 0) {
            throw ApiException.badRequest("Replenish from a bank or cash account, not from another petty cash fund");
        }
        TreasuryGuards.lockAccounts(jdbc, org(), List.of(fundAcc, in.sourceAccountId()));
        BigDecimal due = Money.dec(f.get("floatAmount")).subtract(balance(fundAcc));
        if (due.signum() <= 0) {
            throw ApiException.badRequest("The fund is at or above its float: nothing to replenish");
        }
        BigDecimal amount = in.amount() != null ? in.amount() : due;
        if (amount.compareTo(due) > 0) {
            throw ApiException.badRequest("Petty cash fund " + f.get("name") + " is " + JsNumbers.dec(due)
                    + " below its float: replenish at most that amount (raise the float to hold more)");
        }
        ForeignCash.Denomination fundCcy = ForeignCash.of(jdbc, org(), fundAcc);
        ForeignCash.Denomination srcCcy = ForeignCash.of(jdbc, org(), in.sourceAccountId());
        if (fundCcy != null || srcCcy != null) {
            return replenishForeign(id, f, fundAcc, in, amount, fundCcy, srcCcy);
        }
        TreasuryGuards.assertSufficientFunds(jdbc, org(), in.sourceAccountId(), amount,
                jdbc.sql("SELECT name FROM \"Account\" WHERE id = ?").param(in.sourceAccountId()).query(String.class)
                        .single());
        String value = JsNumbers.dec(amount);
        String label = "Petty cash replenishment - " + f.get("name");
        Map<String, Object> entry = posting.post(PostingRequest.of(ExpensesService.journalForMethod(in.paymentMethod()),
                Instant.now(), label, "petty_cash_replenish", id, "petty_cash_replenish:" + UUID.randomUUID(), List.of(
                        new Line(fundAcc, value, null, null, label, (String) f.get("branchId"), null, null),
                        Line.credit(in.sourceAccountId(), value, label))));
        audit.recordInTx(AuditInput.of("PettyCashFund", id, "post", null, Obj.of("replenished", value, "journalEntryId",
                entry.get("id"), "reference", in.reference())));
        Map<String, Object> out = findOne(id);
        out.put("journalEntryId", entry.get("id"));
        return out;
    }

    /**
     * FX-4: a replenishment where the fund or the source is held in a foreign currency; {@code amount} is in the fund's
     * currency. Same currency: moved at the source's carrying value (no FX). Functional source into a foreign fund: valued
     * at the rate (stated, else table, context treasury). Foreign source into a functional fund: the foreign units needed
     * at that rate are relieved at the source's carrying value and the difference is realised FX. Two different foreign
     * currencies are refused.
     */
    private Map<String, Object> replenishForeign(String id, Map<String, Object> f, String fundAcc, ReplenishInput in,
            BigDecimal amount, ForeignCash.Denomination fundCcy, ForeignCash.Denomination srcCcy) {
        String src = in.sourceAccountId();
        String functional = posting.baseCurrency();
        if (fundCcy != null && srcCcy != null && !fundCcy.currency().equals(srcCcy.currency())) {
            throw ApiException.badRequest("Petty cash fund " + f.get("name") + " is held in " + fundCcy.currency()
                    + "; replenish it from a " + fundCcy.currency() + " or functional account");
        }
        TreasuryGuards.lockAccounts(jdbc, org(), List.of(fundAcc, src));
        String ccy = fundCcy != null ? fundCcy.currency() : srcCcy.currency();
        com.inventoryerp.accounting.application.CurrencyService.Resolution rate = null;
        BigDecimal fundBase;
        BigDecimal srcBase;
        BigDecimal srcUnits = null;
        if (fundCcy != null && srcCcy != null) {
            ForeignCash.Balance bal = ForeignCash.balance(jdbc, org(), src, ccy);
            ForeignCash.assertFunds(bal, amount, srcCcy.name(), ccy);
            srcBase = ForeignCash.relieve(bal, amount, BigDecimal.ONE);
            fundBase = srcBase;
            srcUnits = amount;
        } else if (fundCcy != null) {
            rate = currencies.resolveStated(ccy, functional, in.exchangeRate(), Instant.now(), "treasury");
            fundBase = amount.multiply(rate.rate()).setScale(6, java.math.RoundingMode.HALF_UP);
            srcBase = fundBase;
            TreasuryGuards.assertSufficientFunds(jdbc, org(), src, srcBase, jdbc.sql("SELECT name FROM \"Account\" WHERE"
                    + " id = ?").param(src).query(String.class).single());
        } else {
            rate = currencies.resolveStated(ccy, functional, in.exchangeRate(), Instant.now(), "treasury");
            srcUnits = amount.divide(rate.rate(), 2, java.math.RoundingMode.HALF_UP);
            ForeignCash.Balance bal = ForeignCash.balance(jdbc, org(), src, ccy);
            ForeignCash.assertFunds(bal, srcUnits, srcCcy.name(), ccy);
            srcBase = ForeignCash.relieve(bal, srcUnits, rate.rate());
            fundBase = amount;
        }
        BigDecimal fx = fundBase.subtract(srcBase);
        String label = "Petty cash replenishment - " + f.get("name");
        Line fundLine = new Line(fundAcc, JsNumbers.dec(fundBase), null, null, label, (String) f.get("branchId"), null,
                null);
        Line srcLine = Line.credit(src, JsNumbers.dec(srcBase), label);
        List<Line> lines = new ArrayList<>(List.of(fundCcy != null ? fundLine.inCurrency(ccy, JsNumbers.dec(amount))
                : fundLine, srcCcy != null ? srcLine.inCurrency(ccy, JsNumbers.dec(srcUnits)) : srcLine));
        if (fx.signum() > 0) {
            lines.add(Line.credit(accounts.byMapping("fx_gain"), JsNumbers.dec(fx), "Realised FX · " + label));
        } else if (fx.signum() < 0) {
            lines.add(Line.debit(accounts.byMapping("fx_loss"), JsNumbers.dec(fx.negate()), "Realised FX · " + label));
        }
        PostingRequest req = PostingRequest.of(ExpensesService.journalForMethod(in.paymentMethod()), Instant.now(), label,
                "petty_cash_replenish", id, "petty_cash_replenish:" + UUID.randomUUID(), lines);
        Map<String, Object> entry = rate == null ? posting.post(req) : posting.post(req, List.of(rate));
        audit.recordInTx(AuditInput.of("PettyCashFund", id, "post", null, Obj.of("replenished", JsNumbers.dec(amount),
                "currencyCode", fundCcy != null ? ccy : functional, "fxAmount", JsNumbers.dec(fx), "journalEntryId",
                entry.get("id"), "reference", in.reference())));
        Map<String, Object> out = findOne(id);
        out.put("journalEntryId", entry.get("id"));
        return out;
    }

    /**
     * Count the cash: a difference against the GL balance posts to cash short &amp; over. Custodian or approver.
     * EXP-R2 (D2): the fund row is locked, an inactive fund cannot be counted, and a custodian's own count whose
     * difference is above the fund's count tolerance is held for an approver other than the custodian
     * ({@link #decideCount}); while it waits, the fund cannot be counted again.
     */
    @Transactional
    public Map<String, Object> count(String id, CountInput in) {
        Map<String, Object> f = lockFund(id);
        String actorId = actor();
        if (f.get("custodianId") != null && !actorId.equals(f.get("custodianId"))
                && !TenantContext.has("expense:approve")) {
            throw ApiException.forbidden("Only the custodian or an expense approver can count this fund");
        }
        if (!Boolean.TRUE.equals(f.get("isActive"))) {
            throw ApiException.badRequest("Petty cash fund is inactive");
        }
        if (in.countedAmount() == null || in.countedAmount().signum() < 0) {
            throw ApiException.badRequest("countedAmount must be zero or more");
        }
        if (jdbc.sql("SELECT count(*) FROM \"PettyCashCount\" WHERE \"fundId\" = ? AND \"organizationId\" = ? AND"
                + " status = 'pending'").params(id, org()).query(Long.class).single() > 0) {
            throw ApiException.badRequest("A count of petty cash fund " + f.get("name") + " is waiting for approval:"
                    + " approve or reject it first");
        }
        String fundAcc = (String) f.get("accountId");
        BigDecimal expected = balance(fundAcc);
        BigDecimal diff = in.countedAmount().subtract(expected);
        boolean selfCount = actorId.equals(f.get("custodianId"));
        BigDecimal tolerance = f.get("countTolerance") == null ? BigDecimal.ZERO : Money.dec(f.get("countTolerance"));
        boolean hold = selfCount && diff.abs().compareTo(tolerance) > 0;
        String entryId = hold ? null : postVariance(id, f, diff);
        String countId = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"PettyCashCount\" (id, \"organizationId\", \"fundId\", \"expectedBalance\", \"countedAmount\","
                        + " difference, denominations, \"journalEntryId\", notes, \"countedById\", status) VALUES (?, ?, ?, ?,"
                        + " ?, ?, ?::jsonb, ?, ?, ?, ?)")
                .params(countId, org(), id, expected, in.countedAmount(), diff,
                        in.denominations() == null ? null : EntityJson.toJson(in.denominations()), entryId, in.notes(),
                        actorId, hold ? "pending" : "posted")
                .update();
        audit.recordInTx(AuditInput.of("PettyCashFund", id, "update", null, Obj.of("counted",
                JsNumbers.js(in.countedAmount()), "expected", JsNumbers.js(expected), "difference", JsNumbers.js(diff),
                "countId", countId, "status", hold ? "pending" : "posted")));
        return findOne(id);
    }

    /**
     * EXP-R2 (D2): decide a custodian's count held above the tolerance. Approved: the recorded difference posts to cash
     * short &amp; over. Rejected: nothing posts. The approver is neither the custodian nor whoever counted.
     */
    @Transactional
    public Map<String, Object> decideCount(String id, String countId, boolean approve, String notes) {
        Map<String, Object> f = lockFund(id);
        Map<String, Object> c = SqlRows.one(jdbc.sql("SELECT * FROM \"PettyCashCount\" WHERE id = ? AND \"fundId\" = ? AND"
                + " \"organizationId\" = ? FOR UPDATE").params(countId, id, org()));
        if (c == null) {
            throw ApiException.notFound("Petty cash count not found");
        }
        if (!"pending".equals(c.get("status"))) {
            throw ApiException.badRequest("This count is not waiting for approval");
        }
        String actorId = actor();
        if (actorId.equals(c.get("countedById")) || actorId.equals(f.get("custodianId"))) {
            throw ApiException.forbidden("The custodian's count must be decided by someone else");
        }
        String entryId = approve ? postVariance(id, f, Money.dec(c.get("difference"))) : null;
        jdbc.sql("UPDATE \"PettyCashCount\" SET status = ?, \"journalEntryId\" = ?, \"decidedById\" = ?, \"decidedAt\" = "
                + NOW + ", \"decisionNotes\" = ? WHERE id = ?").params(approve ? "posted" : "rejected", entryId, actorId,
                        notes, countId).update();
        audit.recordInTx(AuditInput.of("PettyCashFund", id, approve ? "approve" : "reject", null, Obj.of("countId",
                countId, "difference", JsNumbers.js(Money.dec(c.get("difference"))), "journalEntryId", entryId,
                "notes", notes)));
        return findOne(id);
    }

    /** Post a count difference (counted − expected) against cash short &amp; over; null when there is none. */
    private String postVariance(String id, Map<String, Object> f, BigDecimal diff) {
        String fundAcc = (String) f.get("accountId");
        if (diff.signum() == 0) {
            return null;
        }
        ForeignCash.Denomination held = ForeignCash.of(jdbc, org(), fundAcc);
        String overShort = accounts.byMapping("cash_short_over");
        String label = "Petty cash count " + (diff.signum() < 0 ? "short" : "over") + " - " + f.get("name");
        if (held != null) {
            // FX-4: a foreign fund's difference is in its currency, valued at the fund's carrying rate (no FX)
            ForeignCash.Balance bal = ForeignCash.balance(jdbc, org(), fundAcc, held.currency());
            BigDecimal carrying = bal.foreign().signum() == 0 ? BigDecimal.ZERO
                    : bal.base().divide(bal.foreign(), 10, java.math.RoundingMode.HALF_UP);
            if (carrying.signum() == 0) {
                throw ApiException.badRequest("Petty cash fund " + f.get("name") + " has no " + held.currency()
                        + " carrying value to count against");
            }
            String base = JsNumbers.dec(diff.abs().multiply(carrying).setScale(6, java.math.RoundingMode.HALF_UP));
            String units = JsNumbers.dec(diff.abs());
            Map<String, Object> entry = posting.post(PostingRequest.of("CASH", Instant.now(), label, "petty_cash_count",
                    id, "petty_cash_count:" + UUID.randomUUID(), diff.signum() < 0
                            ? List.of(Line.debit(overShort, base, label), Line.credit(fundAcc, base, label)
                                    .inCurrency(held.currency(), units))
                            : List.of(Line.debit(fundAcc, base, label).inCurrency(held.currency(), units),
                                    Line.credit(overShort, base, label))));
            return (String) entry.get("id");
        }
        String value = JsNumbers.dec(diff.abs());
        Map<String, Object> entry = posting.post(PostingRequest.of("CASH", Instant.now(), label, "petty_cash_count",
                id, "petty_cash_count:" + UUID.randomUUID(), diff.signum() < 0
                        ? List.of(Line.debit(overShort, value, label), Line.credit(fundAcc, value, label))
                        : List.of(Line.debit(fundAcc, value, label), Line.credit(overShort, value, label))));
        return (String) entry.get("id");
    }

    /**
     * Spending rule of a payment from {@code accountId} (called by expense payments): when the account backs an active
     * fund, the payer must be its custodian or hold {@code expense:approve}, and the amount within its cap.
     */
    void assertCanSpend(String accountId, BigDecimal amount) {
        Map<String, Object> f = SqlRows.one(jdbc.sql("SELECT * FROM \"PettyCashFund\" WHERE \"organizationId\" = ? AND"
                + " \"accountId\" = ?").params(org(), accountId));
        if (f == null) {
            return;
        }
        if (!Boolean.TRUE.equals(f.get("isActive"))) {
            // EXP-R2: a deactivated fund's cash is not spent around its rules
            throw ApiException.badRequest("Petty cash fund " + f.get("name") + " is inactive");
        }
        if (f.get("custodianId") != null && !f.get("custodianId").equals(TenantContext.userId())
                && !TenantContext.has("expense:approve")) {
            throw ApiException.forbidden("Only the custodian can pay from petty cash fund " + f.get("name"));
        }
        if (f.get("maxPayment") != null && amount.compareTo(Money.dec(f.get("maxPayment"))) > 0) {
            throw ApiException.badRequest("Petty cash fund " + f.get("name") + " pays at most "
                    + JsNumbers.dec(Money.dec(f.get("maxPayment"))) + " per payment");
        }
    }

    /** EXP-R2: the fund row, locked for the rest of the transaction. */
    private Map<String, Object> lockFund(String id) {
        Map<String, Object> f = SqlRows.one(jdbc.sql("SELECT * FROM \"PettyCashFund\" WHERE id = ? AND \"organizationId\" = ?"
                + " FOR UPDATE").params(id, org()));
        if (f == null) {
            throw ApiException.notFound("Petty cash fund not found");
        }
        return f;
    }

    private static void assertTolerance(BigDecimal tolerance) {
        if (tolerance != null && tolerance.signum() < 0) {
            throw ApiException.badRequest("countTolerance must be zero or more");
        }
    }

    private void assertCashAccount(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            throw ApiException.badRequest("accountId is required");
        }
        if (jdbc.sql("SELECT count(*) FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\" WHERE"
                + " a.id = ? AND a.\"organizationId\" = ? AND c.\"isCashEquivalent\" AND a.\"isPostable\" AND"
                + " a.\"isActive\" AND a.\"deletedAt\" IS NULL").params(accountId, org()).query(Long.class).single() == 0) {
            throw ApiException.badRequest("Use an active, postable cash-equivalent account");
        }
        TreasuryGuards.assertNotDrawerAccount(jdbc, org(), accountId, "A petty cash fund");
    }

    private void assertUser(String userId) {
        if (userId != null && !userId.isBlank() && jdbc.sql("SELECT count(*) FROM \"User\" WHERE id = ? AND"
                + " \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(userId, org()).query(Long.class).single() == 0) {
            throw ApiException.badRequest("User not found");
        }
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
