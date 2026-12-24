package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S094 C7b (AD-3 = period-end accrual): revenue of goods delivered but not invoiced at a period end is accrued on
 * that day (Dr unbilled receivable / Cr revenue, no VAT) and reversed the next day; the figures are taken as of the
 * period end; the R5f bridge explains it; cancelling reverses both entries. Everything through the HTTP API; each
 * scenario has its own customer, so balances by partner are exact. The accrual covers the whole organization, so
 * assertions read this test's own sale lines and partners only.
 */
class SalesUnbilledAccrualIT extends ApiTestSupport {

    @Autowired
    StockService stock;

    @Autowired
    PlatformTransactionManager txm;

    @Autowired
    AccountResolverService accounts;

    final String sfx = UUID.randomUUID().toString().substring(0, 8);
    SalesLedgerAssertions ledger;
    String adminId;
    String income;
    String stone;
    String yard;
    String vat;
    ZoneId zone;
    LocalDate today;

    @BeforeAll
    void fixtures() {
        ledger = new SalesLedgerAssertions(jdbc, demoOrg);
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE \"organizationId\" = ? AND email = 'admin@demo.test'")
                .param(demoOrg).query(String.class).single();
        String tz = jdbc.sql("SELECT timezone FROM \"Organization\" WHERE id = ?").param(demoOrg).query(String.class)
                .optional().orElse(null);
        zone = tz == null || tz.isBlank() ? ZoneId.of("UTC") : ZoneId.of(tz);
        today = LocalDate.now(zone);
        // A category with its own income account: the accrual must credit the account the invoice will use.
        String revenueCategory = jdbc.sql("SELECT \"categoryId\" FROM \"Account\" WHERE id = ?")
                .param(ledger.mapped("sales_revenue")).query(String.class).single();
        income = ok(201, "POST", "/accounts", Map.of("code", "4" + ThreadLocalRandom.current().nextInt(100000, 999999),
                "name", "Accrual sales " + sfx, "categoryId", revenueCategory)).get("id").asString();
        String category = ok(201, "POST", "/product-categories", Map.of("name", "Accrual " + sfx, "incomeAccountId",
                income)).get("id").asString();
        stone = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"salesPrice\","
                + " \"costPrice\", \"trackInventory\", \"invoicePolicy\", \"categoryId\", \"updatedAt\") VALUES (?, ?, ?,"
                + " ?, 'stockable', 100, 60, true, 'delivered', ?, now())").params(stone, demoOrg, "UBA-"
                        + UUID.randomUUID().toString().substring(0, 8), "Accrual stone " + sfx, category).update();
        yard = ok(201, "POST", "/inventory/locations", Map.of("code", "UBY-" + sfx, "name", "Accrual yard " + sfx,
                "type", "warehouse")).get("id").asString();
        TenantContext.run(TenantContext.TenantStore.user(demoOrg, adminId), () -> new TransactionTemplate(txm)
                .executeWithoutResult(s -> stock.receive(StockMove.of(stone, yard, new BigDecimal("1000"))
                        .unitCost(new BigDecimal("60")))));
        String[] vatAccount = new String[1];
        TenantContext.run(TenantContext.TenantStore.user(demoOrg, adminId), () -> new TransactionTemplate(txm)
                .executeWithoutResult(s -> vatAccount[0] = accounts.ensureByCode("229" + ThreadLocalRandom.current()
                        .nextInt(10000, 99999), "Output VAT UBA " + sfx, "current_liability", null)));
        vat = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Tax\" (id, \"organizationId\", name, code, rate, \"accountId\", \"updatedAt\") VALUES"
                + " (?, ?, ?, ?, 18, ?, now())").params(vat, demoOrg, "VAT 18 UBA " + sfx, "UB" + UUID.randomUUID()
                        .toString().substring(0, 6), vatAccount[0]).update();
    }

    // ------------------------------------------------------------------ helpers

    String customer() {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"isCompany\", \"updatedAt\")"
                + " VALUES (?, ?, ?, ?, true, true, now())").params(id, demoOrg, "UBC-" + UUID.randomUUID().toString()
                        .substring(0, 8), "UBA cust " + sfx).update();
        return id;
    }

    String user(String name, String... permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, name + " " + sfx, permissions).update();
        String email = name + "-" + sfx + "@demo.test";
        createUser(demoOrg, email, "Accrual@12345", role);
        return login("DEMO", email, "Accrual@12345");
    }

    Map<String, String> key(String token) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + token);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        return h;
    }

    JsonNode money(String path, Object body) {
        Res r = call("POST", path, body, key(adminToken));
        assertThat(r.status()).as(path + " → " + r.raw().body()).isLessThan(300);
        return r.body();
    }

    /** A confirmed credit order of {@code qty} × 100.00 + 18 % VAT. */
    String order(String c, int qty, Map<String, Object> extra) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("partnerId", c, "locationId", yard, "paymentMode", "credit",
                "lines", List.of(Map.of("productId", stone, "quantity", qty, "unitPrice", 100, "taxId", vat))));
        body.putAll(extra);
        String so = ok(201, "POST", "/sales/orders", body).get("id").asString();
        ok(200, "POST", "/sales/orders/" + so + "/confirm", null);
        return so;
    }

    String lineId(String so) {
        return ok(200, "GET", "/sales/orders/" + so, null).get("lines").get(0).get("id").asString();
    }

    /** A trip of {@code qty}, dispatched (the goods leave); returns the trip. */
    JsonNode dispatch(String so, int qty) {
        JsonNode trip = ok(201, "POST", "/sales/orders/" + so + "/deliveries", Map.of("vehiclePlate", "UBA 1",
                "driverName", "Okello", "lines", List.of(Map.of("lineId", lineId(so), "quantity", qty))));
        money("/sales/deliveries/" + trip.get("id").asString() + "/issue", null);
        drainOutboxFully();
        return trip;
    }

    /** Proof of delivery: everything on the trip accepted. */
    void accept(JsonNode trip, int qty) {
        money("/sales/deliveries/" + trip.get("id").asString() + "/confirm", Map.of("receiverName", "Site agent",
                "lines", List.of(Map.of("loadLineId", trip.get("lines").get(0).get("id").asString(), "deliveredQty",
                        qty))));
        drainOutboxFully();
    }

    String invoice(String so) {
        String id = money("/sales/orders/" + so + "/invoices", Map.of("mode", "regular")).get("id").asString();
        money("/invoices/" + id + "/post", null);
        drainOutboxFully();
        return id;
    }

    JsonNode preview(LocalDate day) {
        return ok(200, "GET", "/sales/unbilled-accruals/preview?periodEnd=" + day, null);
    }

    /** This sale's line in a preview or an accrual, or null. */
    static JsonNode line(JsonNode accrual, String so) {
        for (JsonNode l : accrual.get("lines")) {
            if (so.equals(l.get("orderId").asString())) {
                return l;
            }
        }
        return null;
    }

    /** Cancel the accrual posted for {@code day} by an earlier run on a reused database, if any. */
    void cancelPosted(LocalDate day) {
        for (String id : jdbc.sql("SELECT id FROM \"SalesUnbilledAccrual\" WHERE \"organizationId\" = ? AND"
                + " \"periodEnd\" = ? AND status = 'posted'").params(demoOrg, java.sql.Date.valueOf(day))
                .query(String.class).list()) {
            money("/sales/unbilled-accruals/" + id + "/cancel", Map.of("reason", "test reset"));
        }
    }

    /** Debit − credit (functional) of one account for one customer on one journal entry. */
    BigDecimal onEntry(String entryId, String account, String partner) {
        return jdbc.sql("SELECT COALESCE(sum(\"baseDebit\" - \"baseCredit\"), 0) FROM \"JournalLine\" WHERE"
                + " \"journalEntryId\" = ? AND \"accountId\" = ? AND \"partnerId\" = ?").params(entryId, account, partner)
                .query(BigDecimal.class).single();
    }

    /** Debit − credit (functional) of an account for one customer over every entry, reversed ones included. */
    BigDecimal balance(String account, String partner) {
        return jdbc.sql("SELECT COALESCE(SUM(l.\"baseDebit\" - l.\"baseCredit\"), 0) FROM \"JournalLine\" l JOIN"
                + " \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE e.\"organizationId\" = ? AND e.status::text IN"
                + " ('posted', 'reversed') AND l.\"accountId\" = ? AND l.\"partnerId\" = ?").params(demoOrg, account,
                        partner).query(BigDecimal.class).single();
    }

    String unbilled() {
        return jdbc.sql("SELECT id FROM \"Account\" WHERE \"organizationId\" = ? AND code = '1215'").param(demoOrg)
                .query(String.class).single();
    }

    Map<String, Object> entry(String id) {
        return jdbc.sql("SELECT e.\"sourceType\", e.\"sourceId\", e.status::text AS status, (e.\"postingDate\" AT TIME"
                + " ZONE 'UTC' AT TIME ZONE ?)::date::text AS day FROM \"JournalEntry\" e WHERE e.id = ?")
                .params(zone.getId(), id).query().singleRow();
    }

    /** One line of the R5f revenue bridge for today. */
    JsonNode bridgeRow(String key) {
        JsonNode bridge = ok(200, "GET", "/sales/report-center/run/revenue-bridge?from=" + today + "&to=" + today, null);
        return SalesCentralReportingIT.row(bridge.get("rows"), "key", key);
    }

    static BigDecimal dec(JsonNode n) {
        return n.decimalValue();
    }

    // ------------------------------------------------------------------ AC

    @Test
    @DisplayName("AC-1 goods dispatched and not invoiced are accrued on the period end (Dr 1215 / Cr the invoice's revenue"
            + " account, no VAT) and reversed the next day; a second accrual for that day is refused; R5f explains it")
    void accrueAndReverse() {
        String c = customer();
        String so = order(c, 5, Map.of());
        dispatch(so, 5);

        JsonNode p = preview(today);
        JsonNode mine = line(p, so);
        assertThat(mine).as("preview line").isNotNull();
        assertThat(dec(mine.get("qtyDispatched"))).isEqualByComparingTo("5");
        assertThat(dec(mine.get("qtyInvoiced"))).isEqualByComparingTo("0");
        assertThat(dec(mine.get("quantity"))).isEqualByComparingTo("5");
        assertThat(dec(mine.get("amount"))).isEqualByComparingTo("500");
        assertThat(mine.get("revenueAccountId").asString()).isEqualTo(income);
        assertThat(p.get("reverseOn").asString()).isEqualTo(today.plusDays(1).toString());

        cancelPosted(today);
        BigDecimal bridgedBefore = dec(bridgeRow("unbilled_accrual").get("amount"));
        String id = null;
        try {
            JsonNode a = money("/sales/unbilled-accruals", Map.of("periodEnd", today.toString()));
            id = a.get("id").asString();
            assertThat(a.get("number").asString()).startsWith("UBA-" + today.getYear() + "-");
            assertThat(a.get("status").asString()).isEqualTo("posted");
            assertThat(dec(line(a, so).get("amount"))).isEqualByComparingTo("500");
            String accrual = a.get("journalEntryId").asString();
            String reversal = a.get("reversalEntryId").asString();

            Map<String, Object> e1 = entry(accrual);
            assertThat(e1).containsEntry("sourceType", "sales_unbilled_accrual").containsEntry("sourceId", id)
                    .containsEntry("status", "posted").containsEntry("day", today.toString());
            Map<String, Object> e2 = entry(reversal);
            assertThat(e2).containsEntry("sourceType", "sales_unbilled_accrual_reversal").containsEntry("sourceId", id)
                    .containsEntry("status", "posted").containsEntry("day", today.plusDays(1).toString());
            assertThat(onEntry(accrual, unbilled(), c)).isEqualByComparingTo("500");
            assertThat(onEntry(accrual, income, c)).isEqualByComparingTo("-500");
            assertThat(onEntry(reversal, unbilled(), c)).isEqualByComparingTo("-500");
            assertThat(onEntry(reversal, income, c)).isEqualByComparingTo("500");
            // No VAT: the accrual entry touches only the unbilled receivable and revenue accounts.
            assertThat(jdbc.sql("SELECT count(*) FROM \"JournalLine\" l JOIN \"Account\" a ON a.id = l.\"accountId\""
                    + " LEFT JOIN \"AccountCategory\" g ON g.id = a.\"categoryId\" WHERE l.\"journalEntryId\" = ? AND"
                    + " a.code <> '1215' AND COALESCE(g.classification::text, '') <> 'revenue'").param(accrual)
                    .query(Long.class).single()).isZero();

            Res again = call("POST", "/sales/unbilled-accruals", Map.of("periodEnd", today.toString()), key(adminToken));
            assertThat(again.status()).isEqualTo(409);
            assertThat(again.body().get("message").asString()).isEqualTo("Revenue delivered but not invoiced by " + today
                    + " is already accrued (" + a.get("number").asString() + "); cancel that accrual first");

            // R5f: the bridge of the period-end day carries the accrual and still explains recognised revenue.
            assertThat(dec(bridgeRow("unbilled_accrual").get("amount")).subtract(bridgedBefore))
                    .isEqualByComparingTo(dec(a.get("amount")));
            assertThat(dec(bridgeRow("difference").get("amount")).abs()).isLessThanOrEqualTo(new BigDecimal("0.01"));

            JsonNode listed = ok(200, "GET", "/sales/unbilled-accruals", null);
            boolean found = false;
            for (JsonNode r : listed) {
                found |= id.equals(r.get("id").asString());
            }
            assertThat(found).isTrue();
        } finally {
            if (id != null) {
                money("/sales/unbilled-accruals/" + id + "/cancel", Map.of("reason", "AC-1 done"));
            }
        }
    }

    @Test
    @DisplayName("AC-2 the figures are those of the period end: dispatches, invoices, bring-backs and returns after it do"
            + " not count, partial invoices and returns before it do")
    void asOfThePeriodEnd() {
        String c = customer();
        // Dispatched three days ago, invoiced today: unbilled at the end of two days ago, billed by today.
        String early = order(c, 4, Map.of());
        JsonNode trip = dispatch(early, 4);
        accept(trip, 4);
        jdbc.sql("UPDATE \"FleetLoad\" SET \"dispatchedAt\" = \"dispatchedAt\" - interval '3 days', \"deliveredAt\" ="
                + " \"deliveredAt\" - interval '3 days' WHERE id = ?").param(trip.get("id").asString()).update();
        invoice(early);
        assertThat(dec(line(preview(today.minusDays(2)), early).get("quantity"))).isEqualByComparingTo("4");
        assertThat(dec(line(preview(today.minusDays(2)), early).get("amount"))).isEqualByComparingTo("400");
        assertThat(line(preview(today), early)).as("invoiced by today").isNull();
        assertThat(line(preview(today.minusDays(4)), early)).as("not yet dispatched").isNull();

        // 10 ordered: 4 delivered and invoiced, 6 more dispatched, 1 of the first 4 returned → 10 − 1 − 4 = 5 unbilled.
        String partial = order(c, 10, Map.of());
        JsonNode first = dispatch(partial, 4);
        accept(first, 4);
        invoice(partial);
        dispatch(partial, 6);
        String rma = ok(201, "POST", "/sales/returns", Map.of("orderId", partial, "reason", "damaged", "lines",
                List.of(Map.of("orderLineId", lineId(partial), "quantity", 1, "loadLineId", first.get("lines").get(0)
                        .get("id").asString())))).get("id").asString();
        ok(200, "POST", "/sales/returns/" + rma + "/approve", null);
        money("/sales/returns/" + rma + "/receive", Map.of());
        JsonNode l = line(preview(today), partial);
        assertThat(dec(l.get("qtyDispatched"))).isEqualByComparingTo("10");
        assertThat(dec(l.get("qtyReturned"))).isEqualByComparingTo("1");
        assertThat(dec(l.get("qtyInvoiced"))).isEqualByComparingTo("4");
        assertThat(dec(l.get("quantity"))).isEqualByComparingTo("5");
        assertThat(dec(l.get("amount"))).isEqualByComparingTo("500");
    }

    @Test
    @DisplayName("what the customer did not accept, and what was decided not to be billed, is not accrued once it is known")
    void onlyWhatCanBeInvoiced() {
        String so = order(customer(), 5, Map.of());
        JsonNode trip = dispatch(so, 5);
        assertThat(dec(line(preview(today), so).get("quantity"))).as("on the road").isEqualByComparingTo("5");
        money("/sales/deliveries/" + trip.get("id").asString() + "/confirm", Map.of("receiverName", "Site agent", "lines",
                List.of(Map.of("loadLineId", trip.get("lines").get(0).get("id").asString(), "deliveredQty", 4, "damagedQty", 1,
                        "reason", "damaged"))));
        drainOutboxFully();
        JsonNode l = line(preview(today), so);
        assertThat(dec(l.get("qtyDispatched"))).isEqualByComparingTo("5");
        assertThat(dec(l.get("qtyNotBillable"))).as("broken on the way").isEqualByComparingTo("1");
        assertThat(dec(l.get("quantity"))).isEqualByComparingTo("4");
        assertThat(dec(l.get("amount"))).isEqualByComparingTo("400");

        ok(200, "POST", "/sales/orders/" + so + "/lines/" + lineId(so) + "/billable", Map.of("quantity", 3, "reason",
                "One is a sample"));
        l = line(preview(today), so);
        assertThat(dec(l.get("qtyNotBillable"))).isEqualByComparingTo("2");
        assertThat(dec(l.get("quantity"))).isEqualByComparingTo("3");
        invoice(so);
        assertThat(line(preview(today), so)).as("invoiced for all that can be").isNull();
    }

    @Test
    @DisplayName("AC-3 a foreign sale is accrued at its rate in the functional currency")
    void foreignSaleAtItsRate() {
        String ccy = "XUB";
        jdbc.sql("INSERT INTO \"Currency\" (id, code, symbol, name, \"updatedAt\") VALUES (?, ?, ?, 'Accrual test currency',"
                + " now()) ON CONFLICT DO NOTHING").params(UUID.randomUUID().toString(), ccy, ccy).update();
        String c = customer();
        String so = order(c, 2, Map.of("currencyCode", ccy, "exchangeRate", 3700));
        dispatch(so, 2);
        JsonNode l = line(preview(today), so);
        assertThat(l.get("currencyCode").asString()).isEqualTo(ccy);
        assertThat(dec(l.get("exchangeRate"))).isEqualByComparingTo("3700");
        assertThat(dec(l.get("amount"))).isEqualByComparingTo("740000");
    }

    @Test
    @DisplayName("the lines of the preview and of the posted accrual name the sale's branch")
    void linesNameTheirBranch() {
        String branch = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Branch\" (id, \"organizationId\", code, name, \"updatedAt\") VALUES (?, ?, ?, ?, now())")
                .params(branch, demoOrg, "UBB-" + sfx, "Quarry gate " + sfx).update();
        String so = order(customer(), 1, Map.of("branchId", branch));
        dispatch(so, 1);
        assertThat(line(preview(today), so).get("branchName").asString()).isEqualTo("Quarry gate " + sfx);
        cancelPosted(today);
        String id = money("/sales/unbilled-accruals", Map.of("periodEnd", today.toString())).get("id").asString();
        try {
            JsonNode l = line(ok(200, "GET", "/sales/unbilled-accruals/" + id, null), so);
            assertThat(l.get("branchId").asString()).isEqualTo(branch);
            assertThat(l.get("branchName").asString()).isEqualTo("Quarry gate " + sfx);
        } finally {
            money("/sales/unbilled-accruals/" + id + "/cancel", Map.of("reason", "branch names done"));
        }
    }

    @Test
    @DisplayName("AC-4 cancelling reverses both entries and frees the day for a new accrual")
    void cancelAndRepost() {
        String c = customer();
        String so = order(c, 2, Map.of());
        dispatch(so, 2);
        cancelPosted(today);
        String second = null;
        try {
            JsonNode a = money("/sales/unbilled-accruals", Map.of("periodEnd", today.toString(), "notes", "AC-4"));
            String id = a.get("id").asString();
            assertThat(balance(unbilled(), c)).isZero(); // accrued today, reversed tomorrow: the two net to zero
            Res noReason = call("POST", "/sales/unbilled-accruals/" + id + "/cancel", Map.of(), key(adminToken));
            assertThat(noReason.status()).isEqualTo(400);

            JsonNode cancelled = money("/sales/unbilled-accruals/" + id + "/cancel", Map.of("reason", "recount"));
            assertThat(cancelled.get("status").asString()).isEqualTo("cancelled");
            assertThat(cancelled.get("cancelReason").asString()).isEqualTo("recount");
            assertThat(entry(a.get("journalEntryId").asString())).containsEntry("status", "reversed");
            assertThat(entry(a.get("reversalEntryId").asString())).containsEntry("status", "reversed");
            assertThat(balance(unbilled(), c)).isZero();
            assertThat(balance(income, c)).isZero();
            assertThat(jdbc.sql("SELECT count(*) FROM \"JournalEntry\" e JOIN \"JournalEntry\" o ON o.id ="
                    + " e.\"reversalOfId\" WHERE o.\"sourceId\" = ? AND e.\"sourceType\" = 'reversal'").param(id)
                    .query(Long.class).single()).isEqualTo(2L);
            Res twice = call("POST", "/sales/unbilled-accruals/" + id + "/cancel", Map.of("reason", "again"),
                    key(adminToken));
            assertThat(twice.status()).isEqualTo(400);
            assertThat(twice.body().get("message").asString()).isEqualTo("Accrual " + a.get("number").asString()
                    + " is already cancelled");

            JsonNode again = money("/sales/unbilled-accruals", Map.of("periodEnd", today.toString()));
            second = again.get("id").asString();
            assertThat(again.get("number").asString()).isNotEqualTo(a.get("number").asString());
            assertThat(dec(line(again, so).get("amount"))).isEqualByComparingTo("200");
        } finally {
            if (second != null) {
                money("/sales/unbilled-accruals/" + second + "/cancel", Map.of("reason", "AC-4 done"));
            }
        }
    }

    @Test
    @DisplayName("AC-5 reading needs report:accounting, posting journal_entry:post and an Idempotency-Key; dates are"
            + " checked")
    void authorizationAndValidation() {
        String reader = user("uba-reader", "report:accounting");
        assertThat(call("GET", "/sales/unbilled-accruals/preview?periodEnd=" + today, null, bearer(reader)).status())
                .isEqualTo(200);
        assertThat(call("GET", "/sales/unbilled-accruals", null, bearer(reader)).status()).isEqualTo(200);
        assertThat(call("POST", "/sales/unbilled-accruals", Map.of("periodEnd", today.toString()), key(reader))
                .status()).isEqualTo(403);
        String seller = user("uba-seller", "sales:order:read", "sales:report:read");
        assertThat(call("GET", "/sales/unbilled-accruals/preview?periodEnd=" + today, null, bearer(seller)).status())
                .isEqualTo(403);

        Map<String, String> noKey = bearer(adminToken);
        assertThat(call("POST", "/sales/unbilled-accruals", Map.of("periodEnd", today.toString()), noKey).status())
                .isEqualTo(400);
        Res future = call("POST", "/sales/unbilled-accruals", Map.of("periodEnd", today.plusDays(1).toString()),
                key(adminToken));
        assertThat(future.status()).isEqualTo(400);
        assertThat(future.body().get("message").asString()).isEqualTo("periodEnd cannot be after today (" + today
                + ")");
        assertThat(call("POST", "/sales/unbilled-accruals", Map.of("periodEnd", "30/11/2026"), key(adminToken))
                .status()).isEqualTo(400);
        assertThat(call("POST", "/sales/unbilled-accruals", Map.of("periodEnd", today.toString(), "reverseOn",
                today.toString()), key(adminToken)).body().get("message").asString())
                .isEqualTo("reverseOn must be after periodEnd");
        assertThat(call("POST", "/sales/unbilled-accruals", Map.of("periodEnd", today.toString(), "extra", 1),
                key(adminToken)).status()).isEqualTo(400);

        // Revenue at delivery (P7) already recognises delivered goods: the accrual would count them twice.
        String policy = "UPDATE \"SalesSettings\" SET \"revenueRecognition\" = ? WHERE \"organizationId\" = ?";
        assertThat(jdbc.sql(policy).params("at_ownership_transfer", demoOrg).update()).isEqualTo(1);
        try {
            Res refused = call("GET", "/sales/unbilled-accruals/preview?periodEnd=" + today, null, bearer(adminToken));
            assertThat(refused.status()).isEqualTo(400);
            assertThat(refused.body().get("message").asString()).isEqualTo("The period-end accrual applies only while"
                    + " revenue is recognised at the invoice");
        } finally {
            jdbc.sql(policy).params("at_invoice", demoOrg).update();
        }
    }

    Map<String, String> bearer(String token) {
        return Map.of("Authorization", "Bearer " + token);
    }
}
