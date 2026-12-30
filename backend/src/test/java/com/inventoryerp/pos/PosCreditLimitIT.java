package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.security.Permissions;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * A sale on account at the till is measured against everything the customer owes (ADR-S022), not only against what the
 * till sold them, and it is due when the customer's payment terms say so.
 */
class PosCreditLimitIT extends ApiTestSupport {

    String service;
    final List<String> registers = new ArrayList<>();
    String session;
    String cashier;
    String cashierSession;

    @BeforeAll
    void fixtures() {
        String s = sfx();
        service = ok(201, "POST", "/products", Map.of("code", "PCL-" + s, "name", "Counter service " + s, "productType",
                "service", "salesPrice", 100, "costPrice", 0)).get("id").asString();
        session = openShift(adminToken);
        cashier = tokenHolding(Permissions.POS__READ, Permissions.POS__CHECKOUT, Permissions.POS__CREDIT,
                Permissions.CASH_SESSION__OPEN);
        cashierSession = openShift(cashier);
    }

    /** A till of their own: nobody sells in another cashier's shift. */
    String openShift(String token) {
        String s = sfx();
        String register = ok(201, "POST", "/cash-registers", Map.of("code", "PCL-" + s, "name", "Credit till " + s))
                .get("id").asString();
        registers.add(register);
        Res opened = keyed("/cash-sessions/open", Map.of("cashRegisterId", register, "openingFloat", 0), token);
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        return opened.body().get("id").asString();
    }

    @AfterAll
    void cleanup() {
        releaseHeldOrders();
        forceCloseSessions(registers);
    }

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 6).toUpperCase();
    }

    Res keyed(String path, Object body, String token) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + token);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        return call("POST", path, body, h);
    }

    String customer(int limit) {
        String s = sfx();
        String id = ok(201, "POST", "/partners", Map.of("code", "PCL-C-" + s, "name", "Regular " + s, "isCustomer", true))
                .get("id").asString();
        jdbc.sql("UPDATE \"Partner\" SET \"creditLimit\" = ? WHERE id = ?").params(limit, id).update();
        return id;
    }

    /** The office invoices {@code hundreds} × 100; the customer owes it. */
    String officeInvoice(String customer, int hundreds) {
        String id = ok(200, "POST", "/invoices", Map.of("partnerId", customer, "issueDate", LocalDate.now().toString(),
                "lines", List.of(line(hundreds)))).get("id").asString();
        ok(200, "POST", "/invoices/" + id + "/post", null);
        return id;
    }

    Map<String, Object> line(int hundreds) {
        return Map.of("productId", service, "description", "Service", "quantity", hundreds, "unitPrice", 100);
    }

    Res onAccount(String customer, int hundreds, String token) {
        return keyed("/pos/checkout", Map.of("partnerId", customer, "cashSessionId", token.equals(cashier)
                ? cashierSession : session, "settleMode", "credit", "lines", List.of(line(hundreds))), token);
    }

    JsonNode standing(String customer, String token) {
        Res r = call("GET", "/pos/customers/" + customer + "/credit", null, token);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body();
    }

    static void assertFigures(JsonNode standing, String limit, String owes, String free) {
        assertThat(standing.get("creditLimit").decimalValue()).as("limit").isEqualByComparingTo(limit);
        assertThat(standing.get("outstanding").decimalValue()).as("owes").isEqualByComparingTo(owes);
        assertThat(standing.get("available").decimalValue()).as("free").isEqualByComparingTo(free);
    }

    static String message(Res r) {
        assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
        return r.body().get("message").asString();
    }

    @Test
    @DisplayName("an office invoice uses up the limit at the till: the till shows it, refuses what goes over and sells what"
            + " is left")
    void officeDebtCounts() {
        String c = customer(1000);
        officeInvoice(c, 7);
        assertFigures(standing(c, adminToken), "1000", "700", "300");

        assertThat(message(onAccount(c, 4, adminToken)))
                .isEqualTo("Credit limit exceeded: outstanding 700 + 400 > limit 1000");
        assertThat(jdbc.sql("SELECT count(*) FROM \"Invoice\" WHERE \"partnerId\" = ?").param(c).query(Long.class)
                .single()).as("a refused sale leaves no bill").isZero();

        Res sold = onAccount(c, 3, adminToken);
        assertThat(sold.status()).as(sold.raw().body()).isEqualTo(200);
        assertFigures(standing(c, adminToken), "1000", "1000", "0");
        assertThat(message(onAccount(c, 1, adminToken))).isEqualTo("Credit limit reached: outstanding 1000 of limit 1000");
        JsonNode office = ok(200, "GET", "/credit-control/customers/" + c, null);
        assertThat(office.get("exposure").decimalValue()).as("the office sees the same figure").isEqualByComparingTo("1000");
    }

    @Test
    @DisplayName("an open cart is no debt, at the till and in the office, until it is charged; then the limit is asked again")
    void openCartIsNoDebt() {
        String c = customer(1000);
        String order = savedSale(c, 9);
        assertFigures(standing(c, adminToken), "1000", "0", "1000");
        assertThat(ok(200, "GET", "/credit-control/customers/" + c, null).get("exposure").decimalValue())
                .as("nor does the office count it").isEqualByComparingTo("0");
        Res settled = chargeOrder(order);
        assertThat(settled.status()).as(settled.raw().body()).isEqualTo(200);
        assertFigures(standing(c, adminToken), "1000", "900", "100");

        String other = customer(1000);
        String parked = savedSale(other, 8);
        Res sold = onAccount(other, 3, adminToken);
        assertThat(sold.status()).as(sold.raw().body()).isEqualTo(200);
        assertThat(message(chargeOrder(parked))).isEqualTo("Credit limit exceeded: outstanding 300 + 800 > limit 1000");
    }

    @Test
    @DisplayName("an order taken on account in the office counts at the till, but not on top of itself when it is charged there")
    void officeOrderCountsOnce() {
        String c = customer(1000);
        String order = ok(200, "POST", "/orders", Map.of("partnerId", c, "lines", List.of(Map.of("productId", service,
                "quantity", 6, "unitPrice", 100)))).get("id").asString();
        assertFigures(standing(c, adminToken), "1000", "600", "400");
        assertThat(message(onAccount(c, 5, adminToken)))
                .isEqualTo("Credit limit exceeded: outstanding 600 + 500 > limit 1000");
        JsonNode charging = ok(200, "GET", "/pos/customers/" + c + "/credit?orderId=" + order, null);
        assertFigures(charging, "1000", "0", "1000");
        Res settled = chargeOrder(order);
        assertThat(settled.status()).as(settled.raw().body()).isEqualTo(200);
        assertFigures(standing(c, adminToken), "1000", "600", "400");
    }

    Res chargeOrder(String order) {
        return keyed("/pos/orders/" + order + "/settle", Map.of("cashSessionId", session, "settleMode", "credit"),
                adminToken);
    }

    String savedSale(String customer, int hundreds) {
        return ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1, "cashSessionId", session,
                "partnerId", customer, "lines", List.of(line(hundreds)))).get("id").asString();
    }

    @Test
    @DisplayName("extra room the office granted, and a hold it waived, work at the till for everyone but the person who"
            + " granted them")
    void grantsWorkAtTheTill() {
        String c = customer(1000);
        officeInvoice(c, 10);
        assertThat(message(onAccount(c, 2, cashier))).startsWith("Credit limit reached");
        grant(c, Map.of("amount", 200));
        assertFigures(standing(c, cashier), "1200", "1000", "200");
        assertThat(message(onAccount(c, 2, adminToken))).as("not for the person who granted it")
                .startsWith("Credit limit reached");
        Res sold = onAccount(c, 2, cashier);
        assertThat(sold.status()).as(sold.raw().body()).isEqualTo(200);

        String held = customer(1000);
        jdbc.sql("UPDATE \"Partner\" SET \"creditHold\" = true WHERE id = ?").param(held).update();
        assertThat(message(onAccount(held, 1, cashier)))
                .isEqualTo("This customer is on credit hold — new credit sales are blocked");
        grant(held, Map.of("coversHold", true));
        assertThat(standing(held, cashier).get("creditHold").asBoolean()).isFalse();
        assertThat(onAccount(held, 1, cashier).status()).isEqualTo(200);
    }

    void grant(String customer, Map<String, Object> what) {
        Map<String, Object> body = new HashMap<>(what);
        body.put("reason", "Agreed by telephone");
        body.put("expiresAt", Instant.now().plus(1, ChronoUnit.DAYS).toString());
        ok(200, "POST", "/credit-control/customers/" + customer + "/overrides", body);
    }

    @Test
    @DisplayName("goods brought back leave the customer's page: the balance under the movements is what is still owed")
    void returnedGoodsLeaveTheStatement() {
        String c = customer(1000);
        Res sold = onAccount(c, 5, adminToken);
        assertThat(sold.status()).as(sold.raw().body()).isEqualTo(200);
        String invoice = sold.body().get("invoiceId").asString();
        String line = jdbc.sql("SELECT id FROM \"InvoiceItem\" WHERE \"invoiceId\" = ?").param(invoice)
                .query(String.class).single();
        String admin = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        jdbc.sql("UPDATE \"User\" SET \"pinHash\" = ?, \"pinHashRounds\" = 10 WHERE id = ?")
                .params(passwords.hash("4826"), admin).update();
        Res back = keyed("/pos/invoices/" + invoice + "/refund", Map.of("reason", "Brought back", "overrideById", admin,
                "overridePin", "4826", "stockDisposition", "no_return", "cashSessionId", session, "lines",
                List.of(Map.of("lineId", line, "quantity", 2))), adminToken);
        assertThat(back.status()).as(back.raw().body()).isEqualTo(200);

        JsonNode page = ok(200, "GET", "/pos/customers/" + c + "/statement", null);
        List<String> types = new ArrayList<>();
        page.get("entries").forEach(e -> types.add(e.get("type").asString()));
        assertThat(types).containsExactly("credit_issue", "return");
        assertThat(page.get("entries").get(1).get("amount").decimalValue()).isEqualByComparingTo("-200");
        assertThat(page.get("entries").get(1).get("runningBalance").decimalValue()).isEqualByComparingTo("300");
        assertThat(page.get("outstanding").decimalValue()).isEqualByComparingTo("300");

        Res gone = keyed("/pos/invoices/" + invoice + "/write-off", Map.of("reason", "Left town"), adminToken);
        assertThat(gone.status()).as(gone.raw().body()).isEqualTo(200);
        JsonNode after = ok(200, "GET", "/pos/customers/" + c + "/statement", null).get("entries");
        JsonNode last = after.get(after.size() - 1);
        assertThat(last.get("type").asString()).isEqualTo("write_off");
        assertThat(last.get("amount").decimalValue()).as("only what was still owed").isEqualByComparingTo("-300");
        assertThat(last.get("runningBalance").decimalValue()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("a customer whose credit risk is blocked cannot buy on account at the till either")
    void blockedRisk() {
        String c = customer(1000);
        jdbc.sql("UPDATE \"Partner\" SET \"creditRiskCategory\" = 'blocked' WHERE id = ?").param(c).update();
        assertThat(standing(c, cashier).get("creditHold").asBoolean()).isTrue();
        assertThat(message(onAccount(c, 1, cashier)))
                .isEqualTo("This customer is on credit hold — new credit sales are blocked");
    }

    @Test
    @DisplayName("money the customer has with the shop frees the limit; more than they owe shows nothing owed")
    void creditsFreeTheLimit() {
        String c = customer(1000);
        officeInvoice(c, 10);
        jdbc.sql("UPDATE \"Document\" SET \"amountResidual\" = 0 WHERE \"partnerId\" = ?").param(c).update();
        assertFigures(standing(c, adminToken), "1000", "0", "1000");
        assertThat(standing(UUID.randomUUID().toString(), adminToken).get("outstanding").decimalValue())
                .as("an unknown customer: nothing, as before").isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("a sale on account is due by the customer's payment terms; without terms it has no due date")
    void dueDate() {
        String term = null;
        for (JsonNode t : ok(200, "GET", "/payment-terms", null)) {
            if (t.get("netDays").asInt() == 30 && "net_days".equals(t.get("method").asString())) {
                term = t.get("id").asString();
            }
        }
        assertThat(term).as("a 30-day term").isNotNull();
        String c = customer(1000);
        jdbc.sql("UPDATE \"Partner\" SET \"paymentTermId\" = ? WHERE id = ?").params(term, c).update();
        String invoice = onAccount(c, 1, adminToken).body().get("invoiceId").asString();
        Map<String, Object> row = jdbc.sql("SELECT \"issueDate\", \"dueDate\", \"paymentTermId\" FROM \"Invoice\""
                + " WHERE id = ?").param(invoice).query().singleRow();
        LocalDate sold = ((Timestamp) row.get("issueDate")).toInstant().atZone(zone()).toLocalDate();
        assertThat(((Timestamp) row.get("dueDate")).toInstant().atOffset(ZoneOffset.UTC).toLocalDate())
                .isEqualTo(sold.plusDays(30));
        assertThat(row.get("paymentTermId")).isEqualTo(term);

        // The statement of ten days later: the customer still has time.
        JsonNode statement = ok(200, "GET", "/reports/ar/customers/" + c + "/statement?from=" + sold + "&to="
                + sold.plusDays(10), null);
        List<Integer> late = new ArrayList<>();
        statement.get("aging").get("documents").forEach(i -> late.add(i.get("daysOverdue").asInt()));
        assertThat(late).as("not overdue before the due date").containsExactly(0);

        String none = customer(1000);
        String plain = onAccount(none, 1, adminToken).body().get("invoiceId").asString();
        assertThat(jdbc.sql("SELECT \"dueDate\" FROM \"Invoice\" WHERE id = ?").param(plain).query().singleRow()
                .get("dueDate")).isNull();
    }

    ZoneId zone() {
        return ZoneId.of(jdbc.sql("SELECT timezone FROM \"Organization\" WHERE id = ?").param(demoOrg)
                .query(String.class).single());
    }
}
