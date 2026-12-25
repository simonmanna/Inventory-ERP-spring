package com.inventoryerp.decision.application;

import com.inventoryerp.decision.application.DcForecastSeries.Series;
import com.inventoryerp.decision.application.DcForecastSeries.Snapshot;
import com.inventoryerp.decision.application.ForecastEngine.Accuracy;
import com.inventoryerp.decision.application.ForecastEngine.Point;
import com.inventoryerp.decision.application.ForecastEngine.Result;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * DC-3 forecasts (ADR-S107, DC-FC-1..10): queues a forecast job, runs it (every series of {@link DcForecastSeries}
 * through {@link ForecastEngine}), stores runs, points and backtest accuracy, records actuals of ended months and
 * reports forecast against actual with drift (DC-FC-9, DC-FC-10). Reads only; writes only Decision Center tables.
 */
@Service
public class DcForecastService {

    public static final String KIND = "forecast";
    public static final int DEFAULT_HORIZON = 12;
    /** Months after a month has ended during which its actual is refreshed for late postings. */
    public static final int ACTUAL_REFRESH_MONTHS = 3;
    /** DC-FC-10: this many tracked months in a row outside the 80 % range is drift. */
    public static final int DRIFT_MONTHS = 3;

    private static final List<String> ORDER = List.of("revenue", "gross_profit", "net_profit", "cash", "expense:",
            "revenue:branch:", "revenue:category:", "demand:");

    /** A series' latest forecast, for the list. */
    public record Summary(String runId, String seriesKey, String label, String reliability, List<String> reasons,
            String method, String benchmark, LocalDate asOf, String firstMonth, int horizonMonths,
            List<String> historyMonths, List<BigDecimal> history, List<Point> points, List<Accuracy> accuracy,
            Instant createdAt) {}

    /** One forecast with its actuals so far. */
    public record Detail(Summary summary, Map<String, Object> result, List<Map<String, Object>> actuals,
            String engineVersion, String inputsHash, String resultHash) {}

    public record Verification(String id, boolean intact, boolean inputsIntact, String storedHash,
            String recomputedHash, String engineVersion, String currentEngineVersion) {}

    /** One month of a series tracked against the forecast made most recently before it. */
    public record Tracked(String month, String runId, int ahead, BigDecimal point, BigDecimal lo80, BigDecimal hi80,
            BigDecimal lo95, BigDecimal hi95, BigDecimal actual, boolean inside80, boolean inside95) {}

    public record Monitor(String seriesKey, String label, List<Tracked> months, BigDecimal mae, BigDecimal wape,
            BigDecimal coverage80, boolean drift) {}

    public record Overview(DcJobs.Job lastJob, List<Summary> series) {}

    private final DcDb db;
    private final DcJobs jobs;
    private final DcForecastSeries series;
    private final DcAudit audit;
    private final TransactionTemplate tx;

    DcForecastService(DcDb db, DcJobs jobs, DcForecastSeries series, DcAudit audit, PlatformTransactionManager tm) {
        this.db = db;
        this.jobs = jobs;
        this.series = series;
        this.audit = audit;
        this.tx = new TransactionTemplate(tm);
    }

    /** DC-JOB-1: queues a forecast of every series; one at a time per company. */
    @Transactional
    public DcJobs.Job request(Integer horizonMonths) {
        int h = horizonMonths == null ? DEFAULT_HORIZON : horizonMonths;
        if (h < 1 || h > 24) {
            throw ApiException.badRequest("horizonMonths must be between 1 and 24");
        }
        if (jobs.active(KIND)) {
            throw ApiException.conflict("A forecast run is already queued or running");
        }
        String id = jobs.enqueue(KIND, Map.of("horizonMonths", h));
        audit.record("DcJob", id, "request_forecast", Map.of("horizonMonths", h));
        return jobs.get(id);
    }

    /**
     * Runs a claimed forecast job in its company's tenant scope: reads and computes first, then writes everything in
     * one transaction that holds the job by its lease token (DC-JOB-4).
     */
    public Map<String, Object> execute(DcJobs.Claimed job) {
        Map<?, ?> params = DcHash.read(job.params(), Map.class);
        int h = params.get("horizonMonths") instanceof Number n ? n.intValue() : DEFAULT_HORIZON;
        Snapshot snap = series.build();
        List<Computed> computed = new ArrayList<>();
        for (Series s : snap.series()) {
            long t0 = System.nanoTime();
            ForecastEngine.Input in = new ForecastEngine.Input(s.key(), s.label(), s.months(), s.values(),
                    snap.grade(), h, s.nonNegative());
            Result r = ForecastEngine.run(in);
            computed.add(new Computed(in, r, (int) ((System.nanoTime() - t0) / 1_000_000)));
        }
        return tx.execute(status -> {
            jobs.lock(job.id(), job.token());
            Map<String, Integer> counts = new LinkedHashMap<>();
            counts.put("ok", 0);
            counts.put("low", 0);
            counts.put("withheld", 0);
            for (Computed c : computed) {
                store(job, snap.asOf(), c);
                counts.merge(c.result().reliability(), 1, Integer::sum);
            }
            int actuals = recordActuals(snap);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("series", computed.size());
            result.putAll(counts);
            result.put("actualsRecorded", actuals);
            result.put("grade", snap.grade());
            result.put("lastMonth", snap.lastMonth());
            jobs.finish(job.id(), job.token(), result);
            return result;
        });
    }

    private record Computed(ForecastEngine.Input input, Result result, int durationMs) {}

    private void store(DcJobs.Claimed job, LocalDate asOf, Computed c) {
        Result r = c.result();
        String inputs = DcHash.canonical(c.input());
        String result = DcHash.canonical(r);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("jobId", job.id());
        row.put("seriesKey", r.seriesKey());
        row.put("label", r.label());
        row.put("asOf", asOf);
        row.put("firstMonth", r.firstMonth() == null ? YearMonth.from(asOf).toString() : r.firstMonth());
        row.put("horizonMonths", r.horizonMonths());
        row.put("method", r.method());
        row.put("engineVersion", ForecastEngine.VERSION);
        row.put("reliability", r.reliability());
        row.put("reasons", DcDb.jsonb(DcHash.canonical(r.reasons())));
        row.put("inputs", DcDb.jsonb(inputs));
        row.put("inputsHash", DcHash.sha256(inputs));
        row.put("result", DcDb.jsonb(result));
        row.put("resultHash", DcHash.sha256(result));
        row.put("durationMs", c.durationMs());
        row.put("createdBy", job.createdBy());
        String runId = db.insert("DcForecastRun", row);
        String org = DcDb.org();
        if (!r.points().isEmpty()) {
            List<Object> ps = new ArrayList<>();
            for (Point p : r.points()) {
                Collections.addAll(ps, UUID.randomUUID().toString(), org, runId, r.seriesKey(), p.month(), p.ahead(),
                        p.point(), p.lo80(), p.hi80(), p.lo95(), p.hi95());
            }
            insertMany("DcForecastPoint", List.of("id", "organizationId", "runId", "seriesKey", "month", "ahead",
                    "point", "lo80", "hi80", "lo95", "hi95"), ps);
        }
        if (!r.accuracy().isEmpty()) {
            List<Object> as = new ArrayList<>();
            for (Accuracy a : r.accuracy()) {
                Collections.addAll(as, UUID.randomUUID().toString(), org, runId, a.method(), a.horizon(), a.n(),
                        a.mae(), a.wape(), a.mase(), a.coverage80(), a.coverage95(), a.chosen());
            }
            insertMany("DcForecastAccuracy", List.of("id", "organizationId", "runId", "method", "horizon", "n", "mae",
                    "wape", "mase", "coverage80", "coverage95", "chosen"), as);
        }
    }

    private void insertMany(String table, List<String> columns, List<Object> params) {
        int width = columns.size();
        int rows = params.size() / width;
        String one = "(" + String.join(", ", Collections.nCopies(width, "?")) + ")";
        String cols = String.join(", ", columns.stream().map(c -> '"' + c + '"').toList());
        db.update("INSERT INTO \"" + table + "\" (" + cols + ") VALUES " + String.join(", ", Collections.nCopies(rows,
                one)), params.toArray());
    }

    /**
     * DC-FC-9: the actual of every forecast month that has ended; refreshed while the month is one of the last
     * {@link #ACTUAL_REFRESH_MONTHS} ended ones, then left as it is.
     */
    int recordActuals(Snapshot snap) {
        if (snap.lastMonth() == null) {
            return 0;
        }
        String refreshFrom = YearMonth.parse(snap.lastMonth()).minusMonths(ACTUAL_REFRESH_MONTHS - 1L).toString();
        Map<String, Series> byKey = new LinkedHashMap<>();
        snap.series().forEach(s -> byKey.put(s.key(), s));
        int n = 0;
        for (Map<String, Object> p : db.rows("SELECT id, \"seriesKey\", month, actual FROM \"DcForecastPoint\" WHERE"
                + " \"organizationId\" = ? AND month <= ? AND (actual IS NULL OR month >= ?)", DcDb.org(),
                snap.lastMonth(), refreshFrom)) {
            Series s = byKey.get((String) p.get("seriesKey"));
            BigDecimal v = s == null ? null : DcForecastSeries.valueAt(s, (String) p.get("month"));
            if (v == null && s != null && ((String) p.get("month")).compareTo(s.months().getFirst()) < 0) {
                v = BigDecimal.ZERO;
            }
            if (v == null) {
                continue;
            }
            BigDecimal old = DcDb.dec(p.get("actual"));
            if (old == null || old.compareTo(v) != 0) {
                db.update("UPDATE \"DcForecastPoint\" SET actual = ?, \"actualRecordedAt\" = CURRENT_TIMESTAMP WHERE"
                        + " id = ?", v, p.get("id"));
                n++;
            }
        }
        return n;
    }

    /** The latest forecast of every series and the last forecast job. */
    @Transactional(readOnly = true)
    public Overview overview() {
        List<Summary> out = new ArrayList<>();
        for (Map<String, Object> r : db.rows("SELECT DISTINCT ON (\"seriesKey\") id, \"asOf\", \"createdAt\","
                + " result::text AS result FROM \"DcForecastRun\" WHERE \"organizationId\" = ? ORDER BY \"seriesKey\","
                + " \"createdAt\" DESC, id DESC", DcDb.org())) {
            out.add(summary(r, true));
        }
        out.sort(Comparator.comparingInt((Summary s) -> rank(s.seriesKey())).thenComparing(Summary::label)
                .thenComparing(Summary::seriesKey));
        return new Overview(jobs.latest(KIND), out);
    }

    /** One forecast with its actuals. */
    @Transactional(readOnly = true)
    @SuppressWarnings("unchecked")
    public Detail get(String id) {
        Map<String, Object> r = row(id);
        List<Map<String, Object>> actuals = db.rows("SELECT month, ahead, point, lo80, hi80, lo95, hi95, actual,"
                + " \"actualRecordedAt\" FROM \"DcForecastPoint\" WHERE \"runId\" = ? AND \"organizationId\" = ? AND"
                + " actual IS NOT NULL ORDER BY month", id, DcDb.org());
        return new Detail(summary(r, false), DcHash.read((String) r.get("result"), Map.class), actuals,
                (String) r.get("engineVersion"), (String) r.get("inputsHash"), (String) r.get("resultHash"));
    }

    /** DC-RULE-3: runs the engine again on the frozen inputs and compares the result's hash. */
    @Transactional(readOnly = true)
    public Verification verify(String id) {
        Map<String, Object> r = row(id);
        String inputs = (String) r.get("inputs");
        ForecastEngine.Input in = DcHash.read(inputs, ForecastEngine.Input.class);
        boolean inputsIntact = DcHash.sha256(DcHash.canonical(in)).equals(r.get("inputsHash"));
        String recomputed = DcHash.sha256(DcHash.canonical(ForecastEngine.run(in)));
        String stored = (String) r.get("resultHash");
        return new Verification(id, inputsIntact && recomputed.equals(stored), inputsIntact, stored, recomputed,
                (String) r.get("engineVersion"), ForecastEngine.VERSION);
    }

    /** DC-FC-9, DC-FC-10: forecast against actual per series, with live accuracy and drift. */
    @Transactional(readOnly = true)
    public List<Monitor> monitoring() {
        Map<String, List<Tracked>> by = new LinkedHashMap<>();
        Map<String, String> labels = new LinkedHashMap<>();
        for (Map<String, Object> p : db.rows("""
                SELECT DISTINCT ON (p."seriesKey", p.month) p."seriesKey", p.month, p."runId", p.ahead, p.point,
                       p.lo80, p.hi80, p.lo95, p.hi95, p.actual, r.label
                  FROM "DcForecastPoint" p JOIN "DcForecastRun" r ON r.id = p."runId"
                 WHERE p."organizationId" = ? AND p.actual IS NOT NULL
                 ORDER BY p."seriesKey", p.month, r."createdAt" DESC, r.id DESC""", DcDb.org())) {
            BigDecimal actual = DcDb.dec(p.get("actual"));
            BigDecimal lo80 = DcDb.dec(p.get("lo80"));
            BigDecimal hi80 = DcDb.dec(p.get("hi80"));
            BigDecimal lo95 = DcDb.dec(p.get("lo95"));
            BigDecimal hi95 = DcDb.dec(p.get("hi95"));
            String key = (String) p.get("seriesKey");
            labels.putIfAbsent(key, (String) p.get("label"));
            by.computeIfAbsent(key, k -> new ArrayList<>()).add(new Tracked((String) p.get("month"),
                    (String) p.get("runId"), ((Number) p.get("ahead")).intValue(), DcDb.dec(p.get("point")), lo80,
                    hi80, lo95, hi95, actual, inside(actual, lo80, hi80), inside(actual, lo95, hi95)));
        }
        List<Monitor> out = new ArrayList<>();
        by.forEach((key, months) -> {
            List<Tracked> last = months.size() > 12 ? months.subList(months.size() - 12, months.size()) : months;
            out.add(monitor(key, labels.get(key), last));
        });
        out.sort(Comparator.comparingInt((Monitor m) -> rank(m.seriesKey())).thenComparing(Monitor::label));
        return out;
    }

    static Monitor monitor(String key, String label, List<Tracked> months) {
        BigDecimal abs = BigDecimal.ZERO;
        BigDecimal act = BigDecimal.ZERO;
        int in80 = 0;
        for (Tracked t : months) {
            abs = abs.add(t.actual().subtract(t.point()).abs());
            act = act.add(t.actual().abs());
            in80 += t.inside80() ? 1 : 0;
        }
        int n = months.size();
        boolean drift = n >= DRIFT_MONTHS && months.subList(n - DRIFT_MONTHS, n).stream().noneMatch(Tracked::inside80);
        return new Monitor(key, label, List.copyOf(months), n == 0 ? null
                : abs.divide(BigDecimal.valueOf(n), 2, RoundingMode.HALF_UP), act.signum() == 0 ? null
                : abs.divide(act, 4, RoundingMode.HALF_UP), n == 0 ? null
                : BigDecimal.valueOf(in80).divide(BigDecimal.valueOf(n), 4, RoundingMode.HALF_UP), drift);
    }

    private static boolean inside(BigDecimal v, BigDecimal lo, BigDecimal hi) {
        return v.compareTo(lo) >= 0 && v.compareTo(hi) <= 0;
    }

    private Map<String, Object> row(String id) {
        Map<String, Object> r = db.row("SELECT id, \"asOf\", \"createdAt\", \"engineVersion\", \"inputsHash\","
                + " \"resultHash\", inputs::text AS inputs, result::text AS result FROM \"DcForecastRun\" WHERE id = ?"
                + " AND \"organizationId\" = ?", id, DcDb.org());
        if (r == null) {
            throw ApiException.notFound("Forecast not found");
        }
        return r;
    }

    @SuppressWarnings("unchecked")
    private static Summary summary(Map<String, Object> r, boolean brief) {
        Result res = DcHash.read((String) r.get("result"), Result.class);
        List<Accuracy> acc = res.accuracy().stream().filter(a -> a.chosen() && (!brief || a.horizon() <= 3)).toList();
        List<String> hm = res.historyMonths();
        List<BigDecimal> hv = res.history();
        if (brief && hm.size() > 24) {
            hm = hm.subList(hm.size() - 24, hm.size());
            hv = hv.subList(hv.size() - 24, hv.size());
        }
        Object asOf = r.get("asOf");
        LocalDate day = asOf instanceof java.sql.Date d ? d.toLocalDate() : LocalDate.parse(asOf.toString());
        Object c = r.get("createdAt");
        Instant created = c instanceof java.sql.Timestamp t ? t.toInstant()
                : c instanceof java.time.LocalDateTime l ? l.toInstant(java.time.ZoneOffset.UTC) : null;
        return new Summary((String) r.get("id"), res.seriesKey(), res.label(), res.reliability(), res.reasons(),
                res.method(), res.benchmark(), day, res.firstMonth(), res.horizonMonths(), hm, hv, res.points(), acc,
                created);
    }

    private static int rank(String key) {
        for (int i = 0; i < ORDER.size(); i++) {
            String o = ORDER.get(i);
            if (o.endsWith(":") ? key.startsWith(o) : key.equals(o)) {
                return i;
            }
        }
        return ORDER.size();
    }
}
