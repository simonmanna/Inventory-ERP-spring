package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService.GlReceiptContext;
import com.inventoryerp.inventory.audit.InventoryAuditSupport;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.performance.application.KpiMath;
import com.inventoryerp.performance.spi.KpiFilter;
import com.inventoryerp.performance.spi.KpiMethod;
import com.inventoryerp.performance.spi.KpiOwner;
import com.inventoryerp.performance.spi.KpiOwner.Person;
import com.inventoryerp.performance.spi.KpiParts;
import com.inventoryerp.performance.spi.KpiQuery;
import com.inventoryerp.performance.spi.KpiSource;
import com.inventoryerp.performance.spi.KpiUnit;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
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
 * The stock, purchasing, staff and project figures beside cases worked by hand and beside the reports they must equal
 * (docs/spec/performance.md section 8). In a company of its own, so nothing else moves its stock.
 */
class OperationsKpiSourceIT extends InventoryAuditSupport {

    static final KpiOwner COMPANY = KpiOwner.company("company");

    @Autowired
    List<KpiSource> sources;

    LocalDate today;
    /** The last complete month. */
    YearMonth month;
    /** A second administrator: buys on their own and approves what the first one asks for. */
    String colleagueId;
    String colleagueToken;

    @BeforeAll
    void people() {
        today = companyToday();
        month = YearMonth.from(today).minusMonths(1);
        String role = jdbc.sql("SELECT id FROM \"Role\" WHERE \"organizationId\" = ?").param(org).query(String.class)
                .single();
        String email = "colleague-" + sfx() + "@audit.test";
        colleagueId = createUser(org, email, "Audit@12345", role);
        colleagueToken = login(orgCode, email, "Audit@12345");
    }

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    static Map<String, Object> body(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    // ---- measuring -------------------------------------------------------------------------------------------------

    KpiSource source(String key) {
        return sources.stream().filter(s -> s.kpis().stream().anyMatch(k -> k.key().equals(key))).findFirst()
                .orElseThrow();
    }

    /** Measured as the nightly job does: as the system, without a user. */
    Map<String, KpiParts> measure(String organization, String key, LocalDate from, LocalDate to,
            Map<KpiFilter, String> filters, KpiOwner... owners) {
        return TenantContext.run(TenantStore.organization(organization), () -> new TransactionTemplate(txm).execute(
                s -> source(key).measure(new KpiQuery(key, from, to, filters, List.of(owners)))));
    }

    KpiParts company(String key, LocalDate from, LocalDate to, Map<KpiFilter, String> filters) {
        return measure(org, key, from, to, filters, COMPANY).get("company");
    }

    static void parts(KpiParts p, String part, String whole) {
        assertThat(p).isNotNull();
        assertThat(p.part()).as("part").isEqualByComparingTo(part);
        assertThat(p.whole()).as("whole").isEqualByComparingTo(whole);
    }

    static BigDecimal percent(KpiParts p) {
        return KpiMath.value(KpiMethod.RATIO, KpiUnit.PERCENT, p.part(), p.whole()).setScale(1, RoundingMode.HALF_UP);
    }

    static KpiOwner person(String key, String employeeId, String userId) {
        return KpiOwner.of(key, List.of(new Person(employeeId, userId)));
    }

    // ---- stock -----------------------------------------------------------------------------------------------------

    static Instant noon(LocalDate day) {
        return day.atTime(12, 0).toInstant(ZoneOffset.UTC);
    }

    void receiveOn(String product, int qty, int cost, LocalDate day) {
        asOrg(() -> stock.receiveForDocument(StockMove.of(product, main, dec(qty)).unitCost(dec(cost)),
                new GlReceiptContext("audit_seed", "seed-" + UUID.randomUUID(), noon(day), null)));
    }

    void issueOn(String product, int qty, LocalDate day) {
        issue(product, main, qty, m -> m.date(noon(day)));
    }

    /** The stock value of the Inventory Valuation report at the end of a day. */
    BigDecimal valuation(LocalDate day) {
        return num(okA(200, "GET", "/reports/inventory/valuation?asOf=" + day, null).get("summary").get("totalValue"));
    }

    String category(String name) {
        return insert("ProductCategory", body("organizationId", org, "name", name, "updatedAt", now()));
    }

    @Test
    @DisplayName("stock turnover: 60,000 issued with 50,000 opening and 30,000 closing stock = 1.5 times")
    void turnover() {
        YearMonth whole = month.minusMonths(1); // the other test puts stock into the month after it
        LocalDate from = whole.atDay(1);
        LocalDate to = whole.atEndOfMonth();
        String cement = product("Cement", Map.of("costPrice", 100));
        receiveOn(cement, 500, 100, from.minusDays(10));
        receiveOn(cement, 400, 100, from.plusDays(4));
        issueOn(cement, 600, from.plusDays(19));

        KpiParts p = company("stock.turnover", from, to, Map.of());
        parts(p, "60000", "40000");
        assertThat(KpiMath.value(KpiMethod.RATIO, KpiUnit.TIMES, p.part(), p.whole())).isEqualByComparingTo("1.5");

        // both ends are the stock values of the Inventory Valuation report, and the next month starts where this one ended
        assertThat(valuation(from.minusDays(1))).isEqualByComparingTo("50000");
        assertThat(valuation(to)).isEqualByComparingTo("30000");
        assertThat(company("stock.turnover", from.minusMonths(1), from.minusDays(1), Map.of()).part()).isZero();

        // a month without stock at either end has no turnover: no data, not 0
        assertThat(company("stock.turnover", from.minusMonths(6), from.minusMonths(5).minusDays(1), Map.of())).isNull();
        // another company has none of it
        assertThat(measure(otherOrg, "stock.turnover", from, to, Map.of(), COMPANY)).isEmpty();
    }

    @Test
    @DisplayName("stock turnover counts what left for sale and production: not waste, transfers or reversed issues")
    void issued() {
        LocalDate from = today.withDayOfMonth(1);
        String tiles = category("Tiles " + sfx());
        String branch = insert("Branch", body("organizationId", org, "code", "B" + sfx(), "name", "Shop", "updatedAt",
                now()));
        String shop = insert("InventoryLocation", body("organizationId", org, "code", "S" + sfx(), "name", "Shop", "type",
                "warehouse", "isActive", true, "branchId", branch, "updatedAt", now()));
        String tile = product("Tile", Map.of("categoryId", tiles, "costPrice", 10));
        receiveOn(tile, 100, 10, month.atDay(3)); // 1,000 of opening stock

        String out = okA(200, "POST", "/inventory/stock-outs", body("locationId", main, "responsibleById", auditUserId,
                "approvedById", auditUserId, "category", "general_use", "items", List.of(body("productId", tile, "qty", 40))))
                .get("id").asString();
        okA(200, "POST", "/inventory/stock-outs/" + out + "/approve", null);
        parts(company("stock.turnover", from, today, Map.of(KpiFilter.CATEGORY, tiles)), "400", "800");
        okA(200, "POST", "/inventory/stock-outs/" + out + "/reverse", body("reason", "Wrong product"));
        parts(company("stock.turnover", from, today, Map.of(KpiFilter.CATEGORY, tiles)), "0", "1000");

        issue(tile, main, 30, m -> m.moveType("production_consume"));
        asOrg(() -> stock.receiveReturn(StockMove.of(tile, main, dec(5)).unitCost(dec(10)).source("audit_return", sfx())));
        issue(tile, main, 10, m -> m.moveType("waste"));
        String move = okA(200, "POST", "/inventory/transfers", body("fromLocationId", main, "toLocationId", shop,
                "responsibleById", auditUserId, "approvedById", auditUserId, "items", List.of(body("productId", tile,
                        "qtyRequested", 20)))).get("id").asString();
        okA(200, "POST", "/inventory/transfers/" + move + "/approve", null);
        issue(tile, shop, 10, null);

        // 300 for production − 50 back + 100 sold in the shop; 1,000 − 300 + 50 − 100 wasted − 100 sold = 550 left
        parts(company("stock.turnover", from, today, Map.of(KpiFilter.CATEGORY, tiles)), "350", "775");
        // the shop started empty, received 200 and sold half
        parts(company("stock.turnover", from, today, Map.of(KpiFilter.BRANCH, branch)), "100", "50");
        parts(company("stock.turnover", from, today, Map.of(KpiFilter.BRANCH, branch, KpiFilter.CATEGORY, tiles)), "100",
                "50");
    }

    /** Counts {@code products} in one session; {@code counted} gives the quantity found of the i-th. */
    String count(String type, String location, List<String> products, java.util.function.IntUnaryOperator counted,
            Runnable meanwhile) {
        JsonNode session = okA(201, "POST", "/inventory/counts/start", body("locationId", location, "countType", type,
                "scopeProductIds", products));
        meanwhile.run();
        List<Map<String, Object>> lines = new ArrayList<>();
        for (JsonNode l : session.get("lines")) {
            int i = products.indexOf(l.get("productId").asString());
            lines.add(body("lineId", l.get("id").asString(), "countedQty", counted.applyAsInt(i), "reason", "Counted"));
        }
        String id = session.get("id").asString();
        okA(200, "PATCH", "/inventory/counts/" + id + "/draft", body("lines", lines));
        return id;
    }

    void submit(String count) {
        Res r = call("POST", "/inventory/counts/" + count + "/submit", Map.of(), colleagueToken);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
    }

    @Test
    @DisplayName("count accuracy: 188 of 200 lines without a difference = 94.0 %")
    void counts() {
        String shelf = category("Shelf " + sfx());
        Map<KpiFilter, String> filter = Map.of(KpiFilter.CATEGORY, shelf);
        List<String> products = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            String p = product("Shelf " + i, Map.of("categoryId", shelf, "costPrice", 5));
            receive(p, 10, 5);
            products.add(p);
        }
        parts(company("stock.count_accuracy", today, today, filter), "0", "0");
        // twelve are one short; of the last one two were sold during the count, so eight on the shelf is right
        String count = count("cycle", main, products, i -> i < 12 ? 9 : i == 199 ? 8 : 10,
                () -> issue(products.get(199), main, 2, null));
        parts(company("stock.count_accuracy", today, today, filter), "0", "0"); // not submitted yet
        submit(count);

        KpiParts p = company("stock.count_accuracy", today, today, filter);
        parts(p, "188", "200");
        assertThat(percent(p)).isEqualByComparingTo("94.0");

        // neither the count that opens a warehouse nor a cancelled one says how well the stock is kept
        submit(count("opening", alt, products.subList(0, 3), i -> 7, () -> { }));
        okA(201, "POST", "/inventory/counts/" + count("cycle", main, products.subList(0, 3), i -> 1, () -> { })
                + "/cancel", null);
        parts(company("stock.count_accuracy", today, today, filter), "188", "200");
        assertThat(company("stock.count_accuracy", today.minusDays(7), today.minusDays(1), filter).whole()).isZero();
        parts(measure(otherOrg, "stock.count_accuracy", today, today, Map.of(), COMPANY).get("company"), "0", "0");
    }

    // ---- purchasing ------------------------------------------------------------------------------------------------

    JsonNode okT(int status, String token, String method, String path, Object body) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + token);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        Res r = call(method, path, body, h);
        assertThat(r.status()).as(method + " " + path + " → " + r.raw().body()).isEqualTo(status);
        return r.body();
    }

    String supplier() {
        return insert("Partner", body("organizationId", org, "code", "SUP-" + sfx(), "name", "Quarry parts " + sfx(),
                "isSupplier", true, "updatedAt", now()));
    }

    /** An order of one buyer, received today; {@code expected} null = no expected date. */
    void ordered(String token, String supplier, String product, LocalDate expected) {
        Map<String, Object> order = body("partnerId", supplier, "warehouseId", main, "paymentType", "credit",
                "currencyCode", "UGX", "lines", List.of(body("productId", product, "description", "Belt", "quantity", 1,
                        "unitPrice", 100)));
        if (expected != null) {
            order.put("expectedDeliveryDate", expected.toString());
        }
        String id = okT(201, token, "POST", "/procurement/purchase-orders", order).get("id").asString();
        okT(200, token, "POST", "/procurement/purchase-orders/" + id + "/receive", body("warehouseId", main, "lines",
                List.of(body("productId", product, "description", "Belt", "quantity", 1, "unitCost", 100))));
    }

    @Test
    @DisplayName("supplier on time: 18 of 24 receipts = 75.0 %, as the Supplier Performance report says")
    void supplierOnTime() {
        String supplier = supplier();
        String belt = product("Belt", Map.of("costPrice", 100));
        for (int i = 0; i < 20; i++) {
            ordered(auditToken, supplier, belt, i < 14 ? today.plusDays(i % 3) : today.minusDays(1));
        }
        for (int i = 0; i < 4; i++) {
            ordered(colleagueToken, supplier, belt, today);
        }
        ordered(colleagueToken, supplier, belt, null); // without an expected date nobody can say whether it was late

        Map<String, KpiParts> p = measure(org, "purchasing.supplier_on_time", today, today, Map.of(), COMPANY,
                person("first", null, auditUserId), person("second", null, colleagueId),
                KpiOwner.of("both", List.of(new Person(null, auditUserId), new Person(null, colleagueId))),
                person("nobody", "an employee without a login", null));
        parts(p.get("company"), "18", "24");
        assertThat(percent(p.get("company"))).isEqualByComparingTo("75.0");
        parts(p.get("first"), "14", "20");
        parts(p.get("second"), "4", "4");
        parts(p.get("both"), "18", "24"); // the mean of 70 % and 100 % would say 85 %
        parts(p.get("nobody"), "0", "0");

        JsonNode report = okA(200, "GET", "/procurement/reports/supplier-performance?partnerId=" + supplier + "&from=" + today
                + "&to=" + today, null).get("rows").get(0);
        assertThat(report.get("onTimeRate").asDouble()).isEqualTo(75.0);
        parts(company("purchasing.supplier_on_time", today.minusDays(5), today.minusDays(1), Map.of()), "0", "0");
        parts(measure(otherOrg, "purchasing.supplier_on_time", today, today, Map.of(), COMPANY).get("company"), "0", "0");
    }

    /** A request of one buyer that the other approved {@code days} days ago, ordered and sent today; returns the order. */
    String processed(String token, String approver, String supplier, String product, int days, boolean send) {
        String request = okT(201, token, "POST", "/procurement/purchase-requests", body("description", "Spares", "lines",
                List.of(body("productId", product, "description", "Bolt", "quantity", 1, "estimatedUnitPrice", 10))))
                .get("id").asString();
        okT(200, token, "PATCH", "/procurement/purchase-requests/" + request + "/submit", null);
        okT(200, approver, "PATCH", "/procurement/purchase-requests/" + request + "/approve", null);
        String line = okT(200, token, "GET", "/procurement/purchase-requests/" + request, null).get("lines").get(0).get("id")
                .asString();
        String order = okT(200, token, "POST", "/procurement/sourcing/orders", body("partnerId", supplier, "warehouseId",
                main, "currencyCode", "UGX", "lines", List.of(body("requestLineId", line)))).get("id").asString();
        if (send) {
            okT(200, token, "POST", "/procurement/purchase-orders/" + order + "/send", null);
        }
        assertThat(jdbc.sql("UPDATE \"PurchaseRequest\" SET \"approvedAt\" = \"approvedAt\" - make_interval(days => ?) WHERE id ="
                + " ? AND \"approvedAt\" IS NOT NULL").params(days, request).update()).isEqualTo(1);
        return order;
    }

    @Test
    @DisplayName("order processing time: 10 orders of 2 days and 2 of 8 days take 3.0 days, not 5.0")
    void processingTime() {
        String supplier = supplier();
        String bolt = product("Bolt", Map.of("costPrice", 10));
        for (int i = 0; i < 10; i++) {
            processed(auditToken, colleagueToken, supplier, bolt, 2, true);
        }
        processed(colleagueToken, auditToken, supplier, bolt, 8, true);
        processed(colleagueToken, auditToken, supplier, bolt, 8, false); // never sent: the day it was approved counts
        for (String status : List.of("draft", "cancelled")) {
            String order = processed(colleagueToken, auditToken, supplier, bolt, 90, false);
            assertThat(jdbc.sql("UPDATE \"PurchaseOrder\" SET status = ? WHERE id = ?").params(status, order).update())
                    .isEqualTo(1);
        }

        Map<String, KpiParts> p = measure(org, "purchasing.order_processing_time", today, today, Map.of(), COMPANY,
                person("first", null, auditUserId), person("second", null, colleagueId),
                KpiOwner.of("both", List.of(new Person(null, auditUserId), new Person(null, colleagueId))));
        parts(p.get("first"), "20", "10");
        parts(p.get("second"), "16", "2");
        for (String all : List.of("both", "company")) {
            parts(p.get(all), "36", "12");
            assertThat(KpiMath.value(KpiMethod.AVERAGE, KpiUnit.DAYS, p.get(all).part(), p.get(all).whole()))
                    .isEqualByComparingTo("3");
        }
        parts(company("purchasing.order_processing_time", today.minusDays(5), today.minusDays(1), Map.of()), "0", "0");
    }

    // ---- staff -----------------------------------------------------------------------------------------------------

    String employee(String name) {
        return okA(201, "POST", "/hr/employees", body("firstName", name, "lastName", sfx(), "hireDate", "2026-01-05"))
                .get("id").asString();
    }

    void record(String employee, LocalDate day, String status) {
        okA(201, "POST", "/hr/attendance/manual", body("employeeId", employee, "date", day.toString(), "status", status));
    }

    @Test
    @DisplayName("attendance 17 of 18 = 94.4 %, lateness 2 of 17 = 11.8 %; people without records are named, not counted as absent")
    void attendance() {
        LocalDate from = LocalDate.of(2026, 9, 1);
        LocalDate to = LocalDate.of(2026, 9, 30);
        LocalDate holiday = LocalDate.of(2026, 9, 9);
        okA(201, "POST", "/hr/holidays", body("name", "Company day", "date", holiday.toString()));
        String leave = okA(201, "POST", "/hr/leave/types", body("code", "AN" + sfx(), "name", "Annual", "daysPerYear", 21))
                .get("id").asString();
        String eva = employee("Eva");
        String ben = employee("Ben");
        String cara = employee("Cara"); // nobody recorded a day of hers
        String request = okA(201, "POST", "/hr/leave/requests", body("employeeId", eva, "leaveTypeId", leave, "startDate",
                "2026-09-14", "endDate", "2026-09-16", "days", 3, "reason", "Family")).get("id").asString();
        okA(201, "POST", "/hr/leave/requests/" + request + "/approve", Map.of());
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY || d.equals(holiday)) {
                continue;
            }
            int n = d.getDayOfMonth();
            if (n != 21 && (n < 14 || n > 16)) {
                record(eva, d, n == 3 || n == 24 ? "LATE" : "PRESENT");
            }
            record(ben, d, "PRESENT");
        }

        // ATT-13: closed until somebody confirms the two rules
        String closed = asOrg(() -> source("staff.attendance").closed("staff.attendance"));
        assertThat(closed).isEqualTo("Confirm the two attendance rules in the performance setup first. Until then this KPI"
                + " cannot be used.");
        okA(200, "PUT", "/hr/attendance/performance-rules", body("noRecordIsAbsence", true, "shiftsUsed", false));
        assertThat(asOrg(() -> source("staff.attendance").closed("staff.attendance") == null)).isTrue();

        KpiOwner[] owners = {COMPANY, person("eva", eva, null), person("cara", cara, null),
                KpiOwner.of("team", List.of(new Person(eva, null), new Person(ben, null), new Person(cara, null)))};
        Map<String, KpiParts> p = measure(org, "staff.attendance", from, to, Map.of(), owners);
        parts(p.get("eva"), "17", "18");
        assertThat(percent(p.get("eva"))).isEqualByComparingTo("94.4");
        assertThat(p.get("eva").detail()).isEmpty();
        assertThat(p).doesNotContainKey("cara"); // no data, which is not 0 %
        parts(p.get("team"), "38", "39");
        assertThat(p.get("team").detail()).containsEntry("people", 3).containsEntry("withoutRecords", 1);
        parts(p.get("company"), "38", "39");

        Map<String, KpiParts> late = measure(org, "staff.lateness", from, to, Map.of(), owners);
        parts(late.get("eva"), "2", "17");
        assertThat(percent(late.get("eva"))).isEqualByComparingTo("11.8");
        parts(late.get("team"), "2", "38");

        // the list HR checks says the same
        JsonNode list = okA(200, "GET", "/hr/attendance/performance-summary?from=" + from + "&to=" + to, null);
        JsonNode row = list.get("data").valueStream().filter(r -> eva.equals(r.get("employee").get("id").asString()))
                .findFirst().orElseThrow();
        assertThat(row.get("attendance").decimalValue()).isEqualByComparingTo("94.4");
        assertThat(row.get("lateness").decimalValue()).isEqualByComparingTo("11.8");
        assertThat(list.get("totals").get("present").decimalValue()).isEqualByComparingTo("38");
        assertThat(list.get("totals").get("expected").decimalValue()).isEqualByComparingTo("39");
        assertThat(measure(otherOrg, "staff.attendance", from, to, Map.of(), COMPANY)).isEmpty();
    }

    // ---- projects --------------------------------------------------------------------------------------------------

    JsonNode project(Object... more) {
        Map<String, Object> b = body("name", "Site " + sfx());
        b.putAll(body(more));
        return okA(201, "POST", "/projects/workspace", b);
    }

    /** A milestone due on {@code due}, reached {@code late} days after it; null = still open. */
    void milestone(String project, LocalDate due, Integer late) {
        JsonNode all = okA(201, "POST", "/projects/" + project + "/milestones", body("name", "M" + sfx(), "deadline",
                due.toString()));
        String id = all.get(all.size() - 1).get("id").asString();
        if (late != null) {
            okA(200, "PATCH", "/projects/milestones/" + id, body("isReached", true));
            jdbc.sql("UPDATE \"ProjectMilestone\" SET \"reachedAt\" = ? WHERE id = ?").params(java.sql.Timestamp.from(noon(due
                    .plusDays(late))), id).update();
        }
    }

    String task(String project, LocalDate due, Integer late, String... assignees) {
        String id = okA(201, "POST", "/project-tasks", body("projectId", project, "title", "T" + sfx(), "deadline",
                due.toString(), "assigneeIds", List.of(assignees))).get("id").asString();
        if (late != null) {
            okA(200, "POST", "/project-tasks/" + id + "/done", body("done", true));
            jdbc.sql("UPDATE \"ProjectTask\" SET \"closedAt\" = ? WHERE id = ?").params(java.sql.Timestamp.from(noon(due
                    .plusDays(late))), id).update();
        }
        return id;
    }

    @Test
    @DisplayName("milestones on time: 3 of 4 due in the period = 75.0 %, for the project manager")
    void milestones() {
        LocalDate from = month.atDay(1);
        LocalDate to = month.atEndOfMonth();
        String plant = project("managerId", auditUserId).get("id").asString();
        String road = project("managerId", colleagueId).get("id").asString();
        milestone(plant, from.plusDays(2), 0);
        milestone(plant, from.plusDays(9), -3);
        milestone(plant, from.plusDays(12), null); // due and never reached
        milestone(road, to, 0);
        milestone(road, to.plusDays(1), -10); // due in the next month
        String draft = project("managerId", auditUserId, "status", "draft").get("id").asString();
        String template = project("managerId", auditUserId, "isTemplate", true).get("id").asString();
        milestone(draft, from.plusDays(2), null);
        milestone(template, from.plusDays(2), null);

        Map<String, KpiParts> p = measure(org, "projects.milestones_on_time", from, to, Map.of(), COMPANY,
                person("first", null, auditUserId), person("second", null, colleagueId));
        parts(p.get("company"), "3", "4");
        assertThat(percent(p.get("company"))).isEqualByComparingTo("75.0");
        parts(p.get("first"), "2", "3");
        parts(p.get("second"), "1", "1");
        parts(company("projects.milestones_on_time", from, to, Map.of(KpiFilter.PROJECT, road)), "1", "1");

        // due today: open it counts from tomorrow, reached it counts at once
        milestone(plant, today, null);
        parts(company("projects.milestones_on_time", today, today, Map.of(KpiFilter.PROJECT, plant)), "0", "0");
        milestone(plant, today, 0);
        parts(company("projects.milestones_on_time", today, today, Map.of(KpiFilter.PROJECT, plant)), "1", "1");
        parts(measure(otherOrg, "projects.milestones_on_time", from, to, Map.of(), COMPANY).get("company"), "0", "0");
    }

    @Test
    @DisplayName("tasks on time: a task two people share counts once for their team, a cancelled one not at all")
    void tasks() {
        LocalDate from = month.atDay(1);
        LocalDate to = month.atEndOfMonth();
        JsonNode site = project("memberIds", List.of(auditUserId, colleagueId));
        String id = site.get("id").asString();
        task(id, from.plusDays(1), 0, auditUserId);
        task(id, from.plusDays(2), 2, auditUserId);
        task(id, from.plusDays(3), -1, auditUserId, colleagueId);
        task(id, from.plusDays(4), null, colleagueId);
        task(id, from.plusDays(5), 0); // nobody's task counts for the company only
        String cancelled = task(id, from.plusDays(6), null, auditUserId);
        okA(200, "POST", "/project-tasks/" + cancelled + "/move", body("stageId", stage(site, "Cancelled")));
        task(null, from.plusDays(7), null, auditUserId); // a personal to-do

        Map<String, KpiParts> p = measure(org, "projects.tasks_on_time", from, to, Map.of(), COMPANY,
                person("first", null, auditUserId), person("second", null, colleagueId),
                KpiOwner.of("both", List.of(new Person(null, auditUserId), new Person(null, colleagueId))));
        parts(p.get("first"), "2", "3");
        parts(p.get("second"), "1", "2");
        parts(p.get("both"), "2", "4"); // not 3 of 5: the shared task is one task
        parts(p.get("company"), "3", "5");
        assertThat(percent(p.get("company"))).isEqualByComparingTo("60.0");
        parts(measure(otherOrg, "projects.tasks_on_time", from, to, Map.of(), COMPANY).get("company"), "0", "0");
    }

    static String stage(JsonNode project, String name) {
        return project.get("stages").valueStream().filter(s -> name.equals(s.get("name").asString())).findFirst()
                .orElseThrow().get("id").asString();
    }
}
