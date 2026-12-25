package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.security.Permissions;
import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The filters of the report center: every filter a report offers changes what it shows. A value nothing has empties the
 * report, two values give the sum of each, "not set" finds the documents without the value, the text search finds what a row
 * shows, a period without sales is empty, and the answer names the filters it was made with.
 */
class SalesReportFilterIT extends SaleTestBase {

    static final String NOBODY = "00000000-0000-4000-8000-000000000000";
    static final Map<String, String> PARAM = Map.of("branch", "branchId", "salesperson", "salespersonId", "customer",
            "partnerId", "product", "productId", "category", "categoryId", "customerCategory", "customerCategoryId", "team",
            "teamId");
    /** Values the customers of this test never have, for the filters whose values are fixed words. */
    static final Map<String, String> UNUSED = Map.of("channel", "direct_sale", "paymentMode", "mobile_money", "itemType",
            "menu");

    final LocalDate today = demoToday();
    String hotels;
    String seller;
    String team;
    /** A customer with a type, a salesperson and a team, buying at the branch. */
    String known;
    /** A customer with none of them, buying at no branch. */
    String plain;
    String knownInvoice;
    List<JsonNode> reports;

    String insert(String table, Map<String, Object> values) {
        String id = UUID.randomUUID().toString();
        List<Object> params = new ArrayList<>(List.of(id, demoOrg));
        params.addAll(values.values());
        jdbc.sql("INSERT INTO \"" + table + "\" (id, \"organizationId\", " + String.join(", ", values.keySet().stream().map(
                k -> "\"" + k + "\"").toList()) + ") VALUES (" + "?, ".repeat(params.size() - 1) + "?)").params(params)
                .update();
        return id;
    }

    /** A posted invoice of {@code quantity} at 100 less 10 %; one typed by hand has no branch, so it is stamped here. */
    String invoice(String partner, LocalDate day, LocalDate due, int quantity, boolean atBranch) {
        String id = ok(200, "POST", "/invoices", Map.of("partnerId", partner, "issueDate", day.toString(), "dueDate",
                due.toString(), "lines", List.of(Map.of("productId", goods, "quantity", quantity, "unitPrice", 100,
                        "discountPercent", 10, "taxId", vat)))).get("id").asString();
        ok(200, "POST", "/invoices/" + id + "/post", null);
        return atBranch ? stamped(id) : id;
    }

    String stamped(String document) {
        jdbc.sql("UPDATE \"Document\" SET \"branchId\" = ? WHERE id = ?").params(branch, document).update();
        return document;
    }

    String quotation(String partner) {
        String id = ok(201, "POST", "/sales/quotations", Map.of("partnerId", partner, "lines", List.of(Map.of("productId",
                goods, "quantity", 3, "unitPrice", 100)))).get("id").asString();
        as("POST", "/sales/quotations/" + id + "/send", Map.of());
        return id;
    }

    @BeforeAll
    void sales() {
        freshVat();
        java.sql.Timestamp at = java.sql.Timestamp.from(java.time.Instant.now());
        hotels = insert("PartnerCategory", new LinkedHashMap<>(Map.of("name", "Hotels " + sfx, "updatedAt", at)));
        String login = user("filter-seller", branch, Permissions.SALES__REPORT_READ);
        assertThat(login).isNotBlank();
        seller = jdbc.sql("SELECT id FROM \"User\" WHERE email = ?").param("filter-seller-" + sfx + "@demo.test").query(
                String.class).single();
        team = insert("CrmTeam", new LinkedHashMap<>(Map.of("name", "Team " + sfx)));
        known = partner("Known Hotel " + sfx, "T-" + sfx);
        plain = partner("Plain Buyer " + sfx, null);
        jdbc.sql("UPDATE \"Partner\" SET \"categoryId\" = ?, \"salespersonId\" = ?, \"salesTeamId\" = ? WHERE id = ?").params(hotels,
                seller, team, known).update();

        knownInvoice = invoice(known, today, today.plusDays(30), 10, true); // 900
        invoice(plain, today, today.plusDays(30), 5, false); // 450
        money("/payments", Map.of("partnerId", known, "paymentDate", today.toString(), "amount", 300, "paymentMethod", "bank",
                "allocations", List.of(Map.of("documentId", knownInvoice, "amount", 200))));
        String credit = ok(200, "POST", "/credit-notes", Map.of("partnerId", known, "issueDate", today.toString(),
                "reversedDocumentId", knownInvoice, "lines", List.of(Map.of("productId", goods, "quantity", 1, "unitPrice",
                        90)))).get("id").asString();
        ok(200, "POST", "/credit-notes/" + credit + "/post", null);
        stamped(credit);

        // one order delivered, invoiced and partly returned; one late and open; one cancelled
        Map<String, Object> body = orderBody(branch, known, goods, 4);
        body.put("locationId", location);
        String so = ok(201, "POST", "/sales/orders", body).get("id").asString();
        ok(200, "POST", "/sales/orders/" + so + "/confirm", null);
        JsonNode trip = ok(201, "POST", "/sales/orders/" + so + "/deliveries", Map.of("vehiclePlate", "UAF 1"));
        String load = trip.get("id").asString();
        money("/sales/deliveries/" + load + "/issue", null);
        money("/sales/deliveries/" + load + "/confirm", Map.of("receiverName", "Guard", "lines", List.of(Map.of("loadLineId",
                trip.get("lines").get(0).get("id").asString(), "deliveredQty", 4))));
        String billed = money("/sales/orders/" + so + "/invoices", Map.of()).get("id").asString();
        ok(200, "POST", "/invoices/" + billed + "/post", null);
        String back = ok(201, "POST", "/sales/returns", Map.of("orderId", so, "reason", "damaged", "lines", List.of(Map.of(
                "orderLineId", sale(so).get("lines").get(0).get("id").asString(), "quantity", 1)))).get("id").asString();
        ok(200, "POST", "/sales/returns/" + back + "/approve", null);
        money("/sales/returns/" + back + "/receive", Map.of());
        Map<String, Object> late = orderBody(branch, known, goods, 3);
        late.put("commitmentDate", today.minusDays(3).toString());
        String open = ok(201, "POST", "/sales/orders", late).get("id").asString();
        ok(200, "POST", "/sales/orders/" + open + "/confirm", null);
        String gone = ok(201, "POST", "/sales/orders", orderBody(branch, plain, goods, 2)).get("id").asString();
        ok(200, "POST", "/sales/orders/" + gone + "/confirm", null);
        as("POST", "/sales/orders/" + gone + "/cancel", Map.of("reason", "Price"));
        // after the orders: an overdue invoice puts a customer's orders on hold
        invoice(known, today.minusDays(75), today.minusDays(45), 2, true); // 180, overdue
        quotation(known);
        quotation(plain);

        LocalDate month = today.withDayOfMonth(1);
        ok(201, "POST", "/sales/targets", Map.of("month", month.toString().substring(0, 7), "salespersonId", seller, "amount",
                5000));
        insert("Deal", new LinkedHashMap<>(Map.of("name", "Resort " + sfx, "amount", 50000, "status", "open", "probability", 40,
                "ownerId", seller, "partnerId", known, "expectedClose", java.sql.Date.valueOf(today.plusMonths(1)),
                "updatedAt", at)));
        insert("Deal", new LinkedHashMap<>(Map.of("name", "Lost " + sfx, "amount", 7000, "status", "lost", "ownerId", seller,
                "partnerId", known, "lostAt", at, "lostNote", "price", "updatedAt", at)));

        reports = new ArrayList<>();
        ok(200, "GET", "/sales/report-center/catalog", null).get("categories").forEach(c -> c.get("reports").forEach(
                reports::add));
    }

    // ------------------------------------------------------------------ helpers

    String period() {
        return "from=" + today.minusMonths(6).withDayOfMonth(1) + "&to=" + today;
    }

    String both() {
        return known + "," + plain;
    }

    static boolean offers(JsonNode report, String filter) {
        return report.get("filters").valueStream().anyMatch(f -> filter.equals(f.asString()));
    }

    static String enc(String v) {
        return URLEncoder.encode(v, StandardCharsets.UTF_8);
    }

    /** The parameters {@code report} knows of {@code query}: the period only where it has one. */
    String query(JsonNode report, String more) {
        return (offers(report, "period") ? period() : "") + (more.isEmpty() ? "" : "&" + more);
    }

    Res run(JsonNode report, String query) {
        return as("GET", "/sales/report-center/run/" + report.get("key").asString() + "?" + query, null);
    }

    JsonNode run(String key, String query) {
        return ok(200, "GET", "/sales/report-center/run/" + key + "?" + query, null);
    }

    private long signedIn = System.nanoTime();

    /** On a slow machine these tests outlive the 15 minutes of a token. */
    @BeforeEach
    synchronized void signIn() {
        if (System.nanoTime() - signedIn > java.time.Duration.ofMinutes(5).toNanos()) {
            adminToken = login("DEMO", "admin@demo.test", "Admin@123");
            signedIn = System.nanoTime();
        }
    }

    /** {@code body} for each item, a few at a time; what it throws fails the test. */
    <T> void each(List<T> items, Consumer<T> body) {
        try (ExecutorService pool = Executors.newFixedThreadPool(6)) {
            List<Future<?>> all = new ArrayList<>();
            items.forEach(i -> all.add(pool.submit(() -> {
                signIn();
                body.accept(i);
            })));
            for (Future<?> f : all) {
                f.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException e) {
            throw new AssertionError(e.getCause());
        }
    }

    /** The figures of a report that are not zero: cells of its columns, totals and tiles. */
    static List<String> figures(JsonNode report) {
        return figures(report, x -> true);
    }

    static List<String> figures(JsonNode report, Predicate<JsonNode> which) {
        List<String> out = new ArrayList<>();
        report.get("columns").valueStream().filter(which).forEach(c -> {
            String key = c.get("key").asString();
            report.get("rows").forEach(r -> add(out, key, r.get(key)));
            add(out, "total " + key, report.get("totals").get(key));
        });
        report.get("kpis").valueStream().filter(which).forEach(k -> add(out, "tile " + k.get("key").asString(), k.get(
                "value")));
        return out;
    }

    /** Whether a column or tile is about the period: what is owed "now" is not, nor how many checks passed. */
    static boolean ofThePeriod(JsonNode x) {
        return !x.get("label").asString().endsWith(" now") && !"passed".equals(x.get("key").asString());
    }

    private static void add(List<String> out, String what, JsonNode v) {
        if (v != null && v.isNumber() && v.decimalValue().signum() != 0) {
            out.add(what + "=" + v.asString());
        }
    }

    static BigDecimal number(JsonNode v) {
        return v == null || !v.isNumber() ? BigDecimal.ZERO : v.decimalValue();
    }

    static BigDecimal total(JsonNode report, String key) {
        return number(report.get("totals").get(key));
    }

    // ------------------------------------------------------------------ tests

    @Test
    @DisplayName("a value nothing has empties every report that offers the filter")
    void impossibleValues() {
        record Check(JsonNode report, String filter, String query) {}
        List<Check> checks = new ArrayList<>();
        for (JsonNode r : reports) {
            PARAM.forEach((filter, param) -> {
                if (offers(r, filter)) {
                    checks.add(new Check(r, filter, param + "=" + NOBODY));
                }
            });
            UNUSED.forEach((filter, value) -> {
                if (offers(r, filter) && offers(r, "customer")) {
                    checks.add(new Check(r, filter, filter + "=" + value + "&partnerId=" + both()));
                }
            });
            if (offers(r, "search")) {
                checks.add(new Check(r, "search", "search=zzqxj+no+such+thing"));
            }
        }
        assertThat(checks).hasSizeGreaterThan(900);
        Queue<String> left = new ConcurrentLinkedQueue<>();
        each(checks, c -> {
            Res res = run(c.report(), query(c.report(), c.query()));
            String what = c.report().get("key").asString() + " by " + c.filter() + ": ";
            if (res.status() != 200) {
                left.add(what + res.status() + " " + res.raw().body());
            } else if (!figures(res.body()).isEmpty()) {
                left.add(what + figures(res.body()).stream().limit(4).toList());
            }
        });
        assertThat(left).isEmpty();
    }

    @Test
    @DisplayName("the test's own sales are in most reports, and a period without sales is empty in all of them")
    void periodFilters() {
        Queue<String> empty = new ConcurrentLinkedQueue<>();
        Queue<String> left = new ConcurrentLinkedQueue<>();
        each(reports, r -> {
            String key = r.get("key").asString();
            JsonNode mine = run(key, query(r, offers(r, "customer") ? "partnerId=" + both() : ""));
            if (figures(mine).isEmpty()) {
                empty.add(key);
            }
            // "now" reports (open orders, the pipeline) have no period; a comparison with a year is about the years
            if (offers(r, "period") && !"non-moving-products".equals(key)) { // what did not sell is all of it
                List<String> old = figures(run(key, "from=2001-01-01&to=2001-01-31"), SalesReportFilterIT::ofThePeriod);
                if (!old.isEmpty()) {
                    left.add(key + ": " + old.stream().limit(4).toList());
                }
            }
        });
        assertThat(left).isEmpty();
        assertThat(empty.size()).as("reports without a figure of this test: " + empty).isLessThan(60);
        // a product sold since a past period has a last sale after it, not a negative number of days since
        run("non-moving-products", "from=2001-01-01&to=2001-01-31&productId=" + goods).get("rows").forEach(r -> assertThat(
                r.get("daysSince").asInt()).isBetween(0, 1));
    }

    @Test
    @DisplayName("two customers together are the sum of each, in every report with net sales; so are the branch and \"no branch\"")
    void valuesAddUp() {
        Queue<String> wrong = new ConcurrentLinkedQueue<>();
        // the history of one customer lists their documents, that of several adds each up
        List<JsonNode> sales = reports.stream().filter(r -> offers(r, "customer") && offers(r, "period") && !"customer-history"
                .equals(r.get("key").asString())).toList();
        each(sales, r -> {
            String key = r.get("key").asString();
            JsonNode all = run(key, query(r, "partnerId=" + both()));
            if (all.get("totals").has("revenue") && all.get("cut").isNull()) {
                BigDecimal sum = total(run(key, query(r, "partnerId=" + known)), "revenue").add(total(run(key, query(r,
                        "partnerId=" + plain)), "revenue"));
                if (total(all, "revenue").compareTo(sum) != 0) {
                    wrong.add(key + ": " + total(all, "revenue") + " is not " + sum);
                }
                if (offers(r, "branch")) {
                    BigDecimal split = total(run(key, query(r, "partnerId=" + both() + "&branchId=" + branch)), "revenue")
                            .add(total(run(key, query(r, "partnerId=" + both() + "&branchId=none")), "revenue"));
                    if (total(all, "revenue").compareTo(split) != 0) {
                        wrong.add(key + " by branch: " + total(all, "revenue") + " is not " + split);
                    }
                }
            }
        });
        assertThat(wrong).isEmpty();
        // 900 + 180 − 90 + 400 of the known customer (its goods return is not credited yet), 450 of the other
        assertThat(total(run("customer-summary", period() + "&partnerId=" + known), "revenue")).isEqualByComparingTo("1390");
        assertThat(total(run("customer-summary", period() + "&partnerId=" + plain), "revenue")).isEqualByComparingTo("450");
    }

    /** Totals that are no sums, as their columns say: averages, per trip, per tonne, and points of a margin. */
    static final Set<String> AVERAGES = Set.of("avg", "perTrip", "freightPerTonne", "points");

    /** The lines with which a report of targets says why its rows are more than its total. */
    static final List<String> TARGETS = List.of("Targets about the same sales are not added together",
            "Totals and chart cover the revenue targets only", "sales above one target make up for what is missing");

    @Test
    @DisplayName("the rows of every report add up to the total under them, or the report says why they do not")
    void rowsAddUp() {
        Queue<String> wrong = new ConcurrentLinkedQueue<>();
        AtomicInteger checked = new AtomicInteger();
        each(reports, r -> {
            String key = r.get("key").asString();
            for (String more : offers(r, "customer") ? List.of("", "partnerId=" + both()) : List.of("")) {
                JsonNode a = run(key, query(r, more));
                // "Top 10 of 35. Totals and shares cover all 35.", and a last line that is an average says so
                if (!a.get("cut").isNull() || a.get("totals").propertyStream().anyMatch(t -> "Average".equals(
                        t.getValue().asString()))) {
                    continue;
                }
                String notes = a.get("notes").toString();
                boolean once = notes.contains("counts once in the total");
                // a target that is not in the total says so in its row
                List<JsonNode> added = a.get("rows").valueStream().filter(x -> !"No".equals(x.path("inTotal")
                        .asString())).toList();
                boolean targets = key.startsWith("target-") && TARGETS.stream().anyMatch(notes::contains);
                a.get("columns").forEach(c -> {
                    String column = c.get("key").asString();
                    String type = c.get("type").asString();
                    JsonNode total = a.get("totals").get(column);
                    if (added.isEmpty() || total == null || !total.isNumber() || AVERAGES.contains(column)
                            || List.of("percent", "days").contains(type)) {
                        return;
                    }
                    checked.incrementAndGet();
                    BigDecimal sum = added.stream().map(x -> number(x.get(column))).reduce(BigDecimal.ZERO,
                            BigDecimal::add);
                    BigDecimal off = sum.subtract(total.decimalValue());
                    boolean explained = "count".equals(type) ? once : targets && (key.equals("target-planning")
                            || column.equals("remaining"));
                    boolean fine = off.abs().compareTo("count".equals(type) ? BigDecimal.ZERO : new BigDecimal("0.01")
                            .multiply(BigDecimal.valueOf(added.size()))) <= 0 || explained && off.signum() > 0;
                    if (!fine) {
                        wrong.add(key + "." + column + " " + more + ": the rows are " + sum + ", the total "
                                + total.asString());
                    }
                });
            }
        });
        assertThat(wrong).isEmpty();
        assertThat(checked.get()).isGreaterThan(300);
    }

    @Test
    @DisplayName("a figure of the summary, a day, a week or a month opens a list with the same total, under any filter")
    void opensWhatItIsMadeOf() {
        record Opened(String what, JsonNode drill, String filters, String column, BigDecimal figure) {}
        List<Opened> all = new ArrayList<>();
        for (String more : List.of("", "&partnerId=" + both(), "&productId=" + goods, "&branchId=none",
                "&itemType=product")) {
            run("sales-summary", period() + more).get("rows").forEach(r -> {
                String figure = r.get("key").asString();
                assertThat(r.has("_drill")).as(figure).isEqualTo(!"aov".equals(figure));
                if (r.has("_drill")) {
                    all.add(new Opened(figure + more, r.get("_drill"), period() + more,
                            "baseQty".equals(figure) ? "quantity" : figure, number(r.get("current"))));
                }
            });
        }
        String mine = "&partnerId=" + both();
        Map.of("daily-sales", "revenue", "weekly-sales", "revenue", "monthly-sales", "revenue", "quarterly-sales",
                "revenue", "annual-sales", "revenue", "net-sales", "revenue", "daily-collections", "total",
                "collection-summary", "total").forEach((list, column) -> {
                    JsonNode rows = run(list, period() + mine).get("rows");
                    assertThat(rows.size()).as(list).isPositive();
                    rows.forEach(r -> all.add(new Opened(list + " " + r.get("label").asString(), r.get("_drill"),
                            "from=" + r.at("/_drill/params/from").asString() + "&to=" + r.at("/_drill/params/to")
                                    .asString() + mine, "total".equals(column) ? "amount" : column,
                            number(r.get(column)))));
                });
        Queue<String> wrong = new ConcurrentLinkedQueue<>();
        each(all, o -> {
            BigDecimal total = total(run(o.drill().get("report").asString(), o.filters()), o.column());
            if (total.compareTo(o.figure()) != 0) {
                wrong.add(o.what() + ": " + o.figure() + " opens " + o.drill() + " with " + total);
            }
        });
        assertThat(wrong).isEmpty();
    }

    @Test
    @DisplayName("\"not set\" finds the sales without a branch, salesperson, team or customer type")
    void notSet() {
        String mine = period() + "&partnerId=" + both();
        assertThat(total(run("customer-summary", mine + "&branchId=none"), "revenue")).isEqualByComparingTo("450");
        assertThat(total(run("customer-summary", mine + "&customerCategoryId=none"), "revenue")).isEqualByComparingTo("450");
        assertThat(total(run("customer-summary", mine + "&customerCategoryId=" + hotels), "revenue")).isEqualByComparingTo(
                "1390");
        assertThat(total(run("customer-summary", mine + "&customerCategoryId=none," + hotels), "revenue"))
                .isEqualByComparingTo("1840");
        assertThat(total(run("customer-summary", mine + "&teamId=" + team), "revenue")).isEqualByComparingTo("1390");
        assertThat(total(run("customer-summary", mine + "&teamId=none"), "revenue")).isEqualByComparingTo("450");
        BigDecimal bySeller = total(run("customer-summary", mine + "&salespersonId=" + seller), "revenue");
        assertThat(bySeller).isGreaterThanOrEqualTo(new BigDecimal("990"));
    }

    @Test
    @DisplayName("the text search finds a customer in every report that searches and shows one")
    void searchFinds() {
        Queue<String> missed = new ConcurrentLinkedQueue<>();
        List<JsonNode> searched = reports.stream().filter(r -> offers(r, "search") && offers(r, "customer")).toList();
        assertThat(searched).hasSizeGreaterThan(20);
        String name = "Known Hotel " + sfx;
        each(searched, r -> {
            String key = r.get("key").asString();
            // of several customers it lists the documents of the chosen kinds, else the customers
            String kinds = "customer-history".equals(key) ? "&status=order,invoice" : "";
            JsonNode all = run(key, query(r, "partnerId=" + known + kinds));
            if (all.get("rows").toString().contains(name)) {
                JsonNode found = run(key, query(r, "partnerId=" + both() + kinds + "&search=" + enc("hotel " + sfx)));
                if (found.get("rows").size() != all.get("rows").size()) {
                    missed.add(key + ": " + found.get("rows").size() + " of " + all.get("rows").size() + " rows");
                }
            }
        });
        assertThat(missed).isEmpty();
    }

    @Test
    @DisplayName("every choice a report offers is one it accepts, and the most rows it shows are what was asked for")
    void choicesAndLimit() {
        record Choice(JsonNode report, String param, String value) {}
        List<Choice> choices = new ArrayList<>();
        for (JsonNode r : reports) {
            r.get("params").propertyStream().forEach(p -> {
                if (!PARAM.containsKey(p.getKey()) && !UNUSED.containsKey(p.getKey())) {
                    p.getValue().path("options").forEach(o -> choices.add(new Choice(r, p.getKey(), o.get("id").asString())));
                }
            });
        }
        assertThat(choices).hasSizeGreaterThan(100);
        Queue<String> refused = new ConcurrentLinkedQueue<>();
        each(choices, c -> {
            // a year of days is refused as columns, so the choice is tried on a month
            String span = offers(c.report(), "period") ? "from=" + today.minusDays(20) + "&to=" + today + "&" : "";
            Res res = run(c.report(), span + c.param() + "=" + c.value());
            if (res.status() != 200) {
                refused.add(c.report().get("key").asString() + " " + c.param() + "=" + c.value() + " → " + res.status());
            }
        });
        assertThat(refused).isEmpty();
        assertThat(as("GET", "/sales/report-center/run/sales-summary?channel=planet", null).status()).isEqualTo(400);

        JsonNode top = run("top-customers", period() + "&partnerId=" + both() + "&limit=1");
        assertThat(top.get("rows").size()).isEqualTo(1);
        assertThat(top.at("/rows/0/label").asString()).isEqualTo("Known Hotel " + sfx);
        assertThat(top.at("/cut/shown").asInt()).isEqualTo(1);
        assertThat(top.at("/cut/of").asInt()).isEqualTo(2);
        assertThat(total(top, "revenue")).as("totals cover every customer").isEqualByComparingTo("1840");
    }

    @Test
    @DisplayName("the answer says what it covers: period, comparison and the names of the chosen values")
    void answerNamesItsFilters() {
        JsonNode r = run("customer-summary", "from=" + today.minusDays(6) + "&to=" + today + "&partnerId=" + both()
                + "&branchId=" + branch + ",none&channel=order,manual");
        assertThat(r.get("from").asString()).isEqualTo(today.minusDays(6).toString());
        Map<String, List<String>> applied = new LinkedHashMap<>();
        r.get("applied").forEach(a -> applied.put(a.get("param").asString(), a.get("values").valueStream().map(v -> v.get("name")
                .asString()).toList()));
        assertThat(applied.get("partnerId")).containsExactlyInAnyOrder("Known Hotel " + sfx, "Plain Buyer " + sfx);
        assertThat(applied.get("branchId")).contains("Sales branch " + sfx).hasSize(2);
        assertThat(applied.get("channel")).containsExactlyInAnyOrder("Sales order", "Manual invoice");
        assertThat(run("customer-summary", period()).get("applied").size()).isZero();
        JsonNode compared = run("sales-comparison", "from=" + today.minusDays(6) + "&to=" + today + "&span=days").get("compared");
        assertThat(compared.get("to").asString()).isEqualTo(today.minusDays(7).toString());
    }

    @Test
    @DisplayName("the spreadsheet holds the rows of the screen, with the same filters")
    void exportIsFiltered() {
        String q = period() + "&partnerId=" + known;
        String csv = new String(downloadBytes("/sales/report-center/export/invoice-register?format=csv&" + q).body(),
                StandardCharsets.UTF_8);
        int rows = run("invoice-register", q).get("rows").size();
        assertThat(rows).isEqualTo(3);
        assertThat(csv.lines()).as("it names its filter").contains("Customer: Known Hotel " + sfx);
        assertThat(csv.lines().filter(l -> l.contains("Known Hotel " + sfx)).count()).isEqualTo(rows + 1);
        assertThat(csv).doesNotContain("Plain Buyer " + sfx);

        // one of the two bought at no branch: its column has a title on the screen and in the file
        q = period() + "&partnerId=" + both();
        assertThat(run("customer-by-branch", q).get("columns").valueStream().map(c -> c.get("label").asString()).toList())
                .containsExactlyInAnyOrder("Customer", "Sales branch " + sfx, "Not assigned", "Total");
        assertThat(new String(downloadBytes("/sales/report-center/export/customer-by-branch?format=csv&" + q).body(),
                StandardCharsets.UTF_8)).contains("Not assigned").doesNotContain("(none)");
    }

    @Test
    @DisplayName("somebody limited to a branch gets that branch only, whatever they pick, and is told so")
    void branchLimited() {
        String token = user("filter-clerk", branch, Permissions.SALES__REPORT_READ);
        String id = jdbc.sql("SELECT id FROM \"User\" WHERE email = ?").param("filter-clerk-" + sfx + "@demo.test").query(
                String.class).single();
        insert("UserDataScope", new LinkedHashMap<>(Map.of("userId", id, "branchId", branch)));
        String mine = "/sales/report-center/run/customer-summary?" + period() + "&partnerId=" + both();
        for (String more : List.of("", "&branchId=none", "&branchId=" + NOBODY)) {
            JsonNode r = call("GET", mine + more, null, token).body();
            assertThat(total(r, "revenue")).as(more).isEqualByComparingTo(more.isEmpty() ? "1390" : "0");
            JsonNode b = r.get("applied").valueStream().filter(a -> "branchId".equals(a.get("param").asString())).findFirst()
                    .orElseThrow();
            assertThat(b.get("fixed").asBoolean()).isTrue();
        }
        // whole-company pages say so instead of showing part of the company as all of it
        for (String path : List.of("/sales/analytics/dashboard", "/sales/analytics/presentation")) {
            Res r = call("GET", path, null, token);
            assertThat(r.status()).as(path).isEqualTo(403);
            assertThat(message(r)).isEqualTo("This report covers all branches and is outside your data access");
        }
    }

    @Test
    @DisplayName("Sales Analytics takes the same filters and gives the figures of the reports")
    void analyticsAgree() {
        String mine = period() + "&partnerId=" + both();
        for (String more : List.of("", "&branchId=none", "&branchId=" + branch, "&customerCategoryId=" + hotels, "&teamId=none",
                "&channel=order", "&productId=" + goods, "&paymentMode=mobile_money")) {
            BigDecimal net = total(run("customer-summary", mine + more), "revenue");
            BigDecimal gross = total(run("gp-customer", mine + more), "margin");
            for (String by : List.of("customer", "product", "month", "branch", "salesperson")) {
                JsonNode a = ok(200, "GET", "/sales/analytics/analysis?groupBy=" + by + "&" + mine + more, null);
                assertThat(a.at("/totals/revenue").decimalValue()).as(by + more).isEqualByComparingTo(net);
                assertThat(a.at("/totals/margin").decimalValue()).as(by + more + " margin").isEqualByComparingTo(gross);
                assertThat(a.get("rows").valueStream().map(r -> r.get("revenue").decimalValue()).reduce(BigDecimal.ZERO,
                        BigDecimal::add)).as(by + more + " rows").isEqualByComparingTo(net);
            }
            assertThat(ok(200, "GET", "/sales/analytics/kpis?" + mine + more, null).get("revenue").decimalValue()).as(more)
                    .isEqualByComparingTo(net);
            assertThat(ok(200, "GET", "/sales/analytics/profitability?" + mine + more, null).at("/totals/revenue")
                    .decimalValue()).as(more).isEqualByComparingTo(net);
        }
        // freight cannot be split by a product, a rebate belongs to a customer
        assertThat(ok(200, "GET", "/sales/analytics/profitability?" + mine + "&productId=" + goods, null).get("leftOut")
                .toString()).contains("freight", "rebates");
        assertThat(ok(200, "GET", "/sales/analytics/profitability?" + mine, null).get("leftOut").size()).isZero();

        JsonNode dash = ok(200, "GET", "/sales/analytics/dashboard?partnerId=" + known, null);
        LocalDate month = today.withDayOfMonth(1);
        assertThat(dash.get("revenueThisMonth").decimalValue()).isEqualByComparingTo(total(run("customer-summary", "from="
                + month + "&to=" + today + "&partnerId=" + known), "revenue"));
        LocalDate then = today.getDayOfMonth() == today.lengthOfMonth() ? month.minusDays(1) : today.minusMonths(1);
        assertThat(dash.get("revenueLastMonthToDate").decimalValue()).isEqualByComparingTo(total(run("customer-summary",
                "from=" + month.minusMonths(1) + "&to=" + then + "&partnerId=" + known), "revenue"));
        assertThat(dash.at("/overdueReceivables/customers").asInt()).isEqualTo(1);
        assertThat(ok(200, "GET", "/sales/analytics/dashboard?paymentMode=cash", null).at("/ignores/quotationsPending").toString())
                .as("a quotation has no payment mode").contains("paymentMode");
        JsonNode ahead = ok(200, "GET", "/sales/analytics/forecast?partnerId=" + known, null).get("months").get(0);
        assertThat(ahead.get("openOrders").decimalValue()).as("the late order of three").isEqualByComparingTo("300");
        assertThat(ok(200, "GET", "/sales/analytics/forecast?partnerId=" + NOBODY, null).get("months").valueStream().map(m -> m
                .get("expected").decimalValue().signum()).distinct().toList()).containsExactly(0);
    }

    @Test
    @DisplayName("the presentation takes filters, names them, and leaves out the sections they do not apply to")
    void presentationFilters() {
        String week = "from=" + today.minusDays(6) + "&to=" + today + "&span=days";
        JsonNode deck = ok(200, "GET", "/sales/analytics/presentation?" + week + "&customerCategoryId=" + hotels, null);
        assertThat(deck.at("/kpis/revenue/current").decimalValue()).as("900 − 90 + 400").isEqualByComparingTo("1210");
        assertThat(deck.at("/kpis/revenue/previous").decimalValue()).isEqualByComparingTo("0");
        assertThat(deck.at("/categories/0/products/0/key").asString()).isEqualTo(goods);
        assertThat(deck.at("/applied/0/values/0/name").asString()).isEqualTo("Hotels " + sfx);
        assertThat(deck.get("leftOut").valueStream().map(JsonNode::asString).toList()).containsExactly("advisories");
        assertThat(deck.at("/previousPeriod/from").asString()).isEqualTo(today.minusDays(13).toString());
        assertThat(deck.at("/olderPeriod/from").asString()).isEqualTo(today.minusDays(20).toString());
        assertThat(deck.at("/trend/buckets/5/revenue").decimalValue()).isEqualByComparingTo("1210");

        JsonNode atBranch = ok(200, "GET", "/sales/analytics/presentation?" + week + "&branchId=" + branch, null);
        assertThat(atBranch.get("leftOut").valueStream().map(JsonNode::asString).toList()).containsExactly("pipeline",
                "activities", "advisories");
        assertThat(atBranch.get("pipeline").isNull() && atBranch.get("activities").isNull()).isTrue();
        assertThat(atBranch.at("/kpis/revenue/current").decimalValue()).isEqualByComparingTo("1210");
        JsonNode all = ok(200, "GET", "/sales/analytics/presentation?" + week, null);
        assertThat(all.get("leftOut").size()).isZero();
        assertThat(all.get("pipeline").isNull()).isFalse();
    }

    @Test
    @DisplayName("without the permission for cost no analytics answer and no deck holds a cost or a margin")
    void costIsHidden() {
        String token = user("filter-nocost", null, Permissions.SALES__REPORT_READ);
        String week = "from=" + today.minusDays(6) + "&to=" + today;
        for (String path : List.of("/sales/analytics/dashboard", "/sales/analytics/analysis?groupBy=customer&" + week,
                "/sales/analytics/kpis?" + week, "/sales/analytics/presentation?" + week)) {
            Res r = call("GET", path, null, token);
            assertThat(r.status()).as(path).isEqualTo(200);
            assertThat(r.raw().body()).as(path).doesNotContain("\"margin", "\"cost\"", "\"grossProfit\"", "\"grossMargin\"");
            assertThat(as("GET", path, null).raw().body()).as("the administrator sees it: " + path).containsAnyOf("\"margin",
                    "\"grossProfit\"");
        }
        assertThat(call("GET", "/sales/analytics/profitability?" + week, null, token).status()).isEqualTo(403);
    }

    @Test
    @DisplayName("what was owed on a past day: later payments and credit notes are not in it, a later invoice neither")
    void asOfAPastDay() {
        String c = partner("As of " + sfx, null);
        String old = invoice(c, today.minusDays(40), today.minusDays(10), 10, false); // 900 + 162 VAT
        invoice(c, today.minusDays(5), today.plusDays(25), 5, false); // 450 + 81 VAT
        money("/payments", Map.of("partnerId", c, "paymentDate", today.minusDays(20).toString(), "amount", 62, "paymentMethod",
                "bank", "allocations", List.of(Map.of("documentId", old, "amount", 62))));
        money("/payments", Map.of("partnerId", c, "paymentDate", today.toString(), "amount", 500, "paymentMethod", "bank",
                "allocations", List.of(Map.of("documentId", old, "amount", 500))));
        assertThat(owed(c, today)).isEqualByComparingTo("1031");
        assertThat(owed(c, today.minusDays(1))).as("before the last payment").isEqualByComparingTo("1531");
        assertThat(owed(c, today.minusDays(6))).as("before the second invoice").isEqualByComparingTo("1000");
        assertThat(owed(c, today.minusDays(21))).as("before the first payment").isEqualByComparingTo("1062");
        assertThat(owed(c, today.minusDays(41))).as("before the first invoice").isEqualByComparingTo("0");
    }

    /** What {@code partner} owed at the end of {@code day}. */
    BigDecimal owed(String partner, LocalDate day) {
        return total(run("invoice-aging", "partnerId=" + partner + "&asOf=" + day), "total");
    }
}
