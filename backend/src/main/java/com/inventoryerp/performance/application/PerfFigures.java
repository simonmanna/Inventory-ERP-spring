package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.dec;
import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.performance.application.KpiMath.Limits;
import com.inventoryerp.performance.application.KpiMath.Overall;
import com.inventoryerp.performance.application.KpiMath.Progress;
import com.inventoryerp.performance.application.KpiMath.Weighted;
import com.inventoryerp.performance.application.PerfMeasure.Result;
import com.inventoryerp.performance.application.PerfSetup.Band;
import com.inventoryerp.performance.spi.KpiMethod;
import com.inventoryerp.performance.spi.KpiParts;
import com.inventoryerp.performance.spi.KpiUnit;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Calculates and stores the figures of scorecards (spec section 6, OPS-1 to OPS-3). It always runs as the system, also
 * when somebody presses Refresh, so every viewer sees the same number (CAL-11). Goals of many scorecards that measure the
 * same thing over the same days share one call to their source.
 */
@Component
class PerfFigures {

    /** Parts are stored with six decimals (section 16). */
    private static final int SCALE = 6;

    private final PerfDb db;
    private final PerfMeasure measure;
    private final PerfSetup setup;
    private final PerfNotices notices;
    private final TransactionTemplate tx;

    PerfFigures(PerfDb db, PerfMeasure measure, PerfSetup setup, PerfNotices notices, PlatformTransactionManager txm) {
        this.db = db;
        this.measure = measure;
        this.setup = setup;
        this.notices = notices;
        this.tx = new TransactionTemplate(txm);
    }

    /**
     * Calculates the scorecards up to and including {@code upTo} and stores the result; a period that has not begun is
     * left alone. Must not be called inside a transaction: every source gets its own, so that one that fails does not
     * take the others with it (SRC-4).
     *
     * @return the names of the KPIs that could not be measured
     */
    Set<String> calculate(Collection<String> scorecardIds, LocalDate upTo) {
        String org = org();
        return TenantContext.run(TenantStore.organization(org), () -> calculateAsSystem(scorecardIds, upTo));
    }

    private Set<String> calculateAsSystem(Collection<String> scorecardIds, LocalDate upTo) {
        List<Map<String, Object>> scorecards = read(() -> db.rows("SELECT id, level, \"ownerId\", status,"
                + " \"periodType\", \"startDate\", \"endDate\", \"lastDay\" FROM \"PerfScorecard\" WHERE id = ANY(?) AND \"organizationId\" = ? AND"
                + " \"startDate\" <= ? ORDER BY \"startDate\", id", scorecardIds, org(), upTo));
        if (scorecards.isEmpty()) {
            return Set.of();
        }
        Map<String, Map<String, Object>> cards = new LinkedHashMap<>();
        scorecards.forEach(s -> cards.put((String) s.get("id"), s));
        List<Map<String, Object>> goals = read(() -> db.rows("SELECT * FROM \"PerfGoal\" WHERE \"scorecardId\" = ANY(?)"
                + " AND \"organizationId\" = ? AND state = 'active' ORDER BY \"sortOrder\", id", cards.keySet(), org()));
        Map<String, Result> results = measure.measure(cards, goals, upTo);
        Set<String> failed = new LinkedHashSet<>();
        Instant at = PerfDb.now();
        PerfSetup.Settings settings = read(setup::settings);
        List<Band> bands = read(setup::bands);
        for (Map<String, Object> card : scorecards) {
            List<Map<String, Object>> own = goals.stream().filter(g -> card.get("id").equals(g.get("scorecardId")))
                    .toList();
            tx.executeWithoutResult(s -> store(card, own, results, PerfMeasure.end(card, upTo), at, settings, bands));
            own.stream().filter(g -> results.get((String) g.get("id")).failed())
                    .forEach(g -> failed.add((String) g.get("name")));
        }
        return failed;
    }

    private <T> T read(java.util.function.Supplier<T> body) {
        return tx.execute(s -> body.get());
    }

    // ---- storing ---------------------------------------------------------------------------------------------------

    private void store(Map<String, Object> card, List<Map<String, Object>> goals, Map<String, Result> results,
            LocalDate to, Instant at, PerfSetup.Settings settings, List<Band> bands) {
        String scorecardId = (String) card.get("id");
        // in the same order as every change of a scorecard: the scorecard first, then its goals
        db.rows("SELECT 1 FROM \"PerfScorecard\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE", scorecardId, org());
        PerfPeriod period = period(card);
        // the days that are over, as of the day of the calculation (CAL-9)
        long done = period.completedDays(BusinessZone.day(at));
        List<Weighted> weighted = new ArrayList<>();
        for (Map<String, Object> g : goals) {
            Result r = results.get((String) g.get("id"));
            BigDecimal weight = dec(g.get("weight"));
            if (r.failed()) {
                db.update("UPDATE \"PerfGoal\" SET \"failedAt\" = COALESCE(\"failedAt\", ?) WHERE id = ? AND"
                        + " \"organizationId\" = ?", at, g.get("id"), org());
                weighted.add(new Weighted(weight, dec(g.get("achievement"))));
                continue;
            }
            Stored stored = store(g, r.parts(), to, at, done, period.days());
            weighted.add(new Weighted(weight, stored.achievement()));
            if (stored.progress() == Progress.BEHIND && !Progress.BEHIND.value().equals(g.get("progress"))
                    && "active".equals(card.get("status"))) {
                notices.behind(scorecardId, (String) g.get("id"));
            }
        }
        if (goals.isEmpty()) {
            return;
        }
        Overall overall = KpiMath.overall(weighted, settings.achievementCap());
        Band band = PerfSetup.rate(bands, overall.percent());
        db.update("UPDATE \"PerfScorecard\" SET overall = ?, basis = ?, rating = ?, \"ratingScore\" = ?, \"figuresTo\" = ?,"
                        + " \"figuresAt\" = ? WHERE id = ? AND \"organizationId\" = ?", overall.percent(), overall.basis(),
                band == null ? null : band.name(), band == null ? null : band.score(), to, at, scorecardId, org());
    }

    /** @param achievement unrounded */
    private record Stored(BigDecimal achievement, Progress progress) {}

    /** One value per goal and day (OPS-1), and the goal's current figure. */
    private Stored store(Map<String, Object> g, KpiParts parts, LocalDate to, Instant at, long done, long days) {
        KpiMethod method = KpiMethod.of((String) g.get("method"));
        BigDecimal part = scaled(parts.part());
        BigDecimal whole = scaled(parts.whole());
        BigDecimal target = dec(g.get("target"));
        boolean lower = Boolean.TRUE.equals(g.get("lowerIsBetter"));
        KpiUnit unit = KpiUnit.of((String) g.get("unit"));
        BigDecimal actual = KpiMath.value(method, unit, part, whole);
        BigDecimal achievement = KpiMath.achievement(target, actual, lower);
        Progress progress = KpiMath.progress(method, unit, target, actual, lower, done, days, limits(g));
        db.patch("PerfGoal", (String) g.get("id"), Obj.of("part", part, "whole", whole, "actual", actual, "achievement",
                achievement, "progress", progress.value(), "detail", parts.detail().isEmpty() ? null : parts.detail(),
                "figuresTo", to, "figuresAt", at, "failedAt", null));
        db.update("""
                INSERT INTO "PerfGoalValue" ("goalId", date, "organizationId", part, whole, actual, achievement,
                                             "calculatedAt")
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT ("goalId", date) DO UPDATE SET part = excluded.part, whole = excluded.whole,
                    actual = excluded.actual, achievement = excluded.achievement,
                    "calculatedAt" = excluded."calculatedAt\"""", g.get("id"), to, org(), part, whole, actual, achievement, at);
        return new Stored(achievement, progress);
    }

    static Limits limits(Map<String, Object> goal) {
        return new Limits(dec(goal.get("aheadLimit")), dec(goal.get("onTrackLimit")), dec(goal.get("atRiskLimit")));
    }

    static PerfPeriod period(Map<String, Object> card) {
        return new PerfPeriod(PerfPeriod.Type.of((String) card.get("periodType")), (LocalDate) card.get("startDate"),
                (LocalDate) card.get("endDate"));
    }

    private static BigDecimal scaled(BigDecimal v) {
        return v == null ? null : v.setScale(SCALE, java.math.RoundingMode.HALF_UP);
    }
}
