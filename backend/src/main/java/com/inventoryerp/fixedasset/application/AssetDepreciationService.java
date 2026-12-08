package com.inventoryerp.fixedasset.application;

import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.fixedasset.application.AssetBookService.Accounts;
import com.inventoryerp.fixedasset.application.AssetBookService.Balances;
import com.inventoryerp.fixedasset.application.AssetBookService.Movement;
import com.inventoryerp.fixedasset.application.DepreciationCalculator.State;
import com.inventoryerp.fixedasset.domain.Asset;
import com.inventoryerp.fixedasset.domain.AssetCategory;
import com.inventoryerp.fixedasset.domain.AssetDepreciation;
import com.inventoryerp.fixedasset.domain.AssetStatus;
import com.inventoryerp.fixedasset.domain.DepreciationMethod;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.persistence.DbEnum;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.EntityJson;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Depreciation (ADR-S103; replaces the run of {@code asset-depreciation.service.ts}). Only capitalised assets that are
 * not disposed depreciate, whatever their operational status (owner decision D1). A month is charged when the asset
 * is held at its end: from the in-service month (D2) to the month a run targets, one month at a time, each from the
 * book value the ledger holds at its start ({@link DepreciationCalculator}). A month that has ended can be posted:
 * {@code Dr depreciation expense / Cr accumulated depreciation} dated its last day (today when that day is in a closed
 * period), one journal entry and one ledger row per asset and month. The other months are drafts: they show what is
 * due and never move the book value. Each asset runs in its own transaction, so a failed post rolls that asset back and
 * the run goes on with the next one.
 *
 * <p>Units-of-production assets need {@code Asset.totalUnits} and each month's usage ({@code AssetUsage}); a run
 * stops an asset at the first month without usage. A posted month can be reversed while it is the asset's latest
 * movement; its entry becomes a draft again.
 */
@Service
public class AssetDepreciationService {

    private static final Logger log = LoggerFactory.getLogger(AssetDepreciationService.class);
    private static final Pattern MONTH = Pattern.compile("^\\d{4}-(0[1-9]|1[0-2])$");

    /** Why a register-only asset is not depreciated. */
    static final String NOT_CAPITALISED = "Not capitalised: record the asset's acquisition (or import its opening"
            + " balance) before depreciating it";

    private final EntityManager em;
    private final JdbcClient jdbc;
    private final EventBus events;
    private final AssetService assets;
    private final AssetBookService book;
    private final PostingService posting;
    private final AuditService audit;
    private final TransactionTemplate tx;

    public AssetDepreciationService(EntityManager em, JdbcClient jdbc, EventBus events, AssetService assets,
            AssetBookService book, PostingService posting, AuditService audit, PlatformTransactionManager txm) {
        this.em = em;
        this.jdbc = jdbc;
        this.events = events;
        this.assets = assets;
        this.book = book;
        this.posting = posting;
        this.audit = audit;
        this.tx = new TransactionTemplate(txm);
    }

    // ------------------------------------------------------------------ reads

    @Transactional(readOnly = true)
    public List<Map<String, Object>> findByAsset(String assetId) {
        return EntityJson.list(em.createQuery("select d from AssetDepreciation d where d.assetId = :id"
                + " order by d.period desc", AssetDepreciation.class).setParameter("id", assetId).getResultList());
    }

    /** Every entry of the period with {@code asset: {name, assetCode, categoryId}}, by asset name. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> findByPeriod(String period) {
        List<AssetDepreciation> rows = em.createQuery("select d from AssetDepreciation d left join d.asset a"
                + " where d.period = :p order by a.name asc", AssetDepreciation.class).setParameter("p", period)
                .getResultList();
        return assets.withAssetBrief(rows, true);
    }

    // ------------------------------------------------------------------ the plan

    /** One month an asset is due: its charge, the units used, and the totals after it. */
    public record Step(YearMonth month, BigDecimal amount, BigDecimal units, BigDecimal accumulated,
            BigDecimal bookValue, boolean postable) {}

    /** The months an asset is due through a month, in order, and why it stops early (null: it does not). */
    public record Plan(String method, List<Step> steps, String skipped) {

        static Plan none(String method) {
            return new Plan(method, List.of(), null);
        }

        static Plan skip(String method, String reason) {
            return new Plan(method, List.of(), reason);
        }

        BigDecimal total(boolean postableOnly) {
            return steps.stream().filter(s -> !postableOnly || s.postable()).map(Step::amount)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
        }
    }

    /** The asset's category (null when it has none). */
    AssetCategory category(Asset asset) {
        return asset.getCategoryId() == null ? null : em.find(AssetCategory.class, asset.getCategoryId());
    }

    /** The depreciation method (the category's, else straight line). */
    static String method(AssetCategory c) {
        return c != null && c.getDepreciationMethod() != null ? c.getDepreciationMethod().value()
                : DepreciationMethod.STRAIGHT_LINE.value();
    }

    /** Useful life in months: the asset's (converted when given in years), else the category default, else 60. */
    static int lifeMonths(Asset a, AssetCategory c) {
        if (a.getUsefulLife() != null) {
            int life = a.getUsefulLife();
            return Math.max(1, "years".equalsIgnoreCase(a.getUsefulLifeUnit()) ? life * 12 : life);
        }
        return Math.max(1, c != null && c.getDefaultUsefulLife() != null ? c.getDefaultUsefulLife() : 60);
    }

    static BigDecimal residual(Asset a) {
        return a.getSalvageValue() == null ? BigDecimal.ZERO : a.getSalvageValue();
    }

    /** The month depreciation starts (D2): the in-service month, else the month the asset was capitalised. */
    YearMonth inServiceMonth(Asset asset) {
        if (asset.getInServiceDate() != null) {
            return YearMonth.from(asset.getInServiceDate());
        }
        Date first = jdbc.sql("SELECT min(\"entryDate\") FROM \"AssetBookEntry\" WHERE \"organizationId\" = ? AND"
                + " \"assetId\" = ? AND kind IN ('capitalisation', 'opening') AND \"reversedAt\" IS NULL")
                .params(TenantContext.organizationId(), asset.getId()).query(Date.class).optional().orElse(null);
        return first == null ? null : YearMonth.from(first.toLocalDate());
    }

    /** The first month not yet depreciated: after the last posted (or imported) month, never before the in-service month. */
    YearMonth firstDue(Asset asset, Balances b) {
        YearMonth inService = inServiceMonth(asset);
        YearMonth next = b.coveredThrough() == null ? null : b.coveredThrough().plusMonths(1);
        if (inService == null) {
            return next;
        }
        return next == null || inService.isAfter(next) ? inService : next;
    }

    /** What the asset is due from its first due month through {@code through} (computes, writes nothing). */
    Plan plan(Asset asset, YearMonth through, LocalDate today) {
        AssetCategory category = category(asset);
        String method = method(category);
        if (!Boolean.TRUE.equals(asset.getCapitalised())) {
            return Plan.skip(method, NOT_CAPITALISED);
        }
        if (asset.getStatus() == AssetStatus.DISPOSED || DepreciationMethod.MANUAL.value().equals(method)) {
            return Plan.none(method);
        }
        Balances b = book.balances(asset.getId());
        YearMonth start = firstDue(asset, b);
        if (start == null || start.isAfter(through)) {
            return Plan.none(method);
        }
        boolean byUnits = DepreciationCalculator.byUnits(method);
        if (byUnits && (asset.getTotalUnits() == null || asset.getTotalUnits().signum() <= 0)) {
            return Plan.skip(method, "Units of production needs the asset's total estimated units (totalUnits)");
        }
        Map<String, BigDecimal> usage = byUnits ? usage(asset.getId(), start, through) : Map.of();
        BigDecimal factor = category == null ? null : category.getDecliningFactor();
        int scale = book.scale();
        State s = new State(b.bookValue(), residual(asset), lifeMonths(asset, category), b.months(),
                asset.getTotalUnits(), b.units());
        List<Step> steps = new ArrayList<>();
        BigDecimal accumulated = b.depreciation();
        String skipped = null;
        for (YearMonth m = start; !m.isAfter(through); m = m.plusMonths(1)) {
            if (DepreciationCalculator.exhausted(method, s)) {
                break;
            }
            BigDecimal units = byUnits ? usage.get(m.toString()) : null;
            BigDecimal amount = byUnits && units == null ? null
                    : DepreciationCalculator.monthly(method, s, factor, units, scale);
            if (amount == null) {
                skipped = "No usage recorded for " + m;
                break;
            }
            s = s.after(amount, units);
            accumulated = accumulated.add(amount);
            steps.add(new Step(m, amount, units, accumulated, s.bookValue(), !m.atEndOfMonth().isAfter(today)));
        }
        return new Plan(method, steps, skipped);
    }

    private Map<String, BigDecimal> usage(String assetId, YearMonth from, YearMonth through) {
        Map<String, BigDecimal> out = new LinkedHashMap<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT period, units FROM \"AssetUsage\" WHERE"
                + " \"organizationId\" = ? AND \"assetId\" = ? AND period >= ? AND period <= ?")
                .params(TenantContext.organizationId(), assetId, from.toString(), through.toString()))) {
            out.put((String) r.get("period"), SqlRows.dec(r, "units"));
        }
        return out;
    }

    // ------------------------------------------------------------------ writes

    /** Unposted entries of an asset by period. */
    private Map<String, AssetDepreciation> drafts(String assetId) {
        Map<String, AssetDepreciation> out = new LinkedHashMap<>();
        em.createQuery("select d from AssetDepreciation d where d.assetId = :id and d.isPosted = false",
                AssetDepreciation.class).setParameter("id", assetId).getResultList()
                .forEach(d -> out.put(d.getPeriod(), d));
        return out;
    }

    private void fill(AssetDepreciation row, Asset asset, AssetCategory category, String method, Step step,
            BigDecimal gross) {
        row.setMethod(DbEnum.fromValue(DepreciationMethod.class, method));
        row.setAssetCost(gross);
        row.setSalvageValue(residual(asset));
        row.setUsefulLife(lifeMonths(asset, category));
        row.setDepreciationAmount(step.amount());
        row.setAccumulatedDepr(step.accumulated());
        row.setBookValue(step.bookValue());
    }

    /**
     * Write a plan for a locked asset: the months that ended are posted when {@code post} (in order, stopping at the
     * first one that has not ended), the others are drafts; with {@code prune}, drafts outside the plan are removed.
     */
    private List<AssetDepreciation> apply(Asset asset, Plan plan, boolean post, boolean prune) {
        AssetCategory category = category(asset);
        Accounts acc = book.accounts(category);
        BigDecimal gross = book.balances(asset.getId()).gross();
        Map<String, AssetDepreciation> drafts = drafts(asset.getId());
        List<AssetDepreciation> out = new ArrayList<>();
        boolean posting = post;
        for (Step step : plan.steps()) {
            String period = step.month().toString();
            AssetDepreciation row = drafts.remove(period);
            if (row == null) {
                row = new AssetDepreciation();
                row.setId(UUID.randomUUID().toString());
                row.setOrganizationId(TenantContext.organizationId());
                row.setAssetId(asset.getId());
                row.setPeriod(period);
                row.setIsPosted(false);
                row.setCreatedBy(TenantContext.userId());
                fill(row, asset, category, plan.method(), step, gross);
                em.persist(row);
            } else {
                fill(row, asset, category, plan.method(), step, gross);
            }
            em.flush();
            posting = posting && step.postable();
            if (posting) {
                postMonth(asset, acc, row, step);
            }
            out.add(row);
        }
        if (prune) {
            drafts.values().forEach(em::remove);
        }
        em.flush();
        book.sync(asset);
        out.forEach(em::refresh);
        return out;
    }

    /** Post one month: its journal entry (none for a zero charge), its ledger row, and the entry stamped posted. */
    private void postMonth(Asset asset, Accounts acc, AssetDepreciation row, Step step) {
        Instant at = posting.openDateOrToday(book.at(step.month().atEndOfMonth()));
        String jeId = null;
        if (step.amount().signum() > 0) {
            String value = JsNumbers.dec(step.amount());
            Map<String, Object> dims = Map.of("assetId", asset.getId());
            Map<String, Object> je = posting.post(new PostingRequest("GEN", at, "Depreciation " + row.getPeriod()
                    + " · " + asset.getAssetCode(), null, null, "asset_depreciation", row.getId(), null,
                    "asset_depreciation:" + row.getId(), asset.getBranchId(), null, null, List.of(
                            new Line(acc.expense(), value, null, null, "Depreciation expense", asset.getBranchId(),
                                    null, dims),
                            new Line(acc.accumulated(), null, value, null, "Accumulated depreciation",
                                    asset.getBranchId(), null, dims))));
            jeId = (String) je.get("id");
        }
        book.write(asset.getId(), Movement.of("depreciation", book.dateOf(at), "asset_depreciation", row.getId(), jeId)
                .period(row.getPeriod()).depreciation(step.amount(), acc.accumulated()).life(1, step.units()));
        row.setIsPosted(true);
        row.setJournalEntryId(jeId);
        row.setPostedAt(Instant.now());
        em.flush();
    }

    // ------------------------------------------------------------------ runs

    /** What a run did: the entries written (posted and drafts) and the assets it skipped, with the reason. */
    public record RunResult(String period, boolean posted, List<Map<String, Object>> entries,
            List<Map<String, Object>> skipped, BigDecimal postedAmount, BigDecimal draftAmount) {

        public Map<String, Object> json() {
            return Obj.of("period", period, "postEntries", posted, "entries", entries, "skipped", skipped,
                    "postedAmount", JsNumbers.dec(postedAmount), "draftAmount", JsNumbers.dec(draftAmount));
        }
    }

    /** The month of a run: {@code YYYY-MM}, not after the current month. */
    YearMonth month(String period, LocalDate today) {
        if (period == null || !MONTH.matcher(period).matches()) {
            throw ApiException.badRequest("period must be a YYYY-MM month");
        }
        YearMonth m = YearMonth.parse(period);
        if (m.isAfter(YearMonth.from(today))) {
            throw ApiException.badRequest("Depreciation cannot run for a future month (" + period + ")");
        }
        return m;
    }

    /** The assets a run covers: one asset (404 when missing), else every capitalised asset not disposed. */
    private List<String> candidates(String assetId) {
        if (assetId != null) {
            return List.of(assets.require(assetId).getId());
        }
        return em.createQuery("select a.id from Asset a where a.capitalised = true and a.status <> :disposed"
                + " order by a.assetCode", String.class).setParameter("disposed", AssetStatus.DISPOSED).getResultList();
    }

    /** {@code POST /fixed-assets/depreciation/preview}: what a run would charge, month by month, writing nothing. */
    @Transactional(readOnly = true)
    public Map<String, Object> preview(String period, String assetId) {
        LocalDate today = book.today();
        YearMonth through = month(period, today);
        List<Map<String, Object>> out = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        BigDecimal postable = BigDecimal.ZERO;
        for (String id : candidates(assetId)) {
            Asset a = assets.require(id);
            Plan p = plan(a, through, today);
            if (p.skipped() != null) {
                skipped.add(Obj.of("assetId", id, "assetCode", a.getAssetCode(), "name", a.getName(), "reason",
                        p.skipped()));
            }
            if (p.steps().isEmpty()) {
                continue;
            }
            List<Map<String, Object>> months = new ArrayList<>();
            for (Step s : p.steps()) {
                months.add(Obj.of("period", s.month().toString(), "amount", JsNumbers.dec(s.amount()), "units",
                        s.units() == null ? null : JsNumbers.dec(s.units()), "accumulatedDepr",
                        JsNumbers.dec(s.accumulated()), "bookValue", JsNumbers.dec(s.bookValue()), "postable",
                        s.postable()));
            }
            total = total.add(p.total(false));
            postable = postable.add(p.total(true));
            out.add(Obj.of("assetId", id, "assetCode", a.getAssetCode(), "name", a.getName(), "method", p.method(),
                    "amount", JsNumbers.dec(p.total(false)), "postableAmount", JsNumbers.dec(p.total(true)),
                    "months", months));
        }
        long registerOnly = assetId != null ? 0 : em.createQuery("select count(a) from Asset a where"
                + " a.capitalised = false and a.status <> :disposed", Long.class)
                .setParameter("disposed", AssetStatus.DISPOSED).getSingleResult();
        return Obj.of("period", through.toString(), "assets", out, "skipped", skipped, "amount", JsNumbers.dec(total),
                "postableAmount", JsNumbers.dec(postable), "registerOnlyAssets", registerOnly);
    }

    /**
     * {@code POST /fixed-assets/:assetId/depreciation/run} (Nest route; {@code :assetId} is ignored, the body names
     * the asset): the entries written.
     */
    public List<Map<String, Object>> run(String period, Boolean postEntries, String assetId) {
        return execute(period, Boolean.TRUE.equals(postEntries), assetId).entries();
    }

    /** {@code POST /fixed-assets/depreciation/run}: the entries written, the assets skipped and the totals. */
    public RunResult runAll(String period, Boolean postEntries, String assetId) {
        return execute(period, Boolean.TRUE.equals(postEntries), assetId);
    }

    private RunResult execute(String period, boolean post, String assetId) {
        String org = TenantContext.organizationId();
        LocalDate today = tx.execute(s -> book.today());
        YearMonth through = month(period, today);
        List<String> ids = tx.execute(s -> candidates(assetId));
        if (post) {
            // ADR-S103: a run that posts needs the depreciation_run approval (one request per month and scope, for
            // the amount it posts), not only a single post.
            BigDecimal amount = tx.execute(s -> {
                BigDecimal sum = BigDecimal.ZERO;
                for (String id : ids) {
                    sum = sum.add(plan(assets.require(id), through, today).total(true));
                }
                return sum;
            });
            if (amount.signum() > 0) {
                Map<String, Object> gate = assets.gate("depreciation_run", "run:" + through + ":"
                        + (assetId == null ? "all" : assetId), Obj.of("amount", JsNumbers.js(amount), "period",
                                through.toString(), "assets", ids.size()));
                if (AssetService.needsApproval(gate)) {
                    throw ApiException.badRequest("Approval required before posting depreciation. Pending approval"
                            + " request " + gate.get("requestId") + ".");
                }
            }
        }
        List<Map<String, Object>> entries = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();
        BigDecimal posted = BigDecimal.ZERO;
        BigDecimal drafted = BigDecimal.ZERO;
        for (String id : ids) {
            List<AssetDepreciation> written;
            String reason;
            try {
                Object[] r = tx.execute(s -> {
                    Asset asset = book.lock(id);
                    Plan p = plan(asset, through, today);
                    return new Object[] {apply(asset, p, post, true), p.skipped()};
                });
                @SuppressWarnings("unchecked")
                List<AssetDepreciation> w = (List<AssetDepreciation>) r[0];
                written = w;
                reason = (String) r[1];
            } catch (RuntimeException e) {
                log.warn("[depreciation] asset {} not depreciated for {}: {}", id, through, e.getMessage());
                skipped.add(Obj.of("assetId", id, "reason", post ? "GL posting failed; the asset was not depreciated: "
                        + e.getMessage() : "Depreciation failed: " + e.getMessage()));
                continue;
            }
            if (reason != null) {
                log.info("[depreciation] asset {} stopped for {}: {}", id, through, reason);
                skipped.add(Obj.of("assetId", id, "reason", reason));
            }
            for (AssetDepreciation d : written) {
                entries.add(EntityJson.of(d));
                if (Boolean.TRUE.equals(d.getIsPosted())) {
                    posted = posted.add(d.getDepreciationAmount());
                } else {
                    drafted = drafted.add(d.getDepreciationAmount());
                }
            }
        }
        events.publish("fixed_asset.depreciation_run", Obj.of("organizationId", org, "period", through.toString(),
                "entriesCount", entries.size(), "skipped", skipped));
        return new RunResult(through.toString(), post, entries, skipped, posted, drafted);
    }

    /**
     * Post every month due through {@code through} for a locked asset, without the approval gate: disposal and
     * revaluation (each behind its own approval) first bring the depreciation up to their date. Refused when a month
     * cannot be computed (units of production without usage).
     */
    void catchUp(Asset asset, YearMonth through, String purpose) {
        Plan p = plan(asset, through, book.today());
        if (p.skipped() != null) {
            throw ApiException.badRequest(p.skipped() + ": depreciation through " + through + " must be posted before "
                    + purpose);
        }
        if (p.steps().stream().anyMatch(s -> !s.postable())) {
            throw ApiException.badRequest("Depreciation through " + through + " cannot be posted yet");
        }
        // Drafts after the date are stale once the movement is recorded: they go.
        apply(asset, p, true, true);
    }

    /**
     * 400 unless the depreciation due through {@code through} is posted and none is posted after it: a movement
     * measured at a date (an impairment) needs the carrying amount of that date, and must not post depreciation itself
     * (a run needs its own permission and approval).
     */
    void requireUpToDate(Asset asset, YearMonth through, String what) {
        Balances b = book.balances(asset.getId());
        if (b.coveredThrough() != null && b.coveredThrough().isAfter(through)) {
            throw ApiException.badRequest("Depreciation is already posted through " + b.coveredThrough() + ", after the"
                    + " date of " + what + ". Reverse those months first.");
        }
        Plan p = plan(asset, through, book.today());
        if (!p.steps().isEmpty() || p.skipped() != null) {
            YearMonth first = p.steps().isEmpty() ? null : p.steps().getFirst().month();
            throw ApiException.badRequest("Depreciation is due" + (first == null ? "" : " from " + first) + " through "
                    + through + (p.skipped() != null ? " (" + p.skipped() + ")" : "") + ": post it before " + what);
        }
    }

    /**
     * The carrying amount the asset would have without any impairment (IAS 36.117): its live ledger rows replayed in
     * order with every impairment and impairment reversal left out, each posted month recharged from the book value it
     * would then have had. A revaluation measures the asset at fair value either way, so the replay takes its result.
     */
    BigDecimal withoutImpairment(Asset asset) {
        AssetCategory c = category(asset);
        String method = method(c);
        BigDecimal factor = c == null ? null : c.getDecliningFactor();
        int life = lifeMonths(asset, c);
        int scale = book.scale();
        boolean byUnits = DepreciationCalculator.byUnits(method);
        BigDecimal gross = BigDecimal.ZERO;
        BigDecimal dep = BigDecimal.ZERO;
        BigDecimal units = BigDecimal.ZERO;
        int months = 0;
        BigDecimal actualGross = BigDecimal.ZERO;
        BigDecimal actualDep = BigDecimal.ZERO;
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT kind, gross, depreciation, months, units FROM"
                + " \"AssetBookEntry\" WHERE \"organizationId\" = ? AND \"assetId\" = ? AND \"reversedAt\" IS NULL AND"
                + " kind <> 'reversal' ORDER BY \"entryDate\", \"createdAt\", seq")
                .params(TenantContext.organizationId(), asset.getId()))) {
            String kind = (String) r.get("kind");
            BigDecimal g = SqlRows.dec(r, "gross");
            BigDecimal d = SqlRows.dec(r, "depreciation");
            BigDecimal u = SqlRows.dec(r, "units");
            int m = ((Number) r.get("months")).intValue();
            actualGross = actualGross.add(g);
            actualDep = actualDep.add(d);
            switch (kind) {
                case "impairment", "impairment_reversal" -> {
                    // left out
                }
                case "depreciation" -> {
                    State st = new State(gross.subtract(dep), residual(asset), life, months, asset.getTotalUnits(),
                            units);
                    BigDecimal amount = DepreciationCalculator.monthly(method, st, factor, byUnits ? u : null, scale);
                    dep = dep.add(amount == null ? d : amount);
                    months += m;
                    units = units.add(u);
                }
                case "revaluation" -> {
                    gross = actualGross;
                    dep = actualDep;
                }
                default -> {
                    gross = gross.add(g);
                    dep = dep.add(d);
                    months += m;
                    units = units.add(u);
                }
            }
        }
        return gross.subtract(dep);
    }

    // ------------------------------------------------------------------ single entries

    private AssetDepreciation requireEntry(String id) {
        List<AssetDepreciation> rows = em.createQuery("select d from AssetDepreciation d where d.id = :id",
                AssetDepreciation.class).setParameter("id", id).getResultList();
        if (rows.isEmpty()) {
            throw ApiException.notFound("Depreciation entry " + id + " not found");
        }
        return rows.getFirst();
    }

    /**
     * Post one draft behind the {@code depreciation_run} approval gate (400 while pending). Months post in order:
     * the entry must be the asset's next due month and that month must have ended; its amount is recomputed from the
     * ledger. Posting a posted entry is a no-op.
     */
    @Transactional
    public Map<String, Object> postEntry(String id) {
        AssetDepreciation dep = requireEntry(id);
        if (Boolean.TRUE.equals(dep.getIsPosted())) {
            return EntityJson.of(dep);
        }
        Asset asset = book.lock(dep.getAssetId());
        em.refresh(dep);
        if (Boolean.TRUE.equals(dep.getIsPosted())) {
            return EntityJson.of(dep);
        }
        if (!Boolean.TRUE.equals(asset.getCapitalised())) {
            throw ApiException.badRequest(NOT_CAPITALISED);
        }
        if (asset.getStatus() == AssetStatus.DISPOSED) {
            throw ApiException.badRequest("Asset " + asset.getAssetCode() + " is disposed");
        }
        if (dep.getPeriod() == null || !MONTH.matcher(dep.getPeriod()).matches()) {
            throw ApiException.badRequest("Depreciation entry " + id + " has no valid month (" + dep.getPeriod()
                    + "); run the month again");
        }
        YearMonth m = YearMonth.parse(dep.getPeriod());
        LocalDate today = book.today();
        Plan p = plan(asset, m, today);
        if (p.steps().isEmpty()) {
            throw ApiException.badRequest(p.skipped() != null ? p.skipped()
                    : "Nothing is due for " + m + ": the month is already depreciated or the asset is fully"
                            + " depreciated");
        }
        Step first = p.steps().getFirst();
        if (!first.month().equals(m)) {
            throw ApiException.badRequest("Post " + first.month() + " first: depreciation is posted month by month");
        }
        if (!first.postable()) {
            throw ApiException.badRequest(m + " has not ended yet: a month is depreciated after its last day");
        }
        Map<String, Object> gate = assets.gate("depreciation_run", dep.getId(), Obj.of(
                "amount", JsNumbers.js(first.amount()), "period", dep.getPeriod()));
        if (AssetService.needsApproval(gate)) {
            throw ApiException.badRequest("Approval required before posting depreciation. Pending approval request "
                    + gate.get("requestId") + ".");
        }
        apply(asset, new Plan(p.method(), List.of(first), null), true, false);
        em.refresh(dep);
        return EntityJson.of(dep);
    }

    /**
     * {@code POST /fixed-assets/:assetId/depreciation/:id/reverse}: reverse a posted month while it is the asset's
     * latest movement (journal reversal + reversing ledger row); the entry becomes a draft again and later drafts go.
     */
    @Transactional
    public Map<String, Object> reverse(String assetId, String id) {
        Asset asset = book.lock(assetId);
        AssetDepreciation dep = requireEntry(id);
        if (!assetId.equals(dep.getAssetId())) {
            throw ApiException.notFound("Depreciation entry " + id + " not found");
        }
        if (!Boolean.TRUE.equals(dep.getIsPosted())) {
            throw ApiException.badRequest("Depreciation entry " + id + " is not posted");
        }
        List<Map<String, Object>> rows = book.live(assetId, "asset_depreciation", id);
        if (rows.isEmpty()) {
            throw ApiException.badRequest("Depreciation for " + dep.getPeriod() + " has no ledger entry to reverse");
        }
        Map<String, Object> row = rows.getLast();
        Map<String, Object> latest = book.latest(assetId);
        if (latest == null || !row.get("id").equals(latest.get("id"))) {
            throw ApiException.badRequest("Depreciation for " + dep.getPeriod() + " cannot be reversed: a later "
                    + String.valueOf(latest == null ? "movement" : latest.get("kind")).replace('_', ' ')
                    + " of this asset depends on it. Reverse that first.");
        }
        Map<String, Object> before = EntityJson.of(dep);
        String reversalJe = null;
        LocalDate date = book.today();
        if (dep.getJournalEntryId() != null) {
            Map<String, Object> rev = posting.reverse(dep.getJournalEntryId(), null, "Reversal of depreciation "
                    + dep.getPeriod() + " · " + asset.getAssetCode());
            reversalJe = (String) rev.get("id");
            date = book.entryDate(reversalJe);
        }
        book.reverse((String) row.get("id"), date, reversalJe, "Depreciation " + dep.getPeriod() + " reversed");
        dep.setIsPosted(false);
        dep.setJournalEntryId(null);
        dep.setPostedAt(null);
        em.flush();
        em.createQuery("delete from AssetDepreciation d where d.assetId = :id and d.isPosted = false"
                + " and d.period > :p").setParameter("id", assetId).setParameter("p", dep.getPeriod()).executeUpdate();
        book.sync(asset);
        audit.recordInTx(AuditInput.of("AssetDepreciation", id, "cancel", before, Obj.of("reversalEntryId",
                reversalJe, "period", dep.getPeriod())));
        em.refresh(dep);
        return EntityJson.of(dep);
    }

    // ------------------------------------------------------------------ usage (units of production)

    /** R14: the usage recorded for an asset, newest month first. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> usage(String assetId) {
        assets.require(assetId);
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT id, \"assetId\", period, units, notes,"
                + " \"createdBy\", \"createdAt\", \"updatedAt\" FROM \"AssetUsage\" WHERE \"organizationId\" = ? AND"
                + " \"assetId\" = ? ORDER BY period DESC").params(TenantContext.organizationId(), assetId));
        rows.forEach(r -> r.put("units", JsNumbers.dec(SqlRows.dec(r, "units"))));
        return rows;
    }

    /**
     * R14: record (or correct) the units an asset used in {@code period} ({@code YYYY-MM}) for units-of-production
     * depreciation. Refused once that month is posted: the posted charge was computed from it (a draft is recomputed).
     */
    @Transactional
    public Map<String, Object> recordUsage(String assetId, String period, BigDecimal units, String notes) {
        assets.require(assetId);
        if (units == null || units.signum() < 0) {
            throw ApiException.badRequest("units must not be less than 0");
        }
        if (YearMonth.parse(period).isAfter(YearMonth.from(book.today()))) {
            throw ApiException.badRequest("Usage cannot be recorded for a future month (" + period + ")");
        }
        long done = jdbc.sql("SELECT count(*) FROM \"AssetBookEntry\" WHERE \"organizationId\" = ? AND \"assetId\" = ?"
                + " AND kind = 'depreciation' AND \"reversedAt\" IS NULL AND left(period, 7) = ?")
                .params(TenantContext.organizationId(), assetId, period).query(Long.class).single();
        if (done > 0) {
            throw ApiException.badRequest("Depreciation for " + period + " is already recorded; its usage can no"
                    + " longer change");
        }
        jdbc.sql("INSERT INTO \"AssetUsage\" (id, \"organizationId\", \"assetId\", period, units, notes, \"createdBy\")"
                + " VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (\"organizationId\", \"assetId\", period) DO UPDATE SET"
                + " units = EXCLUDED.units, notes = EXCLUDED.notes, \"updatedAt\" = CURRENT_TIMESTAMP")
                .params(UUID.randomUUID().toString(), TenantContext.organizationId(), assetId, period, units, notes,
                        TenantContext.userId()).update();
        return usage(assetId).stream().filter(r -> period.equals(r.get("period"))).findFirst().orElseThrow();
    }

    // ------------------------------------------------------------------ the asset's depreciation state

    /** For the asset detail ({@code book}): the ledger balances and where depreciation stands. */
    Map<String, Object> state(Asset asset) {
        Balances b = book.balances(asset.getId());
        Map<String, Object> out = AssetBookService.json(b);
        AssetCategory c = category(asset);
        out.put("capitalised", Boolean.TRUE.equals(asset.getCapitalised()));
        out.put("method", method(c));
        out.put("usefulLifeMonths", lifeMonths(asset, c));
        out.put("remainingLifeMonths", Math.max(0, lifeMonths(asset, c) - b.months()));
        YearMonth next = Boolean.TRUE.equals(asset.getCapitalised()) && asset.getStatus() != AssetStatus.DISPOSED
                ? firstDue(asset, b) : null;
        out.put("nextDueMonth", next == null ? null : next.toString());
        out.put("inServiceDate", asset.getInServiceDate() == null ? null : asset.getInServiceDate().toString());
        return out;
    }
}
