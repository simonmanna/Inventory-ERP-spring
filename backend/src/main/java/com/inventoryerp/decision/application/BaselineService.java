package com.inventoryerp.decision.application;

import com.inventoryerp.decision.application.BusinessState.AccountLine;
import com.inventoryerp.decision.application.BusinessState.Balance;
import com.inventoryerp.decision.application.BusinessState.Branch;
import com.inventoryerp.decision.application.BusinessState.Cash;
import com.inventoryerp.decision.application.BusinessState.Pnl;
import com.inventoryerp.decision.application.BusinessState.Stock;
import com.inventoryerp.decision.application.CostClasses.CostClass;
import com.inventoryerp.reporting.application.LedgerAggregator.AccountInfo;
import com.inventoryerp.reporting.application.StatementLayoutService;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.reporting.spi.ReportContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Builds and freezes the business state every calculation starts from (DC-BASE-1..6). A frozen baseline keeps the
 * canonical state, its SHA-256, the schema and engine version, the branch scope and the data-quality result, so a
 * figure shown months later can be traced back to exactly what it was calculated from.
 */
@Service
public class BaselineService {

    /** Raised when the way a state is built changes; stored on every baseline. */
    public static final String ENGINE_VERSION = "baseline-1";
    /** DC-BASE-6: a baseline larger than this is refused rather than stored. */
    static final int MAX_BYTES = 8 * 1024 * 1024;

    /** A stored baseline without its state. */
    public record Summary(String id, LocalDate asOf, String fromMonth, String toMonth, int schemaVersion,
            String engineVersion, List<String> branchIds, String stateHash, int sizeBytes, String qualityGrade,
            String purpose, boolean pinned, String note, java.time.Instant createdAt, String createdBy) {}

    /** A stored baseline with its state and data quality. */
    public record Detail(Summary summary, BusinessState state, DataQuality quality) {}

    /**
     * DC-BASE-7: the result of re-checking a baseline. {@code intact}: the stored state still hashes to the stored hash.
     * {@code ledgerUnchanged}: building the same state from the books today gives the same hash; when it does not,
     * {@code changedMonths} names the months whose net profit or net revenue moved (back-dated postings, reversals).
     */
    public record Verification(String id, boolean intact, String storedHash, String recomputedHash,
            boolean ledgerUnchanged, String rebuiltHash, List<String> changedMonths) {}

    private final DcDb db;
    private final LedgerFacts facts;
    private final CostClasses costClasses;
    private final DataQualityService quality;
    private final DcSettingsService settings;
    private final DcAudit audit;

    BaselineService(DcDb db, LedgerFacts facts, CostClasses costClasses, DataQualityService quality,
            DcSettingsService settings, DcAudit audit) {
        this.db = db;
        this.facts = facts;
        this.costClasses = costClasses;
        this.quality = quality;
        this.settings = settings;
        this.audit = audit;
    }

    /** Today in the company's zone. */
    LocalDate today() {
        return facts.context(BusinessZone.today(), BusinessZone.today(), List.of()).today();
    }

    /** The business state now (asOf null = today in the company's zone), scoped to the caller's branches. */
    @Transactional(readOnly = true)
    public BusinessState current() {
        return build(null, settings.get().historyMonths(), List.of());
    }

    /** Data quality of the business state now. */
    @Transactional(readOnly = true)
    public DataQuality currentQuality() {
        BusinessState s = current();
        return quality.evaluate(s, facts.context(s.asOf(), s.asOf(), List.of()).today(), settings.get().staleDays());
    }

    /**
     * DC-BASE-2: the state at {@code asOf} with {@code historyMonths} months of income statements (the month of
     * {@code asOf} included), cash, stock and open items, for the requested branches within the caller's scope.
     */
    BusinessState build(LocalDate asOf, int historyMonths, List<String> branchIds) {
        String org = DcDb.org();
        ReportContext probe = facts.context(BusinessZone.today(), BusinessZone.today(), branchIds);
        LocalDate day = asOf != null ? asOf : probe.today();
        if (day.isAfter(probe.today())) {
            throw ApiException.badRequest("asOf must not be after today");
        }
        LocalDate from = day.withDayOfMonth(1).minusMonths(historyMonths - 1L);
        ReportContext ctx = facts.context(from, day, branchIds);
        Map<String, AccountInfo> accounts = facts.accounts(org);
        List<String> months = LedgerFacts.months(from, day);

        Map<String, Map<String, BigDecimal[]>> byMonth = facts.byMonth(ctx);
        TreeMap<String, Pnl> pnl = new TreeMap<>();
        for (String m : months) {
            pnl.put(m, LedgerFacts.pnl(byMonth.getOrDefault(m, Map.of()), accounts));
        }

        TreeMap<String, Map<String, Pnl>> byBranch = new TreeMap<>();
        for (String m : months) {
            LocalDate start = LocalDate.parse(m + "-01");
            LocalDate end = start.plusMonths(1).minusDays(1);
            if (end.isAfter(day)) {
                end = day;
            }
            for (Map.Entry<String, Map<String, BigDecimal[]>> b : facts.byBranch(ctx, start, end).entrySet()) {
                Pnl p = LedgerFacts.pnl(b.getValue(), accounts);
                byBranch.computeIfAbsent(b.getKey(), k -> new TreeMap<>()).put(m, p);
            }
        }

        Map<String, CostClass> overrides = costClasses.overrides();
        List<AccountLine> lines = new ArrayList<>();
        for (AccountInfo a : accounts.values()) {
            if (!StatementLayoutService.PL_SECTIONS.contains(a.section())) {
                continue;
            }
            boolean income = a.section().equals("revenue") || a.section().equals("contra_revenue")
                    || a.section().equals("other_income");
            TreeMap<String, BigDecimal> monthly = new TreeMap<>();
            for (String m : months) {
                BigDecimal[] dc = byMonth.getOrDefault(m, Map.of()).get(a.id());
                if (dc != null) {
                    BigDecimal v = income ? dc[1].subtract(dc[0]) : dc[0].subtract(dc[1]);
                    if (v.signum() != 0) {
                        monthly.put(m, LedgerFacts.m(v));
                    }
                }
            }
            if (monthly.isEmpty()) {
                continue;
            }
            CostClass cc = CostClasses.effective(a.id(), a.section(), overrides);
            lines.add(new AccountLine(a.id(), a.code(), a.name(), a.section(), cc.behaviour(), cc.directness(),
                    cc.overridden(), cc.stepCapacity(), monthly));
        }
        lines.sort(Comparator.comparing(AccountLine::code).thenComparing(AccountLine::id));

        Map<String, BigDecimal[]> at = facts.balancesAt(ctx, day);
        List<Balance> cashAccounts = LedgerFacts.categoryBalances(at, accounts, LedgerFacts.cashCategories());
        BigDecimal cash = cashAccounts.stream().map(Balance::balance).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal stock = LedgerFacts.categoryBalances(at, accounts, LedgerFacts.stockCategories()).stream()
                .map(Balance::balance).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal receivable = LedgerFacts.categoryBalances(at, accounts, List.of("receivable")).stream()
                .map(Balance::balance).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal payable = LedgerFacts.categoryBalances(at, accounts, List.of("payable")).stream()
                .map(Balance::balance).reduce(BigDecimal.ZERO, BigDecimal::add).negate();

        List<Branch> branches = db.rows("SELECT id, code, name FROM \"Branch\" WHERE \"organizationId\" = ? ORDER BY"
                + " code, id", org).stream().map(r -> new Branch((String) r.get("id"), DcDb.str(r.get("code")),
                DcDb.str(r.get("name")))).toList();
        Map<String, Object> o = db.row("SELECT \"currencyCode\" FROM \"Organization\" WHERE id = ?", org);
        String currency = o == null ? null : DcDb.str(o.get("currencyCode"));

        return new BusinessState(BusinessState.SCHEMA_VERSION, day, ctx.zone().getId(), currency,
                List.copyOf(ctx.request().branchIds()), months, pnl, byBranch, branches, List.copyOf(lines),
                new Cash(LedgerFacts.m(cash), cashAccounts), facts.openSide(ctx, "AR", day),
                facts.openSide(ctx, "AP", day), new Stock(LedgerFacts.m(stock)),
                new BusinessState.Ledger(LedgerFacts.m(receivable), LedgerFacts.m(payable)));
    }

    /** DC-BASE-1: freezes the state now (or at {@code asOf}) as a baseline. */
    @Transactional
    public Summary create(LocalDate asOf, List<String> branchIds, String purpose, String note) {
        String p = purpose == null ? "manual" : purpose;
        if (!List.of("manual", "scenario", "forecast", "decision").contains(p)) {
            throw ApiException.badRequest("purpose must be one of manual, scenario, forecast, decision");
        }
        DcSettingsService.Settings set = settings.get();
        BusinessState s = build(asOf, set.historyMonths(), branchIds == null ? List.of() : branchIds);
        DataQuality q = quality.evaluate(s, facts.context(s.asOf(), s.asOf(), List.of()).today(), set.staleDays());
        String text = DcHash.canonical(s);
        int size = text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (size > MAX_BYTES) {
            throw ApiException.badRequest("The baseline is larger than " + (MAX_BYTES / (1024 * 1024)) + " MB; choose"
                    + " fewer history months or branches");
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("asOf", s.asOf());
        row.put("fromMonth", LocalDate.parse(s.months().getFirst() + "-01"));
        row.put("toMonth", LocalDate.parse(s.months().getLast() + "-01"));
        row.put("schemaVersion", s.schemaVersion());
        row.put("engineVersion", ENGINE_VERSION);
        row.put("branchIds", s.branchScope());
        row.put("state", DcDb.jsonb(text));
        row.put("stateHash", DcHash.sha256(text));
        row.put("sizeBytes", size);
        row.put("qualityGrade", q.grade());
        row.put("quality", DcDb.jsonb(DcHash.canonical(q)));
        row.put("purpose", p);
        row.put("note", note == null || note.isBlank() ? null : note.trim());
        row.put("createdBy", DcDb.user());
        String id = db.insert("DcBaselineSnapshot", row);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("asOf", s.asOf().toString());
        detail.put("stateHash", row.get("stateHash"));
        detail.put("qualityGrade", q.grade());
        audit.record("baseline", id, "create", detail);
        return summary(id);
    }

    @Transactional(readOnly = true)
    public List<Summary> list(int limit) {
        int n = Math.max(1, Math.min(limit <= 0 ? 50 : limit, 200));
        List<String> scope = callerScope();
        return db.rows(SUMMARY + " WHERE \"organizationId\" = ? ORDER BY \"createdAt\" DESC, id LIMIT ?", DcDb.org(), n)
                .stream().map(BaselineService::toSummary).filter(b -> covers(scope, b.branchIds())).toList();
    }

    /**
     * DC-SEC-3: a user limited to some branches sees only baselines built inside those branches; an unrestricted
     * user sees every baseline of the company.
     */
    @Transactional(readOnly = true)
    public boolean visible(String id) {
        Map<String, Object> r = db.row("SELECT \"branchIds\" FROM \"DcBaselineSnapshot\" WHERE id = ? AND"
                + " \"organizationId\" = ?", id, DcDb.org());
        return r != null && covers(callerScope(), branches(r.get("branchIds")));
    }

    /** The caller's branch scope: empty when unrestricted. */
    List<String> callerScope() {
        LocalDate any = LocalDate.of(2000, 1, 1);
        return facts.context(any, any, List.of()).request().branchIds();
    }

    static boolean covers(List<String> scope, List<String> baselineBranches) {
        return scope.isEmpty() || (!baselineBranches.isEmpty() && scope.containsAll(baselineBranches));
    }

    /** DC-BASE-7, first half only: does the stored state still hash to its stored hash? */
    @Transactional(readOnly = true)
    public Verification verifyStored(String id) {
        Map<String, Object> r = db.row("SELECT state::text AS state, \"stateHash\" FROM \"DcBaselineSnapshot\""
                + " WHERE id = ? AND \"organizationId\" = ?", id, DcDb.org());
        if (r == null || !visible(id)) {
            throw ApiException.notFound("Baseline not found");
        }
        String stored = (String) r.get("stateHash");
        String recomputed = DcHash.sha256(DcHash.canonical(DcHash.read((String) r.get("state"), BusinessState.class)));
        return new Verification(id, stored.equals(recomputed), stored, recomputed, false, null, List.of());
    }

    @Transactional(readOnly = true)
    public Detail get(String id) {
        if (!visible(id)) {
            throw ApiException.notFound("Baseline not found");
        }
        Map<String, Object> r = db.row("SELECT state::text AS state, quality::text AS quality FROM"
                + " \"DcBaselineSnapshot\" WHERE id = ? AND \"organizationId\" = ?", id, DcDb.org());
        if (r == null) {
            throw ApiException.notFound("Baseline not found");
        }
        return new Detail(summary(id), DcHash.read((String) r.get("state"), BusinessState.class),
                DcHash.read((String) r.get("quality"), DataQuality.class));
    }

    /** DC-BASE-7: is the stored state intact, and would the books today give the same state? */
    @Transactional(readOnly = true)
    public Verification verify(String id) {
        if (!visible(id)) {
            throw ApiException.notFound("Baseline not found");
        }
        Map<String, Object> r = db.row("SELECT state::text AS state, \"stateHash\", \"schemaVersion\", \"fromMonth\","
                + " \"toMonth\" FROM \"DcBaselineSnapshot\" WHERE id = ? AND \"organizationId\" = ?", id, DcDb.org());
        if (r == null) {
            throw ApiException.notFound("Baseline not found");
        }
        String stored = (String) r.get("stateHash");
        BusinessState s = DcHash.read((String) r.get("state"), BusinessState.class);
        String recomputed = DcHash.sha256(DcHash.canonical(s));
        if (((Number) r.get("schemaVersion")).intValue() != BusinessState.SCHEMA_VERSION) {
            return new Verification(id, stored.equals(recomputed), stored, recomputed, false, null, List.of());
        }
        BusinessState again = build(s.asOf(), s.months().size(), s.branchScope());
        String rebuilt = DcHash.sha256(DcHash.canonical(again));
        List<String> changed = new ArrayList<>();
        for (String m : s.months()) {
            Pnl a = s.pnl().get(m);
            Pnl b = again.pnl().get(m);
            if (a == null || b == null || a.netProfit().compareTo(b.netProfit()) != 0
                    || a.netRevenue().compareTo(b.netRevenue()) != 0) {
                changed.add(m);
            }
        }
        return new Verification(id, stored.equals(recomputed), stored, recomputed, rebuilt.equals(stored), rebuilt,
                changed);
    }

    private static final String SUMMARY = "SELECT id, \"asOf\", \"fromMonth\", \"toMonth\", \"schemaVersion\","
            + " \"engineVersion\", \"branchIds\", \"stateHash\", \"sizeBytes\", \"qualityGrade\", purpose, pinned, note,"
            + " \"createdAt\", \"createdBy\" FROM \"DcBaselineSnapshot\"";

    private Summary summary(String id) {
        Map<String, Object> r = db.row(SUMMARY + " WHERE id = ? AND \"organizationId\" = ?", id, DcDb.org());
        if (r == null) {
            throw ApiException.notFound("Baseline not found");
        }
        return toSummary(r);
    }

    private static List<String> branches(Object b) {
        return b instanceof String[] arr ? List.of(arr) : b instanceof java.sql.Array a ? arrayOf(a)
                : b instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of();
    }

    private static Summary toSummary(Map<String, Object> r) {
        List<String> branches = branches(r.get("branchIds"));
        return new Summary((String) r.get("id"), toLocalDate(r.get("asOf")), ym(r.get("fromMonth")), ym(r.get(
                "toMonth")), ((Number) r.get("schemaVersion")).intValue(), (String) r.get("engineVersion"), branches,
                (String) r.get("stateHash"), ((Number) r.get("sizeBytes")).intValue(), (String) r.get("qualityGrade"),
                (String) r.get("purpose"), Boolean.TRUE.equals(r.get("pinned")), (String) r.get("note"),
                toInstant(r.get("createdAt")), (String) r.get("createdBy"));
    }

    private static List<String> arrayOf(java.sql.Array a) {
        try {
            return List.of((String[]) a.getArray());
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String ym(Object v) {
        return toLocalDate(v).toString().substring(0, 7);
    }

    private static LocalDate toLocalDate(Object v) {
        return v instanceof java.sql.Date d ? d.toLocalDate() : v instanceof LocalDate l ? l
                : LocalDate.parse(v.toString().substring(0, 10));
    }

    private static java.time.Instant toInstant(Object v) {
        return v instanceof java.sql.Timestamp t ? t.toInstant() : v instanceof java.time.Instant i ? i
                : v instanceof java.time.LocalDateTime l ? l.toInstant(java.time.ZoneOffset.UTC) : null;
    }
}
