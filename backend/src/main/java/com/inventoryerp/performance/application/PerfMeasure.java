package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.dec;
import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.performance.spi.KpiFilter;
import com.inventoryerp.performance.spi.KpiOwner;
import com.inventoryerp.performance.spi.KpiOwner.Person;
import com.inventoryerp.performance.spi.KpiParts;
import com.inventoryerp.performance.spi.KpiPeople;
import com.inventoryerp.performance.spi.KpiPeople.Member;
import com.inventoryerp.performance.spi.KpiQuery;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reads the two parts behind each goal, from its source or from what was typed in (spec section 6). Goals of many
 * scorecards that measure the same thing over the same days share one question (OPS-3). Call it as the system, outside a
 * transaction: every question gets its own, so one that fails does not take the others with it (SRC-4).
 */
@Component
class PerfMeasure {

    private static final Logger log = LoggerFactory.getLogger(PerfMeasure.class);

    private final PerfDb db;
    private final PerfKpiSources sources;
    private final KpiPeople people;
    private final TransactionTemplate tx;

    PerfMeasure(PerfDb db, PerfKpiSources sources, KpiPeople people, PlatformTransactionManager txm) {
        this.db = db;
        this.sources = sources;
        this.people = people;
        this.tx = new TransactionTemplate(txm);
    }

    /** What is measured once for several goals. */
    private record Measure(String key, LocalDate from, LocalDate to, Map<String, String> filters) {}

    /** A figure that was read, or the reason why it could not be. */
    record Result(KpiParts parts, boolean failed) {
        static final Result NO_DATA = new Result(new KpiParts(null, null, Map.of()), false);
        static final Result FAILED = new Result(null, true);
    }

    private <T> T read(java.util.function.Supplier<T> body) {
        return tx.execute(s -> body.get());
    }

    /** The last day that counts: of the period, or of somebody who left during it (LIF-8). */
    static LocalDate end(Map<String, Object> card, LocalDate upTo) {
        LocalDate end = (LocalDate) (card.get("lastDay") == null ? card.get("endDate") : card.get("lastDay"));
        return upTo.isBefore(end) ? upTo : end;
    }

    /**
     * The result of every goal by its id.
     *
     * @param cards the scorecards of the goals by id: level, ownerId, startDate, endDate, lastDay
     */
    Map<String, Result> measure(Map<String, Map<String, Object>> cards, List<Map<String, Object>> goals,
            LocalDate upTo) {
        Map<String, Result> out = new HashMap<>(typedIn(goals, upTo));
        Map<Measure, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (Map<String, Object> g : goals) {
            String key = (String) g.get("sourceKey");
            if (key == null) {
                continue;
            }
            Map<String, String> filters = PerfGoals.strings(g.get("filters"));
            if (!sources.complete(key, filters)) {
                out.put((String) g.get("id"), Result.NO_DATA); // a draft whose budget is still to be chosen
                continue;
            }
            Map<String, Object> card = cards.get((String) g.get("scorecardId"));
            groups.computeIfAbsent(new Measure(key, (LocalDate) card.get("startDate"), end(card, upTo), filters),
                    k -> new ArrayList<>()).add(g);
        }
        Map<String, List<Member>> members = new HashMap<>();
        for (var e : groups.entrySet()) {
            Measure m = e.getKey();
            try {
                List<Member> counted = members.computeIfAbsent(m.from() + "/" + m.to(),
                        k -> read(() -> people.members(m.from(), m.to())));
                Map<String, KpiOwner> owners = new LinkedHashMap<>();
                for (Map<String, Object> g : e.getValue()) {
                    KpiOwner o = owner(g, cards.get((String) g.get("scorecardId")), counted);
                    if (o != null) {
                        owners.putIfAbsent(o.key(), o);
                    }
                }
                Map<String, KpiParts> parts = owners.isEmpty() ? Map.of()
                        : read(() -> sources.measure(new KpiQuery(m.key(), m.from(), m.to(), filters(m.filters()),
                                List.copyOf(owners.values()))));
                for (Map<String, Object> g : e.getValue()) {
                    KpiParts p = parts.get(key(g, cards.get((String) g.get("scorecardId"))));
                    out.put((String) g.get("id"), p == null ? Result.NO_DATA : new Result(p, false));
                }
            } catch (RuntimeException err) {
                log.error("KPI {} could not be measured for {} to {}: {}", m.key(), m.from(), m.to(), err.toString());
                e.getValue().forEach(g -> out.put((String) g.get("id"), Result.FAILED));
            }
        }
        return out;
    }

    /**
     * KPI-5: entries add up; for a closing balance the latest one counts. Nothing typed in is no data. A goal that rolls up
     * adds the parts of the goals handed down from it (LIF-10). Also inside the caller's transaction.
     */
    Map<String, Result> typedIn(List<Map<String, Object>> goals, LocalDate upTo) {
        Map<String, List<String>> counted = new LinkedHashMap<>();
        List<String> rollUps = new ArrayList<>();
        for (Map<String, Object> g : goals) {
            if (g.get("sourceKey") == null) {
                String id = (String) g.get("id");
                boolean rollUp = Boolean.TRUE.equals(g.get("rollUp"));
                counted.put(id, rollUp ? new ArrayList<>() : List.of(id));
                if (rollUp) {
                    rollUps.add(id);
                }
            }
        }
        if (counted.isEmpty()) {
            return Map.of();
        }
        if (!rollUps.isEmpty()) {
            read(() -> handedDown(rollUps)).forEach(r -> counted.get((String) r.get("root")).add((String) r.get("id")));
        }
        Map<String, KpiParts> typed = new HashMap<>();
        Set<String> all = new HashSet<>();
        counted.values().forEach(all::addAll);
        read(() -> entries(all, upTo)).forEach(r -> typed.put((String) r.get("id"), new KpiParts(dec(r.get("part")),
                dec(r.get("whole")), Map.of())));
        Map<String, Result> out = new HashMap<>();
        counted.forEach((id, ids) -> out.put(id, ids.stream().map(typed::get).filter(Objects::nonNull)
                .reduce(KpiParts::plus).map(p -> new Result(p, false)).orElse(Result.NO_DATA)));
        return out;
    }

    private List<Map<String, Object>> entries(Set<String> goalIds, LocalDate upTo) {
        return db.rows("""
                SELECT g.id, COALESCE(last.part, total.part) AS part, COALESCE(last.whole, total.whole) AS whole
                  FROM "PerfGoal" g
                  JOIN LATERAL (SELECT "startDate" AS from_day, LEAST("endDate", "lastDay", ?) AS to_day
                                  FROM "PerfScorecard" WHERE id = g."scorecardId") s ON true
                  JOIN LATERAL (SELECT sum(e.part) AS part, sum(e.whole) AS whole, count(*) AS n FROM "PerfEntry" e
                                 WHERE e."goalId" = g.id AND e.date BETWEEN s.from_day AND s.to_day) total ON total.n > 0
                  LEFT JOIN LATERAL (SELECT e.part, e.whole FROM "PerfEntry" e
                                      WHERE e."goalId" = g.id AND e.date BETWEEN s.from_day AND s.to_day
                                      ORDER BY e.date DESC, e."createdAt" DESC, e.id DESC LIMIT 1) last
                    ON g.method = 'closing'
                 WHERE g.id = ANY(?) AND g."organizationId" = ?""", upTo, goalIds, org());
    }

    /** The goals with typed-in figures below each of these, through any number of levels, whose targets are approved. */
    private List<Map<String, Object>> handedDown(List<String> goalIds) {
        return db.rows("""
                WITH RECURSIVE tree AS (
                    SELECT g.id AS root, g.id, g."rollUp" FROM "PerfGoal" g WHERE g.id = ANY(?) AND g."organizationId" = ?
                    UNION
                    SELECT t.root, c.id, c."rollUp"
                      FROM tree t
                      JOIN "PerfGoal" c ON c."parentGoalId" = t.id AND c.state = 'active' AND c."organizationId" = ?
                      JOIN "PerfScorecard" s ON s.id = c."scorecardId"
                           AND s.status IN ('active', 'review', 'evaluated', 'closed')
                     WHERE t."rollUp")
                SELECT root, id FROM tree WHERE NOT "rollUp\"""", goalIds, org(), org());
    }

    /**
     * Whose results each automatic goal of a scorecard counts, as employee ids by goal; nothing for a goal that measures
     * the whole company.
     */
    Map<String, List<String>> counted(Map<String, Object> card, List<Map<String, Object>> goals) {
        Map<String, List<String>> out = new HashMap<>();
        List<String> own = null;
        for (Map<String, Object> g : goals) {
            if (g.get("sourceKey") != null && "people".equals(g.get("scope"))) {
                if (own == null) {
                    own = people(card, people.members((LocalDate) card.get("startDate"), end(card, LocalDate.MAX))).stream()
                            .map(Person::employeeId).toList();
                }
                out.put((String) g.get("id"), own);
            }
        }
        return out;
    }

    private static Map<KpiFilter, String> filters(Map<String, String> byKey) {
        Map<KpiFilter, String> out = new EnumMap<>(KpiFilter.class);
        byKey.forEach((k, v) -> out.put(KpiFilter.of(k), v));
        return out;
    }

    private static String key(Map<String, Object> goal, Map<String, Object> card) {
        return "company".equals(goal.get("scope")) ? "company" : card.get("level") + ":" + card.get("ownerId");
    }

    /** Whose results the goal measures (KPI-8, ORG-5); null for a group without any people, which has no data. */
    private static KpiOwner owner(Map<String, Object> goal, Map<String, Object> card, List<Member> members) {
        String key = key(goal, card);
        if ("company".equals(goal.get("scope"))) {
            return KpiOwner.company(key);
        }
        List<Person> own = people(card, members);
        return own.isEmpty() ? null : KpiOwner.of(key, own);
    }

    private static List<Person> people(Map<String, Object> card, List<Member> members) {
        String ownerId = (String) card.get("ownerId");
        return members.stream().filter(m -> switch ((String) card.get("level")) {
            case "employee" -> ownerId.equals(m.employeeId());
            case "team" -> m.teamIds().contains(ownerId);
            default -> ownerId.equals(m.departmentId());
        }).map(m -> new Person(m.employeeId(), m.userId())).toList();
    }
}
