package com.inventoryerp.decision;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.decision.application.DcRetentionService;
import com.inventoryerp.decision.web.PricingController;
import com.inventoryerp.decision.web.RunController;
import com.inventoryerp.decision.web.ScenarioController;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.math.BigDecimal;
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
 * DC-1 gate (ADR-S107): business and pricing scenarios through the API on a company with known postings: hand-checked
 * projection, versions, preview without storing, verify reproduces every run, finalize pins the baseline, compare,
 * copy, archive, retention, nothing written to the books, tenancy and permissions.
 */
class DecisionScenarioIT extends ApiTestSupport {

    @Autowired
    PostingService posting;

    @Autowired
    AccountResolverService accountResolver;

    @Autowired
    DcRetentionService retention;

    String org;
    String token;
    Map<String, String> acc;
    String product;

    @BeforeAll
    void company() {
        String code = "dc1-" + UUID.randomUUID().toString().substring(0, 8);
        Res boot = call("POST", "/organizations/bootstrap", Map.of("organizationCode", code, "organizationName",
                "Scenario Co", "adminEmail", "owner@" + code + ".test", "adminFirstName", "Owner", "adminPassword",
                "Owner@12345", "timezone", "UTC"), (String) null);
        assertThat(boot.status()).as(boot.raw().body()).isEqualTo(201);
        org = boot.body().get("organization").get("id").asString();
        token = login(code, "owner@" + code + ".test", "Owner@12345");
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        LocalDate m1 = today.withDayOfMonth(1).minusMonths(1);
        LocalDate m0 = m1.minusMonths(1);
        acc = TenantContext.run(TenantContext.TenantStore.organization(org), () -> {
            Map<String, String> m = new HashMap<>();
            m.put("cash", accountResolver.ensureByCode("1105", "Test cash", "cash", null));
            m.put("rev", accountResolver.ensureByCode("4950", "Test revenue", "revenue", null));
            m.put("cogs", accountResolver.ensureByCode("5050", "Test cost of sales", "cost_of_goods_sold", null));
            m.put("opex", accountResolver.ensureByCode("6950", "Test overhead", "operating_expense", null));
            return m;
        });
        // m0: revenue 1,400, cost of sales 600, overhead 100; m1: revenue 1,750, cost 900, overhead 300
        post(m0.plusDays(5), "rev", 1400);
        post(m0.plusDays(5), "cogs", -600);
        post(m0.plusDays(7), "opex", -100);
        post(m1.plusDays(2), "rev", 1750);
        post(m1.plusDays(2), "cogs", -900);
        post(m1.plusDays(9), "opex", -300);
        product = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"salesPrice\", \"costPrice\","
                + " \"updatedAt\") VALUES (?, ?, ?, 'Pricing widget', 100, 60, now())").params(product, org,
                "PW-" + code).update();
    }

    void post(LocalDate day, String account, int amount) {
        Instant at = day.atTime(12, 0).toInstant(ZoneOffset.UTC);
        String other = acc.get(account);
        String cash = acc.get("cash");
        List<Line> lines = amount > 0
                ? List.of(new Line(cash, amount, null, null, "dr", null, null, null),
                        new Line(other, null, amount, null, "cr", null, null, null))
                : List.of(new Line(other, -amount, null, null, "dr", null, null, null),
                        new Line(cash, null, -amount, null, "cr", null, null, null));
        TenantContext.run(TenantContext.TenantStore.organization(org), () -> posting.post(new PostingRequest("GEN",
                at, "dc1", null, null, "test", UUID.randomUUID().toString(), null, null, null, null, null, lines)));
    }

    long booksRows() {
        return jdbc.sql("SELECT (SELECT count(*) FROM \"JournalEntry\") + (SELECT count(*) FROM \"JournalLine\")"
                + " + (SELECT count(*) FROM \"InventoryLedger\") + (SELECT count(*) FROM \"Payment\")"
                + " + (SELECT count(*) FROM \"Budget\")").query(Long.class).single();
    }

    static BigDecimal dec(JsonNode n) {
        return new BigDecimal(n.asString());
    }

    static Map<String, Object> business(int horizon, List<Map<String, Object>> drivers) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("horizonMonths", horizon);
        a.put("drivers", drivers);
        return a;
    }

    String create(String name, Map<String, Object> business, String baselineId) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "kind", "business", "business", business));
        if (baselineId != null) {
            body.put("baselineId", baselineId);
        }
        Res r = call("POST", "/decision/scenarios", body, token);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body().get("scenario").get("id").asString();
    }

    long runs(String scenario) {
        return jdbc.sql("SELECT count(*) FROM \"DcScenarioRun\" WHERE \"scenarioId\" = ?").param(scenario)
                .query(Long.class).single();
    }

    @Test
    @DisplayName("DC-1 gate: hand-checked projection, versions, preview, verify, finalize, compare, copy, archive")
    void businessFlow() {
        long books = booksRows();
        JsonNode templates = call("GET", "/decision/scenarios/templates", null, token).body();
        assertThat(templates.has("optimistic") && templates.has("realistic") && templates.has("pessimistic")).isTrue();

        String id = create("Grow 10 %", business(3, List.of(Map.of("type", "volume_pct", "value", 10))), null);
        JsonNode detail = call("GET", "/decision/scenarios/" + id, null, token).body();
        String baseline = detail.get("scenario").get("baselineId").asString();
        assertThat(detail.get("scenario").get("status").asString()).isEqualTo("draft");
        assertThat(detail.get("versions")).hasSize(1);
        assertThat(jdbc.sql("SELECT purpose FROM \"DcBaselineSnapshot\" WHERE id = ?").param(baseline)
                .query(String.class).single()).isEqualTo("scenario");

        Res run = call("POST", "/decision/scenarios/" + id + "/run", null, token);
        assertThat(run.status()).as(run.raw().body()).isEqualTo(201);
        JsonNode result = run.body().get("result");
        // base = average of the two months with postings: revenue 1,575, cost 750, overhead 200, net profit 625
        assertThat(result.get("baseMonths")).hasSize(2);
        assertThat(result.get("warnings").toString()).contains("FEW_BASE_MONTHS");
        JsonNode first = result.get("months").get(0);
        assertThat(dec(first.get("baseline").get("netProfit"))).isEqualByComparingTo("625");
        // volume +10 %: revenue 1,732.50, cost 825, overhead fixed 200 → 707.50 a month
        assertThat(dec(first.get("scenario").get("revenue"))).isEqualByComparingTo("1732.50");
        assertThat(dec(first.get("scenario").get("cogs"))).isEqualByComparingTo("825");
        assertThat(dec(first.get("scenario").get("netProfit"))).isEqualByComparingTo("707.50");
        assertThat(dec(result.get("totals").get("change").get("netProfit"))).isEqualByComparingTo("247.50");
        String runId = run.body().get("id").asString();

        JsonNode v = call("POST", "/decision/runs/" + runId + "/verify", null, token).body();
        assertThat(v.get("resultIntact").asBoolean()).isTrue();
        assertThat(v.get("baselineIntact").asBoolean()).isTrue();
        assertThat(v.get("reproduced").asBoolean()).as(v.toString()).isTrue();

        long before = runs(id);
        JsonNode preview = call("POST", "/decision/scenarios/" + id + "/preview", Map.of("business",
                business(3, List.of(Map.of("type", "volume_pct", "value", 20)))), token).body();
        assertThat(dec(preview.get("months").get(0).get("scenario").get("revenue"))).isEqualByComparingTo("1890");
        assertThat(runs(id)).isEqualTo(before);

        Res upd = call("PUT", "/decision/scenarios/" + id, Map.of("business", business(3, List.of(Map.of("type",
                "volume_pct", "value", 20))), "note", "bolder"), token);
        assertThat(upd.status()).as(upd.raw().body()).isEqualTo(200);
        assertThat(upd.body().get("scenario").get("currentVersion").asInt()).isEqualTo(2);
        assertThat(upd.body().get("lastRun").isNull()).isTrue();
        Res early = call("POST", "/decision/scenarios/" + id + "/finalize", null, token);
        assertThat(early.status()).isEqualTo(400);
        assertThat(early.raw().body()).contains("Run the scenario before finalizing it");
        call("POST", "/decision/scenarios/" + id + "/run", null, token);
        JsonNode fin = call("POST", "/decision/scenarios/" + id + "/finalize", null, token).body();
        assertThat(fin.get("scenario").get("status").asString()).isEqualTo("final");
        assertThat(jdbc.sql("SELECT pinned FROM \"DcBaselineSnapshot\" WHERE id = ?").param(baseline)
                .query(Boolean.class).single()).isTrue();
        Res locked = call("PUT", "/decision/scenarios/" + id, Map.of("business", business(3, List.of())), token);
        assertThat(locked.status()).isEqualTo(400);
        assertThat(locked.raw().body()).contains("Only a draft scenario can be changed");

        Res copy = call("POST", "/decision/scenarios/" + id + "/copy", Map.of("name", "Grow 20 % again"), token);
        assertThat(copy.status()).as(copy.raw().body()).isEqualTo(201);
        String copyId = copy.body().get("scenario").get("id").asString();
        assertThat(copy.body().get("scenario").get("baselineId").asString()).isEqualTo(baseline);
        call("POST", "/decision/scenarios/" + copyId + "/run", null, token);
        JsonNode cmp = call("POST", "/decision/scenarios/compare", Map.of("scenarioIds", List.of(id, copyId)), token)
                .body();
        assertThat(cmp.get("sameBaseline").asBoolean()).isTrue();
        assertThat(cmp.get("scenarios")).hasSize(2);
        assertThat(dec(cmp.get("scenarios").get(0).get("totals").get("change").get("netProfit")))
                .isEqualByComparingTo(dec(cmp.get("scenarios").get(1).get("totals").get("change").get("netProfit")));

        JsonNode archived = call("POST", "/decision/scenarios/" + copyId + "/archive", null, token).body();
        assertThat(archived.get("scenario").get("status").asString()).isEqualTo("archived");
        assertThat(call("POST", "/decision/scenarios/" + copyId + "/run", null, token).status()).isEqualTo(400);
        long audits = jdbc.sql("SELECT count(*) FROM \"DcAuditEvent\" WHERE \"entityId\" IN (?, ?)")
                .params(id, copyId).query(Long.class).single();
        assertThat(audits).isGreaterThanOrEqualTo(6); // create, version, finalize; create, copy, archive
        assertThat(booksRows()).isEqualTo(books);
    }

    @Test
    @DisplayName("DC-PRC: pricing scenario on a product without sales; inputs frozen, verify reproduces")
    void pricing() {
        long books = booksRows();
        String baseline = call("POST", "/decision/baselines", Map.of(), token).body().get("id").asString();
        JsonNode list = call("GET", "/decision/pricing/products?baselineId=" + baseline + "&search=widget", null,
                token).body();
        assertThat(list.toString()).contains(product);
        JsonNode est = call("GET", "/decision/pricing/products/" + product + "/elasticity?baselineId=" + baseline,
                null, token).body();
        assertThat(est.get("estimate").get("accepted").asBoolean()).isFalse();
        assertThat(est.get("estimate").get("reason").asString()).isEqualTo("TOO_FEW_MONTHS");

        Map<String, Object> pricing = Map.of("lookbackMonths", 3, "targetMarginPct", 30, "items", List.of(
                Map.of("productId", product, "newPrice", 110, "competitorPrice", 105)));
        Res created = call("POST", "/decision/scenarios", Map.of("name", "Widget +10", "kind", "pricing",
                "baselineId", baseline, "pricing", pricing), token);
        assertThat(created.status()).as(created.raw().body()).isEqualTo(201);
        String id = created.body().get("scenario").get("id").asString();
        Res run = call("POST", "/decision/scenarios/" + id + "/run", null, token);
        assertThat(run.status()).as(run.raw().body()).isEqualTo(201);
        JsonNode item = run.body().get("result").get("items").get(0);
        assertThat(item.get("flags").toString()).contains("NO_SALES", "VOLUME_HELD", "ABOVE_COMPETITOR");
        assertThat(dec(item.get("current").get("listPrice"))).isEqualByComparingTo("100");
        // no fee accounts: minimum price = unit cost 60; for 30 %: 60 ÷ 0.70 = 85.71
        assertThat(dec(item.get("thresholds").get("minimumPrice"))).isEqualByComparingTo("60.00");
        assertThat(dec(item.get("thresholds").get("priceForTarget"))).isEqualByComparingTo("85.71");
        assertThat(run.body().get("inputsHash").asString()).hasSize(64);
        JsonNode v = call("POST", "/decision/runs/" + run.body().get("id").asString() + "/verify", null, token)
                .body();
        assertThat(v.get("reproduced").asBoolean()).as(v.toString()).isTrue();

        Res unknown = call("POST", "/decision/scenarios", Map.of("name", "Bad", "kind", "pricing", "baselineId",
                baseline, "pricing", Map.of("items", List.of(Map.of("productId", UUID.randomUUID().toString())))),
                token);
        assertThat(unknown.status()).isEqualTo(400);
        assertThat(booksRows()).isEqualTo(books);
    }

    @Test
    @DisplayName("DC-SCN-1: wrong kind, unknown fields and impossible drivers are refused")
    void validation() {
        Res wrongKind = call("POST", "/decision/scenarios", Map.of("name", "X", "kind", "business", "pricing",
                Map.of("items", List.of())), token);
        assertThat(wrongKind.status()).isEqualTo(400);
        Res unknownField = call("POST", "/decision/scenarios", Map.of("name", "X", "kind", "business", "business",
                Map.of("horizonMonths", 3, "bogus", 1)), token);
        assertThat(unknownField.status()).isEqualTo(400);
        Res badDriver = call("POST", "/decision/scenarios", Map.of("name", "X", "kind", "business", "business",
                business(3, List.of(Map.of("type", "volume_pct", "value", -150)))), token);
        assertThat(badDriver.status()).isEqualTo(400);
        assertThat(call("POST", "/decision/scenarios/compare", Map.of("scenarioIds", List.of("a")), token).status())
                .isEqualTo(400);
    }

    @Test
    @DisplayName("DC-SEC: another company sees none of the scenarios or runs")
    void isolation() {
        String id = create("Private", business(2, List.of()), null);
        String runId = call("POST", "/decision/scenarios/" + id + "/run", null, token).body().get("id").asString();
        assertThat(call("GET", "/decision/scenarios/" + id, null, otherToken).status()).isEqualTo(404);
        assertThat(call("GET", "/decision/runs/" + runId, null, otherToken).status()).isEqualTo(404);
        assertThat(call("POST", "/decision/runs/" + runId + "/verify", null, otherToken).status()).isEqualTo(404);
        assertThat(call("GET", "/decision/scenarios", null, otherToken).body().toString()).doesNotContain(id);
    }

    @Test
    @DisplayName("DC-RET-1: old unreferenced baselines and old archived drafts go; final ones and their baselines stay")
    void retentionPurge() {
        String loose = call("POST", "/decision/baselines", Map.of(), token).body().get("id").asString();
        String used = call("POST", "/decision/baselines", Map.of(), token).body().get("id").asString();
        String draft = create("Old draft", business(1, List.of()), used);
        call("POST", "/decision/scenarios/" + draft + "/archive", null, token);
        jdbc.sql("UPDATE \"DcBaselineSnapshot\" SET \"createdAt\" = now() - interval '400 days' WHERE id IN (?, ?)")
                .params(loose, used).update();
        jdbc.sql("UPDATE \"DcScenario\" SET \"updatedAt\" = now() - interval '400 days' WHERE id = ?").param(draft)
                .update();
        String kept = create("Kept", business(1, List.of()), null);
        call("POST", "/decision/scenarios/" + kept + "/run", null, token);
        call("POST", "/decision/scenarios/" + kept + "/finalize", null, token);
        String keptBaseline = jdbc.sql("SELECT \"baselineId\" FROM \"DcScenario\" WHERE id = ?").param(kept)
                .query(String.class).single();
        jdbc.sql("UPDATE \"DcBaselineSnapshot\" SET \"createdAt\" = now() - interval '400 days' WHERE id = ?")
                .param(keptBaseline).update();

        Map<String, Integer> out = TenantContext.run(TenantContext.TenantStore.organization(org), retention::purge);
        assertThat(out.get("scenarios")).isGreaterThanOrEqualTo(1);
        assertThat(out.get("baselines")).isGreaterThanOrEqualTo(2);
        long left = jdbc.sql("SELECT count(*) FROM \"DcBaselineSnapshot\" WHERE id IN (?, ?)").params(loose, used)
                .query(Long.class).single();
        assertThat(left).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM \"DcScenario\" WHERE id IN (?, ?)").params(draft, kept)
                .query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM \"DcBaselineSnapshot\" WHERE id = ?").param(keptBaseline)
                .query(Long.class).single()).isEqualTo(1);
    }

    @Test
    @DisplayName("authorization matrix: every scenario, run and pricing route answers 401 anonymous and 403 without permission")
    void authorization() {
        assertThat(assertAuthorizationMatrix(ScenarioController.class, RunController.class, PricingController.class))
                .isGreaterThanOrEqualTo(14);
    }
}
