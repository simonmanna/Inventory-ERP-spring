package com.inventoryerp.decision;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.decision.web.BaselineController;
import com.inventoryerp.decision.web.DecisionController;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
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
 * DC-0 gate (ADR-S107): the baseline equals the statements to the cent for three months and two branches, a frozen
 * baseline verifies, a back-dated posting is detected, nothing is ever written to the books, tenancy and permissions
 * hold. Uses its own company (UTC) with hand-made postings, so every expected figure is known.
 */
class DecisionCenterIT extends ApiTestSupport {

    @Autowired
    PostingService posting;

    @Autowired
    AccountResolverService accountResolver;

    String org;
    String token;
    String branchA;
    String branchB;
    Map<String, String> acc;
    LocalDate today;
    LocalDate m0; // first day of the month two months back
    LocalDate m1; // first day of last month

    @BeforeAll
    void company() {
        String code = "dc0-" + UUID.randomUUID().toString().substring(0, 8);
        Res boot = call("POST", "/organizations/bootstrap", Map.of("organizationCode", code, "organizationName",
                "Decision Co", "adminEmail", "owner@" + code + ".test", "adminFirstName", "Owner", "adminPassword",
                "Owner@12345", "timezone", "UTC"), (String) null);
        assertThat(boot.status()).as(boot.raw().body()).isEqualTo(201);
        org = boot.body().get("organization").get("id").asString();
        token = login(code, "owner@" + code + ".test", "Owner@12345");
        today = LocalDate.now(ZoneOffset.UTC);
        m1 = today.withDayOfMonth(1).minusMonths(1);
        m0 = m1.minusMonths(1);
        branchA = UUID.randomUUID().toString();
        branchB = UUID.randomUUID().toString();
        for (String[] b : new String[][] {{branchA, "A"}, {branchB, "B"}}) {
            jdbc.sql("INSERT INTO \"Branch\" (id, \"organizationId\", code, name, \"updatedAt\") VALUES (?, ?, ?, ?,"
                    + " now())").params(b[0], org, "BR-" + b[1], "Branch " + b[1]).update();
        }
        acc = TenantContext.run(TenantContext.TenantStore.organization(org), () -> {
            Map<String, String> m = new HashMap<>();
            m.put("cash", accountResolver.ensureByCode("1105", "Test cash", "cash", null));
            m.put("rev", accountResolver.ensureByCode("4950", "Test revenue", "revenue", null));
            m.put("cogs", accountResolver.ensureByCode("5050", "Test cost of sales", "cost_of_goods_sold", null));
            m.put("opex", accountResolver.ensureByCode("6950", "Test overhead", "operating_expense", null));
            m.put("eq", accountResolver.ensureByCode("3950", "Test capital", "equity", null));
            return m;
        });
        // month m0: A sells 1000 cost 600; B sells 400; overhead 100 on A
        post(m0.plusDays(4), "eq", 5000, null);
        post(m0.plusDays(5), "rev", 1000, branchA);
        post(m0.plusDays(5), "cogs", -600, branchA);
        post(m0.plusDays(6), "rev", 400, branchB);
        post(m0.plusDays(7), "opex", -100, branchA);
        // month m1: A sells 1500 cost 800; B sells 250 cost 100; overhead 300 on B
        post(m1.plusDays(2), "rev", 1500, branchA);
        post(m1.plusDays(2), "cogs", -800, branchA);
        post(m1.plusDays(3), "rev", 250, branchB);
        post(m1.plusDays(3), "cogs", -100, branchB);
        post(m1.plusDays(9), "opex", -300, branchB);
        // this month (today): A sells 200
        post(today, "rev", 200, branchA);
    }

    /** A balanced entry against cash: a positive amount credits {@code account}, a negative one debits it. */
    void post(LocalDate day, String account, int amount, String branch) {
        post(day, account, amount, branch, "cash");
    }

    void post(LocalDate day, String account, int amount, String branch, String against) {
        Instant at = day.atTime(12, 0).toInstant(ZoneOffset.UTC);
        String other = acc.get(account);
        String offset = acc.get(against);
        List<Line> lines = amount > 0
                ? List.of(new Line(offset, amount, null, null, "dr", branch, null, null),
                        new Line(other, null, amount, null, "cr", branch, null, null))
                : List.of(new Line(other, -amount, null, null, "dr", branch, null, null),
                        new Line(offset, null, -amount, null, "cr", branch, null, null));
        TenantContext.run(TenantContext.TenantStore.organization(org), () -> posting.post(new PostingRequest("GEN",
                at, "dc0", null, null, "test", UUID.randomUUID().toString(), null, null, branch, null, null, lines)));
    }

    long booksRows() {
        return jdbc.sql("SELECT (SELECT count(*) FROM \"JournalEntry\") + (SELECT count(*) FROM \"JournalLine\")"
                + " + (SELECT count(*) FROM \"InventoryLedger\") + (SELECT count(*) FROM \"Payment\")"
                + " + (SELECT count(*) FROM \"Budget\")").query(Long.class).single();
    }

    static BigDecimal dec(JsonNode n) {
        return new BigDecimal(n.asString());
    }

    BigDecimal reportTotal(String report, LocalDate from, LocalDate to, List<String> branches, String field) {
        Map<String, Object> body = new HashMap<>(Map.of("from", from.toString(), "to", to.toString()));
        if (branches != null) {
            body.put("branchIds", branches);
        }
        Res r = call("POST", "/reports/run/" + report, body, token);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        JsonNode totals = r.body().get("totals");
        JsonNode first = totals.properties().iterator().next().getValue();
        return dec(first.get(field));
    }

    @Test
    @DisplayName("DC-0 gate: baseline = statements to the cent (3 months, 2 branches); hand-checked figures")
    void reconciliation() {
        long before = booksRows();
        Res created = call("POST", "/decision/baselines", Map.of("note", "gate"), token);
        assertThat(created.status()).as(created.raw().body()).isEqualTo(201);
        String id = created.body().get("id").asString();
        assertThat(created.body().get("stateHash").asString()).hasSize(64);
        JsonNode detail = call("GET", "/decision/baselines/" + id, null, token).body();
        JsonNode state = detail.get("state");
        JsonNode pnl = state.get("pnl");

        String k0 = m0.toString().substring(0, 7);
        String k1 = m1.toString().substring(0, 7);
        String k2 = today.toString().substring(0, 7);
        // hand-calculated
        assertThat(dec(pnl.get(k0).get("netRevenue"))).isEqualByComparingTo("1400");
        assertThat(dec(pnl.get(k0).get("cogs"))).isEqualByComparingTo("600");
        assertThat(dec(pnl.get(k0).get("grossProfit"))).isEqualByComparingTo("800");
        assertThat(dec(pnl.get(k0).get("operatingExpense"))).isEqualByComparingTo("100");
        assertThat(dec(pnl.get(k0).get("netProfit"))).isEqualByComparingTo("700");
        assertThat(dec(pnl.get(k1).get("netProfit"))).isEqualByComparingTo("550");
        assertThat(dec(pnl.get(k2).get("netRevenue"))).isEqualByComparingTo("200");
        assertThat(dec(state.get("pnlByBranch").get(branchA).get(k1).get("netProfit"))).isEqualByComparingTo("700");
        assertThat(dec(state.get("pnlByBranch").get(branchB).get(k1).get("netProfit"))).isEqualByComparingTo("-150");
        // cash: 5000 + 1000 - 600 + 400 - 100 + 1500 - 800 + 250 - 100 - 300 + 200 = 6450
        assertThat(dec(state.get("cash").get("balance"))).isEqualByComparingTo("6450");

        // equal to the statements, company and per branch, for each month
        for (LocalDate start : List.of(m0, m1, today.withDayOfMonth(1))) {
            LocalDate end = start.plusMonths(1).minusDays(1).isAfter(today) ? today : start.plusMonths(1).minusDays(1);
            String k = start.toString().substring(0, 7);
            assertThat(dec(pnl.get(k).get("netProfit"))).as("net profit " + k)
                    .isEqualByComparingTo(reportTotal("fs.profit-and-loss", start, end, null, "netProfit"));
            assertThat(dec(pnl.get(k).get("netRevenue"))).as("net revenue " + k)
                    .isEqualByComparingTo(reportTotal("fs.profit-and-loss", start, end, null, "netRevenue"));
            for (String b : List.of(branchA, branchB)) {
                JsonNode bp = state.get("pnlByBranch").get(b).get(k);
                BigDecimal mine = bp == null ? BigDecimal.ZERO : dec(bp.get("netProfit"));
                assertThat(mine).as("branch " + b + " " + k).isEqualByComparingTo(reportTotal("fs.profit-and-loss",
                        start, end, List.of(b), "netProfit"));
            }
        }
        assertThat(dec(state.get("cash").get("balance"))).isEqualByComparingTo(reportTotal("fs.cash-flow",
                today.withDayOfMonth(1), today, null, "closingCash"));

        // overview: last complete month vs the one before
        JsonNode ov = call("GET", "/decision/overview", null, token).body();
        assertThat(ov.get("kind").asString()).isEqualTo("actual");
        assertThat(ov.get("financeVisible").asBoolean()).isTrue();
        assertThat(ov.get("lastCompleteMonth").asString()).isEqualTo(k1);
        JsonNode np = kpi(ov.get("kpis"), "netProfit");
        assertThat(dec(np.get("value"))).isEqualByComparingTo("550");
        assertThat(dec(np.get("previous"))).isEqualByComparingTo("700");
        assertThat(dec(np.get("changePct"))).isEqualByComparingTo("-21.4");
        assertThat(ov.get("branches")).hasSize(2);
        assertThat(ov.get("dataQuality").get("grade").asString()).isIn("C", "D");

        // nothing written to the books by any of this
        assertThat(booksRows()).isEqualTo(before);
    }

    static JsonNode kpi(JsonNode list, String key) {
        for (JsonNode k : list) {
            if (k.get("key").asString().equals(key)) {
                return k;
            }
        }
        throw new AssertionError("no kpi " + key);
    }

    @Test
    @DisplayName("DC-BASE-7: a frozen baseline verifies; a back-dated posting shows as a changed month")
    void verify() {
        String id = call("POST", "/decision/baselines", Map.of(), token).body().get("id").asString();
        JsonNode v = call("POST", "/decision/baselines/" + id + "/verify", null, token).body();
        assertThat(v.get("intact").asBoolean()).isTrue();
        assertThat(v.get("ledgerUnchanged").asBoolean()).as(v.toString()).isTrue();
        assertThat(v.get("changedMonths")).isEmpty();

        // a month the reconciliation test does not look at, inside the 24-month window
        LocalDate back = m0.minusMonths(3).plusDays(10);
        post(back, "opex", -7, branchA, "eq");
        JsonNode after = call("POST", "/decision/baselines/" + id + "/verify", null, token).body();
        assertThat(after.get("intact").asBoolean()).isTrue();
        assertThat(after.get("ledgerUnchanged").asBoolean()).isFalse();
        assertThat(after.get("changedMonths").toString()).contains(back.toString().substring(0, 7));
        long audits = jdbc.sql("SELECT count(*) FROM \"DcAuditEvent\" WHERE \"entityId\" = ? AND action = 'create'")
                .param(id).query(Long.class).single();
        assertThat(audits).isEqualTo(1);
    }

    @Test
    @DisplayName("DC-SEC: org isolation, finance blocks need decision:finance, settings and cost classes validated")
    void securityAndSettings() {
        String id = call("POST", "/decision/baselines", Map.of(), token).body().get("id").asString();
        assertThat(call("GET", "/decision/baselines/" + id, null, otherToken).status()).isEqualTo(404);
        assertThat(call("POST", "/decision/baselines/" + id + "/verify", null, otherToken).status()).isEqualTo(404);
        assertThat(call("GET", "/decision/baselines", null, otherToken).body().toString()).doesNotContain(id);

        String viewer = tokenHolding(Permissions.DECISION__VIEW);
        JsonNode ov = call("GET", "/decision/overview", null, viewer).body();
        assertThat(ov.get("financeVisible").asBoolean()).isFalse();
        assertThat(ov.get("kpis")).isEmpty();
        assertThat(ov.get("dataQuality").get("grade")).isNotNull();

        assertThat(call("PUT", "/decision/settings", Map.of("historyMonths", 6), token).status()).isEqualTo(400);
        assertThat(call("PUT", "/decision/settings", Map.of("discountRate", 1), token).status()).isEqualTo(400);
        assertThat(call("PUT", "/decision/settings", Map.of("bogus", 1), token).status()).isEqualTo(400);
        JsonNode s = call("PUT", "/decision/settings", Map.of("minimumCash", 2500, "historyMonths", 12), token).body();
        assertThat(dec(s.get("minimumCash"))).isEqualByComparingTo("2500");
        assertThat(s.get("historyMonths").asInt()).isEqualTo(12);
        assertThat(call("GET", "/decision/settings", null, otherToken).body().get("historyMonths").asInt())
                .isEqualTo(24);

        JsonNode classes = call("GET", "/decision/cost-classes", null, token).body();
        assertThat(classes.toString()).contains(acc.get("cogs"), acc.get("opex")).doesNotContain(acc.get("rev"));
        Res bad = call("PUT", "/decision/cost-classes/" + acc.get("rev"), Map.of("behaviour", "fixed", "directness",
                "direct"), token);
        assertThat(bad.status()).isEqualTo(400);
        assertThat(call("PUT", "/decision/cost-classes/" + acc.get("opex"), Map.of("behaviour", "step_fixed",
                "directness", "indirect"), token).status()).isEqualTo(400);
        JsonNode set = call("PUT", "/decision/cost-classes/" + acc.get("opex"), Map.of("behaviour", "variable_revenue",
                "directness", "indirect", "note", "card fees"), token).body();
        assertThat(set.get("behaviour").asString()).isEqualTo("variable_revenue");
        assertThat(set.get("overridden").asBoolean()).isTrue();
        assertThat(call("PUT", "/decision/cost-classes/" + acc.get("opex"), Map.of(), otherToken).status())
                .isEqualTo(404);
        JsonNode reset = call("PUT", "/decision/cost-classes/" + acc.get("opex"), Map.of(), token).body();
        assertThat(reset.get("behaviour").asString()).isEqualTo("fixed");
        assertThat(reset.get("overridden").asBoolean()).isFalse();
        call("PUT", "/decision/settings", Map.of("historyMonths", 24), token);
    }

    @Test
    @DisplayName("authorization matrix: every Decision Center route answers 401 anonymous and 403 without permission")
    void authorization() {
        assertThat(assertAuthorizationMatrix(DecisionController.class, BaselineController.class)).isGreaterThanOrEqualTo(10);
    }
}
