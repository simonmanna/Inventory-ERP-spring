package com.inventoryerp.decision;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.decision.web.FinancialPlanningController;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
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
 * DC-2 gate (ADR-S107): working capital equal to {@code mgmt.ratios}, cash-flow projection hand-checked through the
 * API with frozen settings, expansion appraisal, a final business scenario adopted as a DRAFT budget, nothing posted.
 */
class DecisionPlanningIT extends ApiTestSupport {

    @Autowired
    PostingService posting;

    @Autowired
    AccountResolverService accountResolver;

    String org;
    String token;
    Map<String, String> acc;
    LocalDate today;

    @BeforeAll
    void company() {
        String code = "dc2-" + UUID.randomUUID().toString().substring(0, 8);
        Res boot = call("POST", "/organizations/bootstrap", Map.of("organizationCode", code, "organizationName",
                "Planning Co", "adminEmail", "owner@" + code + ".test", "adminFirstName", "Owner", "adminPassword",
                "Owner@12345", "timezone", "UTC"), (String) null);
        assertThat(boot.status()).as(boot.raw().body()).isEqualTo(201);
        org = boot.body().get("organization").get("id").asString();
        token = login(code, "owner@" + code + ".test", "Owner@12345");
        today = LocalDate.now(ZoneOffset.UTC);
        LocalDate m1 = today.withDayOfMonth(1).minusMonths(1);
        LocalDate m0 = m1.minusMonths(1);
        acc = TenantContext.run(TenantContext.TenantStore.organization(org), () -> {
            Map<String, String> m = new HashMap<>();
            m.put("cash", accountResolver.ensureByCode("1105", "Test cash", "cash", null));
            m.put("ar", accountResolver.ensureByCode("1305", "Test receivables", "receivable", null));
            m.put("stock", accountResolver.ensureByCode("1405", "Test stock", "inventory", null));
            m.put("ap", accountResolver.ensureByCode("2105", "Test payables", "payable", null));
            m.put("eq", accountResolver.ensureByCode("3950", "Test capital", "equity", null));
            m.put("rev", accountResolver.ensureByCode("4950", "Test revenue", "revenue", null));
            m.put("cogs", accountResolver.ensureByCode("5050", "Test cost of sales", "cost_of_goods_sold", null));
            m.put("opex", accountResolver.ensureByCode("6950", "Test overhead", "operating_expense", null));
            m.put("dep", accountResolver.ensureByCode("6960", "Depreciation of equipment", "operating_expense", null));
            return m;
        });
        jdbc.sql("UPDATE \"Account\" SET \"allowBudgeting\" = (id <> ?) WHERE id IN (?, ?, ?, ?)")
                .params(acc.get("dep"), acc.get("rev"), acc.get("cogs"), acc.get("opex"), acc.get("dep")).update();
        accountResolver.invalidate(org);
        // m0: capital 5,000; sales on credit 1,400; stock bought on credit 2,000; cost of sales 600; overhead 100
        // paid; depreciation 50. m1: sales on credit 1,750; cost of sales 900; 1,000 collected; 800 paid to the
        // supplier; overhead 300 paid; depreciation 50.
        post(m0.plusDays(1), "cash", "eq", 5000);
        post(m0.plusDays(3), "ar", "rev", 1400);
        post(m0.plusDays(3), "stock", "ap", 2000);
        post(m0.plusDays(4), "cogs", "stock", 600);
        post(m0.plusDays(6), "opex", "cash", 100);
        post(m0.plusDays(20), "dep", "eq", 50);
        post(m1.plusDays(2), "ar", "rev", 1750);
        post(m1.plusDays(2), "cogs", "stock", 900);
        post(m1.plusDays(8), "cash", "ar", 1000);
        post(m1.plusDays(9), "ap", "cash", 800);
        post(m1.plusDays(10), "opex", "cash", 300);
        post(m1.plusDays(20), "dep", "eq", 50);
    }

    void post(LocalDate day, String debit, String credit, int amount) {
        Instant at = day.atTime(12, 0).toInstant(ZoneOffset.UTC);
        List<Line> lines = List.of(new Line(acc.get(debit), amount, null, null, "dr", null, null, null),
                new Line(acc.get(credit), null, amount, null, "cr", null, null, null));
        TenantContext.run(TenantContext.TenantStore.organization(org), () -> posting.post(new PostingRequest("GEN",
                at, "dc2", null, null, "test", UUID.randomUUID().toString(), null, null, null, null, null, lines)));
    }

    long booksRows() {
        return jdbc.sql("SELECT (SELECT count(*) FROM \"JournalEntry\") + (SELECT count(*) FROM \"JournalLine\")"
                + " + (SELECT count(*) FROM \"InventoryLedger\") + (SELECT count(*) FROM \"Payment\")")
                .query(Long.class).single();
    }

    static BigDecimal dec(JsonNode n) {
        return new BigDecimal(n.asString());
    }

    static JsonNode row(JsonNode report, String id) {
        for (JsonNode r : report.get("rows")) {
            if (r.get("id").asString().equals(id)) {
                return r;
            }
        }
        throw new AssertionError("no row " + id);
    }

    String baseline() {
        Res r = call("POST", "/decision/baselines", Map.of("note", "planning"), token);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body().get("id").asString();
    }

    String scenario(String kind, String field, Object assumptions, String baselineId) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("name", kind + " " + UUID.randomUUID().toString()
                .substring(0, 6), "kind", kind, field, assumptions));
        if (baselineId != null) {
            body.put("baselineId", baselineId);
        }
        Res r = call("POST", "/decision/scenarios", body, token);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body().get("scenario").get("id").asString();
    }

    JsonNode run(String id) {
        Res r = call("POST", "/decision/scenarios/" + id + "/run", null, token);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body();
    }

    @Test
    @DisplayName("DC-2 gate: DSO / DIO / DPO / CCC equal mgmt.ratios for the same period; balances hand-checked")
    void workingCapitalEqualsRatios() {
        String b = baseline();
        JsonNode pos = call("GET", "/decision/planning/position?baselineId=" + b, null, token).body();
        JsonNode r = pos.get("ratios");
        // receivables 1,400 + 1,750 − 1,000; stock 2,000 − 600 − 900; payables 2,000 − 800; cash 5,000 − 100 + 1,000
        // − 800 − 300
        assertThat(dec(r.get("receivable"))).isEqualByComparingTo("2150");
        assertThat(dec(r.get("inventory"))).isEqualByComparingTo("500");
        assertThat(dec(r.get("payable"))).isEqualByComparingTo("1200");
        assertThat(dec(pos.get("cash"))).isEqualByComparingTo("4800");
        assertThat(dec(r.get("netRevenue"))).isEqualByComparingTo("3150");
        assertThat(dec(r.get("costOfSales"))).isEqualByComparingTo("1500");
        long days = r.get("days").asLong();
        assertThat(dec(r.get("dso"))).isEqualByComparingTo(new BigDecimal(2150 * days).divide(new BigDecimal(3150), 1,
                RoundingMode.HALF_UP));
        JsonNode report = call("POST", "/reports/run/mgmt.ratios", Map.of("from", r.get("from").asString(), "to",
                r.get("to").asString()), token).body();
        for (String[] k : new String[][] {{"DSO", "dso"}, {"DIO", "dio"}, {"DPO", "dpo"}, {"CCC", "ccc"}}) {
            assertThat(dec(r.get(k[1]))).as(k[0]).isEqualByComparingTo(dec(row(report, k[0]).get("values")
                    .get("CURRENT")));
        }

        String wc = scenario("working_capital", "workingCapital", Map.of("targetDso", 30, "rampMonths", 2), b);
        JsonNode res = run(wc).get("result");
        BigDecimal target = new BigDecimal("3150").divide(new BigDecimal(days), 20, RoundingMode.HALF_UP)
                .multiply(new BigDecimal(30)).setScale(2, RoundingMode.HALF_UP);
        assertThat(dec(res.get("levers").get(0).get("released"))).isEqualByComparingTo(new BigDecimal("2150")
                .subtract(target));
        assertThat(dec(res.get("months").get(1).get("cumulative"))).isEqualByComparingTo(dec(res.get("released")));
    }

    @Test
    @DisplayName("DC-CF: cash month by month from the projected P&L; settings frozen with the run; deficit and recovery")
    void cashFlow() {
        long books = booksRows();
        String b = baseline();
        Map<String, Object> a = Map.of("horizonMonths", 3, "collectionDays", 0, "paymentDays", 0, "items",
                List.of(Map.of("type", "capex", "label", "Van", "amount", -1000, "month", 1)));
        String id = scenario("cashflow", "cashflow", a, b);
        JsonNode first = run(id);
        JsonNode res = first.get("result");
        // average month: sales 1,575 collected, cost 750 paid, overhead 200 paid, depreciation 50 without cash
        JsonNode m1 = res.get("months").get(0);
        assertThat(dec(m1.get("opening"))).isEqualByComparingTo("4800");
        assertThat(dec(m1.get("collectionsNew"))).isEqualByComparingTo("1575");
        assertThat(dec(m1.get("purchases"))).isEqualByComparingTo("750");
        assertThat(dec(m1.get("operating"))).isEqualByComparingTo("200");
        assertThat(dec(m1.get("items"))).isEqualByComparingTo("-1000");
        assertThat(dec(m1.get("closing"))).isEqualByComparingTo("4425");
        assertThat(dec(res.get("months").get(2).get("closing"))).isEqualByComparingTo("5675");
        assertThat(dec(res.get("summary").get("nonCashCosts"))).isEqualByComparingTo("150");
        assertThat(res.get("summary").get("deficitMonths").asInt()).isZero();
        assertThat(first.get("inputsHash").asString()).hasSize(64);

        // a higher minimum later: the stored run still verifies (settings frozen), a new run shows the deficit
        assertThat(call("PUT", "/decision/settings", Map.of("minimumCash", 5000), token).status()).isEqualTo(200);
        JsonNode v = call("POST", "/decision/runs/" + first.get("id").asString() + "/verify", null, token).body();
        assertThat(v.get("reproduced").asBoolean()).as(v.toString()).isTrue();
        JsonNode again = run(id).get("result");
        assertThat(dec(again.get("minimumCash"))).isEqualByComparingTo("5000");
        assertThat(again.get("summary").get("firstDeficitMonth").asString()).isEqualTo(again.get("months").get(0)
                .get("month").asString());
        assertThat(again.get("summary").get("recoveryMonth").asString()).isEqualTo(again.get("months").get(1)
                .get("month").asString());
        call("PUT", "/decision/settings", Map.of("minimumCash", 0), token);
        assertThat(booksRows()).isEqualTo(books);
    }

    @Test
    @DisplayName("DC-EXP: a second shop appraised through the API; compare across kinds")
    void expansion() {
        String b = baseline();
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("type", "branch");
        a.put("label", "Second shop");
        a.put("investment", 12000);
        a.put("horizonMonths", 24);
        a.put("monthlyRevenue", 5000);
        a.put("grossMarginPct", 40);
        a.put("monthlyFixedCost", 1200);
        a.put("rampMonths", 2);
        a.put("rampStartPct", 50);
        a.put("discountRatePct", 0);
        String id = scenario("expansion", "expansion", a, b);
        JsonNode m = run(id).get("result").get("metrics");
        assertThat(m.get("breakEvenMonth").asInt()).isEqualTo(2);
        assertThat(m.get("paybackMonth").asInt()).isEqualTo(17);
        assertThat(dec(m.get("netCash"))).isEqualByComparingTo("5700");
        assertThat(dec(m.get("roiPct"))).isEqualByComparingTo("47.5");
        assertThat(dec(m.get("maxCashNeed"))).isEqualByComparingTo("12200");

        String cf = scenario("cashflow", "cashflow", Map.of("horizonMonths", 2), b);
        run(cf);
        JsonNode cmp = call("POST", "/decision/scenarios/compare", Map.of("scenarioIds", List.of(id, cf)), token)
                .body();
        assertThat(cmp.get("sameBaseline").asBoolean()).isTrue();
        assertThat(cmp.get("scenarios").get(0).get("totals").has("paybackMonth")).isTrue();
        assertThat(cmp.get("scenarios").get(1).get("totals").has("closingCash")).isTrue();

        Res bad = call("POST", "/decision/scenarios", Map.of("name", "X", "kind", "expansion", "baselineId", b,
                "expansion", Map.of("type", "castle", "label", "X", "investment", 1, "monthlyRevenue", 1,
                        "grossMarginPct", 10)), token);
        assertThat(bad.status()).isEqualTo(400);
        Res two = call("POST", "/decision/scenarios", Map.of("name", "X", "kind", "expansion", "baselineId", b,
                "expansion", a, "cashflow", Map.of()), token);
        assertThat(two.status()).isEqualTo(400);
    }

    @Test
    @DisplayName("DC-BUD-1: a final business scenario becomes a DRAFT budget; accounts that cannot be budgeted are listed")
    void adoptAsBudget() {
        String b = baseline();
        String id = scenario("business", "business", Map.of("horizonMonths", 3, "drivers", List.of(Map.of("type",
                "volume_pct", "value", 10), Map.of("type", "new_fixed_cost", "value", 100, "label", "Guard"))), b);
        Res early = call("POST", "/decision/scenarios/" + id + "/adopt-budget", Map.of("name", "Plan " + id), token);
        assertThat(early.status()).isEqualTo(400);
        assertThat(early.raw().body()).contains("Finalize the scenario before adopting it as a budget");
        run(id);
        call("POST", "/decision/scenarios/" + id + "/finalize", null, token);

        Res r = call("POST", "/decision/scenarios/" + id + "/adopt-budget", Map.of("name", "Plan " + id), token);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        String budgetId = r.body().get("budgetId").asString();
        assertThat(r.body().get("status").asString()).isEqualTo("draft");
        // revenue, cost of sales and overhead for 3 months; depreciation does not allow budgeting
        assertThat(r.body().get("lines").asInt()).isEqualTo(9);
        assertThat(r.body().get("skipped").toString()).contains(acc.get("dep"), "Budgeting not allowed");
        assertThat(r.body().get("notBudgeted").toString()).contains("Guard");
        Map<String, Object> budget = jdbc.sql("SELECT status::text AS status FROM \"Budget\" WHERE id = ?")
                .param(budgetId).query().singleRow();
        assertThat(budget.get("status")).isEqualTo("draft");
        BigDecimal rev = jdbc.sql("SELECT amount FROM \"BudgetLine\" WHERE \"budgetId\" = ? AND \"accountId\" = ?"
                + " ORDER BY period LIMIT 1").params(budgetId, acc.get("rev")).query(BigDecimal.class).single();
        assertThat(rev).isEqualByComparingTo("1732.50"); // 1,575 × 1.10
        BigDecimal cogs = jdbc.sql("SELECT amount FROM \"BudgetLine\" WHERE \"budgetId\" = ? AND \"accountId\" = ?"
                + " ORDER BY period LIMIT 1").params(budgetId, acc.get("cogs")).query(BigDecimal.class).single();
        assertThat(cogs).isEqualByComparingTo("825");
        long audits = jdbc.sql("SELECT count(*) FROM \"DcAuditEvent\" WHERE \"entityId\" = ? AND action ="
                + " 'adopt_budget'").param(id).query(Long.class).single();
        assertThat(audits).isEqualTo(1);
    }

    @Test
    @DisplayName("authorization matrix: the planning route answers 401 anonymous and 403 without permission")
    void authorization() {
        assertThat(assertAuthorizationMatrix(FinancialPlanningController.class)).isGreaterThanOrEqualTo(1);
    }
}
