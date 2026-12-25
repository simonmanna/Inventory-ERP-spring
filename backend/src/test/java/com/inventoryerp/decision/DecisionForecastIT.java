package com.inventoryerp.decision;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.alerts.spi.AlertItem;
import com.inventoryerp.alerts.spi.AlertScan;
import com.inventoryerp.decision.application.DcForecastDriftAlertSource;
import com.inventoryerp.decision.application.DcJobRunner;
import com.inventoryerp.decision.application.DcJobs;
import com.inventoryerp.decision.web.DecisionForecastController;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * DC-3 gate (ADR-S107): forecasts run as a job, from 30 months of seasonal postings; leases taken over cannot write;
 * actuals of ended months are recorded and drift raises an alert; a company with little history gets no figures;
 * nothing is posted.
 */
class DecisionForecastIT extends ApiTestSupport {

    static final int MONTHS = 30;
    static final int[] SEASON = {0, 50, 100, 150, 100, 50, 0, -50, -100, -150, -100, -50};

    @Autowired
    PostingService posting;

    @Autowired
    AccountResolverService accountResolver;

    @Autowired
    DcJobRunner runner;

    @Autowired
    DcJobs jobs;

    @Autowired
    DcForecastDriftAlertSource driftAlerts;

    String org;
    String token;
    Map<String, String> acc;
    LocalDate today;
    YearMonth start;
    YearMonth lastComplete;
    int[] revenue = new int[MONTHS];

    /** Revenue of month i: trend, season and a fixed disturbance; a multiple of 5 so 40 % is whole. */
    static int revenue(int i) {
        return 1000 + 10 * i + SEASON[i % 12] + (int) (((i * 7919L) % 13 - 6) * 5);
    }

    @BeforeAll
    void company() {
        Company c = bootstrap("Forecast Co");
        org = c.org();
        token = c.token();
        today = LocalDate.now(ZoneOffset.UTC);
        start = YearMonth.from(today).minusMonths(MONTHS);
        lastComplete = today.equals(YearMonth.from(today).atEndOfMonth()) ? YearMonth.from(today)
                : YearMonth.from(today).minusMonths(1);
        acc = accounts(org);
        post(org, acc, start.atDay(1), "cash", "eq", 50_000);
        for (int i = 0; i < MONTHS; i++) {
            revenue[i] = revenue(i);
            YearMonth m = start.plusMonths(i);
            post(org, acc, m.atDay(5), "cash", "rev", revenue[i]);
            post(org, acc, m.atDay(6), "cogs", "cash", revenue[i] * 2 / 5);
            post(org, acc, m.atDay(7), "opex", "cash", 300);
        }
    }

    record Company(String org, String token) {}

    Company bootstrap(String name) {
        String code = "dc3-" + UUID.randomUUID().toString().substring(0, 8);
        Res boot = call("POST", "/organizations/bootstrap", Map.of("organizationCode", code, "organizationName", name,
                "adminEmail", "owner@" + code + ".test", "adminFirstName", "Owner", "adminPassword", "Owner@12345",
                "timezone", "UTC"), (String) null);
        assertThat(boot.status()).as(boot.raw().body()).isEqualTo(201);
        return new Company(boot.body().get("organization").get("id").asString(), login(code, "owner@" + code
                + ".test", "Owner@12345"));
    }

    Map<String, String> accounts(String o) {
        return TenantContext.run(TenantContext.TenantStore.organization(o), () -> {
            Map<String, String> m = new HashMap<>();
            m.put("cash", accountResolver.ensureByCode("1105", "Test cash", "cash", null));
            m.put("eq", accountResolver.ensureByCode("3950", "Test capital", "equity", null));
            m.put("rev", accountResolver.ensureByCode("4950", "Test revenue", "revenue", null));
            m.put("cogs", accountResolver.ensureByCode("5050", "Test cost of sales", "cost_of_goods_sold", null));
            m.put("opex", accountResolver.ensureByCode("6950", "Test overhead", "operating_expense", null));
            return m;
        });
    }

    void post(String o, Map<String, String> a, LocalDate day, String debit, String credit, int amount) {
        Instant at = day.atTime(12, 0).toInstant(ZoneOffset.UTC);
        List<Line> lines = List.of(new Line(a.get(debit), amount, null, null, "dr", null, null, null),
                new Line(a.get(credit), null, amount, null, "cr", null, null, null));
        TenantContext.run(TenantContext.TenantStore.organization(o), () -> posting.post(new PostingRequest("GEN", at,
                "dc3", null, null, "test", UUID.randomUUID().toString(), null, null, null, null, null, lines)));
    }

    long booksRows() {
        return jdbc.sql("SELECT (SELECT count(*) FROM \"JournalEntry\") + (SELECT count(*) FROM \"JournalLine\")"
                + " + (SELECT count(*) FROM \"InventoryLedger\") + (SELECT count(*) FROM \"Payment\")")
                .query(Long.class).single();
    }

    void drain() {
        for (int i = 0; i < 20 && runner.runOnce(); i++) {
            // run every queued job
        }
    }

    /** Queues a forecast of the company and runs it; returns the job. */
    JsonNode forecast(String tok) {
        drain();
        Res r = call("POST", "/decision/forecasts/runs", Map.of(), tok);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(202);
        String id = r.body().get("id").asString();
        drain();
        Res j = call("GET", "/decision/jobs/" + id, null, tok);
        assertThat(j.status()).isEqualTo(200);
        assertThat(j.body().get("status").asString()).as(j.raw().body()).isEqualTo("done");
        return j.body();
    }

    static JsonNode series(JsonNode overview, String key) {
        for (JsonNode s : overview.get("series")) {
            if (s.get("seriesKey").asString().equals(key)) {
                return s;
            }
        }
        throw new AssertionError("no series " + key + " in " + overview);
    }

    static BigDecimal dec(JsonNode n) {
        return new BigDecimal(n.asString());
    }

    @Test
    @DisplayName("DC-JOB-1, DC-FC-1..8: a queued forecast job runs every series; one job at a time; nothing posted")
    void forecastJob() {
        drain();
        long books = booksRows();
        Res queued = call("POST", "/decision/forecasts/runs", Map.of("horizonMonths", 12), token);
        assertThat(queued.status()).as(queued.raw().body()).isEqualTo(202);
        assertThat(queued.body().get("status").asString()).isEqualTo("queued");
        assertThat(queued.body().get("params").get("horizonMonths").asInt()).isEqualTo(12);
        Res again = call("POST", "/decision/forecasts/runs", Map.of(), token);
        assertThat(again.status()).isEqualTo(409);
        assertThat(again.raw().body()).contains("A forecast run is already queued or running");
        assertThat(call("POST", "/decision/forecasts/runs", Map.of("horizonMonths", 25), token).status())
                .isEqualTo(400);
        String jobId = queued.body().get("id").asString();
        drain();
        JsonNode job = call("GET", "/decision/jobs/" + jobId, null, token).body();
        assertThat(job.get("status").asString()).as(job.toString()).isEqualTo("done");
        assertThat(job.get("result").get("series").asInt()).isGreaterThanOrEqualTo(5);

        JsonNode overview = call("GET", "/decision/forecasts", null, token).body();
        assertThat(overview.get("lastJob").get("id").asString()).isEqualTo(jobId);
        JsonNode rev = series(overview, "revenue");
        assertThat(rev.get("reliability").asString()).as(rev.toString()).isNotEqualTo("withheld");
        assertThat(rev.get("method").asString()).isNotBlank();
        assertThat(rev.get("firstMonth").asString()).isEqualTo(lastComplete.plusMonths(1).toString());
        assertThat(rev.get("points")).hasSize(12);
        for (JsonNode p : rev.get("points")) {
            assertThat(dec(p.get("lo95"))).isLessThanOrEqualTo(dec(p.get("lo80")));
            assertThat(dec(p.get("lo80"))).isLessThanOrEqualTo(dec(p.get("point")));
            assertThat(dec(p.get("point"))).isLessThanOrEqualTo(dec(p.get("hi80")));
            assertThat(dec(p.get("hi80"))).isLessThanOrEqualTo(dec(p.get("hi95")));
            assertThat(dec(p.get("lo95")).signum()).isGreaterThanOrEqualTo(0);
        }
        JsonNode hist = rev.get("history");
        JsonNode histMonths = rev.get("historyMonths");
        assertThat(histMonths.get(histMonths.size() - 1).asString()).isEqualTo(lastComplete.toString());
        if (lastComplete.equals(start.plusMonths(MONTHS - 1))) {
            assertThat(dec(hist.get(hist.size() - 1))).isEqualByComparingTo(String.valueOf(revenue[MONTHS - 1]));
            JsonNode gp = series(overview, "gross_profit");
            assertThat(dec(gp.get("history").get(gp.get("history").size() - 1)))
                    .isEqualByComparingTo(String.valueOf(revenue[MONTHS - 1] - revenue[MONTHS - 1] * 2 / 5));
        }
        int cash = 50_000;
        for (int r : revenue) {
            cash += r - r * 2 / 5 - 300;
        }
        JsonNode cashSeries = series(overview, "cash");
        JsonNode ch = cashSeries.get("history");
        assertThat(dec(ch.get(ch.size() - 1))).as("month-end cash = capital + Σ(revenue − cost − overhead)")
                .isEqualByComparingTo(String.valueOf(cash));

        String runId = rev.get("runId").asString();
        JsonNode detail = call("GET", "/decision/forecasts/runs/" + runId, null, token).body();
        assertThat(detail.get("result").get("tried")).hasSize(5);
        assertThat(detail.get("result").get("backtestOrigins").asInt()).isEqualTo(MONTHS - 24);
        assertThat(detail.get("summary").get("accuracy")).isNotEmpty();
        JsonNode verify = call("POST", "/decision/forecasts/runs/" + runId + "/verify", null, token).body();
        assertThat(verify.get("intact").asBoolean()).as(verify.toString()).isTrue();
        assertThat(booksRows()).as("DC-RULE-1: no ledger, stock or payment rows").isEqualTo(books);
    }

    @Test
    @DisplayName("DC-JOB-3, DC-JOB-4: an expired lease goes back to the queue; the old worker cannot write")
    void leaseTakeover() {
        drain();
        Res queued = call("POST", "/decision/forecasts/runs", Map.of("horizonMonths", 3), token);
        assertThat(queued.status()).as(queued.raw().body()).isEqualTo(202);
        String id = queued.body().get("id").asString();
        DcJobs.Claimed first = jobs.claim().orElseThrow();
        assertThat(first.id()).isEqualTo(id);
        jdbc.sql("UPDATE \"DcJob\" SET \"leaseExpiresAt\" = CURRENT_TIMESTAMP - interval '1 minute' WHERE id = ?")
                .params(id).update();
        assertThat(jobs.recover()).isGreaterThanOrEqualTo(1);
        DcJobs.Claimed second = jobs.claim().orElseThrow();
        assertThat(second.id()).isEqualTo(id);
        assertThat(second.token()).isNotEqualTo(first.token());

        runner.run(first);
        assertThat(jdbc.sql("SELECT count(*) FROM \"DcForecastRun\" WHERE \"jobId\" = ?").params(id).query(Long.class)
                .single()).as("the stale worker wrote nothing").isZero();
        assertThat(jdbc.sql("SELECT status FROM \"DcJob\" WHERE id = ?").params(id).query(String.class).single())
                .isEqualTo("running");

        runner.run(second);
        assertThat(jdbc.sql("SELECT count(*) FROM \"DcForecastRun\" WHERE \"jobId\" = ?").params(id).query(Long.class)
                .single()).isPositive();
        JsonNode job = call("GET", "/decision/jobs/" + id, null, token).body();
        assertThat(job.get("status").asString()).isEqualTo("done");
        assertThat(job.get("attempts").asInt()).isEqualTo(2);
    }

    @Test
    @DisplayName("DC-JOB-3: a job whose lease expires three times fails")
    void failsAfterThreeAttempts() {
        drain();
        Res queued = call("POST", "/decision/forecasts/runs", Map.of(), token);
        assertThat(queued.status()).as(queued.raw().body()).isEqualTo(202);
        String id = queued.body().get("id").asString();
        for (int i = 0; i < DcJobs.MAX_ATTEMPTS; i++) {
            assertThat(jobs.claim().orElseThrow().id()).isEqualTo(id);
            jdbc.sql("UPDATE \"DcJob\" SET \"leaseExpiresAt\" = CURRENT_TIMESTAMP - interval '1 minute' WHERE id = ?")
                    .params(id).update();
            jobs.recover();
        }
        JsonNode job = call("GET", "/decision/jobs/" + id, null, token).body();
        assertThat(job.get("status").asString()).isEqualTo("failed");
        assertThat(job.get("error").asString()).isEqualTo("The job did not finish in time");
    }

    @Test
    @DisplayName("DC-FC-9, DC-FC-10: actuals of ended months are recorded; three misses in a row raise a drift alert")
    void actualsAndDrift() {
        forecast(token);
        JsonNode rev = series(call("GET", "/decision/forecasts", null, token).body(), "revenue");
        String runId = rev.get("runId").asString();
        // Pretend the run was made three months ago with a forecast of 1 for each of the last three ended months.
        for (int k = 1; k <= 3; k++) {
            jdbc.sql("UPDATE \"DcForecastPoint\" SET month = ?, point = 1, lo80 = 1, hi80 = 1, lo95 = 1, hi95 = 1"
                    + " WHERE \"runId\" = ? AND ahead = ?").params(lastComplete.minusMonths(3 - k).toString(), runId, k)
                    .update();
        }
        JsonNode job = forecast(token);
        assertThat(job.get("result").get("actualsRecorded").asInt()).isGreaterThanOrEqualTo(3);

        JsonNode detail = call("GET", "/decision/forecasts/runs/" + runId, null, token).body();
        assertThat(detail.get("actuals")).hasSize(3);
        JsonNode monitoring = call("GET", "/decision/forecasts/monitoring", null, token).body();
        JsonNode m = null;
        for (JsonNode x : monitoring) {
            if (x.get("seriesKey").asString().equals("revenue")) {
                m = x;
            }
        }
        assertThat(m).as(monitoring.toString()).isNotNull();
        assertThat(m.get("months")).hasSize(3);
        for (JsonNode t : m.get("months")) {
            int i = (int) java.time.temporal.ChronoUnit.MONTHS.between(start, YearMonth.parse(t.get("month").asString()));
            int expected = i >= 0 && i < MONTHS ? revenue[i] : 0;
            assertThat(dec(t.get("actual"))).isEqualByComparingTo(String.valueOf(expected));
            assertThat(t.get("inside80").asBoolean()).isFalse();
        }
        assertThat(m.get("drift").asBoolean()).isTrue();

        List<AlertItem> alerts = TenantContext.run(TenantContext.TenantStore.organization(org),
                () -> driftAlerts.collect(new AlertScan(org, today, null)));
        assertThat(alerts).anySatisfy(a -> {
            assertThat(a.subjectKey()).isEqualTo("revenue:" + lastComplete);
            assertThat(a.link()).isEqualTo("/decision/forecasts");
            assertThat(a.severity()).isEqualTo(AlertItem.WARNING);
        });
    }

    @Test
    @DisplayName("DC-FC-8: a company with two months of books gets no figures; other companies' runs are not found")
    void withheldAndIsolated() {
        Company small = bootstrap("Young Co");
        Map<String, String> a = accounts(small.org());
        YearMonth m = YearMonth.from(today).minusMonths(2);
        post(small.org(), a, m.atDay(3), "cash", "rev", 500);
        post(small.org(), a, m.plusMonths(1).atDay(3), "cash", "rev", 700);
        forecast(small.token());
        JsonNode overview = call("GET", "/decision/forecasts", null, small.token()).body();
        assertThat(overview.get("series")).isNotEmpty();
        for (JsonNode s : overview.get("series")) {
            assertThat(s.get("reliability").asString()).as(s.toString()).isEqualTo("withheld");
            assertThat(s.get("points")).isEmpty();
            assertThat(s.get("reasons").toString()).containsAnyOf("INSUFFICIENT_HISTORY", "DATA_GRADE_D");
        }
        String mine = series(call("GET", "/decision/forecasts", null, small.token()).body(), "revenue").get("runId")
                .asString();
        assertThat(call("GET", "/decision/forecasts/runs/" + mine, null, token).status()).isEqualTo(404);
        assertThat(call("POST", "/decision/forecasts/runs/" + mine + "/verify", null, token).status()).isEqualTo(404);
    }

    @Test
    @DisplayName("Authorization matrix: every forecast route refuses a user without the permissions")
    void authorization() {
        assertThat(assertAuthorizationMatrix(DecisionForecastController.class)).isGreaterThanOrEqualTo(1);
    }
}
