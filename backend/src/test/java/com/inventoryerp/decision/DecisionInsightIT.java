package com.inventoryerp.decision;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.alerts.spi.AlertItem;
import com.inventoryerp.alerts.spi.AlertScan;
import com.inventoryerp.decision.application.DcJobRunner;
import com.inventoryerp.decision.application.DcWarningAlertSource;
import com.inventoryerp.decision.web.DecisionInsightController;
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
 * DC-5 gate (ADR-S107): an expense spike found and explained, nothing found below the minimum sample, the health
 * scorecard recomputed by hand from its KPIs, weights changing the score as documented, the cash warning raised as an
 * alert, readers without the finance permission seeing no figures, nothing posted, tenancy and permissions.
 */
class DecisionInsightIT extends ApiTestSupport {

    static final int MONTHS = 14;
    /** Noise on the rent of complete month i (the last one is the spike). */
    static final int[] NOISE = {0, 0, 10, -10, 20, -20, 0, 5, -5, 15, -15, 10, -10};

    @Autowired
    PostingService posting;

    @Autowired
    AccountResolverService accountResolver;

    @Autowired
    DcJobRunner runner;

    @Autowired
    DcWarningAlertSource warnings;

    record Company(String org, String token, String code) {}

    Company co;
    Map<String, String> acc;
    LocalDate today;
    YearMonth start;

    @BeforeAll
    void company() {
        co = bootstrap("Insight Co");
        today = LocalDate.now(ZoneOffset.UTC);
        start = YearMonth.from(today).minusMonths(MONTHS);
        acc = accounts(co.org());
        post(co.org(), acc, start.atDay(1), "cash", "eq", 50_000);
        for (int i = 0; i < MONTHS; i++) {
            YearMonth m = start.plusMonths(i);
            post(co.org(), acc, m.atDay(5), "cash", "rev", 10_000);
            post(co.org(), acc, m.atDay(6), "cogs", "cash", 6_000);
            post(co.org(), acc, m.atDay(7), "salary", "cash", 2_500);
            post(co.org(), acc, m.atDay(8), "rent", "cash", i == MONTHS - 1 ? 3_000 : 1_000 + NOISE[i]);
        }
    }

    Company bootstrap(String name) {
        String code = "dc5-" + UUID.randomUUID().toString().substring(0, 8);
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
            m.put("rent", accountResolver.ensureByCode("6950", "Test rent", "operating_expense", null));
            return m;
        });
    }

    void post(String o, Map<String, String> a, LocalDate day, String debit, String credit, int amount) {
        Instant at = day.atTime(12, 0).toInstant(ZoneOffset.UTC);
        List<Line> lines = List.of(new Line(a.get(debit), amount, null, null, "dr", null, null, null),
                new Line(a.get(credit), null, amount, null, "cr", null, null, null));
        TenantContext.run(TenantContext.TenantStore.organization(o), () -> posting.post(new PostingRequest("GEN", at,
                "dc5", null, null, "test", UUID.randomUUID().toString(), null, null, null, null, null, lines)));
    }

    long booksRows() {
        return jdbc.sql("SELECT (SELECT count(*) FROM \"JournalEntry\") + (SELECT count(*) FROM \"JournalLine\")"
                + " + (SELECT count(*) FROM \"InventoryLedger\") + (SELECT count(*) FROM \"Payment\")")
                .query(Long.class).single();
    }

    void score(String tok) {
        for (int i = 0; i < 20 && runner.runOnce(); i++) {
            // drain
        }
        Res r = call("POST", "/decision/intelligence/runs", null, tok);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(202);
        for (int i = 0; i < 20 && runner.runOnce(); i++) {
            // run it
        }
        JsonNode job = call("GET", "/decision/jobs/" + r.body().get("id").asString(), null, tok).body();
        assertThat(job.get("status").asString()).as(job.toString()).isEqualTo("done");
    }

    static JsonNode find(JsonNode list, String rule) {
        for (JsonNode i : list) {
            if (i.get("rule").asString().equals(rule)) {
                return i;
            }
        }
        return null;
    }

    static JsonNode area(JsonNode health, String area) {
        for (JsonNode a : health.get("areas")) {
            if (a.get("area").asString().equals(area)) {
                return a;
            }
        }
        throw new AssertionError("no area " + area);
    }

    static JsonNode kpi(JsonNode health, String key) {
        for (JsonNode a : health.get("areas")) {
            for (JsonNode k : a.get("kpis")) {
                if (k.get("key").asString().equals(key)) {
                    return k;
                }
            }
        }
        throw new AssertionError("no kpi " + key);
    }

    static BigDecimal dec(JsonNode n) {
        return new BigDecimal(n.asString());
    }

    @Test
    @DisplayName("DC-INS-1/2, DC-HLT-1..6, DC-INS-9: spike, scorecard by hand, weights, cash warning, audiences")
    void insightsAndHealth() {
        assertThat(call("PUT", "/decision/settings", Map.of("minimumCash", 60_000), co.token()).status())
                .isEqualTo(200);
        long books = booksRows();
        score(co.token());
        assertThat(booksRows()).as("DC-RULE-1: nothing posted").isEqualTo(books);

        JsonNode ins = call("GET", "/decision/insights", null, co.token()).body();
        // rent: history 1 000 ± noise (median 1 000), last month 3 000; materiality 1 % of 10 000 = 100;
        // the move of 2 000 is 10 × the materiality or more → critical
        JsonNode spike = find(ins.get("insights"), "EXPENSE_SPIKE");
        assertThat(spike).as(ins.toString()).isNotNull();
        assertThat(spike.get("subjectId").asString()).isEqualTo(acc.get("rent"));
        assertThat(dec(spike.get("value"))).isEqualByComparingTo("3000");
        assertThat(dec(spike.get("expected"))).isEqualByComparingTo("1000");
        assertThat(dec(spike.get("impact"))).isEqualByComparingTo("2000");
        assertThat(spike.get("severity").asString()).isEqualTo("critical");
        assertThat(spike.get("evidence").get("n").asInt()).isEqualTo(12);
        assertThat(dec(spike.get("evidence").get("materiality"))).isEqualByComparingTo("100");
        assertThat(ins.get("insights")).noneSatisfy(i -> assertThat(i.get("subjectId").asString())
                .isIn(acc.get("salary"), acc.get("cogs")));
        // cash: 50 000 + Σ profit (13 × 500 − Σ noise 0 − 1 500) = 55 000 < minimum 60 000
        JsonNode cash = find(ins.get("insights"), "CASH_BELOW_MINIMUM");
        assertThat(cash).isNotNull();
        assertThat(dec(cash.get("value"))).isEqualByComparingTo("55000");
        assertThat(dec(cash.get("impact"))).isEqualByComparingTo("5000");
        assertThat(cash.get("severity").asString()).isEqualTo("critical");

        List<AlertItem> alerts = TenantContext.run(TenantContext.TenantStore.organization(co.org()),
                () -> warnings.collect(new AlertScan(co.org(), today, null)));
        assertThat(alerts).anySatisfy(a -> {
            assertThat(a.subjectKey()).isEqualTo("CASH_BELOW_MINIMUM:cash");
            assertThat(a.severity()).isEqualTo(AlertItem.CRITICAL);
        });

        // health by hand, last 3 complete months: revenue 30 000, gross profit 12 000, expenses 7 500 + 5 000
        JsonNode h = call("GET", "/decision/health", null, co.token()).body();
        assertThat(dec(kpi(h, "grossMargin").get("value"))).isEqualByComparingTo("40.00");
        assertThat(dec(kpi(h, "grossMargin").get("score"))).isEqualByComparingTo("100.0");
        assertThat(dec(kpi(h, "netMargin").get("value"))).isEqualByComparingTo("-1.67");
        assertThat(dec(kpi(h, "netMargin").get("score"))).isEqualByComparingTo("0.0");
        assertThat(dec(kpi(h, "opexRatio").get("value"))).isEqualByComparingTo("41.67");
        assertThat(dec(kpi(h, "opexRatio").get("score"))).isEqualByComparingTo("27.8"); // (41.67 − 50) ÷ (20 − 50)
        // no year-earlier months: against the 3 months before, 30 000 vs 30 000 → 0 % → 50
        assertThat(dec(kpi(h, "revenueGrowth").get("value"))).isEqualByComparingTo("0.00");
        assertThat(kpi(h, "revenueGrowth").get("note").asString()).isEqualTo("VS_PREVIOUS_3_MONTHS");
        // profit before: 505 + 485 + 515 = 1 505; now −500 → −133.22 % → 0
        assertThat(dec(kpi(h, "profitGrowth").get("value"))).isEqualByComparingTo("-133.22");
        // runway: average loss of 166.67 a month over the last 3 months; cash 55 000 → 330.0 months
        assertThat(dec(kpi(h, "runwayMonths").get("value"))).isEqualByComparingTo("330.0");
        assertThat(dec(area(h, "financial").get("score"))).isEqualByComparingTo("50.0");
        assertThat(dec(area(h, "sales").get("score"))).isEqualByComparingTo("75.0");
        assertThat(area(h, "customer").get("score").isNull()).as("no customers: not scored").isTrue();
        assertThat(kpi(h, "overdueReceivablesShare").get("note").asString()).isEqualTo("NOTHING_OWED");
        BigDecimal ops = dec(area(h, "operational").get("score"));
        BigDecimal growth = dec(area(h, "growth").get("score"));
        // overall = (50 × 25 + 75 × 20 + ops × 10 + growth × 10) ÷ 65
        BigDecimal expected = new BigDecimal("2750").add(ops.multiply(BigDecimal.TEN)).add(growth.multiply(
                BigDecimal.TEN)).divide(BigDecimal.valueOf(65), 1, java.math.RoundingMode.HALF_UP);
        assertThat(dec(h.get("overall"))).isEqualByComparingTo(expected);
        assertThat(dec(h.get("coverage"))).isEqualByComparingTo("0.6500");
        assertThat(h.get("weakest").get(0).asString()).isIn("growth", "financial", "operational");

        // DC-HLT-4: weights change → overall changes as documented
        Res w = call("PUT", "/decision/health/weights", Map.of("weights", Map.of("financial", 0, "sales", 100,
                "operational", 0, "growth", 0)), co.token());
        assertThat(w.status()).as(w.raw().body()).isEqualTo(200);
        JsonNode h2 = call("GET", "/decision/health", null, co.token()).body();
        assertThat(dec(h2.get("overall"))).isEqualByComparingTo("75.0");
        // coverage: sales 100 of 100 + inventory 15 + customer 15 + supplier 5 = 135 → 0.7407
        assertThat(dec(h2.get("coverage"))).isEqualByComparingTo("0.7407");
        assertThat(call("PUT", "/decision/health/weights", Map.of("weights", Map.of("bogus", 5)), co.token())
                .status()).isEqualTo(400);
        assertThat(call("PUT", "/decision/health/weights", Map.of("weights", Map.of("sales", 101)), co.token())
                .status()).isEqualTo(400);
        assertThat(call("PUT", "/decision/health/weights", Map.of("weights", Map.of("sales", 0, "inventory", 0,
                "customer", 0, "supplier", 0)), co.token()).status()).as("all zero").isEqualTo(400);

        // DC-INS-8 / DC-HLT-6: a reader with decision:view only sees no finance findings and no KPI values
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\") VALUES"
                + " (?, ?, 'DC viewer', false, ?, now())").params(role, co.org(), new String[] {"decision:view"})
                .update();
        createUser(co.org(), "viewer@" + co.code() + ".test", "Viewer@12345", role);
        String viewer = login(co.code(), "viewer@" + co.code() + ".test", "Viewer@12345");
        JsonNode seen = call("GET", "/decision/insights", null, viewer).body();
        assertThat(seen.get("insights")).noneSatisfy(i -> assertThat(i.get("audience").asString())
                .isEqualTo("finance"));
        JsonNode vh = call("GET", "/decision/health", null, viewer).body();
        assertThat(vh.get("valuesVisible").asBoolean()).isFalse();
        assertThat(kpi(vh, "grossMargin").get("value").isNull()).isTrue();
        assertThat(dec(kpi(vh, "grossMargin").get("score"))).isEqualByComparingTo("100.0");
        assertThat(call("PUT", "/decision/health/weights", Map.of("weights", Map.of("sales", 5)), viewer).status())
                .isEqualTo(403);
    }

    @Test
    @DisplayName("DC-INS-1: below the minimum sample nothing fires; another company sees none of the findings")
    void minimumSampleAndIsolation() {
        Company young = bootstrap("Young Co");
        Map<String, String> a = accounts(young.org());
        YearMonth s = YearMonth.from(today).minusMonths(5);
        post(young.org(), a, s.atDay(1), "cash", "eq", 10_000);
        for (int i = 0; i < 5; i++) {
            post(young.org(), a, s.plusMonths(i).atDay(5), "cash", "rev", 5_000);
            post(young.org(), a, s.plusMonths(i).atDay(8), "rent", "cash", i == 4 ? 4_000 : 500);
        }
        score(young.token());
        JsonNode ins = call("GET", "/decision/insights", null, young.token()).body();
        assertThat(find(ins.get("insights"), "EXPENSE_SPIKE")).as("4 earlier months < 6").isNull();
        assertThat(ins.get("insights")).noneSatisfy(i -> assertThat(i.get("subjectId").asString())
                .isEqualTo(acc.get("rent")));
        assertThat(call("GET", "/decision/health/weights", null, young.token()).body().get("sales").asInt())
                .as("the other company's weights do not leak").isEqualTo(20);
    }

    @Test
    @DisplayName("DC-INS-2: a supplier price rise on vendor bills is found; an old balance is no purchase")
    void supplierPriceRise() {
        Company buyer = bootstrap("Buyer Co");
        Map<String, String> a = accounts(buyer.org());
        YearMonth s = YearMonth.from(today).minusMonths(8);
        post(buyer.org(), a, s.atDay(1), "cash", "eq", 50_000);
        for (int i = 0; i < 8; i++) {
            post(buyer.org(), a, s.plusMonths(i).atDay(5), "cash", "rev", 10_000);
        }
        String supplier = UUID.randomUUID().toString();
        String product = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isSupplier\", \"updatedAt\") VALUES"
                + " (?, ?, 'S1', 'Diesel Supplier', true, now())").params(supplier, buyer.org()).update();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"salesPrice\","
                + " \"updatedAt\") VALUES (?, ?, 'DSL', 'Diesel', 'consumable', 0, now())").params(product, buyer.org())
                .update();
        YearMonth last = YearMonth.from(today).minusMonths(1);
        // the sixth bill is an old supplier balance taken over from other books (ADR-S108): no purchase, no price
        int[] prices = {100, 102, 98, 100, 130, 500};
        for (int i = 0; i < prices.length; i++) {
            boolean old = i == 5;
            LocalDate day = old ? last.atDay(20) : last.minusMonths(prices.length - 2 - i).atDay(10);
            String doc = UUID.randomUUID().toString();
            int total = prices[i] * 10;
            jdbc.sql("INSERT INTO \"Document\" (id, \"organizationId\", \"documentNumber\", \"documentType\","
                    + " \"partnerId\", \"issueDate\", \"dueDate\", status, subtotal, \"taxAmount\", \"totalAmount\","
                    + " \"amountResidual\", \"updatedAt\", \"documentTypeId\", \"sourceKind\", \"sourceType\") VALUES"
                    + " (?, ?, ?, 'vendor_bill', ?, ?, ?, 'posted', ?, 0, ?, ?, now(), (SELECT id FROM"
                    + " \"DocumentTypeDef\" ORDER BY (code = 'vendor_bill') DESC LIMIT 1), 'manual', ?)").params(doc,
                    buyer.org(), "BILL-" + i, supplier, java.sql.Timestamp.valueOf(day.atTime(12, 0)),
                    java.sql.Timestamp.valueOf(day.atTime(12, 0)), total, total, total, old ? "opening_balance" : null)
                    .update();
            jdbc.sql("INSERT INTO \"DocumentLine\" (id, \"organizationId\", \"documentId\", \"productId\","
                    + " description, quantity, \"unitPrice\", subtotal, total) VALUES (?, ?, ?, ?, 'Diesel', 10, ?, ?,"
                    + " ?)").params(UUID.randomUUID().toString(), buyer.org(), doc, product, prices[i], total, total)
                    .update();
        }
        score(buyer.token());
        JsonNode rise = find(call("GET", "/decision/insights", null, buyer.token()).body().get("insights"),
                "SUPPLIER_PRICE_RISE");
        assertThat(rise).as("price 130 against a median of 100; the old balance at 500 is no purchase").isNotNull();
        assertThat(rise.get("evidence").get("documentNumber").asString()).isEqualTo("BILL-4");
        assertThat(new BigDecimal(rise.get("evidence").get("risePct").asString())).isEqualByComparingTo("30");
        assertThat(rise.get("evidence").get("day").asString()).isEqualTo(last.atDay(10).toString());
    }

    @Test
    @DisplayName("Authorization matrix: every insight and health route refuses a user without the permission")
    void authorization() {
        assertThat(assertAuthorizationMatrix(DecisionInsightController.class)).isGreaterThanOrEqualTo(1);
    }
}
