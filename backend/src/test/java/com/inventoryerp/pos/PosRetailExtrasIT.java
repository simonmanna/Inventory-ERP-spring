package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.sales.application.SaleFiscalService;
import java.math.BigDecimal;
import java.time.LocalDate;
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
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * R-series (docs/spec/pos-retail.md): gift cards, no-receipt returns, POS fiscal retry / resolve, and promotions
 * (percent and buy-X-get-Y) at the retail till, walk-in customers included.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PosRetailExtrasIT extends ApiTestSupport {

    static final String PIN = "4321";

    @Autowired
    SaleFiscalService fiscal;

    String suffix;
    String productId;
    String registerId;
    String sessionId;
    String adminId;
    String customerId;
    String previousMode;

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
        // Several suites add warehouses to DEMO; without a pinned one the till has no stock location (serial and
        // restock checks then answer differently). Same convention as the sync and manufacturing suites.
        pinPosWarehouse();
        suffix = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        previousMode = ok(200, "GET", "/pos/settings", null).path("posMode").asString("cafe");
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "retail"));
        productId = ok(201, "POST", "/products", Map.of("code", "RXT-" + suffix, "name", "Extras item " + suffix,
                "productType", "service", "salesPrice", 10000)).get("id").asString();
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "RXT-" + suffix, "name", "Extras till"))
                .get("id").asString();
        sessionId = money(200, "POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0))
                .get("id").asString();
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        ok(201, "POST", "/pos/override/pin", Map.of("pin", PIN));
        ok(200, "PUT", "/settings/pos.storeCreditIssueLimit", Map.of("value", 1000000));
        customerId = ok(201, "POST", "/partners", Map.of("name", "Extras customer " + suffix, "isCustomer", true))
                .get("id").asString();
    }

    @AfterAll
    void restore() {
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", previousMode, "retail", Map.of("noReceiptReturns",
                "store_credit")));
        jdbc.sql("UPDATE \"SalesSettings\" SET \"fiscalProvider\" = 'none' WHERE \"organizationId\" = ?")
                .param(demoOrg).update();
        forceCloseSessions(List.of(registerId));
    }

    Map<String, Object> line(String product, int qty, int price) {
        return new LinkedHashMap<>(Map.of("productId", product, "description", "Item", "quantity", qty, "unitPrice",
                price));
    }

    Map<String, Object> sale(List<Map<String, Object>> lines, List<Map<String, Object>> tenders) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cashSessionId", sessionId);
        body.put("lines", lines);
        body.put("tenders", tenders);
        return body;
    }

    void assertBalanced(String journalEntryId) {
        Map<String, Object> sums = jdbc.sql("SELECT coalesce(sum(debit), 0) AS d, coalesce(sum(credit), 0) AS c"
                + " FROM \"JournalLine\" WHERE \"journalEntryId\" = ?").param(journalEntryId).query().singleRow();
        assertThat((BigDecimal) sums.get("d")).isEqualByComparingTo((BigDecimal) sums.get("c"));
        assertThat(((BigDecimal) sums.get("d")).signum()).isPositive();
    }

    BigDecimal giftCardLiability() {
        return jdbc.sql("SELECT coalesce(sum(l.credit - l.debit), 0) FROM \"JournalLine\" l JOIN \"Account\" a ON a.id ="
                + " l.\"accountId\" WHERE a.\"organizationId\" = ? AND a.code = '2195'").param(demoOrg)
                .query(BigDecimal.class).single();
    }

    @Test
    @Order(1)
    @DisplayName("a gift card sold for cash is a liability and a drawer pay-in; it pays a sale and a refund puts the"
            + " money back on the card")
    void giftCards() {
        BigDecimal before = giftCardLiability();
        String code = "GC-" + suffix;
        JsonNode card = money(200, "POST", "/pos/gift-cards", Map.of("code", code, "amount", 25000, "cashSessionId",
                sessionId, "method", "cash"));
        assertThat(card.get("balance").decimalValue()).isEqualByComparingTo("25000");
        assertThat(giftCardLiability().subtract(before)).isEqualByComparingTo("25000");
        assertThat(jdbc.sql("SELECT count(*) FROM \"CashMovement\" WHERE \"cashSessionId\" = ? AND \"movementType\" ="
                + " 'pay_in' AND amount = 25000").param(sessionId).query(Long.class).single()).isEqualTo(1);
        Res duplicate = keyed("POST", "/pos/gift-cards", Map.of("code", code.toLowerCase(), "amount", 1000,
                "cashSessionId", sessionId, "method", "cash"));
        assertThat(duplicate.status()).as(duplicate.raw().body()).isEqualTo(409);
        JsonNode generated = money(200, "POST", "/pos/gift-cards", Map.of("amount", 5000, "cashSessionId", sessionId,
                "method", "cash"));
        assertThat(generated.get("code").asString()).matches("GC-[A-Z0-9]{4}-[A-Z0-9]{4}-[A-Z0-9]{4}");
        assertThat(ok(200, "GET", "/pos/gift-cards/" + code.toLowerCase(), null).get("balance").decimalValue())
                .isEqualByComparingTo("25000");
        assertThat(call("GET", "/pos/gift-cards/NOPE-" + suffix, null, Map.of("Authorization", "Bearer " + adminToken))
                .status()).isEqualTo(404);

        Res tooMuch = keyed("POST", "/pos/checkout", sale(List.of(line(productId, 3, 10000)), List.of(Map.of("method",
                "gift_card", "amount", 30000, "reference", code))));
        assertThat(tooMuch.status()).as(tooMuch.raw().body()).isEqualTo(400);
        assertThat(tooMuch.raw().body()).contains("Gift card " + code + " has only 25000 left");
        Res noCode = keyed("POST", "/pos/checkout", sale(List.of(line(productId, 1, 10000)), List.of(Map.of("method",
                "gift_card", "amount", 10000))));
        assertThat(noCode.status()).isEqualTo(400);
        assertThat(noCode.raw().body()).contains("Enter the gift card code");

        // 20,000 bill: 15,000 from the card, 5,000 in cash
        JsonNode paid = money(200, "POST", "/pos/checkout", sale(List.of(line(productId, 2, 10000)), List.of(
                Map.of("method", "gift_card", "amount", 15000, "reference", code),
                Map.of("method", "cash", "amount", 5000))));
        String invoiceId = paid.get("invoiceId").asString();
        assertThat(ok(200, "GET", "/pos/gift-cards/" + code, null).get("balance").decimalValue())
                .isEqualByComparingTo("10000");
        assertThat(giftCardLiability().subtract(before)).isEqualByComparingTo("15000");

        money(200, "POST", "/pos/invoices/" + invoiceId + "/refund", Map.of("reason", "Returned", "overrideById",
                adminId, "overridePin", PIN, "stockDisposition", "no_return", "cashSessionId", sessionId));
        assertThat(ok(200, "GET", "/pos/gift-cards/" + code, null).get("balance").decimalValue())
                .isEqualByComparingTo("25000");
        assertThat(giftCardLiability().subtract(before)).isEqualByComparingTo("30000");
        assertThat(jdbc.sql("SELECT string_agg(l.kind, ',' ORDER BY l.\"createdAt\") FROM \"PosGiftCardLedger\" l JOIN"
                + " \"PosGiftCard\" c ON c.id = l.\"giftCardId\" WHERE c.code = ?").param(code).query(String.class)
                .single()).isEqualTo("issue,redeem,refund");
    }

    @Test
    @Order(2)
    @DisplayName("no-receipt returns: off refuses, store-credit-only refuses cash, the refund is priced at the lower of"
            + " catalog and given price, reverses revenue and pays from the drawer or to store credit")
    void noReceiptReturns() {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("cashSessionId", sessionId, "reason", "No receipt",
                "lines", List.of(Map.of("productId", productId, "quantity", 1, "unitPrice", 12000)), "refundTo",
                "cash", "stockDisposition", "no_return", "overrideById", adminId, "overridePin", PIN));
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("noReceiptReturns", "off")));
        assertThat(keyed("POST", "/pos/returns/no-receipt", body).status()).isEqualTo(403);
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("noReceiptReturns", "store_credit")));
        Res cashRefused = keyed("POST", "/pos/returns/no-receipt", body);
        assertThat(cashRefused.status()).isEqualTo(400);
        assertThat(cashRefused.raw().body()).contains("No-receipt returns are refunded to store credit only");
        Map<String, Object> walkin = new LinkedHashMap<>(body);
        walkin.put("refundTo", "store_credit");
        assertThat(keyed("POST", "/pos/returns/no-receipt", walkin).raw().body())
                .contains("A refund to store credit needs a named customer");
        Map<String, Object> badPin = new LinkedHashMap<>(walkin);
        badPin.put("partnerId", customerId);
        badPin.put("overridePin", "0000");
        assertThat(keyed("POST", "/pos/returns/no-receipt", badPin).status()).isIn(401, 403);

        Map<String, Object> credit = new LinkedHashMap<>(walkin);
        credit.put("partnerId", customerId);
        JsonNode toCredit = money(200, "POST", "/pos/returns/no-receipt", credit);
        assertThat(toCredit.get("amount").decimalValue()).as("catalog 10,000 beats the 12,000 given")
                .isEqualByComparingTo("10000");
        assertThat(toCredit.get("number").asString()).startsWith("NRR-");
        assertThat(jdbc.sql("SELECT balance FROM \"StoreCredit\" WHERE \"partnerId\" = ?").param(customerId)
                .query(BigDecimal.class).single()).isEqualByComparingTo("10000");
        assertBalanced(jdbc.sql("SELECT \"journalEntryId\" FROM \"PosNoReceiptReturn\" WHERE id = ?")
                .param(toCredit.get("id").asString()).query(String.class).single());

        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("noReceiptReturns", "any")));
        // the drawer holds the earlier cash; a lower given price wins
        Map<String, Object> cash = new LinkedHashMap<>(body);
        cash.put("lines", List.of(Map.of("productId", productId, "quantity", 1, "unitPrice", 4000)));
        JsonNode paidOut = money(200, "POST", "/pos/returns/no-receipt", cash);
        assertThat(paidOut.get("amount").decimalValue()).isEqualByComparingTo("4000");
        String movement = jdbc.sql("SELECT \"cashMovementId\" FROM \"PosNoReceiptReturn\" WHERE id = ?")
                .param(paidOut.get("id").asString()).query(String.class).single();
        assertThat(jdbc.sql("SELECT \"movementType\"::text FROM \"CashMovement\" WHERE id = ?").param(movement)
                .query(String.class).single()).isEqualTo("pay_out");
        BigDecimal clearing = jdbc.sql("SELECT coalesce(sum(l.credit - l.debit), 0) FROM \"JournalLine\" l JOIN"
                + " \"Account\" a ON a.id = l.\"accountId\" WHERE a.\"organizationId\" = ? AND a.code = '2196'")
                .param(demoOrg).query(BigDecimal.class).single();
        assertThat(clearing).as("the clearing account empties").isEqualByComparingTo("0");
        Res tooMuch = keyed("POST", "/pos/returns/no-receipt", Map.of("cashSessionId", sessionId, "reason", "x",
                "lines", List.of(Map.of("productId", productId, "quantity", 1000)), "refundTo", "cash",
                "stockDisposition", "no_return", "overrideById", adminId, "overridePin", PIN));
        assertThat(tooMuch.status()).isEqualTo(400);
        assertThat(tooMuch.raw().body()).contains("The drawer does not contain enough cash");
    }

    @Test
    @Order(3)
    @DisplayName("a restocked no-receipt return brings the goods back at the till's location")
    void noReceiptRestock() {
        String stocked = ok(201, "POST", "/products", Map.of("code", "RXS-" + suffix, "name", "Stocked " + suffix,
                "productType", "stockable", "trackInventory", true, "salesPrice", 3000, "costPrice", 1000))
                .get("id").asString();
        BigDecimal before = cogsVariance();
        JsonNode ret = money(200, "POST", "/pos/returns/no-receipt", Map.of("cashSessionId", sessionId, "reason",
                "Found on shelf", "lines", List.of(Map.of("productId", stocked, "quantity", 2)), "refundTo",
                "store_credit", "partnerId", customerId, "stockDisposition", "restock", "overrideById", adminId,
                "overridePin", PIN));
        assertThat(jdbc.sql("SELECT coalesce(sum(\"quantityChange\"), 0) FROM \"InventoryLedger\" WHERE \"productId\" = ?"
                + " AND \"referenceId\" = ?").params(stocked, ret.get("id").asString()).query(BigDecimal.class).single())
                .isEqualByComparingTo("2");
        // The report "POS against the ledger": the goods are back in stock and out of the cost of sales, so both sides moved.
        BigDecimal after = cogsVariance();
        assertThat(jdbc.sql("SELECT coalesce(sum(\"totalValue\"), 0) FROM \"InventoryLedger\" WHERE \"referenceId\" = ?")
                .param(ret.get("id").asString()).query(BigDecimal.class).single()).as("the goods have a value").isPositive();
        assertThat(after).as("a return without a receipt is no cost difference").isEqualByComparingTo(before);
    }

    @Test
    @Order(8)
    @DisplayName("a tax without an account of its own posts to the mapped one, and the report against the ledger reads it there")
    void taxWithoutOwnAccount() {
        String tax = ok(201, "POST", "/taxes", Map.of("name", "Bare tax " + suffix, "code", "RXV-" + suffix, "rate", 18,
                "type", "vat", "isInclusive", true)).get("id").asString();
        assertThat(jdbc.sql("SELECT count(*) FROM \"Tax\" WHERE id = ? AND \"accountId\" IS NULL").param(tax)
                .query(Long.class).single()).as("the tax has no account").isEqualTo(1);
        String taxed = ok(201, "POST", "/products", Map.of("code", "RXV-" + suffix, "name", "Taxed " + suffix,
                "productType", "service", "salesPrice", 11800, "taxId", tax)).get("id").asString();
        JsonNode before = posGlReport();
        money(200, "POST", "/pos/checkout", sale(List.of(line(taxed, 1, 11800)), List.of(Map.of("method", "cash",
                "amount", 11800))));
        JsonNode after = posGlReport();
        assertThat(decimal(after, "pos", "tax").subtract(decimal(before, "pos", "tax"))).isEqualByComparingTo("1800");
        assertThat(decimal(after, "gl", "tax").subtract(decimal(before, "gl", "tax"))).isEqualByComparingTo("1800");
    }

    private JsonNode posGlReport() {
        return ok(200, "GET", "/reports/accounting/pos-gl-reconciliation", null);
    }

    private static BigDecimal decimal(JsonNode report, String side, String field) {
        return new BigDecimal(report.get(side).get(field).asString());
    }

    private BigDecimal cogsVariance() {
        return decimal(posGlReport(), "inventory", "cogsVariance");
    }

    @Test
    @Order(4)
    @DisplayName("POS fiscal: an operation in review is resolved by hand; a failed issue is retried under a new reference")
    void fiscalRetryAndResolve() {
        ok(200, "GET", "/sales/settings", null); // creates the organisation's SalesSettings row on a fresh database
        jdbc.sql("UPDATE \"SalesSettings\" SET \"fiscalProvider\" = 'mock' WHERE \"organizationId\" = ?")
                .param(demoOrg).update();
        String first = money(200, "POST", "/pos/checkout", sale(List.of(line(productId, 1, 10000)),
                List.of(Map.of("method", "cash", "amount", 10000)))).get("invoiceId").asString();
        JsonNode ops = ok(200, "GET", "/pos/invoices/" + first + "/fiscal", null);
        assertThat(ops.size()).isEqualTo(1);
        String fiscalId = ops.get(0).get("id").asString();
        jdbc.sql("UPDATE \"FiscalDocument\" SET status = 'review' WHERE id = ?").param(fiscalId).update();
        assertThat(ok(200, "GET", "/pos/fiscal/queue", null).get("data").toString()).contains(fiscalId);
        Res noNumber = keyed("POST", "/pos/invoices/" + first + "/fiscal/" + fiscalId + "/resolve",
                Map.of("resolution", "issued", "note", "seen on the portal"));
        assertThat(noNumber.status()).isEqualTo(400);
        JsonNode resolved = money(200, "POST", "/pos/invoices/" + first + "/fiscal/" + fiscalId + "/resolve",
                Map.of("resolution", "issued", "fiscalNumber", "FDN-HAND-" + suffix, "note", "seen on the portal"));
        assertThat(resolved.get("status").asString()).isEqualTo("succeeded");
        Map<String, Object> inv = jdbc.sql("SELECT \"fiscalStatus\", \"fiscalCode\" FROM \"Invoice\" WHERE id = ?")
                .param(first).query().singleRow();
        assertThat(inv.get("fiscalStatus")).isEqualTo("signed");
        assertThat(inv.get("fiscalCode")).isEqualTo("FDN-HAND-" + suffix);

        String second = money(200, "POST", "/pos/checkout", sale(List.of(line(productId, 1, 10000)),
                List.of(Map.of("method", "cash", "amount", 10000)))).get("invoiceId").asString();
        jdbc.sql("UPDATE \"FiscalDocument\" SET status = 'failed', \"lastError\" = 'enabler down' WHERE \"invoiceId\" = ?")
                .param(second).update();
        jdbc.sql("UPDATE \"Invoice\" SET \"fiscalStatus\" = 'failed' WHERE id = ?").param(second).update();
        assertThat(ok(200, "GET", "/pos/fiscal/queue?status=failed", null).get("data").toString()).contains(second);
        JsonNode retried = money(200, "POST", "/pos/invoices/" + second + "/fiscal/retry", null);
        assertThat(retried.size()).isEqualTo(2);
        assertThat(retried.get(1).get("status").asString()).isEqualTo("succeeded");
        assertThat(jdbc.sql("SELECT \"fiscalStatus\" FROM \"Invoice\" WHERE id = ?").param(second).query(String.class)
                .single()).isEqualTo("signed");
        assertThat(call("GET", "/pos/fiscal/queue?status=bogus", null, Map.of("Authorization", "Bearer " + adminToken))
                .status()).isEqualTo(400);
        TenantContext.run(TenantContext.TenantStore.organization(demoOrg), fiscal::processAll);
        jdbc.sql("UPDATE \"SalesSettings\" SET \"fiscalProvider\" = 'none' WHERE \"organizationId\" = ?")
                .param(demoOrg).update();
    }

    @Test
    @Order(5)
    @DisplayName("promotions price walk-in bills: 10 % off, and buy 2 get 1 free")
    void promotions() {
        String today = LocalDate.now().toString();
        String end = LocalDate.now().plusDays(7).toString();
        String pct = ok(201, "POST", "/products", Map.of("code", "RXP-" + suffix, "name", "Promo " + suffix,
                "productType", "service", "salesPrice", 10000)).get("id").asString();
        String bogo = ok(201, "POST", "/products", Map.of("code", "RXB-" + suffix, "name", "Bogo " + suffix,
                "productType", "service", "salesPrice", 1000)).get("id").asString();
        ok(201, "POST", "/sales/promotions", Map.of("name", "Ten off " + suffix, "kind", "percent", "value", 10,
                "startDate", today, "endDate", end, "productId", pct));
        Res bad = call("POST", "/sales/promotions", Map.of("name", "Bad " + suffix, "kind", "buy_x_get_y", "value", 0,
                "startDate", today, "endDate", end, "productId", bogo), Map.of("Authorization", "Bearer " + adminToken));
        assertThat(bad.status()).isEqualTo(400);
        ok(201, "POST", "/sales/promotions", Map.of("name", "B2G1 " + suffix, "kind", "buy_x_get_y", "value", 0,
                "buyQuantity", 2, "freeQuantity", 1, "startDate", today, "endDate", end, "productId", bogo));

        JsonNode ten = ok(201, "POST", "/pos/orders/quote", Map.of("lines", List.of(line(pct, 1, 10000))));
        assertThat(ten.get("total").decimalValue()).isEqualByComparingTo("9000");
        JsonNode three = ok(201, "POST", "/pos/orders/quote", Map.of("lines", List.of(line(bogo, 3, 1000))));
        assertThat(three.get("total").decimalValue()).isEqualByComparingTo("2000");
        JsonNode two = ok(201, "POST", "/pos/orders/quote", Map.of("lines", List.of(line(bogo, 2, 1000))));
        assertThat(two.get("total").decimalValue()).isEqualByComparingTo("2000");
        JsonNode seven = ok(201, "POST", "/pos/orders/quote", Map.of("lines", List.of(line(bogo, 7, 1000))));
        assertThat(seven.get("total").decimalValue()).isEqualByComparingTo("5000");
        JsonNode sold = money(200, "POST", "/pos/checkout", sale(List.of(line(bogo, 3, 1000)),
                List.of(Map.of("method", "cash", "amount", 2000))));
        assertThat(jdbc.sql("SELECT \"totalAmount\" FROM \"Invoice\" WHERE id = ?").param(sold.get("invoiceId")
                .asString()).query(BigDecimal.class).single()).isEqualByComparingTo("2000");
    }

    @Test
    @Order(6)
    @DisplayName("Wave C: gift cards and no-receipt returns need an Idempotency-Key; a cash gift card links its entry;"
            + " a group-VAT return reverses tax on each child account, as the sale credits it")
    void waveCRetailPostings() {
        Res noKey = call("POST", "/pos/gift-cards", Map.of("amount", 1000, "cashSessionId", sessionId, "method", "cash"),
                adminToken);
        assertThat(noKey.status()).isEqualTo(400);
        assertThat(noKey.raw().body()).contains("An Idempotency-Key header is required");
        JsonNode card = money(200, "POST", "/pos/gift-cards", Map.of("code", "GCW-" + suffix, "amount", 5000,
                "cashSessionId", sessionId, "method", "cash"));
        String entry = jdbc.sql("SELECT \"journalEntryId\" FROM \"PosGiftCard\" WHERE code = ?").param("GCW-" + suffix)
                .query(String.class).single();
        assertThat(entry).as("cash gift card keeps its journal link").isNotNull();
        assertBalanced(entry);
        assertThat(card.get("balance").decimalValue()).isEqualByComparingTo("5000");

        String liability = jdbc.sql("SELECT a.id FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\""
                + " WHERE a.\"organizationId\" = ? AND c.key = 'current_liability' AND a.\"isPostable\" AND a.\"isActive\""
                + " AND a.\"deletedAt\" IS NULL AND a.id NOT IN (SELECT \"accountId\" FROM \"AccountMapping\" WHERE"
                + " \"organizationId\" = ? AND key = 'tax_payable') ORDER BY a.code LIMIT 1").params(demoOrg, demoOrg)
                .query(String.class).single();
        String excise = ok(201, "POST", "/taxes", Map.of("name", "WC excise " + suffix, "rate", 10, "type", "sales_tax",
                "vatCategory", "standard", "accountId", liability)).get("id").asString();
        String vat = ok(201, "POST", "/taxes", Map.of("name", "WC vat " + suffix, "rate", 8, "type", "vat",
                "vatCategory", "standard")).get("id").asString();
        String group = ok(201, "POST", "/taxes", Map.of("name", "WC group " + suffix, "type", "vat", "isGroup", true,
                "children", List.of(excise, vat))).get("id").asString();
        String taxed = ok(201, "POST", "/products", Map.of("code", "RXG-" + suffix, "name", "Group taxed " + suffix,
                "productType", "service", "salesPrice", 10000, "taxId", group)).get("id").asString();
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("noReceiptReturns", "any")));
        // Wave D (D5): a group tax carries no rate of its own (0 as created); the return is taxed as a sale of the
        // product is, over the child taxes: 10 % + 8 % of 10,000
        JsonNode sale = ok(201, "POST", "/pos/orders/quote", Map.of("lines", List.of(Map.of("productId", taxed,
                "description", "Group taxed " + suffix, "quantity", 1, "unitPrice", 10000))));
        assertThat(sale.get("taxAmount").decimalValue()).isEqualByComparingTo("1800");
        JsonNode ret = money(200, "POST", "/pos/returns/no-receipt", Map.of("cashSessionId", sessionId, "reason",
                "Group VAT", "lines", List.of(Map.of("productId", taxed, "quantity", 1)), "refundTo", "store_credit",
                "partnerId", customerId, "stockDisposition", "no_return", "overrideById", adminId, "overridePin", PIN));
        assertThat(ret.get("taxAmount").decimalValue()).as("the VAT a sale of the product charges")
                .isEqualByComparingTo(sale.get("taxAmount").decimalValue());
        assertThat(ret.get("amount").decimalValue()).as("price 10,000 + tax 1,800").isEqualByComparingTo("11800");
        String je = jdbc.sql("SELECT \"journalEntryId\" FROM \"PosNoReceiptReturn\" WHERE id = ?")
                .param(ret.get("id").asString()).query(String.class).single();
        assertBalanced(je);
        List<String> taxAccounts = jdbc.sql("SELECT DISTINCT \"accountId\" FROM \"JournalLine\" WHERE \"journalEntryId\" = ?"
                + " AND description = 'Output tax reversed' AND debit > 0").param(je).query(String.class).list();
        assertThat(taxAccounts).as("one debit per child tax account").hasSize(2).contains(liability);
        assertThat(jdbc.sql("SELECT COALESCE(sum(debit), 0) FROM \"JournalLine\" WHERE \"journalEntryId\" = ? AND"
                + " \"accountId\" = ? AND description = 'Output tax reversed'").params(je, liability)
                .query(java.math.BigDecimal.class).single()).as("excise, 10 %").isEqualByComparingTo("1000");
        Res replayless = call("POST", "/pos/returns/no-receipt", Map.of("cashSessionId", sessionId, "reason", "x",
                "lines", List.of(Map.of("productId", taxed, "quantity", 1)), "refundTo", "store_credit", "partnerId",
                customerId, "stockDisposition", "no_return", "overrideById", adminId, "overridePin", PIN), adminToken);
        assertThat(replayless.status()).isEqualTo(400);
    }

    @Test
    @Order(50)
    @DisplayName("a gift card with an expiry date pays a sale (its DATE column used to break the spend check)")
    void giftCardWithExpiryPays() {
        String code = "GCX-" + suffix;
        money(200, "POST", "/pos/gift-cards", Map.of("code", code, "amount", 10000, "cashSessionId", sessionId,
                "method", "cash", "expiresAt", LocalDate.now().plusDays(10).toString()));
        money(200, "POST", "/pos/checkout", sale(List.of(line(productId, 1, 10000)), List.of(Map.of("method",
                "gift_card", "amount", 10000, "reference", code))));
        assertThat(ok(200, "GET", "/pos/gift-cards/" + code, null).get("balance").decimalValue()).isZero();
    }
}
