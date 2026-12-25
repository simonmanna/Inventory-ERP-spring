package com.inventoryerp.performance.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.performance.spi.KpiDescriptor;
import com.inventoryerp.performance.spi.KpiOwner;
import com.inventoryerp.performance.spi.KpiParts;
import com.inventoryerp.performance.spi.KpiPeople;
import com.inventoryerp.performance.spi.KpiQuery;
import com.inventoryerp.performance.spi.KpiSource;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import tools.jackson.databind.JsonNode;

/**
 * The calculation itself, in a company of 200 people with 20,000 invoices: one query per figure however many people it is
 * for (OPS-3), and a figure that cannot be read leaves the others alone (SRC-4). The rows are written by SQL, because the
 * routes are what the other suites test.
 */
class PerfFiguresIT extends ApiTestSupport {

    static final int PEOPLE = 200;
    static final int INVOICES = 20_000;
    static final List<String> KPIS = List.of("sales.net_sales", "sales.units_sold", "sales.gross_profit",
            "sales.new_customers", "sales.cash_collected");

    @Autowired
    PerfDb db;

    @Autowired
    KpiPeople people;

    @Autowired
    PerfSetup setup;

    @Autowired
    PerfNotices notices;

    @Autowired
    List<KpiSource> sources;

    final LocalDate today = demoToday();
    final LocalDate start = today.minusMonths(1).withDayOfMonth(1);
    final LocalDate end = start.plusMonths(1).minusDays(1);
    /** KPI id by the key of its figure. */
    final Map<String, String> kpis = new HashMap<>();

    /** Counts the questions and can refuse to answer one of them. */
    static class Watched implements KpiSource {
        final KpiSource real;
        final AtomicInteger questions;
        final Set<String> broken;

        Watched(KpiSource real, AtomicInteger questions, Set<String> broken) {
            this.real = real;
            this.questions = questions;
            this.broken = broken;
        }

        @Override
        public List<KpiDescriptor> kpis() {
            return real.kpis();
        }

        @Override
        public Map<String, KpiParts> measure(KpiQuery query) {
            questions.incrementAndGet();
            if (broken.contains(query.key())) {
                throw new IllegalStateException("the report behind " + query.key() + " is broken");
            }
            return real.measure(query);
        }
    }

    PerfFigures figures(AtomicInteger questions, Set<String> broken) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        for (int i = 0; i < sources.size(); i++) {
            beans.addBean("source" + i, new Watched(sources.get(i), questions, broken));
        }
        PerfKpiSources watched = new PerfKpiSources(beans.getBeanProvider(KpiSource.class));
        return new PerfFigures(db, new PerfMeasure(db, watched, people, txm), setup, notices, txm);
    }

    <T> T inCompany(java.util.function.Supplier<T> body) {
        return TenantContext.run(TenantStore.organization(otherOrg), body);
    }

    @BeforeAll
    void company() {
        Res library = call("GET", "/performance/kpis?pageSize=200", null, otherToken); // adds the standard figures
        for (JsonNode k : library.body().get("data")) {
            if (!k.get("sourceKey").isNull()) {
                kpis.put(k.get("sourceKey").asString(), k.get("id").asString());
            }
        }
        String o = otherOrg;
        String p = o.substring(0, 8);
        jdbc.sql("INSERT INTO \"HrDepartment\" (id, \"organizationId\", code, name, \"updatedAt\") VALUES (?, ?, 'BULK',"
                + " 'Sales', now())").params(p + "-d", o).update();
        jdbc.sql("INSERT INTO \"User\" (id, \"organizationId\", email, \"passwordHash\", \"firstName\", \"updatedAt\")"
                + " SELECT ? || '-u' || i, ?, ? || i || '@bulk.test', 'x', 'Seller ' || i, now() FROM generate_series(1, ?) i")
                .params(p, o, p, PEOPLE).update();
        jdbc.sql("INSERT INTO \"HrEmployee\" (id, \"organizationId\", \"employeeCode\", \"userId\", \"firstName\","
                + " \"departmentId\", \"hireDate\", \"updatedAt\") SELECT ? || '-e' || i, ?, 'B' || i, ? || '-u' || i,"
                + " 'Seller ' || i, ?, ?::date, now() FROM generate_series(1, ?) i").params(p, o, p, p + "-d",
                        start.minusYears(2).toString(), PEOPLE).update();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"salespersonId\","
                + " \"updatedAt\") SELECT ? || '-c' || i, ?, 'C' || i, 'Customer ' || i, true, ? || '-u' || (1 + i % ?),"
                + " now() FROM generate_series(1, 1000) i").params(p, o, p, PEOPLE).update();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"salesPrice\", \"costPrice\","
                + " \"updatedAt\") VALUES (?, ?, 'BULK', 'Survey', 'service', 100, 60, now())").params(p + "-p", o).update();
        // a third of the invoices in the month measured, the others in the 24 months before it; amounts 1 to 500
        jdbc.sql("INSERT INTO \"Document\" (id, \"organizationId\", \"documentNumber\", \"documentType\", \"partnerId\","
                + " \"issueDate\", status, subtotal, \"totalAmount\", \"salespersonId\", \"sourceKind\", \"updatedAt\","
                + " \"documentTypeId\") SELECT ? || '-i' || i, ?, 'BULK-' || i, 'sales_invoice', ? || '-c' || (1 + i % 1000),"
                + " (?::date + CASE WHEN i % 3 = 0 THEN i % ? ELSE -1 - i % 700 END) + interval '9 hours', 'posted',"
                + " 1 + i % 500, 1 + i % 500, ? || '-u' || (1 + i % ?), 'manual', now(), (SELECT id FROM \"DocumentTypeDef\""
                + " WHERE code = 'sales_invoice') FROM generate_series(1, ?) i").params(p, o, p, start.toString(),
                        end.getDayOfMonth(), p, PEOPLE, INVOICES).update();
        jdbc.sql("INSERT INTO \"DocumentLine\" (id, \"organizationId\", \"documentId\", \"productId\", description, quantity,"
                + " \"unitPrice\", subtotal, total) SELECT ? || '-l' || i, ?, ? || '-i' || i, ?, 'Survey', 2, (1 + i % 500)"
                + " / 2.0, 1 + i % 500, 1 + i % 500 FROM generate_series(1, ?) i").params(p, o, p, p + "-p", INVOICES)
                .update();
        jdbc.sql("INSERT INTO \"PerfScorecard\" (id, \"organizationId\", level, \"employeeId\", \"periodType\","
                + " \"startDate\", \"endDate\", status) SELECT ? || '-s' || i, ?, 'employee', ? || '-e' || i, 'month',"
                + " ?::date, ?::date, 'active' FROM generate_series(1, ?) i").params(p, o, p, start.toString(),
                        end.toString(), PEOPLE).update();
        for (String key : KPIS) {
            jdbc.sql("INSERT INTO \"PerfGoal\" (id, \"organizationId\", \"scorecardId\", \"kpiId\", state, name, \"sourceKey\","
                    + " method, unit, \"lowerIsBetter\", \"aheadLimit\", \"onTrackLimit\", \"atRiskLimit\", scope, target,"
                    + " weight) SELECT gen_random_uuid()::text, k.\"organizationId\", ? || '-s' || i, k.id, 'active', k.name,"
                    + " k.\"sourceKey\", k.method, k.unit, k.\"lowerIsBetter\", k.\"aheadLimit\", k.\"onTrackLimit\","
                    + " k.\"atRiskLimit\", 'people', 1000, 20 FROM \"PerfKpi\" k, generate_series(1, ?) i WHERE k.id = ?")
                    .params(p, PEOPLE, kpis.get(key)).update();
        }
        jdbc.sql("ANALYZE").update();
    }

    BigDecimal sum(String key) {
        return jdbc.sql("SELECT COALESCE(sum(actual), 0) FROM \"PerfGoal\" WHERE \"organizationId\" = ? AND \"sourceKey\" = ?")
                .params(otherOrg, key).query(BigDecimal.class).single();
    }

    @Test
    @DisplayName("OPS-3: a thousand goals are calculated in under two minutes with one question per figure")
    void thousandGoals() {
        AtomicInteger questions = new AtomicInteger();
        List<String> cards = jdbc.sql("SELECT id FROM \"PerfScorecard\" WHERE \"organizationId\" = ?").param(otherOrg)
                .query(String.class).list();
        assertThat(cards).hasSize(PEOPLE);
        long began = System.nanoTime();
        Set<String> failed = inCompany(() -> figures(questions, Set.of()).calculate(cards, today.minusDays(1)));
        Duration took = Duration.ofNanos(System.nanoTime() - began);
        System.out.println("OPS-3: " + PEOPLE * KPIS.size() + " goals over " + INVOICES + " invoices took "
                + took.toMillis() + " ms");
        assertThat(failed).isEmpty();
        assertThat(questions).as("one query per figure, not one per person").hasValue(KPIS.size());
        assertThat(took).isLessThan(Duration.ofMinutes(2));

        BigDecimal sold = jdbc.sql("SELECT sum(l.subtotal) FROM \"DocumentLine\" l JOIN \"Document\" d ON d.id ="
                + " l.\"documentId\" WHERE d.\"organizationId\" = ? AND d.\"issueDate\" >= ?::date AND d.\"issueDate\" <"
                + " ?::date").params(otherOrg, start.toString(), end.plusDays(1).toString()).query(BigDecimal.class).single();
        assertThat(sum("sales.net_sales")).as("everything sold belongs to somebody").isEqualByComparingTo(sold);
        assertThat(sum("sales.cash_collected")).as("nobody paid: a real zero").isEqualByComparingTo("0");
        assertThat(jdbc.sql("SELECT count(*) FROM \"PerfScorecard\" WHERE \"organizationId\" = ? AND overall IS NOT NULL")
                .param(otherOrg).query(Long.class).single()).isEqualTo(PEOPLE);
        assertThat(jdbc.sql("SELECT count(*) FROM \"PerfGoalValue\" WHERE \"organizationId\" = ?").param(otherOrg)
                .query(Long.class).single()).isGreaterThanOrEqualTo(PEOPLE * KPIS.size());
    }

    @Test
    @DisplayName("SRC-4: a figure that cannot be read keeps its last value and is named; the others are calculated")
    void brokenSource() {
        List<String> one = List.of(otherOrg.substring(0, 8) + "-s7");
        inCompany(() -> figures(new AtomicInteger(), Set.of()).calculate(one, today.minusDays(1)));
        Map<String, Object> before = goal("sales.net_sales");
        assertThat(before.get("failedAt")).isNull();
        BigDecimal units = (BigDecimal) goal("sales.units_sold").get("actual");
        jdbc.sql("UPDATE \"DocumentLine\" SET quantity = quantity + 1, subtotal = subtotal + 1 WHERE \"organizationId\" = ? AND"
                + " \"documentId\" IN (SELECT id FROM \"Document\" WHERE \"salespersonId\" = ?)").params(otherOrg,
                        otherOrg.substring(0, 8) + "-u7").update();

        Set<String> failed = inCompany(() -> figures(new AtomicInteger(), Set.of("sales.net_sales")).calculate(one, today
                .minusDays(1)));
        assertThat(failed).containsExactly("Net sales");
        Map<String, Object> kept = goal("sales.net_sales");
        assertThat(kept.get("actual")).isEqualTo(before.get("actual"));
        assertThat(kept.get("figuresAt")).isEqualTo(before.get("figuresAt"));
        assertThat(kept.get("failedAt")).as("shown on the scorecard").isNotNull();
        assertThat((BigDecimal) goal("sales.units_sold").get("actual")).as("the others go on").isGreaterThan(units);
        JsonNode card = call("GET", "/performance/scorecards/" + one.get(0), null, otherToken).body();
        for (JsonNode g : card.get("goals")) {
            assertThat(g.get("failedAt").isNull()).as(g.get("name").asString()).isEqualTo(!"Net sales".equals(g.get("name")
                    .asString()));
        }

        inCompany(() -> figures(new AtomicInteger(), Set.of()).calculate(one, today.minusDays(1)));
        assertThat(goal("sales.net_sales").get("failedAt")).as("read again").isNull();
        assertThat((BigDecimal) goal("sales.net_sales").get("actual")).isGreaterThan((BigDecimal) before.get("actual"));
    }

    Map<String, Object> goal(String key) {
        return jdbc.sql("SELECT * FROM \"PerfGoal\" WHERE \"scorecardId\" = ? AND \"sourceKey\" = ?").params(otherOrg
                .substring(0, 8) + "-s7", key).query().singleRow();
    }

    /** Somebody with a login who may see sales reports, but only those of one new branch. Returns the token and the branch. */
    String[] limited(String name, String roleId) {
        String p = otherOrg.substring(0, 8);
        String email = p + "-" + name + "@bulk.test";
        String user = createUser(otherOrg, email, "Perf@12345", roleId);
        jdbc.sql("INSERT INTO \"HrEmployee\" (id, \"organizationId\", \"employeeCode\", \"userId\", \"firstName\","
                + " \"hireDate\", \"updatedAt\") VALUES (?, ?, ?, ?, ?, ?::date, now())").params(p + "-" + name, otherOrg,
                        name, user, name, start.minusYears(2).toString()).update();
        jdbc.sql("INSERT INTO \"Branch\" (id, \"organizationId\", code, name, \"updatedAt\") VALUES (?, ?, ?, ?, now())")
                .params(p + "-branch-" + name, otherOrg, name, name).update();
        jdbc.sql("INSERT INTO \"UserDataScope\" (id, \"organizationId\", \"userId\", \"branchId\") VALUES (?, ?, ?, ?)")
                .params(p + "-scope-" + name, otherOrg, user, p + "-branch-" + name).update();
        return new String[] {login(otherOrgCode, email, "Perf@12345"), p + "-branch-" + name};
    }

    @Test
    @DisplayName("SEC-4: two managers limited to different branches see and refresh the same figure")
    void branchLimits() {
        String p = otherOrg.substring(0, 8);
        String role = call("POST", "/roles", Map.of("name", "Branch manager", "description", "Manager", "permissions",
                List.of("performance:self", "performance:manage", "sales:report:read")), otherToken).body().get("id")
                        .asString();
        String[] north = limited("north", role);
        String[] south = limited("south", role);
        jdbc.sql("UPDATE \"HrEmployee\" SET \"supervisorId\" = ? WHERE id = ?").params(p + "-north", p + "-e8").update();
        jdbc.sql("UPDATE \"HrDepartment\" SET \"managerId\" = ? WHERE id = ?").params(p + "-south", p + "-d").update();
        // every second invoice of this person in the north, the others in the south
        jdbc.sql("UPDATE \"Document\" SET \"branchId\" = CASE WHEN substring(id from '[0-9]+$')::int / ? % 2 = 0 THEN ? ELSE ?"
                + " END WHERE \"organizationId\" = ? AND \"salespersonId\" = ?").params(PEOPLE, north[1], south[1], otherOrg,
                        p + "-u8").update();

        // in the sales report each of them sees one half only
        BigDecimal inNorth = reported(north[0]);
        BigDecimal inSouth = reported(south[0]);
        BigDecimal all = reported(otherToken);
        assertThat(inNorth).isPositive();
        assertThat(inSouth).isPositive();
        assertThat(inNorth.add(inSouth)).isEqualByComparingTo(all);

        // on the scorecard both see the whole figure, whoever calculated it last
        String path = "/performance/scorecards/" + p + "-s8";
        for (String who : List.of(north[0], south[0], otherToken)) {
            Res r = call("POST", path + "/refresh", null, who);
            assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
            for (String viewer : List.of(north[0], south[0], otherToken)) {
                assertThat(netSales(call("GET", path, null, viewer).body())).isEqualByComparingTo(all);
            }
        }
    }

    /** What the Sales by Salesperson report shows this viewer for seller 8 in the month measured. */
    BigDecimal reported(String token) {
        Res r = call("GET", "/sales/report-center/run/sales-by-salesperson?from=" + start + "&to=" + end, null, token);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body().get("rows").valueStream().filter(x -> (otherOrg.substring(0, 8) + "-u8").equals(x.path("k0")
                .asString(""))).map(x -> new BigDecimal(x.get("revenue").asString())).findFirst().orElse(BigDecimal.ZERO);
    }

    static BigDecimal netSales(JsonNode card) {
        return card.get("goals").valueStream().filter(g -> "Net sales".equals(g.get("name").asString())).findFirst()
                .orElseThrow(() -> new AssertionError("no figure in " + card)).get("actual").decimalValue();
    }

    @Test
    @DisplayName("SRC-5: what one person sold is the same figure for them, their department and the company")
    void sameFigure() {
        LocalDate day = start.plusDays(3); // a day with sales in months of every length
        KpiOwner all = KpiOwner.of("all", inCompany(() -> new org.springframework.transaction.support.TransactionTemplate(txm)
                .execute(s -> people.members(day, day))).stream().map(m -> new KpiOwner.Person(m.employeeId(), m.userId()))
                .toList());
        Map<String, KpiParts> m = inCompany(() -> new org.springframework.transaction.support.TransactionTemplate(txm)
                .execute(s -> sources.stream().filter(x -> x.kpis().stream().anyMatch(k -> "sales.net_sales".equals(k.key())))
                        .findFirst().orElseThrow().measure(new KpiQuery("sales.net_sales", day, day, Map.of(), List.of(all,
                                KpiOwner.company("company"))))));
        assertThat(m.get("all").part()).isPositive().isEqualByComparingTo(m.get("company").part());
    }
}
