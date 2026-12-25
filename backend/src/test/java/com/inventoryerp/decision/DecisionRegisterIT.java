package com.inventoryerp.decision;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.alerts.spi.AlertItem;
import com.inventoryerp.alerts.spi.AlertScan;
import com.inventoryerp.decision.application.DcJobRunner;
import com.inventoryerp.decision.application.DcReviewDueAlertSource;
import com.inventoryerp.decision.web.DecisionAnalysisController;
import com.inventoryerp.decision.web.DecisionRegisterController;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * DC-6 gate (ADR-S107) on a company with known books — 12 complete months of revenue 10 000, cost of sales 6 000
 * (variable), salaries 2 000 (fixed), so net profit is 2 000 a month and 24 000 over 12 months; cash 74 000:
 * hand-checked goal seek (one lever, several levers, out of reach), tornado, Monte Carlo reproducible by seed and
 * widened by correlation, capital allocation with the cash floor, the Action Board kept across runs, the Decision
 * Register life with separation of duties, the frozen baseline, actuals of a closed period and the review alert,
 * nothing written to the books, tenancy and permissions.
 */
class DecisionRegisterIT extends ApiTestSupport {

    static final int MONTHS = 12;

    @Autowired
    PostingService posting;

    @Autowired
    AccountResolverService accountResolver;

    @Autowired
    DcJobRunner runner;

    @Autowired
    DcReviewDueAlertSource reviewDue;

    @Autowired
    com.inventoryerp.decision.application.DcRetentionService retention;

    record Company(String org, String token, String code) {}

    Company co;
    LocalDate today;
    YearMonth start;

    @BeforeAll
    void company() {
        co = bootstrap("Register Co");
        today = LocalDate.now(ZoneOffset.UTC);
        start = YearMonth.from(today).minusMonths(MONTHS);
        Map<String, String> acc = accounts(co.org());
        post(co.org(), acc, start.atDay(1), "cash", "eq", 50_000);
        for (int i = 0; i < MONTHS; i++) {
            YearMonth m = start.plusMonths(i);
            post(co.org(), acc, m.atDay(5), "cash", "rev", 10_000);
            post(co.org(), acc, m.atDay(6), "cogs", "cash", 6_000);
            post(co.org(), acc, m.atDay(7), "salary", "cash", 2_000);
        }
    }

    Company bootstrap(String name) {
        String code = "dc6-" + UUID.randomUUID().toString().substring(0, 8);
        Res boot = call("POST", "/organizations/bootstrap", Map.of("organizationCode", code, "organizationName", name,
                "adminEmail", "owner@" + code + ".test", "adminFirstName", "Owner", "adminPassword", "Owner@12345",
                "timezone", "UTC"), (String) null);
        assertThat(boot.status()).as(boot.raw().body()).isEqualTo(201);
        return new Company(boot.body().get("organization").get("id").asString(), login(code, "owner@" + code
                + ".test", "Owner@12345"), code);
    }

    Map<String, String> accounts(String o) {
        return TenantContext.run(TenantContext.TenantStore.organization(o), () -> {
            Map<String, String> m = new HashMap<>();
            m.put("cash", accountResolver.ensureByCode("1105", "Test cash", "cash", null));
            m.put("eq", accountResolver.ensureByCode("3950", "Test capital", "equity", null));
            m.put("rev", accountResolver.ensureByCode("4950", "Test revenue", "revenue", null));
            m.put("cogs", accountResolver.ensureByCode("5050", "Test cost of sales", "cost_of_goods_sold", null));
            m.put("salary", accountResolver.ensureByCode("6940", "Test salaries", "operating_expense", null));
            return m;
        });
    }

    void post(String o, Map<String, String> a, LocalDate day, String debit, String credit, int amount) {
        Instant at = day.atTime(12, 0).toInstant(ZoneOffset.UTC);
        List<Line> lines = List.of(new Line(a.get(debit), amount, null, null, "dr", null, null, null),
                new Line(a.get(credit), null, amount, null, "cr", null, null, null));
        TenantContext.run(TenantContext.TenantStore.organization(o), () -> posting.post(new PostingRequest("GEN", at,
                "dc6", null, null, "test", UUID.randomUUID().toString(), null, null, null, null, null, lines)));
    }

    long booksRows() {
        return jdbc.sql("SELECT (SELECT count(*) FROM \"JournalEntry\") + (SELECT count(*) FROM \"JournalLine\")"
                + " + (SELECT count(*) FROM \"InventoryLedger\") + (SELECT count(*) FROM \"Payment\")"
                + " + (SELECT count(*) FROM \"Budget\")").query(Long.class).single();
    }

    void minimumCash(int v) {
        assertThat(call("PUT", "/decision/settings", Map.of("minimumCash", v), co.token()).status()).isEqualTo(200);
    }

    JsonNode drain(String tok, String jobId) {
        for (int i = 0; i < 20 && runner.runOnce(); i++) {
            // run what is queued
        }
        return call("GET", "/decision/jobs/" + jobId, null, tok).body();
    }

    void score(String tok) {
        drain(tok, "none");
        Res r = call("POST", "/decision/intelligence/runs", null, tok);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(202);
        JsonNode job = drain(tok, r.body().get("id").asString());
        assertThat(job.get("status").asString()).as(job.toString()).isEqualTo("done");
    }

    String user(String label, String... perms) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\") VALUES"
                + " (?, ?, ?, false, ?, now())").params(role, co.org(), "DC " + label, perms).update();
        String email = label + "-" + UUID.randomUUID().toString().substring(0, 6) + "@" + co.code() + ".test";
        createUser(co.org(), email, "Person@12345", role);
        return login(co.code(), email, "Person@12345");
    }

    static double num(JsonNode n) {
        return Double.parseDouble(n.asString());
    }

    static BigDecimal dec(JsonNode n) {
        return new BigDecimal(n.asString());
    }

    static JsonNode lever(JsonNode list, String type) {
        for (JsonNode l : list) {
            if (l.get("type").asString().equals(type)) {
                return l;
            }
        }
        return null;
    }

    static Map<String, Object> lever(String type) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        return m;
    }

    @Test
    @DisplayName("DC-GS / DC-SEN: goal seek per lever and combined, closest result out of reach, tornado by hand")
    void goalSeekAndSensitivity() {
        long books = booksRows();
        Res gs = call("POST", "/decision/analysis/goal-seek", Map.of("target", 36_000, "levers", List.of(lever(
                "volume_pct"), lever("price_pct"), lever("unit_cost_pct"), lever("fixed_cost_pct"))), co.token());
        assertThat(gs.status()).as(gs.raw().body()).isEqualTo(200);
        JsonNode g = gs.body();
        assertThat(num(g.get("baseline"))).isCloseTo(24_000, within(0.01));
        // net profit a month: 2 000 + 40 × volume % = 3 000 → 25 %; 2 000 + 100 × price % → 10 %;
        // 2 000 − 60 × unit cost % → −16.67 %; 2 000 − 20 × fixed cost % → −50 %
        assertThat(num(lever(g.get("levers"), "volume_pct").get("value"))).isCloseTo(25, within(0.001));
        assertThat(num(lever(g.get("levers"), "price_pct").get("value"))).isCloseTo(10, within(0.001));
        assertThat(num(lever(g.get("levers"), "unit_cost_pct").get("value"))).isCloseTo(-16.6667, within(0.001));
        assertThat(num(lever(g.get("levers"), "fixed_cost_pct").get("value"))).isCloseTo(-50, within(0.001));
        assertThat(lever(g.get("levers"), "volume_pct").get("status").asString()).isEqualTo("reached");
        JsonNode all = g.get("paths").get(0);
        assertThat(all.get("key").asString()).isEqualTo("all");
        assertThat(all.get("status").asString()).isEqualTo("reached");
        assertThat(num(all.get("metric"))).isCloseTo(36_000, within(1.0));
        assertThat(g.get("paths")).hasSize(3);

        JsonNode far = call("POST", "/decision/analysis/goal-seek", Map.of("target", 1_000_000, "levers", List.of(
                lever("volume_pct"))), co.token()).body();
        JsonNode v = lever(far.get("levers"), "volume_pct");
        assertThat(v.get("status").asString()).isEqualTo("closest");
        assertThat(v.get("binding").asString()).isEqualTo("upper");
        assertThat(num(v.get("value"))).isEqualTo(100);
        assertThat(num(v.get("metric"))).isCloseTo(72_000, within(0.01)); // 12 × (2 000 + 4 000)

        Res bad = call("POST", "/decision/analysis/goal-seek", Map.of("target", 1, "levers", List.of(Map.of("type",
                "volume_pct", "min", 10, "max", 5))), co.token());
        assertThat(bad.status()).isEqualTo(400);

        JsonNode t = call("POST", "/decision/analysis/sensitivity", Map.of("levers", List.of(lever("volume_pct"),
                lever("price_pct"))), co.token()).body();
        JsonNode first = t.get("rows").get(0);
        assertThat(first.get("type").asString()).as("price swings most").isEqualTo("price_pct");
        assertThat(num(first.get("low"))).isCloseTo(12_000, within(0.01));
        assertThat(num(first.get("high"))).isCloseTo(36_000, within(0.01));
        JsonNode second = t.get("rows").get(1);
        assertThat(num(second.get("low"))).isCloseTo(19_200, within(0.01));
        assertThat(num(second.get("swing"))).isCloseTo(9_600, within(0.01));
        assertThat(booksRows()).as("nothing posted").isEqualTo(books);
    }

    Map<String, Object> mcBody(double rho) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("iterations", 2000);
        body.put("seed", 7);
        body.put("variables", List.of(Map.of("key", "volume_pct", "dist", "triangular", "min", -20, "mode", 0, "max",
                20), Map.of("key", "price_pct", "dist", "normal", "mean", 0, "sd", 5)));
        body.put("correlations", List.of(List.of(1, rho), List.of(rho, 1)));
        return body;
    }

    JsonNode monteCarlo(double rho) {
        Res r = call("POST", "/decision/analysis/monte-carlo", mcBody(rho), co.token());
        assertThat(r.status()).as(r.raw().body()).isEqualTo(202);
        JsonNode job = drain(co.token(), r.body().get("id").asString());
        assertThat(job.get("status").asString()).as(job.toString()).isEqualTo("done");
        return job.get("result");
    }

    @Test
    @DisplayName("DC-MC: same seed → same result; correlation widens the range; contradictory matrix refused")
    void monteCarlo() {
        minimumCash(0);
        long books = booksRows();
        long t0 = System.nanoTime();
        JsonNode a = monteCarlo(0.9);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        JsonNode b = monteCarlo(0.9);
        assertThat(a.get("p50").asString()).isEqualTo(b.get("p50").asString());
        assertThat(a.get("p10").asString()).isEqualTo(b.get("p10").asString());
        assertThat(num(a.get("baseline"))).isCloseTo(24_000, within(0.01));
        assertThat(num(a.get("p50"))).isBetween(23_000.0, 25_000.0);
        assertThat(num(a.get("p10"))).isLessThan(num(a.get("p50")));
        assertThat(num(a.get("p90"))).isGreaterThan(num(a.get("p50")));
        assertThat(num(a.get("chanceCashBelowMinimum"))).isZero();
        JsonNode indep = monteCarlo(0);
        double wide = num(a.get("p90")) - num(a.get("p10"));
        double narrow = num(indep.get("p90")) - num(indep.get("p10"));
        assertThat(wide).as("volume and price moving together spread the result more").isGreaterThan(narrow * 1.1);
        assertThat(ms).as("2 000 iterations").isLessThan(60_000);

        Map<String, Object> bad = mcBody(0.5);
        bad.put("variables", List.of(Map.of("key", "volume_pct", "dist", "normal", "mean", 0, "sd", 1), Map.of("key",
                "price_pct", "dist", "normal", "mean", 0, "sd", 1), Map.of("key", "inflation_pct", "dist", "normal",
                        "mean", 0, "sd", 1)));
        bad.put("correlations", List.of(List.of(1, 0.9, -0.9), List.of(0.9, 1, 0.9), List.of(-0.9, 0.9, 1)));
        Res r = call("POST", "/decision/analysis/monte-carlo", bad, co.token());
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.raw().body()).contains("positive semi-definite");
        assertThat(booksRows()).isEqualTo(books);
    }

    @Test
    @DisplayName("DC-OPT: hand-checked allocation; the cash floor caps the capital")
    void allocation() {
        Map<String, Object> stock = Map.of("key", "stock", "curve", List.of(List.of(40, 20), List.of(100, 32)),
                "downside", 0.1);
        Map<String, Object> mkt = Map.of("key", "marketing", "curve", List.of(List.of(100, 30)), "downside", 0.5);
        JsonNode r = call("POST", "/decision/analysis/allocation", Map.of("capital", 100, "step", 10, "options",
                List.of(stock, mkt)), co.token()).body();
        assertThat(num(r.get("result").get("allocation").get("stock"))).isEqualTo(40);
        assertThat(num(r.get("result").get("allocation").get("marketing"))).isEqualTo(60);
        assertThat(num(r.get("result").get("expected"))).isCloseTo(38, within(1e-9));

        minimumCash(70_000); // cash 74 000 → 4 000 may be invested
        JsonNode capped = call("POST", "/decision/analysis/allocation", Map.of("capital", 100_000, "useCash", true,
                "options", List.of(Map.of("key", "a", "curve", List.of(List.of(100_000, 10_000))))), co.token()).body();
        assertThat(num(capped.get("available"))).isCloseTo(4_000, within(0.01));
        assertThat(num(capped.get("result").get("allocation").get("a"))).isCloseTo(4_000, within(0.01));
        minimumCash(80_000);
        assertThat(call("POST", "/decision/analysis/allocation", Map.of("capital", 100_000, "useCash", true,
                "options", List.of(Map.of("key", "a", "curve", List.of(List.of(100_000, 10_000))))), co.token())
                .status()).as("nothing above the minimum cash").isEqualTo(400);
        minimumCash(0);
    }

    @Test
    @DisplayName("DC-ACT: cash warning becomes a ranked recommendation; dismissal kept across runs; registered once")
    void actionBoard() {
        minimumCash(80_000);
        score(co.token());
        JsonNode board = call("GET", "/decision/actions", null, co.token()).body();
        JsonNode cash = null;
        for (JsonNode i : board.get("items")) {
            if (i.get("action").asString().equals("protect_cash")) {
                cash = i;
            }
        }
        assertThat(cash).as(board.toString()).isNotNull();
        assertThat(dec(cash.get("impact"))).isEqualByComparingTo("6000.00");
        assertThat(cash.get("urgency").asString()).isEqualTo("critical");
        assertThat(cash.get("confidence").asString()).isEqualTo("high");
        // 100 × 1 + 10 × log10(6 001) = 137.7822
        assertThat(dec(cash.get("rank"))).isEqualByComparingTo("137.7822");
        String id = cash.get("id").asString();

        assertThat(call("PUT", "/decision/actions/" + id + "/status", Map.of("status", "dismissed"), co.token())
                .status()).as("a reason is needed").isEqualTo(400);
        assertThat(call("PUT", "/decision/actions/" + id + "/status", Map.of("status", "dismissed", "note",
                "Owner loan arrives next week"), co.token()).status()).isEqualTo(200);
        score(co.token());
        JsonNode dismissed = call("GET", "/decision/actions?status=dismissed", null, co.token()).body();
        assertThat(dismissed.get("items")).anySatisfy(i -> {
            assertThat(i.get("id").asString()).isEqualTo(id);
            assertThat(i.get("active").asBoolean()).isTrue();
        });
        assertThat(call("PUT", "/decision/actions/" + id + "/status", Map.of("status", "proposed"), co.token())
                .status()).isEqualTo(200);

        Res d = call("POST", "/decision/decisions", Map.of("title", "Arrange an overdraft", "recommendationId", id,
                "metrics", List.of(Map.of("metric", "net_profit", "month", YearMonth.from(today).plusMonths(1)
                        .toString(), "expected", 1900))), co.token());
        assertThat(d.status()).as(d.raw().body()).isEqualTo(201);
        assertThat(call("GET", "/decision/actions?status=registered", null, co.token()).body().get("items"))
                .anySatisfy(i -> assertThat(i.get("decisionId").asString()).isEqualTo(d.body().get("decision").get(
                        "id").asString()));
        assertThat(call("POST", "/decision/decisions", Map.of("title", "Again", "recommendationId", id), co.token())
                .status()).isEqualTo(409);

        // DC-RET-4: stale inactive advice goes; a registered one stays
        jdbc.sql("UPDATE \"DcRecommendation\" SET active = false, \"updatedAt\" = now() - interval '400 days' WHERE"
                + " \"organizationId\" = ?").param(co.org()).update();
        TenantContext.run(TenantContext.TenantStore.organization(co.org()), () -> retention.purge());
        assertThat(jdbc.sql("SELECT status FROM \"DcRecommendation\" WHERE \"organizationId\" = ?").param(co.org())
                .query(String.class).list()).containsExactly("registered");
        minimumCash(0);
    }

    @Test
    @DisplayName("DC-DEC: life of a decision, separation of duties, frozen baseline, closed-period actuals, alert")
    void decisionRegister() {
        long books = booksRows();
        // from a scenario: volume +10 % for 3 months → net profit 2 400 a month against 2 000 without
        Res sc = call("POST", "/decision/scenarios", Map.of("name", "Grow 10 %", "kind", "business", "business", Map.of(
                "horizonMonths", 3, "drivers", List.of(Map.of("type", "volume_pct", "value", 10)))), co.token());
        assertThat(sc.status()).as(sc.raw().body()).isEqualTo(201);
        String scenarioId = sc.body().get("scenario").get("id").asString();
        Res run = call("POST", "/decision/scenarios/" + scenarioId + "/run", null, co.token());
        assertThat(run.status()).as(run.raw().body()).isEqualTo(201);
        Res created = call("POST", "/decision/decisions", Map.of("title", "Grow volume 10 %", "justification",
                "Second delivery van", "scenarioRunId", run.body().get("id").asString(), "reviewDate", today.toString(),
                "implementationDate", today.toString()), co.token());
        assertThat(created.status()).as(created.raw().body()).isEqualTo(201);
        String id = created.body().get("decision").get("id").asString();
        JsonNode metrics = created.body().get("metrics");
        assertThat(metrics).hasSize(12); // 3 months × 4 metrics
        JsonNode np = null;
        for (JsonNode m : metrics) {
            if (m.get("metric").asString().equals("net_profit") && np == null) {
                np = m;
            }
        }
        assertThat(dec(np.get("expected"))).isEqualByComparingTo("2400.00");
        assertThat(np.get("baseline").isNull()).as("frozen only at approval").isTrue();

        assertThat(call("POST", "/decision/decisions/" + id + "/submit", null, co.token()).status()).isEqualTo(200);
        Res self = call("POST", "/decision/decisions/" + id + "/approve", Map.of(), co.token());
        assertThat(self.status()).as("the submitter cannot approve").isEqualTo(403);
        assertThat(self.raw().body()).contains("cannot approve or reject");

        String approver = user("approver", "decision:view", "decision:finance", "decision:approve");
        Res ok = call("POST", "/decision/decisions/" + id + "/approve", Map.of("note", "Go"), approver);
        assertThat(ok.status()).as(ok.raw().body()).isEqualTo(200);
        assertThat(ok.body().get("decision").get("status").asString()).isEqualTo("approved");
        for (JsonNode m : ok.body().get("metrics")) {
            if (m.get("metric").asString().equals("net_profit")) {
                assertThat(dec(m.get("baseline"))).isEqualByComparingTo("2000.00");
                assertThat(m.get("baselineSource").asString()).startsWith("scenario_run:");
            }
        }
        JsonNode totals = null;
        for (JsonNode t : ok.body().get("totals")) {
            if (t.get("metric").asString().equals("net_profit")) {
                totals = t;
            }
        }
        assertThat(dec(totals.get("expectedLift"))).isEqualByComparingTo("1200.00"); // 3 × 400

        assertThat(call("POST", "/decision/decisions/" + id + "/implement", null, approver).status()).isEqualTo(200);
        List<AlertItem> due = TenantContext.run(TenantContext.TenantStore.organization(co.org()),
                () -> reviewDue.collect(new AlertScan(co.org(), today, null)));
        assertThat(due).anySatisfy(a -> assertThat(a.subjectKey()).isEqualTo("decision:" + id));
        assertThat(call("POST", "/decision/decisions/" + id + "/review", Map.of("outcome", ""), approver).status())
                .isEqualTo(400);
        assertThat(call("POST", "/decision/decisions/" + id + "/review", Map.of("outcome", "Too early to tell",
                "lessons", "Review again next quarter"), approver).status()).isEqualTo(200);

        // a decision about months already closed: actuals come from the books at review
        String m1 = YearMonth.from(today).minusMonths(2).toString();
        String m2 = YearMonth.from(today).minusMonths(1).toString();
        Res past = call("POST", "/decision/decisions", Map.of("title", "Price list 2026", "metrics", List.of(Map.of(
                "metric", "net_profit", "month", m1, "expected", 2500), Map.of("metric", "net_profit", "month", m2,
                        "expected", 2500))), co.token());
        String pid = past.body().get("decision").get("id").asString();
        call("POST", "/decision/decisions/" + pid + "/submit", null, co.token());
        call("POST", "/decision/decisions/" + pid + "/approve", null, approver);
        JsonNode live = call("GET", "/decision/decisions/" + pid, null, co.token()).body();
        assertThat(live.get("metrics")).allSatisfy(m -> {
            assertThat(dec(m.get("actual"))).isEqualByComparingTo("2000.00");
            assertThat(m.get("actualFrozen").asBoolean()).isFalse();
            assertThat(dec(m.get("variance"))).isEqualByComparingTo("-500.00");
        });
        call("POST", "/decision/decisions/" + pid + "/implement", Map.of("date", m1 + "-01"), approver);
        JsonNode reviewed = call("POST", "/decision/decisions/" + pid + "/review", Map.of("outcome",
                "Margins held, volume did not grow"), approver).body();
        assertThat(reviewed.get("metrics")).allSatisfy(m -> assertThat(m.get("actualFrozen").asBoolean()).isTrue());
        assertThat(dec(reviewed.get("totals").get(0).get("actual"))).isEqualByComparingTo("4000.00");
        assertThat(reviewed.get("totals").get(0).get("monthsWithActual").asInt()).isEqualTo(2);
        assertThat(reviewed.get("allowed")).isEmpty();

        assertThat(call("POST", "/decision/decisions/" + pid + "/cancel", null, co.token()).status())
                .as("reviewed cannot be cancelled").isEqualTo(409);
        assertThat(call("POST", "/decision/decisions", Map.of("title", "x", "metrics", List.of(Map.of("metric",
                "net_profit", "month", "2026-13", "expected", 1))), co.token()).status()).isEqualTo(400);
        assertThat(call("POST", "/decision/decisions", Map.of("title", "x", "ownerId", "nobody"), co.token())
                .status()).isEqualTo(400);

        // a reader with decision:view only sees the decision but not its figures; cannot analyse
        String viewer = user("viewer", "decision:view");
        JsonNode seen = call("GET", "/decision/decisions/" + pid, null, viewer).body();
        assertThat(seen.get("valuesVisible").asBoolean()).isFalse();
        assertThat(seen.get("metrics")).isEmpty();
        assertThat(call("POST", "/decision/analysis/sensitivity", Map.of("levers", List.of(lever("price_pct"))),
                viewer).status()).isEqualTo(403);

        // another company sees none of it
        Company other = bootstrap("Other Co");
        assertThat(call("GET", "/decision/decisions/" + pid, null, other.token()).status()).isEqualTo(404);
        assertThat(call("GET", "/decision/decisions", null, other.token()).body()).isEmpty();
        assertThat(booksRows()).as("nothing posted").isEqualTo(books);
    }

    @Test
    @DisplayName("DC-DEC-3: with an approval workflow for decisions, the approvals inbox decides")
    void approvalsInbox() {
        Res wf = call("POST", "/approval-workflows", Map.of("name", "Decisions " + UUID.randomUUID().toString()
                .substring(0, 6), "entityType", "decision", "steps", List.of(Map.of("stepOrder", 1, "name", "Board",
                        "approverPermissions", List.of("decision:approve"), "requiredCount", 1))), co.token());
        assertThat(wf.status()).as(wf.raw().body()).isEqualTo(201);
        String wfId = wf.body().get("id").asString();
        try {
            String m = YearMonth.from(today).plusMonths(1).toString();
            String id = call("POST", "/decision/decisions", Map.of("title", "Open on Sundays", "metrics", List.of(Map
                    .of("metric", "net_profit", "month", m, "expected", 2600))), co.token()).body().get("decision")
                    .get("id").asString();
            JsonNode sub = call("POST", "/decision/decisions/" + id + "/submit", null, co.token()).body();
            assertThat(sub.get("approvalPending").asBoolean()).as(sub.toString()).isTrue();
            String req = sub.get("approvalRequestId").asString();
            String approver = user("board", "decision:view", "decision:finance", "decision:approve");
            JsonNode seen = call("GET", "/decision/decisions/" + id, null, approver).body();
            assertThat(seen.get("allowed")).noneSatisfy(a -> assertThat(a.asString()).isEqualTo("approve"));
            Res direct = call("POST", "/decision/decisions/" + id + "/approve", Map.of(), approver);
            assertThat(direct.status()).as("approved in the inbox, not here").isEqualTo(409);
            Res decided = call("POST", "/approvals/" + req + "/decide", Map.of("status", "approved", "comment",
                    "Board agrees"), approver);
            assertThat(decided.status()).as(decided.raw().body()).isLessThan(300);
            drainOutboxFully();
            JsonNode after = call("GET", "/decision/decisions/" + id, null, co.token()).body();
            assertThat(after.get("decision").get("status").asString()).isEqualTo("approved");
            assertThat(after.get("decisionNote").asString()).isEqualTo("Board agrees");
            assertThat(after.get("approvalPending").asBoolean()).isFalse();
        } finally {
            assertThat(call("DELETE", "/approval-workflows/" + wfId, null, co.token()).status()).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("Authorization matrix: every analysis, action and decision route refuses a user without the permission")
    void authorization() {
        assertThat(assertAuthorizationMatrix(DecisionAnalysisController.class)).isGreaterThanOrEqualTo(1);
        assertThat(assertAuthorizationMatrix(DecisionRegisterController.class)).isGreaterThanOrEqualTo(1);
    }
}
