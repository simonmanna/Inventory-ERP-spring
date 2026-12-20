package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.dec;
import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.performance.application.PerfEvaluationService.Judgement;
import com.inventoryerp.performance.application.PerfMeasure.Result;
import com.inventoryerp.performance.spi.KpiMethod;
import com.inventoryerp.performance.spi.KpiUnit;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The evaluations of a scorecard (spec section 11): what the manager and the responsible person write, the figures that
 * are fixed when it is submitted, and what the sources say after it was closed. At most one evaluation is current; the
 * ones before a reopening stay as they were (LIF-6).
 */
@Component
class PerfEvaluations {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final PerfDb db;
    private final PerfMeasure measure;
    private final PerfSetup setup;
    private final TransactionTemplate tx;

    PerfEvaluations(PerfDb db, PerfMeasure measure, PerfSetup setup, PlatformTransactionManager txm) {
        this.db = db;
        this.measure = measure;
        this.setup = setup;
        this.tx = new TransactionTemplate(txm);
    }

    /** The evaluation being written, waiting or approved; null before anybody wrote one. */
    Map<String, Object> current(String scorecardId) {
        return db.row("SELECT * FROM \"PerfEvaluation\" WHERE \"scorecardId\" = ? AND \"organizationId\" = ? AND state <>"
                + " 'reopened'", scorecardId, org());
    }

    /** The evaluation being written; the first call starts it. The caller has locked the scorecard. */
    private Map<String, Object> open(String scorecardId) {
        Map<String, Object> row = current(scorecardId);
        if (row != null) {
            return row;
        }
        start(scorecardId, 1);
        return current(scorecardId);
    }

    private String start(String scorecardId, int revision) {
        return db.insert("PerfEvaluation", Obj.of("scorecardId", scorecardId, "revision", revision, "updatedBy",
                PerfDb.user()));
    }

    // ---- writing ---------------------------------------------------------------------------------------------------

    /** Saves what the manager wrote; a goal that is left out keeps its text. Returns the evaluation's id. */
    String write(Map<String, Object> card, String summary, List<Judgement> judgements) {
        Map<String, Object> evaluation = open((String) card.get("id"));
        String id = (String) evaluation.get("id");
        Map<String, String> goals = new HashMap<>();
        db.rows("SELECT id, name FROM \"PerfGoal\" WHERE \"scorecardId\" = ? AND \"organizationId\" = ? AND state = 'active'",
                card.get("id"), org()).forEach(g -> goals.put((String) g.get("id"), (String) g.get("name")));
        Map<String, String> before = new HashMap<>();
        db.rows("SELECT \"goalId\", \"reasonId\" FROM \"PerfGoalResult\" WHERE \"evaluationId\" = ? AND \"organizationId\" = ?",
                id, org()).forEach(r -> before.put((String) r.get("goalId"), (String) r.get("reasonId")));
        for (Judgement j : judgements) {
            if (!goals.containsKey(j.goalId())) {
                throw ApiException.badRequest("This goal is not on the scorecard any more. Reload it");
            }
            // a reason that was switched off stays where it was chosen before
            if (j.reasonId() != null && !j.reasonId().equals(before.get(j.goalId())) && !db.exists("SELECT 1 FROM"
                    + " \"PerfReason\" WHERE id = ? AND \"organizationId\" = ? AND \"isActive\"", j.reasonId(), org())) {
                throw ApiException.badRequest("Choose a reason from the list for " + goals.get(j.goalId()));
            }
            db.update("""
                    INSERT INTO "PerfGoalResult" ("evaluationId", "goalId", "organizationId", "reasonId", explanation,
                                                  "noActionNote")
                    VALUES (?, ?, ?, ?, ?, ?)
                    ON CONFLICT ("evaluationId", "goalId") DO UPDATE SET "reasonId" = excluded."reasonId",
                        explanation = excluded.explanation, "noActionNote" = excluded."noActionNote\"""", id, j.goalId(), org(),
                    j.reasonId(), PerfKpiService.blankToNull(j.explanation()), PerfKpiService.blankToNull(j.noActionNote()));
        }
        db.patch("PerfEvaluation", id, Obj.of("summary", PerfKpiService.blankToNull(summary), "editorIds",
                PerfLifecycle.with(evaluation.get("editorIds"), PerfDb.user()), "updatedBy", PerfDb.user()));
        return id;
    }

    /** EVA-6: the words of the responsible person, beside those of the manager. */
    String comment(String scorecardId, String comment) {
        String id = (String) open(scorecardId).get("id");
        String text = PerfKpiService.blankToNull(comment);
        db.patch("PerfEvaluation", id, Obj.of("ownerComment", text, "ownerCommentAt", text == null ? null : PerfDb.now(),
                "ownerCommentById", text == null ? null : PerfDb.user()));
        return id;
    }

    // ---- submitting ------------------------------------------------------------------------------------------------

    /**
     * EVA-2 to EVA-4 and LIF-4: checks that every miss is explained and copies the figures of the scorecard, which were
     * calculated since {@code since}, into the evaluation. Returns the evaluation.
     */
    Map<String, Object> fix(Map<String, Object> card, Instant since) {
        String scorecardId = (String) card.get("id");
        Map<String, Object> evaluation = open(scorecardId);
        String id = (String) evaluation.get("id");
        BigDecimal actionBelow = setup.settings().actionBelow();
        List<Map<String, Object>> goals = db.rows("""
                SELECT g.*, r."reasonId", r.explanation, r."noActionNote",
                       EXISTS (SELECT 1 FROM "PerfAction" a WHERE a."goalId" = g.id AND a.status <> 'cancelled') AS "hasAction"
                  FROM "PerfGoal" g
                  LEFT JOIN "PerfGoalResult" r ON r."goalId" = g.id AND r."evaluationId" = ?
                 WHERE g."scorecardId" = ? AND g."organizationId" = ? AND g.state = 'active'
                 ORDER BY g."sortOrder", g.id""", id, scorecardId, org());
        Map<String, Result> typed = measure.typedIn(goals, BusinessZone.today());
        for (Map<String, Object> g : goals) {
            Instant at = (Instant) g.get("figuresAt");
            Result entries = typed.get((String) g.get("id"));
            if (at == null || at.isBefore(since) || entries != null && !(same(g.get("part"), scaled(entries.parts().part()))
                    && same(g.get("whole"), scaled(entries.parts().whole())))) {
                throw ApiException.conflict("The figures changed in the same moment. Submit it again");
            }
            assertExplained(g, actionBelow);
        }
        Map<String, List<Map<String, Object>>> members = members(card, goals);
        Map<String, List<String>> typedBy = typedBy(goals);
        for (Map<String, Object> g : goals) {
            db.update("""
                    INSERT INTO "PerfGoalResult" ("evaluationId", "goalId", "organizationId", target, weight, part, whole,
                                                  actual, achievement, detail, members, "typedBy")
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?)
                    ON CONFLICT ("evaluationId", "goalId") DO UPDATE SET target = excluded.target, weight = excluded.weight,
                        part = excluded.part, whole = excluded.whole, actual = excluded.actual,
                        achievement = excluded.achievement, detail = excluded.detail, members = excluded.members,
                        "typedBy" = excluded."typedBy", "nowPart" = NULL, "nowWhole" = NULL, "nowActual" = NULL,
                        "nowAt" = NULL""", id, g.get("id"), org(),
                    g.get("target"), g.get("weight"), g.get("part"), g.get("whole"), g.get("actual"), g.get("achievement"),
                    g.get("detail") == null ? null : g.get("detail").toString(),
                    PerfDb.jsonText(members.get((String) g.get("id"))), typedBy.get((String) g.get("id")));
        }
        // a goal that a target change took off in the meantime is no part of the result any more
        db.update("DELETE FROM \"PerfGoalResult\" WHERE \"evaluationId\" = ? AND \"organizationId\" = ? AND NOT (\"goalId\" ="
                + " ANY(?))", id, org(), goals.stream().map(g -> g.get("id")).toList());
        db.patch("PerfEvaluation", id, Obj.of("overall", card.get("overall"), "basis", card.get("basis"), "rating",
                card.get("rating"), "ratingScore", card.get("ratingScore"), "figuresTo", card.get("figuresTo"), "figuresAt",
                card.get("figuresAt"), "checkedAt", null));
        return current(scorecardId);
    }

    private static void assertExplained(Map<String, Object> g, BigDecimal actionBelow) {
        String name = (String) g.get("name");
        BigDecimal achievement = KpiMath.round(dec(g.get("achievement")));
        if (achievement == null) {
            if (g.get("explanation") == null) {
                throw ApiException.badRequest(name + " has no data. Explain why");
            }
            return;
        }
        if (achievement.compareTo(HUNDRED) < 0 && (g.get("reasonId") == null || g.get("explanation") == null)) {
            throw ApiException.badRequest(name + " is below its target. Choose a reason and explain it");
        }
        if (achievement.compareTo(actionBelow) < 0 && !Boolean.TRUE.equals(g.get("hasAction"))
                && g.get("noActionNote") == null) {
            throw ApiException.badRequest(name + " is below " + actionBelow.stripTrailingZeros().toPlainString()
                    + "%. Add a corrective action, or say why none is needed");
        }
    }

    /** Whose results each goal counted, by goal; nothing for a goal that measured the whole company. */
    private Map<String, List<Map<String, Object>>> members(Map<String, Object> card, List<Map<String, Object>> goals) {
        Map<String, List<Map<String, Object>>> out = new HashMap<>();
        Map<String, List<String>> ids = measure.counted(card, goals);
        Set<String> all = new LinkedHashSet<>();
        ids.values().forEach(all::addAll);
        Map<String, Object> names = new HashMap<>();
        db.rows("SELECT e.id, " + PerfAccess.NAME + " AS name FROM \"HrEmployee\" e WHERE e.id = ANY(?) AND"
                + " e.\"organizationId\" = ?", all, org()).forEach(r -> names.put((String) r.get("id"), r.get("name")));
        ids.forEach((goalId, people) -> out.put(goalId, people.stream().map(p -> Obj.of("id", p, "name", names.get(p)))
                .sorted((a, b) -> String.valueOf(a.get("name")).compareTo(String.valueOf(b.get("name")))).toList()));
        return out;
    }

    /** KPI-5: who typed the figures of each goal, by goal, in the order of their first one. */
    private Map<String, List<String>> typedBy(List<Map<String, Object>> goals) {
        Map<String, List<String>> out = new HashMap<>();
        db.rows("SELECT e.\"goalId\", " + PerfScorecards.user("u") + " AS name FROM \"PerfEntry\" e JOIN \"User\" u ON u.id ="
                + " e.\"updatedBy\" WHERE e.\"goalId\" = ANY(?) AND e.\"organizationId\" = ? GROUP BY e.\"goalId\", u.id"
                + " ORDER BY min(e.\"createdAt\"), u.id", goals.stream().map(g -> g.get("id")).toList(), org())
                .forEach(r -> out.computeIfAbsent((String) r.get("goalId"), k -> new ArrayList<>())
                        .add((String) r.get("name")));
        return out;
    }

    void submitted(String evaluationId, String requestId) {
        db.patch("PerfEvaluation", evaluationId, Obj.of("state", "submitted", "requestId", requestId, "submittedAt",
                PerfDb.now(), "submittedById", PerfDb.user()));
    }

    // ---- decisions -------------------------------------------------------------------------------------------------

    /** Approved: the result is final (LIF-5). Otherwise it is open again and the figures may change (LIF-4). */
    void decided(String scorecardId, boolean approved) {
        String id = (String) current(scorecardId).get("id");
        db.patch("PerfEvaluation", id, approved
                ? Obj.of("state", "approved", "approvedAt", PerfDb.now(), "approvedById", PerfDb.user(), "editorIds", List.of())
                : Obj.of("state", "open", "requestId", null, "submittedAt", null, "submittedById", null));
    }

    /** LIF-6: the next revision starts with the texts of this one; this one keeps its figures, rating and approver. */
    void reopen(String scorecardId, String reason) {
        Map<String, Object> old = current(scorecardId);
        db.patch("PerfEvaluation", (String) old.get("id"), Obj.of("state", "reopened", "reopenedAt", PerfDb.now(),
                "reopenedById", PerfDb.user(), "reopenReason", reason.trim()));
        String id = start(scorecardId, ((Number) old.get("revision")).intValue() + 1);
        db.patch("PerfEvaluation", id, Obj.of("summary", old.get("summary"), "ownerComment", old.get("ownerComment"),
                "ownerCommentAt", old.get("ownerCommentAt"), "ownerCommentById", old.get("ownerCommentById")));
        db.update("INSERT INTO \"PerfGoalResult\" (\"evaluationId\", \"goalId\", \"organizationId\", \"reasonId\","
                + " explanation, \"noActionNote\") SELECT ?, \"goalId\", \"organizationId\", \"reasonId\", explanation,"
                + " \"noActionNote\" FROM \"PerfGoalResult\" WHERE \"evaluationId\" = ? AND \"organizationId\" = ?", id,
                old.get("id"), org());
    }

    // ---- after closing (LIF-5) -------------------------------------------------------------------------------------

    /** Closed scorecards whose sources are asked again tonight: approved in the last 90 days and not asked today. */
    List<String> dueForCheck() {
        return db.strings("SELECT \"scorecardId\" FROM \"PerfEvaluation\" WHERE \"organizationId\" = ? AND state = 'approved'"
                + " AND \"approvedAt\" > ?::timestamp - interval '90 days' AND (\"checkedAt\" IS NULL OR \"checkedAt\" < ?)",
                org(), PerfDb.now(), BusinessZone.start(BusinessZone.today()));
    }

    /**
     * Asks the sources what they say now about closed scorecards, and writes it beside the fixed figures. Runs as the
     * system and outside a transaction, like {@link PerfFigures#calculate}.
     *
     * @return the names of the KPIs that could not be measured
     */
    Set<String> check(Collection<String> scorecardIds) {
        return scorecardIds.isEmpty() ? Set.of() : TenantContext.run(TenantStore.organization(org()),
                () -> checkAsSystem(scorecardIds));
    }

    private Set<String> checkAsSystem(Collection<String> scorecardIds) {
        Map<String, Map<String, Object>> cards = new LinkedHashMap<>();
        tx.execute(s -> db.rows("SELECT s.id, s.level, s.\"ownerId\", s.\"periodType\", s.\"startDate\", s.\"endDate\","
                + " s.\"lastDay\", v.id AS \"evaluationId\" FROM \"PerfScorecard\" s JOIN \"PerfEvaluation\" v ON"
                + " v.\"scorecardId\" = s.id AND v.state = 'approved' WHERE s.id = ANY(?) AND s.\"organizationId\" = ?",
                scorecardIds, org())).forEach(c -> cards.put((String) c.get("id"), c));
        // what is typed in cannot change after closing
        List<Map<String, Object>> goals = tx.execute(s -> db.rows("SELECT g.* FROM \"PerfGoal\" g JOIN \"PerfGoalResult\" r ON"
                + " r.\"goalId\" = g.id AND r.\"evaluationId\" = ANY(?) WHERE g.\"organizationId\" = ? AND g.\"sourceKey\" IS"
                + " NOT NULL ORDER BY g.id", cards.values().stream().map(c -> c.get("evaluationId")).toList(), org()));
        Map<String, Result> results = measure.measure(cards, goals, LocalDate.MAX);
        Set<String> failed = new LinkedHashSet<>();
        Instant at = PerfDb.now();
        tx.executeWithoutResult(s -> {
            for (Map<String, Object> g : goals) {
                Result r = results.get((String) g.get("id"));
                if (r.failed()) {
                    failed.add((String) g.get("name"));
                    continue;
                }
                BigDecimal part = scaled(r.parts().part());
                BigDecimal whole = scaled(r.parts().whole());
                db.update("UPDATE \"PerfGoalResult\" SET \"nowPart\" = ?, \"nowWhole\" = ?, \"nowActual\" = ?, \"nowAt\" = ?"
                                + " WHERE \"evaluationId\" = ? AND \"goalId\" = ? AND \"organizationId\" = ?", part, whole,
                        KpiMath.value(KpiMethod.of((String) g.get("method")), KpiUnit.of((String) g.get("unit")), part, whole),
                        at, cards.get((String) g.get("scorecardId")).get("evaluationId"), g.get("id"), org());
            }
            db.update("UPDATE \"PerfEvaluation\" SET \"checkedAt\" = ? WHERE id = ANY(?) AND \"organizationId\" = ?", at,
                    cards.values().stream().map(c -> c.get("evaluationId")).toList(), org());
        });
        return failed;
    }

    private static BigDecimal scaled(BigDecimal v) {
        return v == null ? null : v.setScale(6, RoundingMode.HALF_UP);
    }

    // ---- reading ---------------------------------------------------------------------------------------------------

    /** All evaluations of a scorecard with their goals, newest first. */
    List<Map<String, Object>> history(String scorecardId) {
        Map<Object, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> v : db.rows("SELECT v.*, " + PerfScorecards.user("o") + " AS \"ownerCommentBy\", "
                + PerfScorecards.user("m") + " AS \"submittedBy\", " + PerfScorecards.user("a") + " AS \"approvedBy\", "
                + PerfScorecards.user("x") + " AS \"reopenedBy\" FROM \"PerfEvaluation\" v LEFT JOIN \"User\" o ON o.id ="
                + " v.\"ownerCommentById\" LEFT JOIN \"User\" m ON m.id = v.\"submittedById\" LEFT JOIN \"User\" a ON a.id ="
                + " v.\"approvedById\" LEFT JOIN \"User\" x ON x.id = v.\"reopenedById\" WHERE v.\"scorecardId\" = ? AND"
                + " v.\"organizationId\" = ? ORDER BY v.revision DESC", scorecardId, org())) {
            Map<String, Object> e = PerfDb.json(v);
            List.of("organizationId", "scorecardId", "editorIds", "requestId", "createdAt", "updatedAt", "updatedBy",
                    "submittedById", "approvedById", "reopenedById", "ownerCommentById").forEach(e::remove);
            e.put("goals", new ArrayList<>());
            out.put(v.get("id"), e);
        }
        for (Map<String, Object> r : db.rows("SELECT r.*, g.name, g.unit, g.\"unitLabel\", g.method, g.\"lowerIsBetter\","
                + " g.\"sourceKey\", q.name AS reason FROM \"PerfGoalResult\" r JOIN \"PerfEvaluation\" v ON v.id ="
                + " r.\"evaluationId\" JOIN \"PerfGoal\" g ON g.id = r.\"goalId\" LEFT JOIN \"PerfReason\" q ON q.id ="
                + " r.\"reasonId\" WHERE v.\"scorecardId\" = ? AND r.\"organizationId\" = ? ORDER BY g.\"sortOrder\", g.id",
                scorecardId, org())) {
            Map<String, Object> evaluation = out.get(r.get("evaluationId"));
            @SuppressWarnings("unchecked")
            List<Object> goals = (List<Object>) evaluation.get("goals");
            goals.add(goal(r, !"open".equals(evaluation.get("state"))));
        }
        return List.copyOf(out.values());
    }

    /** {@code fixed}: the figures belong to it; while it is open they are those of the scorecard, which still move. */
    private static Map<String, Object> goal(Map<String, Object> r, boolean fixed) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String k : List.of("goalId", "name", "unit", "unitLabel", "lowerIsBetter", "reasonId", "reason", "explanation",
                "noActionNote")) {
            out.put(k, r.get(k));
        }
        BigDecimal target = dec(r.get("target"));
        BigDecimal actual = dec(r.get("actual"));
        if (fixed) {
            BigDecimal variance = KpiMath.variance(target, actual);
            out.put("target", JsNumbers.js(target));
            out.put("weight", JsNumbers.js(dec(r.get("weight"))));
            out.put("part", JsNumbers.js(dec(r.get("part"))));
            out.put("whole", JsNumbers.js(dec(r.get("whole"))));
            out.put("actual", JsNumbers.js(actual));
            out.put("achievement", JsNumbers.js(KpiMath.round(dec(r.get("achievement")))));
            out.put("variance", JsNumbers.js(variance));
            out.put("favourable", KpiMath.favourable(variance, Boolean.TRUE.equals(r.get("lowerIsBetter"))));
            out.put("detail", r.get("detail"));
            out.put("members", r.get("members"));
            out.put("typedBy", r.get("typedBy"));
        }
        out.put("now", fixed ? now(r, target) : null);
        return out;
    }

    /** LIF-5: what the source says now, only when it differs from what was fixed. */
    private static Map<String, Object> now(Map<String, Object> r, BigDecimal target) {
        if (r.get("nowAt") == null || same(r.get("part"), r.get("nowPart")) && same(r.get("whole"), r.get("nowWhole"))) {
            return null;
        }
        BigDecimal actual = dec(r.get("nowActual"));
        return Obj.of("actual", JsNumbers.js(actual), "achievement", JsNumbers.js(KpiMath.round(KpiMath.achievement(target,
                actual, Boolean.TRUE.equals(r.get("lowerIsBetter"))))), "at", r.get("nowAt"));
    }

    private static boolean same(Object a, Object b) {
        return a == null || b == null ? Objects.equals(a, b) : dec(a).compareTo(dec(b)) == 0;
    }
}
