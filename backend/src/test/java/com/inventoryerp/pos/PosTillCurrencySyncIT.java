package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.common.OfflineReplay;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S106 through the sync: what a phone did at the till is booked as it happened, whether it knows of other currencies
 * or not. An older phone counts one drawer at the close and names no pay-out rule for a refund; neither may leave its
 * work unposted, nor book money that did not move.
 */
class PosTillCurrencySyncIT extends PosTillCurrencyRoundingFixtures {

    record Phone(String id, String token) {}

    int seq;

    Phone phone(Till t) {
        JsonNode d = okAs(t.b(), 201, "POST", "/sync/devices/register", Map.of("name", "Phone " + sfx(), "platform",
                "android"));
        return new Phone(d.get("id").asString(), d.get("deviceToken").asString());
    }

    JsonNode applied(Till t, Phone phone, String type, Map<String, Object> payload) {
        JsonNode result = pushed(t, phone, type, payload);
        assertThat(result.get("status").asString()).as(result.toString()).isEqualTo("applied");
        return result;
    }

    JsonNode pushed(Till t, Phone phone, String type, Map<String, Object> payload) {
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("opId", "op-" + UUID.randomUUID());
        op.put("deviceSeq", ++seq);
        op.put("type", type);
        op.put("actorUserId", t.b().ownerId());
        op.put("occurredAt", Instant.now().toString());
        op.put("payload", payload);
        Res r = call("POST", "/sync/push", Map.of("deviceId", phone.id(), "ops", List.of(op)),
                Map.of("X-Device-Token", phone.token()));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body().get("results").get(0);
    }

    Map<String, Object> back(Till t, JsonNode sale, String policy) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("invoiceId", sale.get("invoiceId").asString(), "reason",
                "Wrong bottle", "overrideById", t.b().ownerId(), "overridePin", PIN, "cashSessionId", t.sessionId(),
                "stockDisposition", "no_return"));
        if (policy != null) {
            body.put("refundPolicy", policy);
        }
        return body;
    }

    @Test
    @DisplayName("a phone that counts only its own currency closes its shift; the USD stay on the books for the next one")
    void closeWithoutCurrencyCounts() {
        Till t = till();
        Phone phone = phone(t);
        Map<String, Object> body = sale(t, List.of(tender(t, t.usd(), 90000, 20), tender("cash", 10000)), null);
        body.put("clientId", "sale-" + UUID.randomUUID());
        body.put("provisionalNumber", "P-" + sfx());
        applied(t, phone, "sale.checkout", body);
        assertThat(held(t, t.usdDrawer())[0]).isEqualByComparingTo("20");

        applied(t, phone, "cash_session.close", Map.of("sessionId", t.sessionId(), "closingCounted", 10000));
        Map<String, Object> shift = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT status::text AS status,"
                + " \"closingDifference\" FROM \"CashSession\" WHERE id = ?").param(t.sessionId()).query().singleRow());
        assertThat(shift.get("status")).isEqualTo("closed");
        assertThat((BigDecimal) shift.get("closingDifference")).isEqualByComparingTo("0");
        assertThat(inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT count(*) FROM"
                + " \"CashSessionCurrency\" WHERE \"cashSessionId\" = ? AND \"currencyCode\" = ? AND \"closingCounted\""
                + " IS NULL").params(t.sessionId(), t.usd()).query(Long.class).single())).as("not counted").isEqualTo(1);
        assertThat(held(t, t.usdDrawer())[0]).isEqualByComparingTo("20");
    }

    @Test
    @DisplayName("a refund from a phone goes back in shillings unless the phone says else, whatever the company's rule is")
    void refundWithoutARule() {
        Till t = till();
        okAs(t.b(), 200, "PATCH", "/pos/settings", Map.of("multiCurrency", Map.of("refundPolicies",
                List.of("base_original", "tender_original"), "defaultRefundPolicy", "tender_original")));
        Phone phone = phone(t);
        baseSale(t);
        baseSale(t);
        JsonNode first = checkout(t, List.of(tender(t, t.usd(), 90000, 20), tender("cash", 10000)), null);
        JsonNode second = checkout(t, List.of(tender(t, t.usd(), 90000, 20), tender("cash", 10000)), null);
        JsonNode third = checkout(t, List.of(tender(t, t.usd(), 90000, 20), tender("cash", 10000)), null);

        applied(t, phone, "sale.refund", back(t, first, null));
        assertThat(held(t, t.usdDrawer())[0]).as("the phone gave shillings back").isEqualByComparingTo("60");
        applied(t, phone, "sale.void", back(t, second, null));
        assertThat(held(t, t.usdDrawer())[0]).isEqualByComparingTo("60");
        applied(t, phone, "sale.refund", back(t, third, "tender_original"));
        assertThat(held(t, t.usdDrawer())[0]).as("this phone says it gave the dollars back").isEqualByComparingTo("40");
        reconciles(t);

        // at the counter, with the server's answer on the screen, the company's rule holds
        JsonNode counter = checkout(t, List.of(tender(t, t.usd(), 90000, 20), tender("cash", 10000)), null);
        assertThat(refund(t, counter.get("invoiceId").asString(), null).get("payoutLines").get(0).get("currency").asString())
                .isEqualTo(t.usd());
    }

    /** A sale as a phone sends it later: at {@code total}, its cash rounded by {@code rule}. */
    JsonNode soldAt(Till t, Phone phone, Map<String, Object> body, int total, Object rule) {
        body.put("expectedTotal", total);
        body.put("clientId", "sale-" + UUID.randomUUID());
        body.put("provisionalNumber", "P-" + sfx());
        body.put("cashRounding", rule);
        JsonNode sale = applied(t, phone, "sale.checkout", body).get("mapping");
        assertThat(total(t, sale)).as("the total on the phone's receipt").isEqualByComparingTo(String.valueOf(total));
        assertThat(inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT coalesce(notes, '') FROM \"Invoice\""
                + " WHERE id = ?").param(sale.get("invoiceId").asString()).query(String.class).single()))
                .doesNotContain("price difference");
        return sale;
    }

    void roundTo(Till t, int increment) {
        okAs(t.b(), 200, "PATCH", "/pos/settings", Map.of("retail", Map.of("cashRounding", Map.of("increment", increment,
                "mode", "nearest", "appliesTo", "cash"))));
    }

    static final Map<String, Object> BY_100 = Map.of("increment", 100, "mode", "nearest", "appliesTo", "cash");

    @Test
    @DisplayName("cash a phone rounded by the rule it had is booked as it changed hands, whatever the rule is by then")
    void theRuleOfThePhone() {
        for (int now : new int[] {0, 500}) {
            Till t = nearest100("3755", "3800");
            Phone phone = phone(t);
            baseSale(t);
            roundTo(t, now);
            JsonNode plain = soldAt(t, phone, bill(t, 39285, List.of(tender("cash", 39300)), null), 39300, BY_100);
            JsonNode mixed = soldAt(t, phone, bill(t, 120875, List.of(tender(t, t.usd(), 37550, 10),
                    tender("cash", 83300)), null), 120850, BY_100);
            soldAt(t, phone, bill(t, 120875, List.of(tender(t, t.usd(), 120875, 35)),
                    List.of(leg(t, t.base(), 10600))), 120875, BY_100);
            // everything of the second bill back in shillings: 120,850 is 120,900 in steps of 100
            Map<String, Object> back = back(t, mixed, null);
            back.put("cashRounding", BY_100);
            applied(t, phone, "sale.refund", back);
            Map<String, Object> all = back(t, plain, null);
            all.put("cashRounding", BY_100);
            applied(t, phone, "sale.void", all);
            assertThat(baseMoves(t)).as("rounded to " + now + " by now").containsExactlyInAnyOrder("sale 100000",
                    "sale 39300", "sale 83300", "change 10600", "refund 83300", "refund 37600", "refund 39300");
            everythingTies(t);
            applied(t, phone, "cash_session.close", Map.of("sessionId", t.sessionId(), "closingCounted", 51800,
                    "closingCurrencies", List.of(Map.of("currency", t.usd(), "counted", 45))));
        }
    }

    @Test
    @DisplayName("a rule the company never had, or none at all, leaves its own in place")
    void aRuleNobodyHad() {
        Till t = nearest100("3755", "3800");
        Phone phone = phone(t);
        for (Object rule : List.of(Map.of("increment", 50000, "mode", "nearest", "appliesTo", "cash"),
                Map.of("increment", "much"), Map.of(), "100")) {
            soldAt(t, phone, bill(t, 39285, List.of(tender("cash", 39300)), null), 39300, rule);
        }
        // a phone that did not round says so
        soldAt(t, phone, bill(t, 39285, List.of(tender("cash", 39285)), null), 39285, Map.of("increment", 0));
        soldAt(t, phone, bill(t, 120875, List.of(tender(t, t.usd(), 120875, 35)), List.of(leg(t, t.base(), 10550))),
                120875, Map.of("increment", 0));
        everythingTies(t);
    }

    /** A wallet that is counted at the close of a shift. */
    String countedWallet(Till t) {
        String wallet = wallet(t);
        okAs(t.b(), 201, "POST", "/accounts/pos-payment-methods", Map.of("code", "W" + sfx(), "label", "Mobile money",
                "kind", "mobile_money", "accountId", wallet, "trackInShift", true));
        return wallet;
    }

    /** The shift is closed, but on the list of the manager, who then approves it and makes it final. */
    Map<String, Object> closedForReview(Till t) {
        return closedForReview(t, null);
    }

    /** The same when somebody ({@code approver}) approved at the till what was seen there. */
    Map<String, Object> closedForReview(Till t, String approver) {
        Map<String, Object> shift = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT status::text AS status,"
                + " \"closingDifference\", \"varianceStatus\", \"varianceReason\", \"approvedById\","
                + " \"closingAccounts\"::text AS accounts FROM \"CashSession\" WHERE id = ?").param(t.sessionId()).query()
                .singleRow());
        assertThat(shift.get("status")).isEqualTo("closed");
        assertThat(shift.get("varianceStatus")).isEqualTo("pending_review");
        assertThat(shift.get("approvedById")).as("who approved at the till").isEqualTo(approver);
        String email = jdbc.sql("SELECT email FROM \"User\" WHERE id = ?").param(manager(t.b(), "5678").id())
                .query(String.class).single();
        String token = login(t.b().code(), email, "Mgr@12345");
        String path = "/cash-sessions/" + t.sessionId();
        assertThat(call("PATCH", path + "/reconcile", Map.of(), token).body().get("message").asString())
                .contains("unresolved variance");
        Res review = call("PATCH", path + "/variance", Map.of("reason", "Known", "status", "approved"), token);
        assertThat(review.status()).as(review.raw().body()).isEqualTo(200);
        goodsAreBooked(t);
        Res done = call("PATCH", path + "/reconcile", Map.of(), token);
        assertThat(done.status()).as(done.raw().body()).isEqualTo(200);
        return shift;
    }

    @Test
    @DisplayName("a price the office changed while a phone's sales waited: its shift closes, for the manager to look at")
    void aDifferenceThePhoneCannotSee() {
        Till t = till();
        Phone phone = phone(t);
        String wallet = countedWallet(t);
        List<Map<String, Object>> waiting = List.of(sale(t, List.of(tender("cash", 100000)), null),
                sale(t, List.of(mobile(wallet, 100000)), null),
                sale(t, List.of(tender(t, t.usd(), 90000, 20), tender("cash", 10000)), null));
        okAs(t.b(), 200, "PATCH", "/products/" + t.productId(), Map.of("salesPrice", 90000));
        for (Map<String, Object> body : waiting) {
            body.put("expectedTotal", 100000);
            body.put("clientId", "sale-" + UUID.randomUUID());
            body.put("provisionalNumber", "P-" + sfx());
            applied(t, phone, "sale.checkout", body);
        }
        // at the phone everything matched, so it asked for no reason and no manager
        applied(t, phone, "cash_session.close", Map.of("sessionId", t.sessionId(), "closingCounted", 110000,
                "closingAccounts", Map.of(wallet, 100000), "closingCurrencies", List.of(Map.of("currency", t.usd(),
                        "counted", 20))));
        Map<String, Object> shift = closedForReview(t);
        assertThat(dec(shift.get("closingDifference"))).as("each sale is booked at 90,000").isEqualByComparingTo("20000");
        assertThat((String) shift.get("varianceReason")).startsWith("Not seen at the till");
        assertThat(held(t, t.baseDrawer())[1]).isEqualByComparingTo("110000");
    }

    @Test
    @DisplayName("a payment method a phone did not know yet: its shift closes without that count; the counter must give it")
    void anAccountThePhoneDoesNotKnow() {
        Till t = till();
        Phone phone = phone(t);
        baseSale(t);
        String wallet = countedWallet(t);
        Map<String, Object> counted = Map.of("sessionId", t.sessionId(), "closingCounted", 100000);
        Res counter = moneyAs(t.b(), "POST", "/cash-sessions/close", counted);
        assertThat(counter.status()).as(counter.raw().body()).isEqualTo(400);
        assertThat(counter.body().get("code").asString()).isEqualTo("TENDER_NOT_COUNTED");
        applied(t, phone, "cash_session.close", counted);
        Map<String, Object> shift = closedForReview(t);
        assertThat(dec(shift.get("closingDifference"))).isEqualByComparingTo("0");
        assertThat((String) shift.get("accounts")).contains(wallet).contains("did not know this account");
    }

    @ParameterizedTest(name = "in the {0}")
    @ValueSource(strings = {"cash", "currencies", "accounts"})
    @DisplayName("a manager at the phone approved a difference, and it is another one in the books: the shift is reviewed")
    void anotherDifferenceThanTheApprovedOne(String where) {
        Till t = till();
        Phone phone = phone(t);
        String wallet = countedWallet(t);
        baseSale(t);
        checkout(t, List.of(mobile(wallet, 100000)), null);
        checkout(t, List.of(tender(t, t.usd(), 90000, 20), tender("cash", 10000)), null);
        Manager manager = manager(t.b(), "5678");
        // the books expect 110,000 in cash, 20 dollars and 100,000 in the wallet; something is missing of each
        Map<String, Object> close = new LinkedHashMap<>(Map.of("sessionId", t.sessionId(), "closingCounted", 60000,
                "closingAccounts", Map.of(wallet, 50000), "closingCurrencies", List.of(Map.of("currency", t.usd(),
                        "counted", 10)), "varianceReason", "Robbed", "approvedById", manager.id(), "managerPin", "5678"));
        close.put("tillExpected", Map.of("cash", "cash".equals(where) ? 80000 : 110000, "currencies", Map.of(t.usd(),
                "currencies".equals(where) ? 15 : 20), "accounts", Map.of(wallet, "accounts".equals(where) ? 80000
                        : 100000)));
        applied(t, phone, "cash_session.close", close);
        assertThat(closedForReview(t, manager.id()).get("varianceReason"))
                .isEqualTo("Robbed (the books expected another amount than the till)");
    }

    @Test
    @DisplayName("a wallet the office removed after a phone had counted it: the shift closes; the counter may not name it")
    void aWalletThatIsGone() {
        Till t = till();
        Phone phone = phone(t);
        baseSale(t);
        String wallet = countedWallet(t);
        okAs(t.b(), 204, "DELETE", "/accounts/" + wallet, null);
        Map<String, Object> counted = Map.of("sessionId", t.sessionId(), "closingCounted", 100000, "closingAccounts",
                Map.of(wallet, 0));
        Res counter = moneyAs(t.b(), "POST", "/cash-sessions/close", counted);
        assertThat(counter.status()).as(counter.raw().body()).isEqualTo(400);
        assertThat(counter.raw().body()).contains("Select a bank, wallet or card clearing account");
        applied(t, phone, "cash_session.close", counted);
        assertThat(inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT status::text || ' ' ||"
                + " \"closingDifference\"::int FROM \"CashSession\" WHERE id = ?").param(t.sessionId())
                .query(String.class).single())).isEqualTo("closed 0");
    }

    @Test
    @DisplayName("a difference the phone saw still needs what the phone asked for: a wrong PIN is refused")
    void aDifferenceThePhoneSaw() {
        Till t = till();
        Phone phone = phone(t);
        baseSale(t);
        Manager manager = manager(t.b(), "5678");
        Map<String, Object> close = new LinkedHashMap<>(Map.of("sessionId", t.sessionId(), "closingCounted", 60000,
                "varianceReason", "Note lost", "approvedById", manager.id(), "managerPin", "0000"));
        JsonNode refused = pushed(t, phone, "cash_session.close", close);
        assertThat(refused.get("status").asString()).as(refused.toString()).isEqualTo("failed");
        assertThat(refused.toString()).contains("Invalid manager PIN");
        close.put("managerPin", "5678");
        close.put("tillExpected", Map.of("cash", 100000)); // as the books do, so that is what the manager approved
        applied(t, phone, "cash_session.close", close);
        assertThat(inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT \"varianceStatus\" || ' ' ||"
                + " \"approvedById\" FROM \"CashSession\" WHERE id = ?").param(t.sessionId()).query(String.class)
                .single())).isEqualTo("approved " + manager.id());
    }

    @Test
    @DisplayName("dollars a phone took before the installation switched them off are booked; the counter takes none")
    void switchedOffMeanwhile() {
        Till t = till();
        Phone phone = phone(t);
        Map<String, Object> usd = tender(t, t.usd(), 90000, 20);
        Map<String, Object> body = sale(t, List.of(usd, tender("cash", 10000)), null);
        body.put("clientId", "sale-" + UUID.randomUUID());
        body.put("provisionalNumber", "P-" + sfx());
        gate.set(false);
        try {
            refused(t, 409, List.of(usd, tender("cash", 10000)), null);
            applied(t, phone, "sale.checkout", body);
            applied(t, phone, "cash_session.close", Map.of("sessionId", t.sessionId(), "closingCounted", 10000,
                    "closingCurrencies", List.of(Map.of("currency", t.usd(), "counted", 20))));
        } finally {
            gate.set(true);
        }
        assertThat(held(t, t.usdDrawer())[0]).isEqualByComparingTo("20");
    }

    @Test
    @DisplayName("a refund whose goods wait for the stock keeps the pay-out rule the phone named")
    void heldStockKeepsTheRule() {
        Till t = till();
        allowAllRefundPolicies(t);
        baseSale(t);
        JsonNode s = checkout(t, List.of(tender(t, t.usd(), 90000, 20), tender("cash", 10000)), null);
        Map<String, Object> res = inTenant(t.b().org(), t.b().ownerId(), () -> OfflineReplay.run(
                () -> billing.refundWithHeldStock(s.get("invoiceId").asString(), "Wrong bottle", t.b().ownerId(), PIN,
                        t.sessionId(), null, "tender_original")));
        assertThat(res.get("refundPolicy")).isEqualTo("tender_original");
        assertThat(held(t, t.usdDrawer())[0]).as("20 USD went back").isEqualByComparingTo("0");
        reconciles(t);
    }
}
