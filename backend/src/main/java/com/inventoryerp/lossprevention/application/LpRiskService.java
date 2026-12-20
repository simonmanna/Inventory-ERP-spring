package com.inventoryerp.lossprevention.application;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.lossprevention.application.LpCommands.ReportQuery;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Investigation priority of cashiers (AI-1, ADR-S102 §7). For each person who handled sales in a period, each metric
 * (voids, removals, refunds, no-sale openings, discounts, reprints) is a <b>rate per sale handled</b>, compared with
 * peers of the same branch and role by a robust z-score (median and MAD). Fewer sales than the minimum is
 * {@code insufficient_data}, not a score. Approved actions are left out. Every contribution names the ledger events
 * behind it. The score orders what to look at first; it is never proof of wrongdoing.
 */
@Service
public class LpRiskService {

    /** Bumped whenever the metrics, weights or levels change; stored on every assessment. */
    public static final String POLICY_VERSION = "1";
    public static final int DEFAULT_MIN_OPPORTUNITIES = 30;
    /** A peer group smaller than this is compared with the whole branch instead. */
    static final int MIN_PEERS = 3;
    static final BigDecimal Z_CAP = BigDecimal.valueOf(6);
    static final BigDecimal MAD_SCALE = new BigDecimal("1.4826");
    static final int EVIDENCE_LIMIT = 50;
    public static final String NOTE = "An investigation priority from rates per sale handled against peers of the same"
            + " branch and role. It is not proof of wrongdoing; each contribution links the records behind it.";

    /** One metric: the event type it counts, whether approved events are left out, and its weight. */
    record Metric(String key, String type, String reasonFilter, BigDecimal weight) {}

    static final List<Metric> METRICS = List.of(
            new Metric("voids", LpEventTypes.SALE_LINE_VOIDED, null, BigDecimal.ONE),
            new Metric("removals", LpEventTypes.SALE_LINE_REMOVED, null, new BigDecimal("0.5")),
            new Metric("refunds", LpEventTypes.REFUND_ISSUED, null, BigDecimal.ONE),
            new Metric("noSales", LpEventTypes.CASH_DRAWER_OPENED, "no_sale", BigDecimal.ONE),
            new Metric("discounts", LpEventTypes.DISCOUNT_APPLIED, null, BigDecimal.ONE),
            new Metric("reprints", LpEventTypes.RECEIPT_REPRINTED, null, new BigDecimal("0.5")));

    private final JdbcClient jdbc;
    private final LpScope scope;

    public LpRiskService(JdbcClient jdbc, LpScope scope) {
        this.jdbc = jdbc;
        this.scope = scope;
    }

    /** One person's figures for one metric. */
    record Count(int incidents, List<String> eventIds) {}

    /** Computes and stores the assessments of a period, per branch in scope (or the one named). */
    @Transactional
    public Map<String, Object> compute(ReportQuery q, Integer minOpportunities) {
        LpReportService.Period p = LpReportService.period(q);
        int min = minOpportunities == null ? DEFAULT_MIN_OPPORTUNITIES : Math.max(1, minOpportunities);
        scope.assertBranch(q.branchId());
        List<Object> params = new ArrayList<>();
        String w = scope.where("e", params) + " AND e.\"businessDate\" BETWEEN ? AND ? AND e.\"actorId\" IS NOT NULL"
                + " AND e.\"branchId\" IS NOT NULL AND e.type = ANY(?::text[])";
        params.add(java.sql.Date.valueOf(p.from()));
        params.add(java.sql.Date.valueOf(p.to()));
        List<String> types = new ArrayList<>(List.of(LpEventTypes.SALE_COMPLETED));
        METRICS.forEach(m -> types.add(m.type()));
        params.add(types.toArray(String[]::new));
        if (LpScope.has(q.branchId())) {
            w += " AND e.\"branchId\" = ?";
            params.add(q.branchId());
        }
        // branch → actor → metric → count; branch → actor → sales handled.
        Map<String, Map<String, Integer>> sales = new LinkedHashMap<>();
        Map<String, Map<String, Map<String, List<String>>>> incidents = new LinkedHashMap<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT e.id, e.type, e.\"branchId\", e.\"actorId\","
                + " e.payload ->> 'reason' AS reason, coalesce(e.payload ->> 'approvedById', '') AS approved FROM"
                + " \"LpEvent\" e" + w + " ORDER BY e.seq").params(params))) {
            String branch = (String) r.get("branchId");
            String actor = (String) r.get("actorId");
            String type = (String) r.get("type");
            if (LpEventTypes.SALE_COMPLETED.equals(type)) {
                sales.computeIfAbsent(branch, k -> new LinkedHashMap<>()).merge(actor, 1, Integer::sum);
                continue;
            }
            if (!((String) r.get("approved")).isBlank()) {
                continue;
            }
            for (Metric m : METRICS) {
                if (m.type().equals(type) && (m.reasonFilter() == null || m.reasonFilter().equals(r.get("reason")))) {
                    incidents.computeIfAbsent(branch, k -> new LinkedHashMap<>())
                            .computeIfAbsent(actor, k -> new LinkedHashMap<>())
                            .computeIfAbsent(m.key(), k -> new ArrayList<>()).add((String) r.get("id"));
                }
            }
        }
        Map<String, String> roles = roles(sales.values().stream().flatMap(m -> m.keySet().stream()).distinct()
                .toList());
        List<Map<String, Object>> stored = new ArrayList<>();
        for (Map.Entry<String, Map<String, Integer>> b : sales.entrySet()) {
            String branch = b.getKey();
            Map<String, Map<String, List<String>>> byActor = incidents.getOrDefault(branch, Map.of());
            stored.addAll(assessBranch(branch, b.getValue(), byActor, roles, p, min));
        }
        return Obj.of("from", p.from(), "to", p.to(), "policyVersion", POLICY_VERSION, "minOpportunities", min,
                "assessed", stored.size(), "note", NOTE);
    }

    private List<Map<String, Object>> assessBranch(String branch, Map<String, Integer> sales,
            Map<String, Map<String, List<String>>> incidents, Map<String, String> roles, LpReportService.Period p,
            int min) {
        // Peer groups: same branch and role, among the people with enough sales to be compared.
        Map<String, List<String>> groups = new LinkedHashMap<>();
        List<String> eligible = new ArrayList<>();
        sales.forEach((actor, n) -> {
            if (n >= min) {
                eligible.add(actor);
                groups.computeIfAbsent(roles.getOrDefault(actor, "no role"), k -> new ArrayList<>()).add(actor);
            }
        });
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Integer> s : sales.entrySet()) {
            String actor = s.getKey();
            int opportunities = s.getValue();
            String role = roles.getOrDefault(actor, "no role");
            Map<String, List<String>> mine = incidents.getOrDefault(actor, Map.of());
            if (opportunities < min) {
                List<Map<String, Object>> counts = new ArrayList<>();
                for (Metric m : METRICS) {
                    List<String> ids = mine.getOrDefault(m.key(), List.of());
                    counts.add(Obj.of("metric", m.key(), "incidents", ids.size(), "eventIds",
                            ids.subList(0, Math.min(ids.size(), EVIDENCE_LIMIT))));
                }
                out.add(store(branch, actor, p, branch + "|" + role, opportunities, null, "insufficient_data",
                        counts));
                continue;
            }
            List<String> peers = groups.getOrDefault(role, List.of());
            String peerGroup = branch + "|" + role;
            if (peers.size() < MIN_PEERS) {
                peers = eligible;
                peerGroup = branch + "|all";
            }
            List<Map<String, Object>> contributions = new ArrayList<>();
            BigDecimal total = BigDecimal.ZERO;
            for (Metric m : METRICS) {
                List<BigDecimal> peerRates = new ArrayList<>();
                for (String peer : peers) {
                    peerRates.add(rate(incidents.getOrDefault(peer, Map.of()).getOrDefault(m.key(), List.of()).size(),
                            sales.get(peer)));
                }
                List<String> ids = mine.getOrDefault(m.key(), List.of());
                BigDecimal rate = rate(ids.size(), opportunities);
                BigDecimal median = LpNumbers.median(peerRates);
                BigDecimal z = robustZ(rate, median, peerRates);
                BigDecimal contribution = z.multiply(m.weight());
                total = total.add(contribution);
                contributions.add(Obj.of("metric", m.key(), "incidents", ids.size(), "rate", rate, "peerMedian", median,
                        "z", z, "weight", m.weight(), "contribution", LpNumbers.round(contribution), "eventIds",
                        ids.subList(0, Math.min(ids.size(), EVIDENCE_LIMIT))));
            }
            // One weight-1 metric at the cap scores 100; at 3 robust SDs above peers, 50 ("high"). Not an average,
            // so one stark signal is not diluted by five ordinary ones.
            BigDecimal score = total.multiply(BigDecimal.valueOf(100)).divide(Z_CAP, 2, RoundingMode.HALF_UP)
                    .min(BigDecimal.valueOf(100));
            contributions.sort(Comparator.comparing((Map<String, Object> c) -> (BigDecimal) c.get("contribution"))
                    .reversed());
            out.add(store(branch, actor, p, peerGroup, opportunities, score, level(score), contributions));
        }
        return out;
    }

    static BigDecimal rate(int incidents, int opportunities) {
        return opportunities <= 0 ? BigDecimal.ZERO : BigDecimal.valueOf(incidents)
                .divide(BigDecimal.valueOf(opportunities), 6, RoundingMode.HALF_UP);
    }

    /**
     * How far above its peers a rate is, in robust standard deviations (1.4826 × MAD), from 0 to {@link #Z_CAP}. Below
     * the median is 0: a low rate never raises the priority. Peers all alike (MAD 0): above them is the cap.
     */
    static BigDecimal robustZ(BigDecimal rate, BigDecimal median, List<BigDecimal> peerRates) {
        if (rate.compareTo(median) <= 0) {
            return BigDecimal.ZERO;
        }
        List<BigDecimal> deviations = peerRates.stream().map(r -> r.subtract(median).abs()).toList();
        BigDecimal mad = LpNumbers.median(deviations).multiply(MAD_SCALE);
        if (mad.signum() == 0) {
            return Z_CAP;
        }
        return rate.subtract(median).divide(mad, 4, RoundingMode.HALF_UP).min(Z_CAP);
    }

    static String level(BigDecimal score) {
        if (score.compareTo(BigDecimal.valueOf(50)) >= 0) {
            return "high";
        }
        return score.compareTo(BigDecimal.valueOf(25)) >= 0 ? "medium" : "low";
    }

    private Map<String, Object> store(String branch, String actor, LpReportService.Period p, String peerGroup,
            int opportunities, BigDecimal score, String level, List<Map<String, Object>> contributions) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"LpRiskAssessment\" (id, \"organizationId\", \"branchId\", \"subjectId\", \"periodFrom\","
                + " \"periodTo\", \"peerGroup\", opportunities, score, level, contributions, \"policyVersion\") VALUES"
                + " (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)").params(java.util.Arrays.asList(id, LpScope.org(), branch,
                        actor, java.sql.Date.valueOf(p.from()), java.sql.Date.valueOf(p.to()), peerGroup,
                        opportunities, score, level, scope.json(contributions), POLICY_VERSION)).update();
        return Obj.of("id", id, "subjectId", actor, "level", level, "score", score);
    }

    /** First role name per user (a person with several roles counts under the first, as in the staff insights). */
    private Map<String, String> roles(List<String> users) {
        Map<String, String> out = new HashMap<>();
        if (users.isEmpty()) {
            return out;
        }
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT ur.\"B\" AS id, min(r.name) AS role FROM"
                + " \"_UserRoles\" ur JOIN \"Role\" r ON r.id = ur.\"A\" AND r.\"deletedAt\" IS NULL WHERE ur.\"B\" ="
                + " ANY(?::text[]) AND r.\"organizationId\" = ? GROUP BY ur.\"B\"").params(users.toArray(String[]::new),
                        LpScope.org()))) {
            out.put((String) r.get("id"), (String) r.get("role"));
        }
        return out;
    }

    /**
     * The latest assessment of each person for exactly this period, highest priority first. Needs
     * {@code lp:investigate}; the caller never sees their own.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> list(ReportQuery q) {
        if (!TenantContext.has(Permissions.LOSS_PREVENTION__INVESTIGATE)) {
            throw ApiException.forbidden("Figures per person need the lp:investigate permission");
        }
        LpReportService.Period p = LpReportService.period(q);
        scope.assertBranch(q.branchId());
        List<Object> params = new ArrayList<>();
        String w = scope.where("a", params) + " AND a.\"periodFrom\" = ? AND a.\"periodTo\" = ? AND a.\"subjectId\""
                + " IS DISTINCT FROM ?";
        params.add(java.sql.Date.valueOf(p.from()));
        params.add(java.sql.Date.valueOf(p.to()));
        params.add(TenantContext.userId());
        if (LpScope.has(q.branchId())) {
            w += " AND a.\"branchId\" = ?";
            params.add(q.branchId());
        }
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT * FROM (SELECT DISTINCT ON (a.\"branchId\","
                + " a.\"subjectId\") a.*, coalesce(nullif(trim(coalesce(u.\"firstName\", '') || ' ' ||"
                + " coalesce(u.\"lastName\", '')), ''), u.email) AS \"subjectName\" FROM \"LpRiskAssessment\" a LEFT"
                + " JOIN \"User\" u ON u.id = a.\"subjectId\"" + w + " ORDER BY a.\"branchId\", a.\"subjectId\","
                + " a.\"computedAt\" DESC) x ORDER BY x.score DESC NULLS LAST, x.opportunities DESC").params(params));
        for (Map<String, Object> r : rows) {
            r.put("contributions", com.inventoryerp.lossprevention.application.LpJson.list(r.get("contributions")));
        }
        Object computedAt = rows.stream().map(r -> r.get("computedAt")).filter(java.util.Objects::nonNull)
                .max(Comparator.comparing(Object::toString)).orElse(null);
        return Obj.of("from", p.from(), "to", p.to(), "rows", rows, "computedAt", computedAt, "policyVersion",
                POLICY_VERSION, "note", NOTE);
    }

    /** For the nightly job: the last 30 days up to yesterday, every branch. */
    public Map<String, Object> computeRecent() {
        LocalDate to = BusinessZone.today().minusDays(1);
        return compute(new ReportQuery(to.minusDays(29).toString(), to.toString(), null), null);
    }
}
