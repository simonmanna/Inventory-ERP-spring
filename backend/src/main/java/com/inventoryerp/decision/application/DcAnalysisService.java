package com.inventoryerp.decision.application;

import com.inventoryerp.decision.application.BusinessState.Pnl;
import com.inventoryerp.decision.application.ScenarioModel.Assumptions;
import com.inventoryerp.decision.application.ScenarioModel.Driver;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.DoubleUnaryOperator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * DC-6 analysis on the business scenario engine (ADR-S107, DC-GS, DC-SEN, DC-MC, DC-OPT): goal seek, sensitivity and
 * capital allocation answer at once; Monte Carlo runs as a background job. Every lever is a scenario driver applied
 * from the first projected month, on today's baseline; nothing is stored except the Monte Carlo job and the audit.
 */
@Service
public class DcAnalysisService {

    public static final String KIND = "montecarlo";
    public static final List<String> METRICS = List.of("net_profit", "gross_profit", "net_revenue");
    public static final List<String> LEVERS = List.of("volume_pct", "price_pct", "deductions_pts", "unit_cost_pct",
            "fixed_cost_pct");
    /** DC-GS-1 default ranges, in the driver's unit. */
    public static final Map<String, double[]> DEFAULT_RANGES = Map.of("volume_pct", new double[] {-50, 100},
            "price_pct", new double[] {-30, 50}, "deductions_pts", new double[] {-10, 10}, "unit_cost_pct",
            new double[] {-50, 50}, "fixed_cost_pct", new double[] {-50, 50});
    /** DC-SEN-1 default swing, in the driver's unit. */
    public static final Map<String, Double> DEFAULT_DELTA = Map.of("volume_pct", 10.0, "price_pct", 10.0,
            "deductions_pts", 2.0, "unit_cost_pct", 10.0, "fixed_cost_pct", 10.0);

    public record LeverInput(String type, Double min, Double max, Double delta, Double elasticity) {}

    public record LeverSolution(String type, double min, double max, String status, double value, double metric,
            List<Double> roots, String binding) {}

    public record Path(String key, List<String> levers, String status, double share, Map<String, Double> values,
            double metric, String binding) {}

    public record GoalSeekResult(String metric, double target, double baseline, int horizonMonths, LocalDate asOf,
            List<LeverSolution> levers, List<Path> paths, String engineVersion) {}

    public record TornadoRow(String type, double delta, double low, double high, double swing) {}

    public record Sensitivity(String metric, double baseline, int horizonMonths, LocalDate asOf,
            List<TornadoRow> rows) {}

    public record Variable(String key, String dist, Double min, Double mode, Double max, Double mean, Double sd,
            double[] values, double[] probs, Double elasticity) {}

    public record AllocationOption(String key, String label, List<double[]> curve, Double min, Double max,
            Double downside) {}

    public record Allocation(CapitalSplitEngine.Result result, double capital, double available, Map<String, String> labels,
            String engineVersion) {}

    private final DcDb db;
    private final DcJobs jobs;
    private final BaselineService baselines;
    private final DcSettingsService settings;
    private final DcAudit audit;
    private final TransactionTemplate tx;
    private final TransactionTemplate readTx;

    DcAnalysisService(DcDb db, DcJobs jobs, BaselineService baselines, DcSettingsService settings, DcAudit audit,
            PlatformTransactionManager tm) {
        this.db = db;
        this.jobs = jobs;
        this.baselines = baselines;
        this.settings = settings;
        this.audit = audit;
        this.tx = new TransactionTemplate(tm);
        this.readTx = new TransactionTemplate(tm);
        this.readTx.setReadOnly(true);
    }

    // ------------------------------------------------------------------------------------------------ model

    /** The model: one scenario run on {@code s} with the given lever values; metric over the horizon. */
    static final class Model {
        final BusinessState s;
        final int horizon;
        final String metric;
        final Map<String, Double> elasticity;

        Model(BusinessState s, int horizon, String metric, Map<String, Double> elasticity) {
            this.s = s;
            this.horizon = horizon;
            this.metric = metric;
            this.elasticity = elasticity;
        }

        ScenarioEngine.Result run(Map<String, Double> levers) {
            List<Driver> drivers = new ArrayList<>();
            Map<String, Double> v = new LinkedHashMap<>(levers);
            Double inflation = v.remove("inflation_pct");
            if (inflation != null) {
                // DC-MC-4 structural link: inflation raises unit costs and fixed costs (salaries, rent) alike
                v.merge("unit_cost_pct", inflation, Double::sum);
                v.merge("fixed_cost_pct", inflation, Double::sum);
            }
            for (Map.Entry<String, Double> e : v.entrySet()) {
                double x = clamp(e.getKey(), e.getValue());
                if (x == 0) {
                    continue;
                }
                Double el = e.getKey().equals("price_pct") ? elasticity.get("price_pct") : null;
                drivers.add(new Driver(e.getKey(), BigDecimal.valueOf(x).setScale(6, RoundingMode.HALF_UP), 1, 0,
                        null, null, el == null ? null : BigDecimal.valueOf(el)));
            }
            return ScenarioEngine.run(s, new Assumptions(horizon, "average", null, drivers));
        }

        double metric(Map<String, Double> levers) {
            return pick(run(levers).totals().scenario(), metric);
        }

        static double clamp(String type, double x) {
            return type.equals("deductions_pts") ? Math.max(-100, Math.min(100, x))
                    : Math.max(-99.9, Math.min(1000, x));
        }
    }

    static double pick(Pnl p, String metric) {
        return switch (metric) {
            case "gross_profit" -> p.grossProfit().doubleValue();
            case "net_revenue" -> p.netRevenue().doubleValue();
            default -> p.netProfit().doubleValue();
        };
    }

    private BusinessState state() {
        return baselines.build(null, settings.get().historyMonths(), List.of());
    }

    private static int horizon(Integer h) {
        int v = h == null ? 12 : h;
        if (v < 1 || v > ScenarioModel.MAX_HORIZON) {
            throw ApiException.badRequest("horizonMonths must be between 1 and " + ScenarioModel.MAX_HORIZON);
        }
        return v;
    }

    private static String metric(String m) {
        String v = m == null ? "net_profit" : m;
        if (!METRICS.contains(v)) {
            throw ApiException.badRequest("metric must be one of net_profit, gross_profit, net_revenue");
        }
        return v;
    }

    private static List<LeverInput> levers(List<LeverInput> in) {
        if (in == null || in.isEmpty()) {
            throw ApiException.badRequest("Choose at least one lever");
        }
        List<String> seen = new ArrayList<>();
        for (LeverInput l : in) {
            if (l.type() == null || !LEVERS.contains(l.type())) {
                throw ApiException.badRequest("lever type must be one of " + String.join(", ", LEVERS));
            }
            if (seen.contains(l.type())) {
                throw ApiException.badRequest("Each lever may appear once");
            }
            seen.add(l.type());
            double[] r = range(l);
            double floor = l.type().equals("deductions_pts") ? -100 : -99.9;
            double ceil = l.type().equals("deductions_pts") ? 100 : 1000;
            if (!(r[1] > r[0]) || r[0] < floor || r[1] > ceil) {
                throw ApiException.badRequest(l.type() + ": the range must rise and stay within " + floor + " and "
                        + ceil);
            }
        }
        return in;
    }

    private static double[] range(LeverInput l) {
        double[] d = DEFAULT_RANGES.get(l.type());
        return new double[] {l.min() == null ? d[0] : l.min(), l.max() == null ? d[1] : l.max()};
    }

    private static Map<String, Double> elasticity(List<LeverInput> levers) {
        Map<String, Double> m = new LinkedHashMap<>();
        for (LeverInput l : levers) {
            if (l.type().equals("price_pct") && l.elasticity() != null) {
                m.put("price_pct", l.elasticity());
            }
        }
        return m;
    }

    // ------------------------------------------------------------------------------------------------ goal seek

    /**
     * DC-GS-1..3: per lever the value that reaches {@code target} (or the closest), and three combined paths that move
     * levers together by the same share of their range towards the target: all levers, revenue levers (volume,
     * price, deductions), cost levers (unit and fixed costs).
     */
    @Transactional
    public GoalSeekResult goalSeek(String metricIn, BigDecimal target, Integer horizonMonths, List<LeverInput> in) {
        if (target == null) {
            throw ApiException.badRequest("target is required");
        }
        String metric = metric(metricIn);
        int h = horizon(horizonMonths);
        List<LeverInput> levers = levers(in);
        BusinessState s = state();
        Model model = new Model(s, h, metric, elasticity(levers));
        double base = model.metric(Map.of());
        double t = target.doubleValue();
        List<LeverSolution> out = new ArrayList<>();
        Map<String, Double> favourable = new LinkedHashMap<>();
        for (LeverInput l : levers) {
            double[] r = range(l);
            GoalSeekEngine.Solution sol = GoalSeekEngine.solve(x -> model.metric(Map.of(l.type(), x)), t, r[0], r[1],
                    1e-4);
            out.add(new LeverSolution(l.type(), r[0], r[1], sol.status(), round(sol.x(), 4), round(sol.value(), 2),
                    sol.roots().stream().map(x -> round(x, 4)).toList(), sol.binding()));
            double atLo = model.metric(Map.of(l.type(), r[0]));
            double atHi = model.metric(Map.of(l.type(), r[1]));
            boolean up = t >= base;
            favourable.put(l.type(), (up ? atHi >= atLo : atHi <= atLo) ? r[1] : r[0]);
        }
        List<Path> paths = new ArrayList<>();
        paths.add(path("all", favourable, List.copyOf(favourable.keySet()), model, t));
        List<String> revenue = favourable.keySet().stream().filter(k -> List.of("volume_pct", "price_pct",
                "deductions_pts").contains(k)).toList();
        List<String> cost = favourable.keySet().stream().filter(k -> List.of("unit_cost_pct", "fixed_cost_pct")
                .contains(k)).toList();
        if (!revenue.isEmpty() && revenue.size() < favourable.size()) {
            paths.add(path("revenue", favourable, revenue, model, t));
        }
        if (!cost.isEmpty() && cost.size() < favourable.size()) {
            paths.add(path("cost", favourable, cost, model, t));
        }
        audit.record("DcAnalysis", "goal_seek", "goal_seek", Map.of("metric", metric, "target", target, "levers",
                levers.size()));
        return new GoalSeekResult(metric, t, round(base, 2), h, s.asOf(), out, paths, GoalSeekEngine.VERSION);
    }

    private static Path path(String key, Map<String, Double> favourable, List<String> use, Model model, double t) {
        DoubleUnaryOperator f = share -> model.metric(values(favourable, use, share));
        GoalSeekEngine.Solution sol = GoalSeekEngine.solve(f, t, 0, 1, 1e-6);
        Map<String, Double> v = values(favourable, use, sol.x());
        v.replaceAll((k, x) -> round(x, 4));
        return new Path(key, use, sol.status(), round(sol.x(), 6), v, round(sol.value(), 2), sol.binding());
    }

    private static Map<String, Double> values(Map<String, Double> favourable, List<String> use, double share) {
        Map<String, Double> v = new LinkedHashMap<>();
        for (String k : use) {
            v.put(k, favourable.get(k) * share);
        }
        return v;
    }

    // ------------------------------------------------------------------------------------------------ sensitivity

    /** DC-SEN-1: each lever moved by −delta and +delta alone; rows by swing, largest first. */
    @Transactional(readOnly = true)
    public Sensitivity sensitivity(String metricIn, Integer horizonMonths, List<LeverInput> in) {
        String metric = metric(metricIn);
        int h = horizon(horizonMonths);
        List<LeverInput> levers = levers(in);
        BusinessState s = state();
        Model model = new Model(s, h, metric, elasticity(levers));
        double base = model.metric(Map.of());
        List<TornadoRow> rows = new ArrayList<>();
        for (LeverInput l : levers) {
            double d = l.delta() == null ? DEFAULT_DELTA.get(l.type()) : l.delta();
            if (!(d > 0) || d > 100) {
                throw ApiException.badRequest("delta must be above 0 and at most 100");
            }
            double lo = model.metric(Map.of(l.type(), -d));
            double hi = model.metric(Map.of(l.type(), d));
            rows.add(new TornadoRow(l.type(), d, round(lo, 2), round(hi, 2), round(Math.abs(hi - lo), 2)));
        }
        rows.sort(Comparator.comparingDouble(TornadoRow::swing).reversed().thenComparing(TornadoRow::type));
        return new Sensitivity(metric, round(base, 2), h, s.asOf(), rows);
    }

    // ------------------------------------------------------------------------------------------------ monte carlo

    /** DC-MC-1: validates and queues a Monte Carlo run (one at a time per company). */
    @Transactional
    public DcJobs.Job requestMonteCarlo(String metricIn, Integer horizonMonths, Integer iterations, Long seed,
            List<Variable> variables, double[][] correlations) {
        String metric = metric(metricIn);
        int h = horizon(horizonMonths);
        int n = iterations == null ? 2000 : iterations;
        if (n < 100 || n > MonteCarloEngine.MAX_ITERATIONS) {
            throw ApiException.badRequest("iterations must be between 100 and " + MonteCarloEngine.MAX_ITERATIONS);
        }
        if (variables == null || variables.isEmpty() || variables.size() > 10) {
            throw ApiException.badRequest("Between 1 and 10 variables are needed");
        }
        List<String> keys = new ArrayList<>();
        for (Variable v : variables) {
            if (v.key() == null || !(LEVERS.contains(v.key()) || v.key().equals("inflation_pct"))) {
                throw ApiException.badRequest("variable key must be a lever or inflation_pct");
            }
            if (keys.contains(v.key())) {
                throw ApiException.badRequest("Each variable may appear once");
            }
            keys.add(v.key());
            try {
                MonteCarloEngine.validate(engine(v));
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest(e.getMessage());
            }
        }
        if (correlations != null) {
            if (correlations.length != variables.size()) {
                throw ApiException.badRequest("The correlation matrix must have one row per variable");
            }
            try {
                MonteCarloEngine.cholesky(correlations);
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest(e.getMessage());
            }
        }
        if (jobs.active(KIND)) {
            throw ApiException.conflict("A Monte Carlo run is already queued or running");
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("metric", metric);
        params.put("horizonMonths", h);
        params.put("iterations", n);
        params.put("seed", seed == null ? 1L : seed);
        params.put("variables", variables);
        params.put("correlations", correlations);
        String id = jobs.enqueue(KIND, params);
        audit.record("DcJob", id, "request_monte_carlo", Map.of("iterations", n, "variables", variables.size()));
        return jobs.get(id);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> execute(DcJobs.Claimed job) {
        Map<String, Object> p = DcHash.read(job.params(), Map.class);
        String metric = (String) p.get("metric");
        int h = ((Number) p.get("horizonMonths")).intValue();
        int n = ((Number) p.get("iterations")).intValue();
        long seed = ((Number) p.get("seed")).longValue();
        List<Variable> vars = List.of(DcHash.read(DcHash.canonical(p.get("variables")), Variable[].class));
        double[][] corr = p.get("correlations") == null ? null : DcHash.read(DcHash.canonical(p.get("correlations")),
                double[][].class);
        Map<String, Object> result = readTx.execute(st -> {
            BusinessState s = state();
            BigDecimal min = settings.get().minimumCash();
            Map<String, Double> el = new LinkedHashMap<>();
            vars.stream().filter(v -> v.key().equals("price_pct") && v.elasticity() != null).forEach(v -> el.put(
                    "price_pct", v.elasticity()));
            Model model = new Model(s, h, metric, el);
            double cash0 = s.cash().balance().doubleValue();
            List<MonteCarloEngine.Variable> ev = vars.stream().map(DcAnalysisService::engine).toList();
            MonteCarloEngine.Stats stats = MonteCarloEngine.run(ev, corr, n, seed, min.doubleValue(), x -> {
                Map<String, Double> levers = new LinkedHashMap<>();
                for (int i = 0; i < x.length; i++) {
                    levers.put(vars.get(i).key(), x[i]);
                }
                ScenarioEngine.Result r = model.run(levers);
                double cum = 0;
                double lowest = cash0;
                for (ScenarioEngine.MonthRow m : r.months()) {
                    cum += m.scenario().netProfit().doubleValue();
                    lowest = Math.min(lowest, cash0 + cum);
                }
                return new MonteCarloEngine.Outcome(pick(r.totals().scenario(), metric), lowest);
            });
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("metric", metric);
            out.put("horizonMonths", h);
            out.put("asOf", s.asOf().toString());
            out.put("baseline", round(model.metric(Map.of()), 2));
            out.put("startingCash", round(cash0, 2));
            out.put("minimumCash", min);
            out.put("iterations", stats.iterations());
            out.put("seed", seed);
            out.put("mean", round(stats.mean(), 2));
            out.put("p10", round(stats.p10(), 2));
            out.put("p50", round(stats.p50(), 2));
            out.put("p90", round(stats.p90(), 2));
            out.put("min", round(stats.min(), 2));
            out.put("max", round(stats.max(), 2));
            out.put("chanceOfLoss", round(stats.chanceOfLoss(), 4));
            out.put("chanceCashBelowMinimum", round(stats.chanceCashBelowMinimum(), 4));
            out.put("histogram", stats.histogram());
            out.put("histogramFrom", round(stats.histogramFrom(), 2));
            out.put("histogramStep", round(stats.histogramStep(), 2));
            out.put("engineVersion", MonteCarloEngine.VERSION);
            return out;
        });
        tx.executeWithoutResult(st -> {
            jobs.lock(job.id(), job.token());
            jobs.finish(job.id(), job.token(), result);
        });
        return result;
    }

    static MonteCarloEngine.Variable engine(Variable v) {
        return new MonteCarloEngine.Variable(v.key(), v.dist() == null ? "" : v.dist(), v.min(), v.mode(), v.max(),
                v.mean(), v.sd(), v.values(), v.probs());
    }

    // ------------------------------------------------------------------------------------------------ allocation

    /**
     * DC-OPT-1..4: splits {@code capital} over the options; with {@code useCash} the capital is capped at cash and bank
     * less the minimum cash (the cash floor).
     */
    @Transactional
    public Allocation allocate(BigDecimal capital, BigDecimal step, boolean useCash, BigDecimal p10Floor,
            List<AllocationOption> options) {
        if (capital == null || capital.signum() <= 0) {
            throw ApiException.badRequest("capital must be above 0");
        }
        if (options == null || options.isEmpty()) {
            throw ApiException.badRequest("Add at least one option");
        }
        double available = capital.doubleValue();
        if (useCash) {
            BusinessState s = state();
            double room = s.cash().balance().subtract(settings.get().minimumCash()).doubleValue();
            available = Math.max(0, Math.min(available, room));
            if (available <= 0) {
                throw ApiException.badRequest("Cash and bank are at or below the minimum cash: nothing to invest");
            }
        }
        double st = step == null ? Math.max(1, Math.ceil(available / 100)) : step.doubleValue();
        Map<String, String> labels = new LinkedHashMap<>();
        List<CapitalSplitEngine.Option> opts = new ArrayList<>();
        for (AllocationOption o : options) {
            if (o.key() == null || o.key().isBlank() || labels.containsKey(o.key())) {
                throw ApiException.badRequest("Each option needs its own key");
            }
            labels.put(o.key(), o.label() == null ? o.key() : o.label());
            opts.add(new CapitalSplitEngine.Option(o.key(), o.curve(), o.min() == null ? 0 : o.min(), o.max() == null
                    ? available : o.max(), o.downside() == null ? 0 : o.downside()));
        }
        CapitalSplitEngine.Result r;
        try {
            r = CapitalSplitEngine.allocate(opts, available, st, p10Floor == null ? null : p10Floor.doubleValue());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }
        audit.record("DcAnalysis", "allocation", "allocate", Map.of("options", options.size(), "capital", capital));
        return new Allocation(r, capital.doubleValue(), available, labels, CapitalSplitEngine.VERSION);
    }

    static double round(double v, int digits) {
        return BigDecimal.valueOf(v).setScale(digits, RoundingMode.HALF_UP).doubleValue();
    }
}
