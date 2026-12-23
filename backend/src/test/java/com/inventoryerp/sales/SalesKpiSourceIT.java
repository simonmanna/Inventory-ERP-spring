package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.performance.spi.KpiFilter;
import com.inventoryerp.performance.spi.KpiOwner;
import com.inventoryerp.performance.spi.KpiOwner.Person;
import com.inventoryerp.performance.spi.KpiParts;
import com.inventoryerp.performance.spi.KpiQuery;
import com.inventoryerp.performance.spi.KpiSource;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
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

/**
 * Every sales KPI beside the report it must equal, on the same data (docs/spec/performance.md section 8, SRC-2): for the
 * whole company, for every salesperson of the report, and limited to a branch and a product category.
 */
class SalesKpiSourceIT extends SaleTestBase {

    static final String PIN = "8642";

    @Autowired
    List<KpiSource> sources;

    final LocalDate today = demoToday();
    String ann;
    String ben;
    /** Belongs to Ann. */
    String annsCustomer;
    /** Belongs to nobody. */
    String loose;
    String service;
    String session;
    String annsInvoice;

    @BeforeAll
    void sales() {
        freshVat();
        ann = createUser(demoOrg, "kpi-ann-" + sfx + "@demo.test", "Orders@12345", null);
        ben = createUser(demoOrg, "kpi-ben-" + sfx + "@demo.test", "Orders@12345", null);
        annsCustomer = customerOf(ann);
        loose = customerOf(null);
        service = survey("KPI", category);

        // Ann: 10 x 1,000 less 10 % = 9,000, one unit credited (900 at the invoiced price or 1,000 as typed)
        annsInvoice = invoice(annsCustomer, null, Map.of("productId", service, "quantity", 10, "unitPrice", 1000,
                "discountPercent", 10));
        post("/credit-notes", body("partnerId", annsCustomer, "issueDate", today.toString(), "reversedDocumentId",
                annsInvoice, "lines", List.of(Map.of("productId", service, "quantity", 1, "unitPrice", 1000))));
        // Ben sells to Ann's customer; a customer of nobody; an order of Ann for a customer of nobody
        invoice(annsCustomer, ben, Map.of("productId", service, "quantity", 3, "unitPrice", 1100));
        invoice(loose, null, Map.of("productId", service, "quantity", 2, "unitPrice", 900));
        String order = order(ann, loose);
        ok(200, "POST", "/invoices/" + money("/sales/orders/" + order + "/invoices", Map.of("mode", "regular")).get("id")
                .asString() + "/post", null);

        // At the till: Ben serves, one of two is returned
        String register = ok(201, "POST", "/cash-registers", Map.of("code", "KPI-" + sfx, "name", "KPI till " + sfx,
                "branchId", branch)).get("id").asString();
        session = money("/cash-sessions/open", Map.of("cashRegisterId", register, "openingFloat", 0)).get("id").asString();
        ok(201, "POST", "/pos/override/pin", Map.of("pin", PIN));
        String sale = till(service, 2, null);
        refundOne(sale);
    }

    // ---- fixtures --------------------------------------------------------------------------------------------------

    static Map<String, Object> body(Object... keyValues) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            m.put((String) keyValues[i], keyValues[i + 1]);
        }
        return m;
    }

    String survey(String code, String categoryId) {
        String id = ok(201, "POST", "/products", Map.of("code", code + "-" + sfx, "name", code + " survey " + sfx,
                "productType", "service", "salesPrice", 1000, "costPrice", 400, "categoryId", categoryId)).get("id")
                .asString();
        jdbc.sql("UPDATE \"Product\" SET \"invoicePolicy\" = 'ordered' WHERE id = ?").param(id).update();
        return id;
    }

    /** For a test that sells more: the figures worked out by hand are those of {@link #category}. */
    String otherCategory(String name) {
        return ok(201, "POST", "/product-categories", Map.of("name", name + " " + sfx, "incomeAccountId", income)).get("id")
                .asString();
    }

    String customerOf(String salesperson) {
        String id = partner("KPI customer " + UUID.randomUUID().toString().substring(0, 6), null);
        jdbc.sql("UPDATE \"Partner\" SET \"salespersonId\" = ? WHERE id = ?").params(salesperson, id).update();
        return id;
    }

    String post(String path, Map<String, Object> body) {
        String id = ok(200, "POST", path, body).get("id").asString();
        ok(200, "POST", path + "/" + id + "/post", null);
        return id;
    }

    String invoice(String customer, String salesperson, Map<String, Object> line) {
        Map<String, Object> b = body("partnerId", customer, "issueDate", today.toString(), "dueDate",
                today.plusDays(30).toString(), "lines", List.of(line));
        if (salesperson != null) {
            b.put("salespersonId", salesperson);
        }
        return post("/invoices", b);
    }

    String order(String owner, String customer) {
        String id = ok(201, "POST", "/sales/orders", body("partnerId", customer, "branchId", branch, "ownerId", owner,
                "lines", List.of(Map.of("productId", service, "quantity", 4, "unitPrice", 1000)))).get("id").asString();
        ok(200, "POST", "/sales/orders/" + id + "/confirm", null);
        return id;
    }

    /** A till sale served by Ben, paid in cash; the till takes the product's own price, 1,000. */
    String till(String product, int quantity, String customer) {
        Map<String, Object> b = body("cashSessionId", session, "branchId", branch, "lines", List.of(Map.of("productId",
                product, "description", "Survey", "quantity", quantity, "unitPrice", 1000)), "tenders", List.of(Map.of(
                        "method", "cash", "amount", quantity * 1000)));
        if (customer != null) {
            b.put("partnerId", customer);
        }
        String id = money("/pos/checkout", b).get("invoiceId").asString();
        jdbc.sql("UPDATE \"Invoice\" SET \"waiterId\" = ? WHERE id = ?").params(ben, id).update();
        return id;
    }

    void refundOne(String sale) {
        String line = jdbc.sql("SELECT id FROM \"InvoiceItem\" WHERE \"invoiceId\" = ?").param(sale).query(String.class)
                .single();
        money("/pos/invoices/" + sale + "/refund", Map.of("reason", "Returned", "overrideById", adminId, "overridePin", PIN,
                "stockDisposition", "no_return", "cashSessionId", session, "lines", List.of(Map.of("lineId", line,
                        "quantity", 1))));
    }

    // ---- measuring -------------------------------------------------------------------------------------------------

    static KpiOwner person(String userId) {
        return KpiOwner.of(userId, List.of(new Person(null, userId)));
    }

    /** Measured as the nightly job does: as the system, all owners in one query. */
    Map<String, KpiParts> measure(String key, LocalDate from, LocalDate to, Map<KpiFilter, String> filters,
            List<KpiOwner> owners) {
        KpiSource source = sources.stream().filter(s -> s.kpis().stream().anyMatch(k -> k.key().equals(key))).findFirst()
                .orElseThrow();
        return TenantContext.run(TenantStore.organization(demoOrg), () -> new TransactionTemplate(txm).execute(s ->
                source.measure(new KpiQuery(key, from, to, filters, owners))));
    }

    BigDecimal one(String key, LocalDate from, LocalDate to, Map<KpiFilter, String> filters, KpiOwner owner) {
        KpiParts p = measure(key, from, to, filters, List.of(owner)).get(owner.key());
        return p.whole() == null ? p.part() : p.part().subtract(p.whole());
    }

    BigDecimal today(String key, KpiOwner owner) {
        return one(key, today, today, Map.of(KpiFilter.BRANCH, branch), owner);
    }

    JsonNode report(String key, LocalDate from, LocalDate to, Map<KpiFilter, String> filters) {
        StringBuilder q = new StringBuilder("from=" + from + "&to=" + to);
        filters.forEach((k, v) -> q.append('&').append(k == KpiFilter.BRANCH ? "branchId" : "categoryId").append('=')
                .append(v));
        return ok(200, "GET", "/sales/report-center/run/" + key + "?" + q, null);
    }

    static void same(String what, BigDecimal kpi, JsonNode report) {
        BigDecimal r = report == null || report.isNull() ? BigDecimal.ZERO : new BigDecimal(report.asString());
        assertThat(kpi.setScale(2, java.math.RoundingMode.HALF_UP)).as(what + ": KPI beside report")
                .isEqualByComparingTo(r.setScale(2, java.math.RoundingMode.HALF_UP));
    }

    /** {@code kpi} equals {@code field} of the report for everybody in it and for the whole company. */
    int compare(String kpi, String reportKey, String field, LocalDate from, LocalDate to, Map<KpiFilter, String> filters) {
        JsonNode report = report(reportKey, from, to, filters);
        List<KpiOwner> owners = new ArrayList<>(List.of(KpiOwner.company("company")));
        report.get("rows").forEach(r -> {
            if (!r.path("k0").isMissingNode() && !r.get("k0").isNull()) {
                owners.add(person(r.get("k0").asString()));
            }
        });
        Map<String, KpiParts> figures = measure(kpi, from, to, filters, owners);
        String at = kpi + " " + from + ".." + to + " " + filters.keySet();
        KpiParts company = figures.get("company");
        same(at + " company", company.whole() == null ? company.part() : company.part().subtract(company.whole()),
                report.get("totals").get(field));
        int people = 0;
        for (JsonNode r : report.get("rows")) {
            if (r.path("k0").isMissingNode() || r.get("k0").isNull()) {
                continue;
            }
            KpiParts p = figures.get(r.get("k0").asString());
            same(at + " " + r.get("label").asString(), p.whole() == null ? p.part() : p.part().subtract(p.whole()),
                    r.get(field));
            people++;
        }
        return people;
    }

    // ---- beside the reports ----------------------------------------------------------------------------------------

    @Test
    @DisplayName("SRC-2: net sales, units and gross profit equal the salesperson reports for every person, period and filter")
    void besideTheReports() {
        List<Map<KpiFilter, String>> filters = List.of(Map.of(), Map.of(KpiFilter.BRANCH, branch),
                Map.of(KpiFilter.CATEGORY, category), Map.of(KpiFilter.BRANCH, branch, KpiFilter.CATEGORY, category));
        List<LocalDate> starts = List.of(today, today.withDayOfMonth(1), today.minusMonths(6).withDayOfMonth(1));
        int people = 0;
        for (Map<KpiFilter, String> f : filters) {
            for (LocalDate from : starts) {
                people += compare("sales.net_sales", "sales-by-salesperson", "revenue", from, today, f);
                compare("sales.gross_profit", "gp-salesperson", "margin", from, today, f);
                // every product sold here has one unit, so the report's quantity is the base quantity
                if (f.containsKey(KpiFilter.CATEGORY)) {
                    compare("sales.units_sold", "sales-by-salesperson", "quantity", from, today, f);
                }
            }
        }
        assertThat(people).as("people compared").isGreaterThanOrEqualTo(2 * 4 * 3 / 2);

        // and by hand: Ann 9,000 - 1,000 + 4,000, Ben 3,300 + 2,000 - 1,000, nobody 1,800
        Map<KpiFilter, String> ours = Map.of(KpiFilter.CATEGORY, category);
        assertThat(one("sales.net_sales", today, today, ours, person(ann))).isEqualByComparingTo("12000");
        assertThat(one("sales.net_sales", today, today, ours, person(ben))).isEqualByComparingTo("4300");
        assertThat(one("sales.net_sales", today, today, ours, KpiOwner.company("c"))).as("SRC-5: with nobody's 1,800")
                .isEqualByComparingTo("18100");
        assertThat(one("sales.units_sold", today, today, ours, person(ann))).isEqualByComparingTo("13");
        assertThat(one("sales.units_sold", today, today, ours, person(ben))).isEqualByComparingTo("4");
        assertThat(one("sales.net_sales", today.plusDays(1), today.plusDays(1), ours, person(ann)))
                .as("nothing sold is zero, not missing (CAL-6)").isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("ORG-6, OPS-3: a group is the sum of its people and somebody in two groups counts in both")
    void groups() {
        KpiOwner both = KpiOwner.of("both", List.of(new Person(null, ann), new Person(null, ben)));
        KpiOwner twice = KpiOwner.of("twice", List.of(new Person("employee", ben), new Person(null, ben)));
        Map<String, KpiParts> m = measure("sales.net_sales", today, today, Map.of(KpiFilter.CATEGORY, category),
                List.of(both, twice, person(ann), person(ben), person("nobody")));
        assertThat(m.get("both").part()).isEqualByComparingTo(m.get(ann).part().add(m.get(ben).part()));
        assertThat(m.get("twice").part()).isEqualByComparingTo(m.get(ben).part());
        assertThat(m.get("nobody").part()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("KPI-10: units are base units, so two boxes of 24 count as 48")
    void boxes() {
        String piece = unit("PC");
        String box = unit("BOX");
        String p = ok(201, "POST", "/products", Map.of("code", "KPIB-" + sfx, "name", "Boxed " + sfx, "productType",
                "service", "salesPrice", 240)).get("id").asString();
        jdbc.sql("UPDATE \"Product\" SET \"uomId\" = ?, \"salesUomId\" = ? WHERE id = ?").params(piece, box, p).update();
        ok(200, "PATCH", "/products/" + p, Map.of("units", List.of(Map.of("uomId", box, "factor", 24, "isPurchase", true,
                "isSales", true))));
        String cat = otherCategory("Boxes");
        jdbc.sql("UPDATE \"Product\" SET \"categoryId\" = ? WHERE id = ?").params(cat, p).update();
        invoice(annsCustomer, null, Map.of("productId", p, "quantity", 2, "unitPrice", 240, "uomId", box));
        Map<KpiFilter, String> f = Map.of(KpiFilter.CATEGORY, cat);
        assertThat(one("sales.units_sold", today, today, f, person(ann))).isEqualByComparingTo("48");
        assertThat(report("sales-by-salesperson", today, today, f).get("totals").get("quantity").asString())
                .as("SRC-2: the report counts the same units, so boxes and pieces add up").isEqualTo("48");
    }

    String unit(String code) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"UnitOfMeasure\" (id, \"organizationId\", code, name, category, factor, ratio,"
                + " \"roundingPrecision\", \"updatedAt\") VALUES (?, ?, ?, ?, 'unit', 1, 1, 1, now())").params(id, demoOrg,
                        code + "-" + sfx, code).update();
        return id;
    }

    @Test
    @DisplayName("confirmed orders equal the number-of-orders target report; a cancelled order does not count")
    void orders() {
        String cat = order(ben, loose);
        String gone = order(ben, loose);
        ok(200, "POST", "/sales/orders/" + gone + "/cancel", Map.of("reason", "Customer withdrew"));
        LocalDate first = today.withDayOfMonth(1);
        LocalDate last = first.plusMonths(1).minusDays(1);
        String month = first.toString().substring(0, 7);
        for (String who : List.of(ann, ben)) {
            ok(201, "POST", "/sales/targets", Map.of("month", month, "metric", "order_count", "salespersonId", who,
                    "amount", 10));
        }
        JsonNode targets = ok(200, "GET", "/sales/targets/achievement?month=" + month, null);
        for (JsonNode t : targets) {
            String who = t.path("salespersonId").asString("");
            if ("order_count".equals(t.path("metric").asString("")) && List.of(ann, ben).contains(who)) {
                same("confirmed orders", one("sales.confirmed_orders", first, last, Map.of(), person(who)),
                        t.get("actualAmount"));
            }
        }
        assertThat(cat).isNotEqualTo(gone);
        assertThat(one("sales.confirmed_orders", first, last, Map.of(), person(ann))).isEqualByComparingTo("1");
        assertThat(one("sales.confirmed_orders", first, last, Map.of(), person(ben))).isEqualByComparingTo("1");
        assertThat(one("sales.confirmed_orders", first, last, Map.of(KpiFilter.BRANCH, branch), KpiOwner.company("c")))
                .isEqualByComparingTo("2");
    }

    @Test
    @DisplayName("new customers: each counted once, for whoever made the first sale, at the till too")
    void newCustomers() {
        // Ann's customer was first served by Ann, though Ben sold to them as well; "loose" first bought from nobody
        String more = survey("KPIN", otherCategory("New customers"));
        BigDecimal before = one("sales.new_customers", today, today, Map.of(), person(ann));
        BigDecimal bens = one("sales.new_customers", today, today, Map.of(), person(ben));
        assertThat(before).isEqualByComparingTo("1");
        assertThat(bens).isEqualByComparingTo("0");

        String atTheTill = customerOf(ann);
        till(more, 1, atTheTill);
        assertThat(one("sales.new_customers", today, today, Map.of(), person(ben))).as("served by Ben")
                .isEqualByComparingTo("1");
        invoice(atTheTill, ann, Map.of("productId", more, "quantity", 1, "unitPrice", 10));
        assertThat(one("sales.new_customers", today, today, Map.of(), person(ann))).as("not new a second time")
                .isEqualByComparingTo("1");

        String takenOver = customerOf(ann);
        String opening = invoice(takenOver, ann, Map.of("productId", more, "quantity", 1, "unitPrice", 10));
        jdbc.sql("UPDATE \"Document\" SET \"sourceKind\" = 'opening_balance' WHERE id = ?").param(opening).update();
        invoice(takenOver, ann, Map.of("productId", more, "quantity", 1, "unitPrice", 20));
        assertThat(one("sales.new_customers", today, today, Map.of(), person(ann))).as("came in with an opening balance")
                .isEqualByComparingTo("1");

        // beside the report, where every customer is served by one person
        String own = branch("New customers " + sfx);
        for (String seller : List.of(ann, ann, ben)) {
            String id = invoice(customerOf(seller), null, Map.of("productId", more, "quantity", 1, "unitPrice", 10));
            jdbc.sql("UPDATE \"Document\" SET \"branchId\" = ? WHERE id = ?").params(own, id).update();
        }
        Map<KpiFilter, String> there = Map.of(KpiFilter.BRANCH, own);
        assertThat(compare("sales.new_customers", "customer-acquisition", "newCustomers", today, today, there)).isEqualTo(2);
        assertThat(one("sales.new_customers", today, today, there, person(ann))).isEqualByComparingTo("2");
    }

    /** The company, Ann, Ben, the Sales Collection Summary and the Refund Report, today and in every branch. */
    List<BigDecimal> cashToday() {
        return List.of(one("sales.cash_collected", today, today, Map.of(), KpiOwner.company("c")),
                one("sales.cash_collected", today, today, Map.of(), person(ann)),
                one("sales.cash_collected", today, today, Map.of(), person(ben)),
                new BigDecimal(report("collection-summary", today, today, Map.of()).get("totals").get("total").asString()),
                refunds());
    }

    @Test
    @DisplayName("cash collected by hand: 52,000 received, 2,000 of it by gift card, 1,500 refunded = 48,500")
    void cashByHand() {
        String own = branch("Cash branch " + sfx);
        String sold = survey("KPIP", otherCategory("Cash"));
        String invoice = invoice(annsCustomer, null, Map.of("productId", sold, "quantity", 30, "unitPrice", 1000));
        String register = ok(201, "POST", "/cash-registers", Map.of("code", "KPIC-" + sfx, "name", "Cash till " + sfx,
                "branchId", own)).get("id").asString();
        String till = money("/cash-sessions/open", Map.of("cashRegisterId", register, "openingFloat", 0)).get("id")
                .asString();
        String code = "KPI-" + sfx;
        money("/pos/gift-cards", Map.of("code", code, "amount", 2000, "cashSessionId", till, "method", "cash"));
        List<BigDecimal> before = cashToday();
        receipt(annsCustomer, 30000, own, invoice);
        receipt(loose, 20000, own, null);

        String sale = money("/pos/checkout", Map.of("cashSessionId", till, "branchId", own, "lines", List.of(Map.of(
                "productId", sold, "description", "Survey", "quantity", 2, "unitPrice", 1000)), "tenders", List.of(
                        Map.of("method", "gift_card", "amount", 2000, "reference", code)))).get("invoiceId").asString();
        jdbc.sql("UPDATE \"Invoice\" SET \"waiterId\" = ? WHERE id = ?").params(ben, sale).update();

        String credit = money("/sales/credit-notes", body("partnerId", annsCustomer, "type", "billing_error", "reason",
                "Overcharged", "invoiceId", invoice, "lines", List.of(Map.of("productId", sold, "quantity", 1,
                        "unitPrice", 1500)))).get("id").asString();
        money("/sales/credit-notes/" + credit + "/refund", Map.of("paymentMethod", "bank"));

        List<BigDecimal> after = cashToday();
        List<BigDecimal> change = java.util.stream.IntStream.range(0, after.size()).mapToObj(i -> after.get(i).subtract(
                before.get(i))).toList();
        assertThat(change.get(3)).as("Sales Collection Summary").isEqualByComparingTo("52000");
        assertThat(change.get(4)).as("Refund Report").isEqualByComparingTo("1500");
        assertThat(change.get(0)).isEqualByComparingTo("48500").isEqualByComparingTo(change.get(3).subtract(change.get(4))
                .subtract(new BigDecimal("2000")));
        assertThat(change.get(1)).as("30,000 less the 1,500 refunded").isEqualByComparingTo("28500");
        assertThat(change.get(2)).as("only a gift card").isEqualByComparingTo("0");

        // what the till took, the gift card too, belongs to the branch of the till; a refund on a credit note carries no
        // branch, in the Refund Report as here
        Map<KpiFilter, String> f = Map.of(KpiFilter.BRANCH, own);
        BigDecimal inBranch = one("sales.cash_collected", today, today, f, KpiOwner.company("c"));
        JsonNode summary = report("collection-summary", today, today, f).get("totals");
        assertThat(report("refunds", today, today, f).get("totals").path("amount").asString("0")).isEqualTo("0");
        assertThat(inBranch).isEqualByComparingTo("50000").isEqualByComparingTo(new BigDecimal(summary.get("total")
                .asString()).subtract(new BigDecimal("2000")));
    }

    String receipt(String customer, int amount, String branchId, String invoice) {
        Map<String, Object> b = body("partnerId", customer, "paymentDate", today.toString(), "amount", amount,
                "paymentMethod", "bank", "branchId", branchId);
        if (invoice != null) {
            b.put("allocations", List.of(Map.of("documentId", invoice, "amount", amount)));
        }
        return money("/payments", b).get("id").asString();
    }

    @Test
    @DisplayName("cash collected equals collections less refunds for the company, without gift cards and supplier money")
    void cashBesideTheReports() {
        // somebody who buys and sells: paying their bill is no refund
        String both = partner("Both ways " + sfx, null);
        jdbc.sql("UPDATE \"Partner\" SET \"isSupplier\" = true WHERE id = ?").param(both).update();
        String bill = ok(200, "POST", "/vendor-bills", Map.of("partnerId", both, "issueDate", today.toString(), "lines",
                List.of(Map.of("accountId", income, "description", "Cleaning", "quantity", 1, "unitPrice", 777)))).get("id")
                .asString();
        BigDecimal refundsBefore = refunds();
        Res posted = as("POST", "/vendor-bills/" + bill + "/post", Map.of());
        assertThat(posted.status()).as(posted.raw().body()).isLessThan(300);
        money("/supplier-payments", body("partnerId", both, "paymentDate", today.toString(), "amount", 777,
                "paymentMethod", "cheque", "allocations", List.of(Map.of("documentId", bill, "amount", 777))));
        assertThat(refunds()).as("the Refund Report lists refunds to customers only").isEqualByComparingTo(refundsBefore);

        for (LocalDate from : List.of(today, today.withDayOfMonth(1), today.minusMonths(6).withDayOfMonth(1))) {
            BigDecimal received = new BigDecimal(report("collection-summary", from, today, Map.of()).get("totals")
                    .get("total").asString());
            BigDecimal refunded = new BigDecimal(report("refunds", from, today, Map.of()).get("totals").get("amount")
                    .asString());
            BigDecimal leftOut = jdbc.sql("""
                            SELECT COALESCE(sum(CASE WHEN pm.direction = 'inbound' THEN 1 ELSE -1 END
                                                * round(pm.amount * pm."exchangeRate", 6)), 0)
                              FROM "Payment" pm JOIN "Partner" p ON p.id = pm."partnerId"
                             WHERE pm."organizationId" = ? AND pm."voidedAt" IS NULL AND pm.status NOT IN ('draft', 'cancelled')
                               AND (pm."paymentMethod" IN ('gift_card', 'store_credit') AND (pm.direction = 'inbound' OR
                                    pm."refundOfId" IS NOT NULL) OR pm.direction = 'inbound' AND NOT p."isCustomer"
                                    AND NOT EXISTS (SELECT 1 FROM "PaymentAllocation" a WHERE a."paymentId" = pm.id))
                               AND (pm."paymentDate" AT TIME ZONE 'UTC' AT TIME ZONE 'Africa/Kampala')::date
                                   BETWEEN ? AND ?""").params(demoOrg, from, today).query(BigDecimal.class).single();
            // the same for a till return without a receipt that was paid in store credit
            leftOut = leftOut.subtract(jdbc.sql("""
                            SELECT COALESCE(sum(n.amount), 0) FROM "PosNoReceiptReturn" n
                             WHERE n."organizationId" = ? AND n."refundTo" = 'store_credit'
                               AND (n."createdAt" AT TIME ZONE 'UTC' AT TIME ZONE 'Africa/Kampala')::date
                                   BETWEEN ? AND ?""").params(demoOrg, from, today).query(BigDecimal.class).single());
            assertThat(one("sales.cash_collected", from, today, Map.of(), KpiOwner.company("c")).setScale(2,
                    java.math.RoundingMode.HALF_UP)).as("from " + from).isEqualByComparingTo(received.subtract(refunded)
                            .subtract(leftOut).setScale(2, java.math.RoundingMode.HALF_UP));
        }
    }

    BigDecimal refunds() {
        return new BigDecimal(report("refunds", today, today, Map.of()).get("totals").get("amount").asString());
    }

    @Test
    @DisplayName("SEC-6: figures of another company are never counted")
    void otherCompany() {
        KpiSource source = sources.stream().filter(s -> s.kpis().getFirst().key().startsWith("sales.")).findFirst()
                .orElseThrow();
        for (String key : source.kpis().stream().map(k -> k.key()).toList()) {
            KpiParts p = TenantContext.run(TenantStore.organization(otherOrg), () -> new TransactionTemplate(txm).execute(s ->
                    source.measure(new KpiQuery(key, today.minusYears(2), today, Map.of(), List.of(person(ann),
                            KpiOwner.company("c")))).get("c")));
            assertThat(p.part()).as(key).isEqualByComparingTo("0");
        }
    }
}
