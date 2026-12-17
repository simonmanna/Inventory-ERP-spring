package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.approvals.SegregationOfDutiesService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Accounting Wave D6 (owner decision S5): the POS write-off pairs. With {@code pos_write_off} on, whoever rang up a
 * credit sale cannot write its balance off; with {@code stored_value_write_off} on, whoever sold a gift card or issued
 * store credit cannot write the balance off. Another user holding the permission can. Both pairs do nothing until they
 * are switched on.
 */
class PosWriteOffSodIT extends ApiTestSupport {

    final List<String> registers = new ArrayList<>();
    String suffix;
    String productId;
    String customerId;
    String sessionId;
    String adminId;
    String checkerToken;

    Res keyed(String token, String path, Object body) {
        return call("POST", path, body, Map.of("Authorization", "Bearer " + token, "Idempotency-Key",
                UUID.randomUUID().toString()));
    }

    JsonNode money(String token, int status, String path, Object body) {
        Res r = keyed(token, path, body);
        assertThat(r.status()).as("POST " + path + " → " + r.raw().body()).isEqualTo(status);
        return r.body();
    }

    @BeforeAll
    void fixtures() {
        suffix = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        productId = ok(201, "POST", "/products", Map.of("code", "WOS-" + suffix, "name", "Cake " + suffix,
                "productType", "service", "salesPrice", 1000)).get("id").asString();
        customerId = ok(201, "POST", "/partners", Map.of("code", "WOS-C-" + suffix, "name", "House " + suffix,
                "isCustomer", true)).get("id").asString();
        jdbc.sql("UPDATE \"Partner\" SET \"creditLimit\" = 100000 WHERE id = ?").param(customerId).update();
        sessionId = openAdminShift("WOS-" + suffix, registers);
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        String adminRole = jdbc.sql("SELECT r.id FROM \"Role\" r JOIN \"_UserRoles\" ur ON ur.\"A\" = r.id JOIN \"User\""
                + " u ON u.id = ur.\"B\" WHERE u.email = 'admin@demo.test' LIMIT 1").query(String.class).single();
        String email = "wos-" + suffix.toLowerCase() + "@demo.test";
        createUser(demoOrg, email, "Check@12345", adminRole);
        checkerToken = login("DEMO", email, "Check@12345");
    }

    @AfterAll
    void restore() {
        forceCloseSessions(registers);
    }

    /** Run {@code body} with the pair switched on in DEMO, then put it back the way it was. */
    void withPair(String pair, Runnable body) {
        boolean was = false;
        for (JsonNode r : ok(200, "GET", "/approval-controls/sod-rules", null)) {
            if (pair.equals(r.get("pairKey").asString())) {
                was = r.get("isActive").asBoolean();
            }
        }
        Res on = as("PUT", "/approval-controls/sod-rules/" + pair, Map.of("isActive", true));
        assertThat(on.status()).as(on.raw().body()).isLessThan(300);
        try {
            body.run();
        } finally {
            as("PUT", "/approval-controls/sod-rules/" + pair, Map.of("isActive", was));
        }
    }

    String creditSale() {
        return money(adminToken, 200, "/pos/checkout", Map.of("partnerId", customerId, "cashSessionId", sessionId,
                "settleMode", "credit", "lines", List.of(Map.of("productId", productId, "description", "Cake",
                        "quantity", 2, "unitPrice", 1000)))).get("invoiceId").asString();
    }

    BigDecimal residual(String invoiceId) {
        return jdbc.sql("SELECT \"amountResidual\" FROM \"Invoice\" WHERE id = ?").param(invoiceId)
                .query(BigDecimal.class).single();
    }

    void refusedForItsMaker(Res r, String pairName) {
        assertThat(r.status()).as(r.raw().body()).isEqualTo(403);
        assertThat(r.body().get("message").asString()).contains("Separation of duties").contains(pairName);
    }

    @Test
    @DisplayName("POS bill: whoever rang up the credit sale cannot write its balance off; another user can; with the pair"
            + " off the same user still can")
    void posBillWriteOff() {
        String before = creditSale();
        money(adminToken, 200, "/pos/invoices/" + before + "/write-off", Map.of("reason", "Pair off"));

        withPair(SegregationOfDutiesService.POS_WRITE_OFF, () -> {
            String invoice = creditSale();
            assertThat(jdbc.sql("SELECT \"createdBy\" FROM \"Invoice\" WHERE id = ?").param(invoice).query(String.class)
                    .single()).isEqualTo(adminId);
            refusedForItsMaker(keyed(adminToken, "/pos/invoices/" + invoice + "/write-off", Map.of("reason",
                    "Customer left town")), "POS bill write-off");
            assertThat(residual(invoice)).as("nothing written off").isEqualByComparingTo("2000");
            assertThat(jdbc.sql("SELECT count(*) FROM \"JournalEntry\" WHERE \"postingKey\" = ?")
                    .param("pos_writeoff:" + invoice).query(Long.class).single()).isZero();

            money(checkerToken, 200, "/pos/invoices/" + invoice + "/write-off", Map.of("reason", "Customer left town"));
            assertThat(residual(invoice)).isEqualByComparingTo("0");
            assertThat(jdbc.sql("SELECT \"settlementStatus\"::text FROM \"Invoice\" WHERE id = ?").param(invoice)
                    .query(String.class).single()).isEqualTo("written_off");
        });
    }

    @Test
    @DisplayName("gift card: whoever sold the card cannot write its balance off; another user can")
    void giftCardWriteOff() {
        withPair(SegregationOfDutiesService.STORED_VALUE_WRITE_OFF, () -> {
            String card = money(adminToken, 200, "/pos/gift-cards", Map.of("code", "WOS-G-" + suffix, "amount", 3000,
                    "cashSessionId", sessionId, "method", "cash", "expiresAt", LocalDate.now().plusDays(30).toString()))
                    .get("id").asString();
            jdbc.sql("UPDATE \"PosGiftCard\" SET \"expiresAt\" = ? WHERE id = ?").params(LocalDate.now().minusDays(2), card)
                    .update();
            refusedForItsMaker(keyed(adminToken, "/pos/gift-cards/" + card + "/write-off", Map.of("reason", "Expired")),
                    "Gift card and store credit write-off");
            assertThat(jdbc.sql("SELECT balance FROM \"PosGiftCard\" WHERE id = ?").param(card).query(BigDecimal.class)
                    .single()).as("nothing written off").isEqualByComparingTo("3000");

            JsonNode done = money(checkerToken, 200, "/pos/gift-cards/" + card + "/write-off",
                    Map.of("reason", "Expired, unclaimed"));
            assertThat(done.get("status").asString()).isEqualTo("written_off");
            assertThat(done.get("writtenOff").decimalValue()).isEqualByComparingTo("3000");
        });
    }

    @Test
    @DisplayName("store credit: whoever issued the credit cannot write it off; another user can; the issue names its maker")
    void storeCreditWriteOff() {
        String funding = jdbc.sql("SELECT a.id FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\""
                + " WHERE a.\"organizationId\" = ? AND c.key IN ('bank', 'operating_expense') AND a.\"isPostable\" = true"
                + " AND a.\"isActive\" = true AND a.\"deletedAt\" IS NULL AND a.id NOT IN (SELECT \"defaultAccountId\""
                + " FROM \"CashRegister\" WHERE \"defaultAccountId\" IS NOT NULL) ORDER BY a.code LIMIT 1")
                .param(demoOrg).query(String.class).single();
        ok(200, "PUT", "/settings/pos.storeCreditIssueLimit", Map.of("value", 50000));
        withPair(SegregationOfDutiesService.STORED_VALUE_WRITE_OFF, () -> {
            money(adminToken, 201, "/pos/loyalty/credit/issue", Map.of("partnerId", customerId, "amount", 1000,
                    "source", "gift_card", "fundingAccountId", funding));
            String credit = jdbc.sql("SELECT id FROM \"StoreCredit\" WHERE \"partnerId\" = ?").param(customerId)
                    .query(String.class).single();
            assertThat(jdbc.sql("SELECT \"createdBy\" FROM \"StoreCreditLedger\" WHERE \"storeCreditId\" = ? AND delta > 0")
                    .param(credit).query(String.class).list()).containsExactly(adminId);

            refusedForItsMaker(keyed(adminToken, "/pos/loyalty/credit/redeem", Map.of("partnerId", customerId, "amount",
                    400)), "Gift card and store credit write-off");
            assertThat(jdbc.sql("SELECT balance FROM \"StoreCredit\" WHERE id = ?").param(credit).query(BigDecimal.class)
                    .single()).as("nothing written off").isEqualByComparingTo("1000");

            money(checkerToken, 201, "/pos/loyalty/credit/redeem", Map.of("partnerId", customerId, "amount", 400));
            assertThat(jdbc.sql("SELECT balance FROM \"StoreCredit\" WHERE id = ?").param(credit).query(BigDecimal.class)
                    .single()).isEqualByComparingTo("600");
        });
    }
}
