package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;

/**
 * A shop's day at the retail till (docs/spec/pos-retail.md "Shop day"): the receipt of a discounted sale paid in two
 * ways, goods taken back without a receipt in the reports, closing one till while another has a parked sale, and
 * buying on account without a credit limit.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PosRetailShopDayIT extends ApiTestSupport {

    static final String PIN = "4321";

    String suffix;
    String vatId;
    String colaId;
    String vodkaId;
    String ginId;
    String adminId;
    String customerId;
    String walletId;
    String walletLabel;
    String previousMode;
    final List<String> registers = new java.util.ArrayList<>();
    String till1;
    String till2;

    Res keyed(String method, String path, Object body) {
        return call(method, path, body, Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key",
                UUID.randomUUID().toString()));
    }

    JsonNode money(int status, String method, String path, Object body) {
        Res r = keyed(method, path, body);
        assertThat(r.status()).as(method + " " + path + " → " + r.raw().body()).isEqualTo(status);
        return r.body();
    }

    @BeforeAll
    void fixtures() {
        pinPosWarehouse();
        suffix = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        previousMode = ok(200, "GET", "/pos/settings", null).path("posMode").asString("cafe");
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "retail"));
        vatId = ok(201, "POST", "/taxes", Map.of("name", "Shop VAT " + suffix, "rate", 18, "type", "vat",
                "vatCategory", "standard", "isInclusive", true)).get("id").asString(); // shelf prices with VAT in them
        colaId = product("COLA", "Cola 300 ml", 4400);
        vodkaId = product("VOD", "Premium Vodka Original 350 ml", 38000);
        ginId = product("GIN", "Special Dry London Gin 750 ml", 39500);
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        ok(201, "POST", "/pos/override/pin", Map.of("pin", PIN));
        customerId = ok(201, "POST", "/partners", Map.of("name", "Shop customer " + suffix, "isCustomer", true))
                .get("id").asString();
        walletId = jdbc.sql("SELECT \"accountId\" FROM \"PosPaymentMethod\" WHERE \"organizationId\" = ? AND"
                + " kind::text = 'mobile_money' AND \"isActive\" = true AND \"deletedAt\" IS NULL AND \"accountId\" IS NOT"
                + " NULL ORDER BY \"sortOrder\", id LIMIT 1").param(demoOrg).query(String.class).optional().orElse(null);
        walletLabel = walletId == null ? null : jdbc.sql("SELECT label FROM \"PosPaymentMethod\" WHERE \"organizationId\""
                + " = ? AND \"accountId\" = ? AND \"deletedAt\" IS NULL ORDER BY \"isActive\" DESC, \"sortOrder\", id LIMIT 1")
                .params(demoOrg, walletId).query(String.class).single();
        till1 = openAdminShift("SHD1-" + suffix, registers);
    }

    String product(String code, String name, int price) {
        return ok(201, "POST", "/products", Map.of("code", code + "-" + suffix, "name", name, "productType", "service",
                "salesPrice", price, "taxId", vatId)).get("id").asString();
    }

    @AfterAll
    void restore() {
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", previousMode, "retail", Map.of("noReceiptReturns",
                "store_credit")));
        allowUnlimited(false);
        releaseHeldOrders();
        forceCloseSessions(registers);
    }

    Map<String, Object> line(String product, String name, int qty, int price) {
        return new LinkedHashMap<>(Map.of("productId", product, "description", name, "quantity", qty, "unitPrice", price,
                "taxId", vatId, "taxInclusive", true));
    }

    String receipt(String invoiceId) {
        return new String(downloadBytes("/pos/receipts/" + invoiceId + "/text").body(), StandardCharsets.UTF_8);
    }

    static String oneLine(String text) {
        return text.replaceAll("\\s+", " ");
    }

    @Test
    @Order(1)
    @DisplayName("the receipt of a discounted sale paid in two ways: full names, rows that lead to the total, each payment")
    void discountedReceipt() {
        Map<String, Object> gin = line(ginId, "Special Dry London Gin 750 ml", 1, 39500);
        gin.put("discountPercent", 5);
        gin.put("discountReason", "Damaged label");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cashSessionId", till1);
        body.put("lines", List.of(line(colaId, "Cola 300 ml", 2, 4400),
                line(vodkaId, "Premium Vodka Original 350 ml", 1, 38000), gin));
        body.put("transactionDiscountPercent", 15);
        body.put("discountReason", "Loyal customer");
        body.put("overrideById", adminId);
        body.put("overridePin", PIN);
        body.put("expectedTotal", 71676);
        body.put("tenders", walletId == null
                ? List.of(Map.of("method", "cash", "amount", 71676))
                : List.of(Map.of("method", "cash", "amount", 40000),
                        Map.of("method", "mobile_money", "amount", 31676, "accountId", walletId, "reference", "T-" + suffix)));
        String invoiceId = money(200, "POST", "/pos/checkout", body).get("invoiceId").asString();

        String text = receipt(invoiceId);
        assertThat(oneLine(text)).contains("Premium Vodka").contains("350 ml").contains("750 ml")
                .contains("Subtotal (incl. tax): UGX 86,300").contains("Discount: -UGX 14,624")
                .contains("Why: Loyal customer").contains("TOTAL: UGX 71,676").contains("Paid: UGX 71,676");
        assertThat(text.lines().filter(l -> l.contains("Before tax:"))).hasSize(1);
        assertThat(text.lines().filter(l -> l.contains("Rounding"))).as("no line of items called Rounding").isEmpty();
        assertThat(text.lines()).as("no row wider than the paper").allSatisfy(l -> assertThat(l).hasSizeLessThanOrEqualTo(48));
        if (walletId != null) {
            assertThat(oneLine(text)).contains("Cash: UGX 40,000").contains(oneLine(walletLabel) + ": UGX 31,676");
        }
        JsonNode detail = ok(200, "GET", "/pos/receipts/" + invoiceId, null);
        assertThat(detail.get("lines").size()).isEqualTo(3);
        assertThat(new BigDecimal(detail.get("rounding").asString()).abs()).isLessThan(BigDecimal.ONE);
        assertThat(new String(downloadBytes("/pos/receipts/" + invoiceId + "/pdf").body(), 0, 4, StandardCharsets.US_ASCII))
                .isEqualTo("%PDF");
    }

    @Test
    @Order(2)
    @DisplayName("a receipt without a discount keeps the block it had: subtotal, tax, total")
    void plainReceipt() {
        JsonNode sale = money(200, "POST", "/pos/checkout", Map.of("cashSessionId", till1, "lines",
                List.of(line(colaId, "Cola 300 ml", 1, 4400)), "amountTendered", 5000, "tenders",
                List.of(Map.of("method", "cash", "amount", 4400))));
        String invoiceId = sale.get("invoiceId").asString();
        String text = receipt(invoiceId);
        assertThat(oneLine(text)).contains("Subtotal: UGX").contains("TOTAL: UGX 4,400").contains("Cash tendered: UGX 5,000")
                .contains("Change: UGX 600").doesNotContain("Before tax").doesNotContain("Discount");
        assertThat(ok(200, "GET", "/pos/receipts/" + invoiceId, null).has("payments")).isFalse();

        // The number is a barcode on the receipt of the till: a return begins with one scan of it
        String number = sale.get("invoiceNumber").asString();
        assertThat(sale.get("receiptHtml").asString()).contains("aria-label=\"" + number + "\"");
        assertThat(ok(200, "GET", "/returns/invoices?search=" + number, null).toString()).contains(invoiceId);

        // The till is given the same head and foot, for the receipts it prints itself while there is no server
        JsonNode head = ok(200, "GET", "/pos/settings", null).get("receipt");
        assertThat(text).contains(head.get("businessName").asString().toUpperCase());
        assertThat(text).contains(head.get("footer").asString());
        head.get("contact").forEach(c -> assertThat(text).contains(c.asString().replace("Tel: ", "Telephone: ")));
    }

    @Test
    @Order(2)
    @DisplayName("a receipt paid partly by mobile money says how much of it was cash: that, less the change, is the cash paid")
    void splitReceipt() {
        String wallet = ok(201, "POST", "/accounts", Map.of("code", "SHD-MOMO-" + suffix, "name", "Wallet " + suffix,
                "categoryId", jdbc.sql("SELECT id FROM \"AccountCategory\" WHERE key = 'mobile_money'")
                        .query(String.class).single())).get("id").asString();
        String invoiceId = money(200, "POST", "/pos/checkout", Map.of("cashSessionId", till1, "lines",
                List.of(line(colaId, "Cola 300 ml", 1, 4400)), "amountTendered", 7000, "tenders",
                List.of(Map.of("method", "mobile_money", "amount", 2000, "accountId", wallet, "reference", "S-" + suffix),
                        Map.of("method", "cash", "amount", 2400)))).get("invoiceId").asString();
        assertThat(oneLine(receipt(invoiceId))).contains("Paid: UGX 4,400").contains("Cash: UGX 2,400")
                .doesNotContain("Balance due").contains("Cash tendered: UGX 5,000").contains("Change: UGX 2,600").doesNotContain("7,000");
        JsonNode detail = ok(200, "GET", "/pos/receipts/" + invoiceId, null);
        assertThat(figure(detail, "amountTendered")).isEqualByComparingTo("7000");
        assertThat(figure(detail, "cashTendered")).isEqualByComparingTo("5000");
    }

    BigDecimal figure(JsonNode node, String name) {
        return new BigDecimal(node.path(name).asString("0"));
    }

    @Test
    @Order(3)
    @DisplayName("goods taken back without a receipt lower the net sales of the day and of the shift")
    void noReceiptReturnInReports() {
        String days = "fromDate=" + demoSalesFrom() + "&toDate=" + demoToday();
        String summary = "/pos/reports/sales-summary?groupBy=day&" + days;
        JsonNode before = ok(200, "GET", summary, null).get("totals");
        JsonNode shiftBefore = ok(200, "GET", "/pos/reports/x-report?cashSessionId=" + till1, null).get("totals");
        assertThat(shiftBefore.has("noReceiptReturns")).isFalse();
        BigDecimal back = money(200, "POST", "/pos/returns/no-receipt", Map.of("cashSessionId", till1, "reason",
                "No receipt", "lines", List.of(Map.of("productId", colaId, "quantity", 1, "unitPrice", 4400)), "refundTo",
                "store_credit", "partnerId", customerId, "stockDisposition", "no_return", "overrideById", adminId,
                "overridePin", PIN)).get("amount").decimalValue();
        assertThat(back).isEqualByComparingTo("4400");

        JsonNode after = ok(200, "GET", summary, null).get("totals");
        assertThat(figure(after, "refunds").subtract(figure(before, "refunds"))).isEqualByComparingTo(back);
        assertThat(figure(before, "netSales").subtract(figure(after, "netSales"))).isEqualByComparingTo(back);
        assertThat(figure(after, "grossSales")).isEqualByComparingTo(figure(before, "grossSales"));
        BigDecimal revenue = figure(before, "revenue").subtract(figure(after, "revenue"));
        BigDecimal tax = figure(before, "taxes").subtract(figure(after, "taxes"));
        assertThat(revenue.add(tax)).as("revenue and tax taken back").isEqualByComparingTo(back);

        JsonNode shift = ok(200, "GET", "/pos/reports/x-report?cashSessionId=" + till1, null).get("totals");
        assertThat(figure(shift, "noReceiptReturns")).isEqualByComparingTo(back);
        assertThat(figure(shift, "refundedTotal").subtract(figure(shiftBefore, "refundedTotal"))).isEqualByComparingTo(back);
        assertThat(figure(shiftBefore, "netSalesAfterRefunds").subtract(figure(shift, "netSalesAfterRefunds")))
                .isEqualByComparingTo(back);
        assertThat(figure(shift, "expectedCash")).as("store credit leaves the drawer alone")
                .isEqualByComparingTo(figure(shiftBefore, "expectedCash"));

        // a filtered summary is about the sales that match; a return without a receipt has none
        JsonNode cashOnly = ok(200, "GET", summary + "&paymentMethod=cash", null).get("totals");
        assertThat(figure(cashOnly, "refunds")).isLessThanOrEqualTo(figure(before, "refunds"));

        // The rounding of the discounted sale is no product
        JsonNode groups = ok(200, "GET", "/pos/reports/items-by-group?" + days, null);
        assertThat(groups.toString()).contains("\"Rounding\"");
        for (String report : List.of("sold-items", "waiter-report")) {
            JsonNode sold = ok(200, "GET", "/pos/reports/" + report + "?" + days, null);
            List<BigDecimal> units = new ArrayList<>();
            sold.forEach(row -> {
                if ("Rounding".equals(row.get("item").asString())) {
                    units.add(figure(row, "quantity"));
                }
            });
            assertThat(units).as("rounding lines of " + report).isNotEmpty()
                    .allSatisfy(q -> assertThat(q).isEqualByComparingTo("0"));
        }
    }

    String park(String session) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("orderType", "takeaway", "guestCount", 1, "lines",
                List.of(line(colaId, "Cola 300 ml", 1, 4400))));
        if (session != null) {
            body.put("cashSessionId", session);
        }
        return ok(201, "POST", "/pos/orders", body).get("id").asString();
    }

    int held(String session) {
        return ok(200, "GET", "/cash-sessions/" + session + "/reconciliation", null).get("openOrderCount").asInt();
    }

    void drop(String orderId) {
        jdbc.sql("UPDATE \"Order\" SET status = 'cancelled', \"cancelledAt\" = now() WHERE id = ?").param(orderId).update();
    }

    @Test
    @Order(4)
    @DisplayName("a shop's till answers for its own parked sales and for those nobody answers for, not for another till's;"
            + " a café floor is shared as before")
    void parkedSalesPerTill() {
        releaseHeldOrders();
        till2 = openAdminShift("SHD2-" + suffix, registers);
        String others = park(till2);
        assertThat(held(till1)).as("parked at the other till").isZero();
        assertThat(held(till2)).isEqualTo(1);
        // the list of parked sales is the shop's: it says at which till each one waits, for it is paid there
        JsonNode row = ok(200, "GET", "/pos/orders/open", null).get("rows").valueStream()
                .filter(r -> others.equals(r.get("id").asString())).findFirst().orElseThrow();
        assertThat(row.get("cashSessionId").asString()).isEqualTo(till2);
        assertThat(row.get("registerName").asString()).isNotBlank();
        assertThat(keyed("POST", "/pos/orders/" + others + "/settle", Map.of("cashSessionId", till1, "tenders",
                List.of(Map.of("method", "cash", "amount", 4400)))).body().get("message").asString())
                .isEqualTo("This order belongs to a different register session");

        String own = park(till1);
        assertThat(held(till1)).isEqualTo(1);
        drop(own);

        String nobodys = park(null);
        assertThat(held(till1)).as("a parked sale without a shift").isEqualTo(1);
        drop(nobodys);

        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "cafe"));
        try {
            assertThat(held(till1)).as("café: one floor for every till").isEqualTo(1);
        } finally {
            ok(200, "PATCH", "/pos/settings", Map.of("posMode", "retail"));
        }

        // Till 1 goes home; its count is what the drawer should hold
        BigDecimal expected = figure(ok(200, "GET", "/pos/reports/x-report?cashSessionId=" + till1, null).get("totals"),
                "expectedCash");
        JsonNode closed = money(200, "POST", "/cash-sessions/close", withUncountedTenders(Map.of("sessionId", till1,
                "closingCounted", expected)));
        assertThat(closed.get("status").asString()).isEqualTo("closed");

        // The other till's parked sale is still its own to finish; once that till is closed it would be nobody's
        assertThat(held(till2)).isEqualTo(1);
        Res blocked = keyed("POST", "/cash-sessions/close", withUncountedTenders(Map.of("sessionId", till2,
                "closingCounted", 0)));
        assertThat(blocked.status()).isEqualTo(400);
        assertThat(blocked.body().get("code").asString()).isEqualTo("OPEN_ORDERS");
        drop(others);
        money(200, "POST", "/cash-sessions/close", withUncountedTenders(Map.of("sessionId", till2, "closingCounted", 0)));
    }

    @Test
    @Order(5)
    @DisplayName("cash taken out of the drawer: a manager gives their PIN at the till, no e-mail; the PIN alone is not enough")
    void cashOutByPin() {
        String till = openAdminShift("SHD3-" + suffix, registers);
        String pin = "73" + (100000 + new java.util.Random().nextInt(899999));
        String managerId = tillManager(pin, "pos:read", "pos:override", "cash_session:cash_out");
        String expense = ok(200, "GET", "/cash-sessions/" + till + "/drop-targets", null).get("expenses").get(0).get("id")
                .asString();
        money(200, "POST", "/pos/checkout", Map.of("cashSessionId", till, "lines",
                List.of(line(colaId, "Cola 300 ml", 1, 4400)), "tenders", List.of(Map.of("method", "cash", "amount", 4400))));
        Map<String, Object> out = new LinkedHashMap<>(Map.of("sessionId", till, "movementType", "pay_out", "amount", 1000,
                "reason", "Transport", "counterpartAccountId", expense));
        assertThat(keyed("POST", "/cash-sessions/movement", out).status()).as("no approval").isEqualTo(400);

        JsonNode approver = ok(201, "POST", "/pos/override/verify", Map.of("pin", pin, "overrideKind", "cash_out"));
        assertThat(approver.get("managerId").asString()).isEqualTo(managerId);
        out.put("approvedById", managerId);
        out.put("managerPin", "0000");
        assertThat(keyed("POST", "/cash-sessions/movement", out).status()).as("a wrong PIN").isEqualTo(401);
        out.put("managerPin", pin);
        assertThat(figure(money(200, "POST", "/cash-sessions/movement", out), "amount")).isEqualByComparingTo("1000");
        assertThat(figure(ok(200, "GET", "/pos/reports/x-report?cashSessionId=" + till, null).get("totals"),
                "expectedCash")).isEqualByComparingTo("3400");

        // A person whose PIN may approve a sale but not a cash-out does not pass for one who may
        String other = "74" + (100000 + new java.util.Random().nextInt(899999));
        tillManager(other, "pos:read", "pos:override", "pos:discount");
        assertThat(as("POST", "/pos/override/verify", Map.of("pin", other, "overrideKind", "cash_out")).status())
                .isEqualTo(401);
        assertThat(as("POST", "/pos/override/verify", Map.of("pin", pin, "overrideKind", "no_sale")).status())
                .as("the drawer without a sale").isEqualTo(201);
    }

    @Test
    @Order(7)
    @DisplayName("the till knows who can take payments and who can approve a handover")
    void staffForTheHandover() {
        String cashier = tillManager("65" + (100000 + new java.util.Random().nextInt(899999)), "pos:read", "pos:checkout");
        String manager = tillManager("66" + (100000 + new java.util.Random().nextInt(899999)), "pos:read",
                "cash_session:approve_variance");
        Map<String, JsonNode> staff = new LinkedHashMap<>();
        ok(200, "GET", "/pos/auth/staff", null).forEach(s -> staff.put(s.get("id").asString(), s));
        assertThat(staff.get(cashier).get("canSell").asBoolean()).isTrue();
        assertThat(staff.get(cashier).get("canApproveShift").asBoolean()).isFalse();
        assertThat(staff.get(manager).get("canSell").asBoolean()).isFalse();
        assertThat(staff.get(manager).get("canApproveShift").asBoolean()).isTrue();
    }

    String tillManager(String pin, String... permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, "Till manager " + role, permissions).update();
        String id = createUser(demoOrg, "till-manager-" + role + "@demo.test", "Some@12345", role);
        jdbc.sql("UPDATE \"User\" SET \"pinHash\" = ? WHERE id = ?").params(passwords.hash(pin), id).update();
        return id;
    }

    /** Save the order's lines again as the till does; {@code customer} null = no customer on the sale. */
    JsonNode save(JsonNode order, String customer, Map<String, Object> line) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("lines", List.of(line), "expectedVersion",
                order.get("version").asInt()));
        body.put("partnerId", customer);
        return ok(200, "PUT", "/pos/orders/" + order.get("id").asString() + "/items", body);
    }

    @Test
    @Order(8)
    @DisplayName("a saved sale follows its customer and its prices: chosen after the goods, taken off again, a changed"
            + " price that comes back with the sale, a price that moved while it was parked")
    void savedSaleFollowsCustomerAndPrices() {
        String till = openAdminShift("SHD4-" + suffix, registers);
        String juiceId = product("JUI", "Juice 1 L", 4400);
        ok(201, "POST", "/price-lists", Map.of("code", "SHOP-" + suffix, "name", "Trade " + suffix, "partnerIds",
                List.of(customerId), "items", List.of(Map.of("productId", juiceId, "unitPrice", 4000))));
        Map<String, Object> juice = line(juiceId, "Juice 1 L", 1, 4400);
        JsonNode order = ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "cashSessionId", till,
                "guestCount", 1, "lines", List.of(juice)));
        String id = order.get("id").asString();
        assertThat(figure(order, "totalAmount")).isEqualByComparingTo("4400");

        // the customer is chosen when the goods are already on the sale: their price, in the same save
        order = save(order, customerId, juice);
        assertThat(figure(order, "totalAmount")).as("the customer's price").isEqualByComparingTo("4000");
        assertThat(order.get("partnerId").asString()).isEqualTo(customerId);

        // and taken off again: nobody's sale at the shelf price
        order = save(order, null, juice);
        assertThat(figure(order, "totalAmount")).as("the shelf price").isEqualByComparingTo("4400");
        assertThat(ok(200, "GET", "/pos/orders/" + id + "/resume", null).get("customer").get("code").asString())
                .isEqualTo("WALKIN");

        // a price the cashier changed is still a changed price when the sale is called back
        Map<String, Object> changed = new LinkedHashMap<>(juice);
        changed.put("overridePrice", 4200);
        changed.put("priceOverrideReason", "Price match");
        order = save(order, null, changed);
        JsonNode recalled = ok(200, "GET", "/pos/orders/" + id + "/resume", null).get("lines").get(0);
        assertThat(figure(recalled, "overridePrice")).isEqualByComparingTo("4200");
        assertThat(recalled.get("priceOverrideReason").asString()).isEqualTo("Price match");
        order = save(order, null, juice);
        assertThat(ok(200, "GET", "/pos/orders/" + id + "/resume", null).get("lines").get(0).has("overridePrice")).isFalse();

        // a tax-exempt customer's changed price has the tax in it: it comes off once, not at every save
        String exempt = ok(201, "POST", "/partners", Map.of("name", "Embassy " + suffix, "isCustomer", true, "taxExempt",
                true)).get("id").asString();
        changed.put("overridePrice", 5900);
        order = save(order, exempt, changed);
        assertThat(figure(order, "totalAmount")).as("5,900 less its 18 %").isEqualByComparingTo("5000");
        recalled = ok(200, "GET", "/pos/orders/" + id + "/resume", null).get("lines").get(0);
        assertThat(figure(recalled, "overridePrice")).isEqualByComparingTo("5900");
        changed.put("overridePrice", figure(recalled, "overridePrice"));
        order = save(order, exempt, changed);
        assertThat(figure(order, "totalAmount")).as("saved again").isEqualByComparingTo("5000");
        order = save(order, null, juice);

        // the shelf price moves while the sale is parked: said as a price change, right after the next save
        ok(200, "PATCH", "/products/" + juiceId, Map.of("salesPrice", 4600));
        Map<String, Object> payment = Map.of("cashSessionId", till, "expectedTotal", 4600, "tenders",
                List.of(Map.of("method", "cash", "amount", 4600)));
        Res moved = keyed("POST", "/pos/orders/" + id + "/settle", payment);
        assertThat(moved.status()).as(moved.raw().body()).isEqualTo(400);
        assertThat(moved.raw().body()).contains("The price has changed. Review the refreshed quote before taking payment.");
        order = save(order, null, juice);
        assertThat(figure(order, "totalAmount")).isEqualByComparingTo("4600");
        assertThat(figure(money(200, "POST", "/pos/orders/" + id + "/settle", payment), "total"))
                .isEqualByComparingTo("4600");
    }

    @Test
    @Order(3)
    @DisplayName("a shift's report names what was sold on credit and what came in for older sales: with both, its payment"
            + " modes add up to its sales")
    void creditInTheShiftReport() {
        allowUnlimited(true);
        List<String> own = new java.util.ArrayList<>();
        try {
            String before = openAdminShift("SHDA-" + suffix, own);
            String older = onAccount(before);
            String shift = openAdminShift("SHDB-" + suffix, own);
            onAccount(shift);
            money(200, "POST", "/pos/checkout", Map.of("cashSessionId", shift, "lines",
                    List.of(line(colaId, "Cola 300 ml", 1, 4400)), "tenders", List.of(Map.of("method", "cash", "amount", 4400))));
            money(200, "POST", "/pos/invoices/" + older + "/payments", Map.of("cashSessionId", shift, "allowPartial", true,
                    "tenders", List.of(Map.of("method", "cash", "amount", 3000))));

            JsonNode report = ok(200, "GET", "/pos/reports/x-report?cashSessionId=" + shift, null);
            JsonNode totals = report.get("totals");
            assertThat(figure(totals, "netSalesAfterRefunds")).isEqualByComparingTo("8800");
            assertThat(figure(totals, "unpaidTotal")).isEqualByComparingTo("4400");
            assertThat(figure(totals, "olderDebtsPaid")).isEqualByComparingTo("3000");
            BigDecimal modes = report.get("byMethod").valueStream().map(m -> figure(m, "total"))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            assertThat(modes.add(figure(totals, "unpaidTotal")).subtract(figure(totals, "olderDebtsPaid")))
                    .isEqualByComparingTo("8800");
            // the older shift still says what its own sales are owed; a shift paid in full names neither
            assertThat(figure(ok(200, "GET", "/pos/reports/x-report?cashSessionId=" + before, null).get("totals"),
                    "unpaidTotal")).isEqualByComparingTo("1400");
            // the customer's paper says what is still owed, not only that nothing or a part was paid
            assertThat(oneLine(receipt(older))).contains("Paid: UGX 3,000").contains("Balance due: UGX 1,400");
        } finally {
            forceCloseSessions(own);
        }
    }

    String onAccount(String shift) {
        return money(200, "POST", "/pos/checkout", Map.of("cashSessionId", shift, "partnerId", customerId, "settleMode",
                "credit", "lines", List.of(line(colaId, "Cola 300 ml", 1, 4400)))).get("invoiceId").asString();
    }

    void allowUnlimited(boolean on) {
        jdbc.sql("UPDATE \"Organization\" SET settings = jsonb_set(coalesce(settings, '{}'::jsonb), '{credit}',"
                + " coalesce(settings->'credit', '{}'::jsonb) || jsonb_build_object('allowUnlimited', ?), true) WHERE id = ?")
                .params(on, demoOrg).update();
    }

    @Test
    @Order(6)
    @DisplayName("the till is told whether a customer without a limit may buy on account")
    void creditWithoutLimit() {
        allowUnlimited(false);
        JsonNode standing = ok(200, "GET", "/pos/customers/" + customerId + "/credit", null);
        assertThat(standing.get("creditLimit").decimalValue()).isEqualByComparingTo("0");
        assertThat(standing.get("allowUnlimited").asBoolean()).isFalse();
        allowUnlimited(true);
        assertThat(ok(200, "GET", "/pos/customers/" + customerId + "/credit", null).get("allowUnlimited").asBoolean())
                .isTrue();
    }
}
