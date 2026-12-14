package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Accounting Wave D4 (retry safety): issuing store credit, writing it off and redeeming points each post a journal, so
 * a request sent twice (a double click, a retry after a lost answer) must not post twice. The three routes require an
 * {@code Idempotency-Key}; the journal is keyed on the business row it belongs to.
 */
class StoreCreditRetryIT extends ApiTestSupport {

    private static final String KEY_REQUIRED =
            "An Idempotency-Key header is required for this operation so a retry can never charge twice.";

    String customer() {
        String sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        return ok(201, "POST", "/partners", Map.of("code", "SCR-" + sfx, "name", "Retry " + sfx, "isCustomer", true))
                .get("id").asString();
    }

    String fundingAccount() {
        return jdbc.sql("SELECT a.id FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\""
                + " WHERE a.\"organizationId\" = ? AND c.key IN ('bank', 'operating_expense') AND a.\"isPostable\" = true"
                + " AND a.\"isActive\" = true AND a.\"deletedAt\" IS NULL AND a.id NOT IN (SELECT \"defaultAccountId\""
                + " FROM \"CashRegister\" WHERE \"defaultAccountId\" IS NOT NULL) ORDER BY a.code LIMIT 1")
                .param(demoOrg).query(String.class).single();
    }

    String creditId(String customer) {
        return jdbc.sql("SELECT id FROM \"StoreCredit\" WHERE \"partnerId\" = ?").param(customer).query(String.class)
                .single();
    }

    BigDecimal balance(String customer) {
        return jdbc.sql("SELECT balance FROM \"StoreCredit\" WHERE \"partnerId\" = ?").param(customer)
                .query(BigDecimal.class).single();
    }

    /** Posting keys of the posted journals of {@code sourceType} on the customer's store credit. */
    List<String> postingKeys(String customer, String sourceType) {
        return jdbc.sql("SELECT \"postingKey\" FROM \"JournalEntry\" WHERE \"organizationId\" = ? AND \"sourceType\" = ?"
                + " AND \"sourceId\" = ? ORDER BY \"createdAt\"").params(demoOrg, sourceType, creditId(customer))
                .query(String.class).list();
    }

    void refusedWithoutKey(String path, Map<String, Object> body) {
        Res r = unkeyed("POST", path, body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
        assertThat(r.body().get("message").asString()).isEqualTo(KEY_REQUIRED);
    }

    void refusedWithOtherBody(String key, String path, Map<String, Object> body) {
        Res r = sendKeyed(key, "POST", path, body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(409);
        assertThat(r.raw().body()).contains("different request");
    }

    @Test
    @DisplayName("issue: no key is refused, the same key replays, another body is refused; one journal keyed on its row")
    void issue() {
        String c = customer();
        ok(200, "PUT", "/settings/pos.storeCreditIssueLimit", Map.of("value", 50000));
        Map<String, Object> body = Map.of("partnerId", c, "amount", 1000.25, "source", "gift_card",
                "fundingAccountId", fundingAccount());
        refusedWithoutKey("/pos/loyalty/credit/issue", body);
        assertThat(jdbc.sql("SELECT count(*) FROM \"StoreCredit\" WHERE \"partnerId\" = ?").param(c).query(Long.class)
                .single()).as("nothing issued without a key").isZero();

        String key = UUID.randomUUID().toString();
        Res first = sendKeyed(key, "POST", "/pos/loyalty/credit/issue", body);
        assertThat(first.status()).as(first.raw().body()).isEqualTo(201);
        Res again = sendKeyed(key, "POST", "/pos/loyalty/credit/issue", body);
        assertThat(again.status()).as(again.raw().body()).isEqualTo(201);
        assertThat(again.body()).as("the retry replays the first answer").isEqualTo(first.body());
        assertThat(balance(c)).as("issued once").isEqualByComparingTo("1000.25");

        String row = jdbc.sql("SELECT id FROM \"StoreCreditLedger\" WHERE \"storeCreditId\" = ?").param(creditId(c))
                .query(String.class).single();
        assertThat(postingKeys(c, "store_credit_issue")).as("one journal, keyed on the ledger row")
                .containsExactly("store_credit_issue:" + row);

        Map<String, Object> other = new java.util.LinkedHashMap<>(body);
        other.put("amount", 2000);
        refusedWithOtherBody(key, "/pos/loyalty/credit/issue", other);
        assertThat(balance(c)).isEqualByComparingTo("1000.25");
    }

    @Test
    @DisplayName("write-off: no key is refused, the same key replays, another body is refused; one journal keyed on its row")
    void writeOff() {
        String c = customer();
        ok(200, "PUT", "/settings/pos.storeCreditIssueLimit", Map.of("value", 50000));
        ok(201, "POST", "/pos/loyalty/credit/issue", Map.of("partnerId", c, "amount", 1000, "source", "gift_card",
                "fundingAccountId", fundingAccount()));
        Map<String, Object> body = Map.of("partnerId", c, "amount", 400.1);
        refusedWithoutKey("/pos/loyalty/credit/redeem", body);
        assertThat(balance(c)).as("nothing written off without a key").isEqualByComparingTo("1000");

        String key = UUID.randomUUID().toString();
        Res first = sendKeyed(key, "POST", "/pos/loyalty/credit/redeem", body);
        assertThat(first.status()).as(first.raw().body()).isEqualTo(201);
        Res again = sendKeyed(key, "POST", "/pos/loyalty/credit/redeem", body);
        assertThat(again.status()).as(again.raw().body()).isEqualTo(201);
        assertThat(again.body()).as("the retry replays the first answer").isEqualTo(first.body());
        assertThat(balance(c)).as("written off once, in exact decimals").isEqualByComparingTo("599.9");

        String row = jdbc.sql("SELECT id FROM \"StoreCreditLedger\" WHERE \"storeCreditId\" = ? AND delta < 0")
                .param(creditId(c)).query(String.class).single();
        assertThat(postingKeys(c, "store_credit_write_off")).containsExactly("store_credit_write_off:" + row);

        refusedWithOtherBody(key, "/pos/loyalty/credit/redeem", Map.of("partnerId", c, "amount", 100));
        assertThat(balance(c)).isEqualByComparingTo("599.9");
    }

    @Test
    @DisplayName("points redemption: no key is refused, the same key replays; the credit's journal is keyed on the redemption")
    void redeemPoints() {
        String c = customer();
        ok(201, "POST", "/pos/loyalty/program/ensure", null);
        jdbc.sql("UPDATE \"LoyaltyProgram\" SET \"pointsPerCurrency\" = 0.01, \"currencyPerPoint\" = 100,"
                + " \"minPointsToRedeem\" = 50 WHERE \"organizationId\" = ?").param(demoOrg).update();
        // 100 points (10 000 at 0.01 a unit).
        ok(201, "POST", "/pos/loyalty/earn", Map.of("partnerId", c, "documentId", "seed-" + c, "amount", 10000));
        Map<String, Object> body = Map.of("partnerId", c, "points", 50);
        refusedWithoutKey("/pos/loyalty/redeem", body);

        String key = UUID.randomUUID().toString();
        Res first = sendKeyed(key, "POST", "/pos/loyalty/redeem", body);
        assertThat(first.status()).as(first.raw().body()).isEqualTo(201);
        Res again = sendKeyed(key, "POST", "/pos/loyalty/redeem", body);
        assertThat(again.status()).as(again.raw().body()).isEqualTo(201);
        assertThat(again.body()).as("the retry replays the first answer").isEqualTo(first.body());

        List<String> redemptions = jdbc.sql("SELECT id FROM \"LoyaltyLedger\" WHERE \"partnerId\" = ? AND delta < 0")
                .param(c).query(String.class).list();
        assertThat(redemptions).as("points spent once").hasSize(1);
        assertThat(balance(c)).as("50 points at 100 each, credited once").isEqualByComparingTo("5000");
        assertThat(postingKeys(c, "store_credit_issue")).as("one journal, keyed on the redemption row")
                .containsExactly("store_credit:loyalty_redemption:" + redemptions.getFirst());

        refusedWithOtherBody(key, "/pos/loyalty/redeem", Map.of("partnerId", c, "points", 51));
    }
}
