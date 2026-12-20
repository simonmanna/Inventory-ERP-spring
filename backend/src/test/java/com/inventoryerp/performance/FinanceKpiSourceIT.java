package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.performance.spi.KpiFilter;
import com.inventoryerp.performance.spi.KpiOwner;
import com.inventoryerp.performance.spi.KpiOwner.Person;
import com.inventoryerp.performance.spi.KpiParts;
import com.inventoryerp.performance.spi.KpiQuery;
import com.inventoryerp.performance.spi.KpiSource;
import com.inventoryerp.performance.spi.KpiTarget;
import com.inventoryerp.performance.spi.KpiTargetQuery;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/** Every finance KPI beside the report it must equal, on the same data (docs/spec/performance.md section 8, SRC-2). */
class FinanceKpiSourceIT extends ApiTestSupport {

    static final KpiOwner COMPANY = KpiOwner.company("company");

    @Autowired
    List<KpiSource> sources;

    final LocalDate today = demoToday();
    String parent;
    String child;
    String rent;
    String sales;
    String cash;

    @BeforeAll
    void ledger() {
        parent = centre("Plant", null);
        child = centre("Line", parent);
        rent = account("KPI rent", mapped("default_expense"));
        sales = account("KPI sales", mapped("sales_revenue"));
        cash = account("KPI clearing", mapped("grni_accrued"));
        journal(rent, cash, 1200, parent);
        journal(rent, cash, 800, child);
        journal(cash, sales, 5000, child);
        journal(rent, cash, 70, null);
    }

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    String centre(String name, String parentId) {
        Map<String, Object> b = new LinkedHashMap<>(Map.of("code", "KPI-" + sfx(), "name", name + " " + sfx()));
        if (parentId != null) {
            b.put("parentId", parentId);
        }
        return ok(201, "POST", "/cost-centers", b).get("id").asString();
    }

    String mapped(String key) {
        return jdbc.sql("SELECT \"accountId\" FROM \"AccountMapping\" WHERE \"organizationId\" = ? AND key = ? AND"
                + " \"deletedAt\" IS NULL").params(demoOrg, key).query(String.class).single();
    }

    /** A new account beside {@code like}. */
    String account(String name, String like) {
        Map<String, Object> a = jdbc.sql("SELECT code, \"categoryId\" FROM \"Account\" WHERE id = ?").param(like).query()
                .singleRow();
        return ok(201, "POST", "/accounts", Map.of("code", String.valueOf(a.get("code")).charAt(0) + "" + (int) (Math
                .random() * 900000 + 100000), "name", name + " " + sfx(), "categoryId", a.get("categoryId"))).get("id")
                        .asString();
    }

    void journal(String debit, String credit, int amount, String centre) {
        Map<String, Object> dr = new LinkedHashMap<>(Map.of("accountId", debit, "debit", amount));
        Map<String, Object> cr = new LinkedHashMap<>(Map.of("accountId", credit, "credit", amount));
        if (centre != null) {
            (credit.equals(sales) ? cr : dr).put("costCenterId", centre);
        }
        JsonNode e = as("POST", "/journal-entries", Map.of("journalCode", "GEN", "date", today.toString(), "description",
                "KPI", "lines", List.of(dr, cr))).body();
        assertThat(e.get("id")).as(e.toString()).isNotNull();
        if (!"posted".equals(e.get("status").asString())) {
            Res posted = call("POST", "/journal-entries/" + e.get("id").asString() + "/post", Map.of(), approver());
            assertThat(posted.status()).as(posted.raw().body()).isLessThan(300);
        }
    }

    String approver;

    String approver() {
        if (approver == null) {
            String role = jdbc.sql("SELECT id FROM \"Role\" WHERE \"organizationId\" = ? AND name = 'Administrator' AND"
                    + " \"deletedAt\" IS NULL LIMIT 1").param(demoOrg).query(String.class).single();
            String email = "kpi-poster-" + sfx() + "@demo.test";
            createUser(demoOrg, email, "Passw0rd!x", role);
            approver = login("DEMO", email, "Passw0rd!x");
        }
        return approver;
    }

    // ---- measuring -------------------------------------------------------------------------------------------------

    /** Measured as the nightly job does: as the system, without a user. */
    Map<String, KpiParts> measure(String org, String key, LocalDate from, LocalDate to, Map<KpiFilter, String> filters,
            List<KpiOwner> owners) {
        KpiSource source = sources.stream().filter(s -> s.kpis().stream().anyMatch(k -> k.key().equals(key))).findFirst()
                .orElseThrow();
        return TenantContext.run(TenantStore.organization(org), () -> new TransactionTemplate(txm).execute(s -> source
                .measure(new KpiQuery(key, from, to, filters, owners))));
    }

    KpiParts company(String key, LocalDate from, LocalDate to, Map<KpiFilter, String> filters) {
        return measure(demoOrg, key, from, to, filters, List.of(COMPANY)).get("company");
    }

    static BigDecimal value(KpiParts p) {
        return (p.whole() == null ? p.part() : p.part().subtract(p.whole())).setScale(2, RoundingMode.HALF_UP);
    }

    static BigDecimal of(JsonNode n) {
        return new BigDecimal(n.asString()).setScale(2, RoundingMode.HALF_UP);
    }

    // ---- beside the reports ----------------------------------------------------------------------------------------

    @Test
    @DisplayName("SRC-2: revenue, expenses and net profit equal the Profit & Loss report for a day, a month and a year")
    void profitAndLoss() {
        for (LocalDate from : List.of(today, today.withDayOfMonth(1), today.withDayOfYear(1))) {
            JsonNode r = ok(200, "GET", "/reports/accounting/profit-and-loss?from=" + from + "&to=" + today, null);
            assertThat(value(company("finance.revenue", from, today, Map.of()))).as("revenue from " + from)
                    .isEqualByComparingTo(of(r.get("netRevenue"))).isGreaterThanOrEqualTo(new BigDecimal("5000"));
            assertThat(value(company("finance.expenses", from, today, Map.of()))).as("expenses from " + from)
                    .isEqualByComparingTo(of(r.get("expense"))).isGreaterThanOrEqualTo(new BigDecimal("2070"));
            assertThat(value(company("finance.net_profit", from, today, Map.of()))).as("net profit from " + from)
                    .isEqualByComparingTo(of(r.get("netProfit")));
        }
    }

    @Test
    @DisplayName("SRC-2: one cost centre with everything below it equals the cost centre Profit & Loss")
    void costCentre() {
        JsonNode r = ok(200, "GET", "/cost-centers/reports/profit-and-loss?from=" + today + "&to=" + today
                + "&costCenterId=" + parent, null);
        JsonNode row = null;
        for (JsonNode c : r.get("costCenters")) {
            row = parent.equals(c.get("costCenterId").asString()) ? c : row;
        }
        Map<KpiFilter, String> f = Map.of(KpiFilter.COST_CENTRE, parent);
        assertThat(value(company("finance.revenue", today, today, f))).isEqualByComparingTo("5000")
                .isEqualByComparingTo(of(row.get("rollupIncome")));
        assertThat(value(company("finance.expenses", today, today, f))).isEqualByComparingTo("2000")
                .isEqualByComparingTo(of(row.get("rollupExpense")));
        assertThat(value(company("finance.net_profit", today, today, f))).isEqualByComparingTo("3000")
                .isEqualByComparingTo(of(row.get("rollupNet")));
        assertThat(value(company("finance.expenses", today, today, Map.of(KpiFilter.COST_CENTRE, child))))
                .as("the line alone").isEqualByComparingTo("800");
    }

    @Test
    @DisplayName("SRC-2: budget variance and budget used equal Budget vs Actual; an open month counts by days over")
    void budget() {
        YearMonth month = YearMonth.from(today);
        YearMonth other = month.getMonthValue() == 1 ? month.plusMonths(1) : month.minusMonths(1);
        String id = ok(201, "POST", "/budgets", Map.of("name", "KPI " + sfx(), "fiscalYear", today.getYear(), "costCenterId",
                parent, "lines", List.of(Map.of("accountId", rent, "period", month.toString(), "amount", 3100),
                        Map.of("accountId", rent, "period", other.toString(), "amount", 400),
                        Map.of("accountId", sales, "period", month.toString(), "amount", 9999)))).get("id").asString();
        Map<KpiFilter, String> f = Map.of(KpiFilter.BUDGET, id);

        JsonNode whole = ok(200, "GET", "/budgets/" + id + "/vs-actual?from=" + month + "&to=" + month, null).get("totals")
                .get("expense");
        KpiParts variance = company("finance.budget_variance", month.atDay(1), month.atEndOfMonth(), f);
        assertThat(variance.part()).isEqualByComparingTo("3100").isEqualByComparingTo(of(whole.get("budget")));
        assertThat(variance.whole()).as("the cost centre of the budget alone, as the report").isEqualByComparingTo("1200")
                .isEqualByComparingTo(of(whole.get("actual")));
        assertThat(value(variance)).as("under budget is positive").isEqualByComparingTo("1900")
                .isEqualByComparingTo(of(whole.get("variance")).negate());
        KpiParts used = company("finance.budget_used", month.atDay(1), month.atEndOfMonth(), f);
        assertThat(used.part()).isEqualByComparingTo("1200");
        assertThat(used.whole()).isEqualByComparingTo("3100");

        // ten days of the month over: ten days of its budget, and what was spent by then
        BigDecimal tenDays = new BigDecimal("3100").multiply(BigDecimal.TEN).divide(BigDecimal.valueOf(month
                .lengthOfMonth()), 2, RoundingMode.HALF_UP);
        KpiParts open = company("finance.budget_variance", month.atDay(1), month.atDay(10), f);
        assertThat(open.part().setScale(2, RoundingMode.HALF_UP)).isEqualByComparingTo(tenDays);
        assertThat(open.whole()).isEqualByComparingTo(today.getDayOfMonth() <= 10 ? "1200" : "0");

        YearMonth first = month.isBefore(other) ? month : other;
        YearMonth last = month.isBefore(other) ? other : month;
        JsonNode two = ok(200, "GET", "/budgets/" + id + "/vs-actual?from=" + first + "&to=" + last, null).get("totals")
                .get("expense");
        KpiParts both = company("finance.budget_variance", first.atDay(1), last.atEndOfMonth(), f);
        assertThat(both.part()).isEqualByComparingTo("3500").isEqualByComparingTo(of(two.get("budget")));
        assertThat(both.whole()).isEqualByComparingTo(of(two.get("actual")));
        assertThat(measure(demoOrg, "finance.budget_used", today.plusYears(3), today.plusYears(3), f, List.of(COMPANY)))
                .as("a period the budget does not cover has no data (CAL-6)").isEmpty();
    }

    @Test
    @DisplayName("LIF-11: an approved budget is offered as a target for its months and cost centre, a draft is not")
    void budgetTarget() {
        YearMonth month = YearMonth.from(today);
        String id = ok(201, "POST", "/budgets", Map.of("name", "Plan " + sfx(), "fiscalYear", today.getYear(), "costCenterId",
                child, "lines", List.of(Map.of("accountId", rent, "period", month.toString(), "amount", 3100),
                        Map.of("accountId", sales, "period", month.toString(), "amount", 9000)))).get("id").asString();
        assertThat(targets("finance.expenses", month.atDay(1), month.atEndOfMonth(), child)).as("a draft").isEmpty();
        jdbc.sql("UPDATE \"Budget\" SET status = 'approved' WHERE id = ?").param(id).update();
        List<KpiTarget> offered = targets("finance.expenses", month.atDay(1), month.atEndOfMonth(), child);
        assertThat(offered).hasSize(1);
        assertThat(offered.getFirst().id()).isEqualTo(id);
        assertThat(offered.getFirst().kind()).isEqualTo(KpiTarget.BUDGET);
        assertThat(offered.getFirst().amount()).isEqualByComparingTo("3100");
        assertThat(targets("finance.revenue", month.atDay(1), month.atEndOfMonth(), child).getFirst().amount())
                .isEqualByComparingTo("9000");
        assertThat(targets("finance.net_profit", month.atDay(1), month.atEndOfMonth(), child).getFirst().amount())
                .isEqualByComparingTo("5900");
        // half a month, another cost centre and the whole company are not what was budgeted
        assertThat(targets("finance.expenses", month.atDay(1), month.atDay(14), child)).isEmpty();
        assertThat(targets("finance.expenses", month.atDay(1), month.atEndOfMonth(), parent)).isEmpty();
        assertThat(targets("finance.expenses", month.atDay(1), month.atEndOfMonth(), null).stream().map(KpiTarget::id))
                .doesNotContain(id);
    }

    List<KpiTarget> targets(String key, LocalDate from, LocalDate to, String centre) {
        KpiSource source = sources.stream().filter(s -> s.kpis().stream().anyMatch(k -> k.key().equals(key))).findFirst()
                .orElseThrow();
        return TenantContext.run(TenantStore.organization(demoOrg), () -> new TransactionTemplate(txm).execute(s -> source
                .targets(new KpiTargetQuery(key, from, to, centre == null ? Map.of() : Map.of(KpiFilter.COST_CENTRE, centre),
                        "company", null, null))));
    }

    @Test
    @DisplayName("SRC-2: department spending equals Expense Analysis by department, split expenses too")
    void departmentSpending() {
        String works = ok(201, "POST", "/hr/departments", Map.of("code", "KW-" + sfx(), "name", "Works " + sfx())).get("id")
                .asString();
        String office = ok(201, "POST", "/hr/departments", Map.of("code", "KO-" + sfx(), "name", "Office " + sfx())).get("id")
                .asString();
        String supplier = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isSupplier\", \"updatedAt\") VALUES (?, ?,"
                + " ?, ?, true, now())").params(supplier, demoOrg, "KPS-" + sfx(), "KPI supplier " + sfx()).update();
        String category = ok(201, "POST", "/expense-categories", Map.of("name", "KPI " + sfx(), "ledgerAccountId", rent))
                .get("id").asString();
        expense(300, supplier, category, Map.of("departmentId", works));
        expense(1000, supplier, category, Map.of("allocations", List.of(Map.of("percent", 60, "departmentId", works),
                Map.of("percent", 40, "departmentId", office))));
        JsonNode report = ok(200, "GET", "/expense-reports/summary?groupBy=department&dateFrom=" + today + "&dateTo=" + today,
                null);
        Map<String, BigDecimal> byDepartment = new LinkedHashMap<>();
        report.get("rows").forEach(r -> byDepartment.put(r.path("key").asString(""), of(r.get("amount"))));
        for (Map.Entry<String, String> e : Map.of(works, "900", office, "400").entrySet()) {
            assertThat(value(company("finance.department_spending", today, today, Map.of(KpiFilter.DEPARTMENT, e.getKey()))))
                    .isEqualByComparingTo(e.getValue()).isEqualByComparingTo(byDepartment.get(e.getKey()));
        }
    }

    void expense(int amount, String supplier, String category, Map<String, Object> extra) {
        Map<String, Object> b = new LinkedHashMap<>(Map.of("title", "KPI " + sfx(), "amount", amount, "expenseDate",
                today.toString(), "paymentType", "CREDIT", "categoryId", category, "supplierId", supplier));
        b.putAll(extra);
        Res r = call("POST", "/expenses", b, Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key",
                UUID.randomUUID().toString()));
        assertThat(r.status()).as(r.raw().body()).isLessThan(300);
        assertThat(r.body().get("status").asString()).as("counts in the report").isNotIn("DRAFT", "RETURNED");
    }

    @Test
    @DisplayName("SRC-2: overdue debt equals the ageing report past due, per salesperson and per branch, on any day")
    void overdueDebt() {
        String ann = createUser(demoOrg, "kpi-debt-" + sfx() + "@demo.test", "Passw0rd!x", null);
        String customer = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"salespersonId\","
                + " \"updatedAt\") VALUES (?, ?, ?, ?, true, ?, now())").params(customer, demoOrg, "KPD-" + sfx(),
                        "KPI debtor " + sfx(), ann).update();
        String product = ok(201, "POST", "/products", Map.of("code", "KPD-" + sfx(), "name", "Service " + sfx(),
                "productType", "service", "salesPrice", 1000)).get("id").asString();
        LocalDate issued = today.minusDays(40);
        invoice(customer, product, 700, issued, today.minusDays(10)); // ten days late
        invoice(customer, product, 250, issued, today); // due today: not yet late
        invoice(customer, product, 90, issued, today.plusDays(20));
        String undated = invoice(customer, product, 60, today.minusDays(3), today.minusDays(3));
        jdbc.sql("UPDATE \"Document\" SET \"dueDate\" = NULL WHERE id = ?").param(undated).update();
        String noon = invoice(customer, product, 5, today, today);
        assertThat(noon).isNotBlank();

        for (LocalDate day : List.of(today, today.minusDays(5), today.minusDays(30), today.plusDays(30))) {
            JsonNode report = ageing(day);
            BigDecimal total = BigDecimal.ZERO;
            BigDecimal ours = BigDecimal.ZERO;
            for (JsonNode r : report.get("rows")) {
                JsonNode v = r.path("values");
                if (!v.has("total") || !"line".equalsIgnoreCase(r.path("kind").asString("line"))) {
                    continue;
                }
                BigDecimal late = BigDecimal.ZERO;
                for (Map.Entry<String, JsonNode> c : v.properties()) {
                    if (c.getKey().matches("b\\d+|over") && c.getValue().isValueNode()) { // all but "current"
                        late = late.add(new BigDecimal(c.getValue().asString("0")));
                    }
                }
                total = total.add(late);
                ours = customer.equals(r.path("id").asString("")) ? late : ours;
            }
            Map<String, KpiParts> m = measure(demoOrg, "finance.overdue_debt", day, day, Map.of(), List.of(COMPANY,
                    KpiOwner.of("ann", List.of(new Person(null, ann)))));
            assertThat(value(m.get("company"))).as("company on " + day + ": " + report.get("columns")).isEqualByComparingTo(
                    total.setScale(2, RoundingMode.HALF_UP));
            assertThat(value(m.get("ann"))).as("Ann on " + day).isEqualByComparingTo(ours.setScale(2, RoundingMode.HALF_UP));
        }
        KpiOwner person = KpiOwner.of("ann", List.of(new Person(null, ann)));
        assertThat(value(measure(demoOrg, "finance.overdue_debt", today.withDayOfMonth(1), today, Map.of(), List.of(person))
                .get("ann"))).as("700 late and 60 without a due date").isEqualByComparingTo("760");
    }

    JsonNode ageing(LocalDate day) {
        Res r = as("POST", "/reports/run/ar.aging-summary", Map.of("asOf", day.toString()));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body();
    }

    String invoice(String customer, String product, int amount, LocalDate issued, LocalDate due) {
        String id = ok(200, "POST", "/invoices", Map.of("partnerId", customer, "issueDate", issued.toString(), "dueDate",
                due.toString(), "lines", List.of(Map.of("productId", product, "quantity", 1, "unitPrice", amount))))
                        .get("id").asString();
        ok(200, "POST", "/invoices/" + id + "/post", null);
        return id;
    }

    @Test
    @DisplayName("SEC-6: another company sees none of it")
    void otherCompany() {
        for (String key : List.of("finance.revenue", "finance.expenses", "finance.net_profit", "finance.overdue_debt")) {
            assertThat(value(measure(otherOrg, key, today.minusYears(1), today, Map.of(), List.of(COMPANY)).get("company")))
                    .as(key).isEqualByComparingTo("0");
        }
    }
}
