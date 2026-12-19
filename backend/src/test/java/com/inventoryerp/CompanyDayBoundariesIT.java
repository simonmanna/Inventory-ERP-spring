package com.inventoryerp;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.support.AccountingFixtures;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.IsoFields;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S105: one company day in every report. The same eight moments around midnight are recorded as a POS sale, a ledger
 * entry, a purchase order, an expense and a finished production order, in companies in four time zones. The day, week,
 * month, quarter and year each of them belongs to is written down here by hand, never computed with the code under test.
 */
class CompanyDayBoundariesIT extends AccountingFixtures {

    /** A moment (UTC) and the date on the wall calendar of each company at that moment. */
    private record Moment(String utc, int amount, String juba, String kampala, String utcDay, String newYork) {

        LocalDate day(String zone) {
            return LocalDate.parse(switch (zone) {
                case "Africa/Juba" -> juba;
                case "Africa/Kampala" -> kampala;
                case "UTC" -> utcDay;
                default -> newYork;
            });
        }

        Instant at() {
            return Instant.parse(utc);
        }
    }

    /** Amounts are powers of two, so a total says exactly which sales it holds. */
    private static final List<Moment> MOMENTS = List.of(
            // end of a year and of a quarter: 31 December 2025 / 1 January 2026
            new Moment("2025-12-31T21:30:00Z", 1, "2025-12-31", "2026-01-01", "2025-12-31", "2025-12-31"),
            new Moment("2025-12-31T22:30:00Z", 2, "2026-01-01", "2026-01-01", "2025-12-31", "2025-12-31"),
            new Moment("2026-01-01T03:00:00Z", 4, "2026-01-01", "2026-01-01", "2026-01-01", "2025-12-31"),
            // end of a week: Sunday 28 June / Monday 29 June 2026
            new Moment("2026-06-28T21:30:00Z", 8, "2026-06-28", "2026-06-29", "2026-06-28", "2026-06-28"),
            new Moment("2026-06-28T22:30:00Z", 16, "2026-06-29", "2026-06-29", "2026-06-28", "2026-06-28"),
            // end of a month and of a quarter: 30 June / 1 July 2026
            new Moment("2026-06-30T21:30:00Z", 32, "2026-06-30", "2026-07-01", "2026-06-30", "2026-06-30"),
            new Moment("2026-06-30T22:30:00Z", 64, "2026-07-01", "2026-07-01", "2026-06-30", "2026-06-30"),
            new Moment("2026-07-01T02:00:00Z", 128, "2026-07-01", "2026-07-01", "2026-07-01", "2026-06-30"));

    private static final String FROM = "2025-12-01";
    private static final String TO = "2026-07-31";

    /** One company in {@code zone} with every moment recorded in five modules. */
    private Books company(String zone) {
        Books b = freshBooks();
        String org = b.org();
        jdbc.sql("UPDATE \"Organization\" SET timezone = ? WHERE id = ?").params(zone, org).update();
        String cash = mappedCode(org, "default_cash");
        String revenue = accountCodeOfSection(org, "revenue");
        String partner = UUID.randomUUID().toString();
        String product = UUID.randomUUID().toString();
        String location = UUID.randomUUID().toString();
        inTenant(org, b.ownerId(), () -> {
            jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"isSupplier\","
                    + " \"updatedAt\") VALUES (?, ?, 'TZ-P', 'Boundary Partner', true, true, now())").params(partner, org)
                    .update();
            jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"salesPrice\","
                    + " \"costPrice\", \"trackInventory\", \"updatedAt\") VALUES (?, ?, 'TZ-S', 'Boundary Service',"
                    + " 'service', 1, 0, false, now())").params(product, org).update();
            jdbc.sql("INSERT INTO \"InventoryLocation\" (id, \"organizationId\", code, name, \"updatedAt\") VALUES (?, ?,"
                    + " 'TZ-L', 'Boundary Plant', now())").params(location, org).update();
        });
        int n = 0;
        for (Moment m : MOMENTS) {
            String no = "TZ-" + ++n;
            Timestamp at = Timestamp.valueOf(m.at().atOffset(ZoneOffset.UTC).toLocalDateTime());
            String invoice = UUID.randomUUID().toString();
            String order = UUID.randomUUID().toString();
            inTenant(org, b.ownerId(), () -> {
                jdbc.sql("INSERT INTO \"Invoice\" (id, \"organizationId\", \"invoiceNumber\", \"partnerId\", status,"
                        + " \"issueDate\", subtotal, \"totalAmount\", \"updatedAt\") VALUES (?, ?, ?, ?, 'paid', ?, ?, ?,"
                        + " now())").params(invoice, org, no, partner, at, m.amount(), m.amount()).update();
                jdbc.sql("INSERT INTO \"InvoiceItem\" (id, \"organizationId\", \"invoiceId\", \"productId\", description,"
                        + " quantity, \"unitPrice\", subtotal, total, \"lineNumber\") VALUES (?, ?, ?, ?, 'Service', 1, ?,"
                        + " ?, ?, 1)").params(UUID.randomUUID().toString(), org, invoice, product, m.amount(), m.amount(),
                                m.amount()).update();
                jdbc.sql("INSERT INTO \"PurchaseOrder\" (id, \"organizationId\", \"orderNumber\", \"partnerId\", status,"
                        + " \"orderDate\", \"updatedAt\") VALUES (?, ?, ?, ?, 'approved', ?, now())").params(order, org, no,
                                partner, at).update();
                jdbc.sql("INSERT INTO \"PurchaseOrderLine\" (id, \"organizationId\", \"purchaseOrderId\", \"productId\","
                        + " description, quantity, \"unitPrice\") VALUES (?, ?, ?, ?, 'Service', 1, ?)").params(UUID
                                .randomUUID().toString(), org, order, product, m.amount()).update();
                jdbc.sql("INSERT INTO \"Expense\" (id, \"organizationId\", \"expenseCode\", title, amount, status,"
                        + " \"expenseDate\", \"updatedAt\") VALUES (?, ?, ?, 'Boundary', ?, 'APPROVED', ?, now())").params(
                                UUID.randomUUID().toString(), org, no, m.amount(), at).update();
                jdbc.sql("INSERT INTO \"ProductionOrder\" (id, \"organizationId\", \"orderCode\", \"outputProductId\","
                        + " \"locationId\", status, \"plannedQty\", \"producedQty\", \"completedAt\", \"updatedAt\") VALUES"
                        + " (?, ?, ?, ?, ?, 'completed', ?, ?, ?, now())").params(UUID.randomUUID().toString(), org, no,
                                product, location, m.amount(), m.amount(), at).update();
                posting.post(PostingRequest.of("GEN", m.at(), "Boundary " + no, "pos_invoice", invoice, null, List.of(
                        new PostingRequest.Line(account(org, cash), BigDecimal.valueOf(m.amount()), null, null, cash, null,
                                null, null),
                        new PostingRequest.Line(account(org, revenue), null, BigDecimal.valueOf(m.amount()), null, revenue,
                                null, null, null))));
            });
        }
        return b;
    }

    /** The totals by day, week, ... worked out from the dates written above. */
    private static Map<String, Integer> expected(String zone, Function<LocalDate, String> bucket) {
        Map<String, Integer> out = new TreeMap<>();
        MOMENTS.forEach(m -> out.merge(bucket.apply(m.day(zone)), m.amount(), Integer::sum));
        return out;
    }

    private static int amount(JsonNode n) {
        return n == null || n.isNull() ? 0 : new BigDecimal(n.asString()).intValueExact();
    }

    private static Map<String, Integer> read(JsonNode rows, String key, String value) {
        Map<String, Integer> out = new TreeMap<>();
        for (JsonNode r : rows) {
            int v = amount(r.get(value));
            if (v != 0) {
                out.put(r.get(key).asString(), v);
            }
        }
        return out;
    }

    private Map<String, Integer> sales(Books b, String report) {
        return read(okAs(b, 200, "GET", "/sales/report-center/run/" + report + "?from=" + FROM + "&to=" + TO, null)
                .get("rows"), "k0", "revenue");
    }

    private int ledgerRevenue(Books b, LocalDate from, LocalDate to) {
        return amount(pnl(b, from.toString(), to.toString()).get("revenue"));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"Africa/Juba", "Africa/Kampala", "UTC", "America/New_York"})
    @DisplayName("[ADR-S105] a moment near midnight falls on the same company day, week, month, quarter and year everywhere")
    void oneCompanyDayEverywhere(String zone) {
        Books b = company(zone);
        Map<String, Integer> days = expected(zone, LocalDate::toString);
        Map<String, Integer> months = expected(zone, d -> d.toString().substring(0, 7));

        assertThat(sales(b, "daily-sales")).as("sales by day").isEqualTo(days);
        assertThat(sales(b, "weekly-sales")).as("sales by week, from Monday").isEqualTo(expected(zone,
                d -> d.with(DayOfWeek.MONDAY).toString()));
        assertThat(sales(b, "monthly-sales")).as("sales by month").isEqualTo(months);
        assertThat(sales(b, "quarterly-sales")).as("sales by quarter").isEqualTo(expected(zone,
                d -> d.getYear() + "-Q" + d.get(IsoFields.QUARTER_OF_YEAR)));
        assertThat(sales(b, "annual-sales")).as("sales by year").isEqualTo(expected(zone, d -> "" + d.getYear()));

        // the ledger: every day, the week, the month, the quarter and the year around the boundaries
        for (String d : List.of("2025-12-30", "2025-12-31", "2026-01-01", "2026-01-02", "2026-06-27", "2026-06-28",
                "2026-06-29", "2026-06-30", "2026-07-01", "2026-07-02")) {
            LocalDate day = LocalDate.parse(d);
            assertThat(ledgerRevenue(b, day, day)).as("ledger on " + d).isEqualTo(days.getOrDefault(d, 0));
        }
        Map<String, LocalDate[]> periods = new LinkedHashMap<>();
        periods.put("week", new LocalDate[] {LocalDate.of(2026, 6, 22), LocalDate.of(2026, 6, 28)});
        periods.put("month", new LocalDate[] {LocalDate.of(2026, 6, 1), LocalDate.of(2026, 6, 30)});
        periods.put("quarter", new LocalDate[] {LocalDate.of(2026, 4, 1), LocalDate.of(2026, 6, 30)});
        periods.put("year", new LocalDate[] {LocalDate.of(2025, 1, 1), LocalDate.of(2025, 12, 31)});
        periods.forEach((name, p) -> {
            int want = MOMENTS.stream().filter(m -> !m.day(zone).isBefore(p[0]) && !m.day(zone).isAfter(p[1]))
                    .mapToInt(Moment::amount).sum();
            assertThat(ledgerRevenue(b, p[0], p[1])).as("ledger in the " + name + " ending " + p[1]).isEqualTo(want);
            assertThat(amount(okAs(b, 200, "GET", "/sales/report-center/run/sales-by-branch?from=" + p[0] + "&to=" + p[1],
                    null).at("/totals/revenue"))).as("sales in the " + name + " ending " + p[1]).isEqualTo(want);
        });

        assertThat(read(okAs(b, 200, "GET", "/procurement/analytics/spend?groupBy=month&from=" + FROM + "&to=" + TO, null)
                .get("rows"), "label", "value")).as("purchases by month").isEqualTo(months);
        assertThat(read(okAs(b, 200, "GET", "/expense-reports/summary?groupBy=month&from=" + FROM + "&to=" + TO, null)
                .get("rows"), "key", "amount")).as("expenses by month").isEqualTo(months);
        assertThat(read(okAs(b, 200, "GET", "/manufacturing/reports/trends?from=" + FROM + "&to=" + TO, null), "date",
                "produced")).as("production by day").isEqualTo(days);
        // a period given by two dates holds those two days completely, and nothing else
        Map<String, Integer> june = new TreeMap<>(days);
        june.keySet().removeIf(d -> !d.startsWith("2026-06"));
        assertThat(read(okAs(b, 200, "GET", "/manufacturing/reports/trends?from=2026-06-01&to=2026-06-30", null), "date",
                "produced")).as("production in June").isEqualTo(june);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"Africa/Juba", "America/New_York", "Pacific/Kiritimati"})
    @DisplayName("[ADR-S105] a typed date is that date in every zone: invoice, ledger, sales report and days overdue")
    void typedDatesDoNotMove(String zone) {
        Books b = freshBooks();
        jdbc.sql("UPDATE \"Organization\" SET timezone = ? WHERE id = ?").params(zone, b.org()).update();
        LocalDate today = LocalDate.now(java.time.ZoneId.of(zone));
        String partner = okAs(b, 201, "POST", "/partners", Map.of("name", "Typed " + zone, "isCustomer", true)).get("id")
                .asString();
        String product = okAs(b, 201, "POST", "/products", Map.of("code", "TYPED", "name", "Typed Service",
                "productType", "service", "salesPrice", 100, "trackInventory", false)).get("id").asString();
        List<String> due = new ArrayList<>();
        for (LocalDate d : List.of(today, today.minusDays(1))) {
            JsonNode inv = okAs(b, 200, "POST", "/invoices", Map.of("partnerId", partner, "issueDate", d.toString(),
                    "dueDate", d.toString(), "lines", List.of(Map.of("productId", product, "quantity", 1, "unitPrice",
                            d.equals(today) ? 100 : 40))));
            assertThat(inv.get("issueDate").asString()).as("stored issue date").isEqualTo(d + "T00:00:00.000Z");
            okAs(b, 200, "POST", "/invoices/" + inv.get("id").asString() + "/post", null);
            due.add(inv.get("id").asString());
        }
        for (LocalDate d : List.of(today, today.minusDays(1))) {
            int want = d.equals(today) ? 100 : 40;
            assertThat(ledgerRevenue(b, d, d)).as("ledger on " + d).isEqualTo(want);
            assertThat(amount(okAs(b, 200, "GET", "/sales/report-center/run/sales-by-branch?from=" + d + "&to=" + d, null)
                    .at("/totals/revenue"))).as("sales on " + d).isEqualTo(want);
        }
        // due today is not overdue, due yesterday is, whatever the clock in UTC says
        JsonNode kpi = okAs(b, 200, "GET", "/reports/dashboard-kpi", null);
        assertThat(kpi.get("overdueInvoices").asInt()).as("overdue invoices on the dashboard").isEqualTo(1);
        assertThat(amount(kpi.at("/arAging/current"))).isEqualTo(100);
        assertThat(amount(kpi.at("/arAging/b30"))).isEqualTo(40);
        JsonNode aging = okAs(b, 200, "GET", "/sales/report-center/run/invoice-aging?partnerId=" + partner, null);
        assertThat(amount(aging.at("/totals/current"))).as("ageing, not due").isEqualTo(100);
        assertThat(amount(aging.at("/totals/total"))).as("ageing, all").isEqualTo(140);
    }

    @Test
    @DisplayName("[ADR-S105] moving a company from Kampala to Juba moves the hour after midnight in all its reports at once")
    void changingTheZoneTakesEffectEverywhere() {
        Books b = company("Africa/Kampala");
        assertThat(sales(b, "monthly-sales")).isEqualTo(expected("Africa/Kampala", d -> d.toString().substring(0, 7)));
        okAs(b, 200, "PATCH", "/organizations/me/settings", Map.of("timezone", "Africa/Juba"));
        Map<String, Integer> months = expected("Africa/Juba", d -> d.toString().substring(0, 7));
        assertThat(sales(b, "monthly-sales")).isEqualTo(months);
        assertThat(ledgerRevenue(b, LocalDate.of(2026, 6, 1), LocalDate.of(2026, 6, 30))).isEqualTo(months.get("2026-06"));
        assertThat(ledgerRevenue(b, LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31))).isEqualTo(months.get("2026-07"));
    }
}
