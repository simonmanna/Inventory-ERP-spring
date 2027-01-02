package com.inventoryerp.sync;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S119, the online inbox for phones: a branch node on the internet while the main server stands in the shop. Order
 * behind a retry, a main server restored from a backup, the paged first download, lists longer than one answer, the cash
 * of a shift, tills that go on while the main server is away, and a price changed on a phone.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SyncPhoneInboxIT extends SyncBranchNodeSupport {

    static final int MANY = 1_100;
    static final String AWAY = "http://127.0.0.1:9/api/v1";

    String prefix = "PHI" + UUID.randomUUID().toString().substring(0, 6);
    String otherTill;
    String otherToken;
    int otherSeq;
    String managerPin;

    @Override
    String branchDatabase() {
        return "erp_inbox_it";
    }

    @Override
    void beforeFirstCycle() {
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"updatedAt\") SELECT"
                + " gen_random_uuid()::text, ?, ? || '-' || n, 'Inbox customer ' || n, true, now() FROM"
                + " generate_series(1, ?) n").params(demoOrg, prefix, MANY).update();
        JsonNode t = ok(201, "POST", "/sync/devices/register", Map.of("name", "Second phone " + prefix, "platform",
                "android", "branchId", branchId));
        otherTill = t.get("id").asString();
        otherToken = t.get("deviceToken").asString();
        devices.add(otherTill);
        managerPin = String.valueOf(10_000_000 + (int) (Math.random() * 89_999_999));
        ok(201, "POST", "/pos/override/pin", Map.of("pin", managerPin));
    }

    @AfterAll
    void removeCustomers() {
        jdbc.sql("DELETE FROM \"Partner\" WHERE \"organizationId\" = ? AND code LIKE ? || '-%'").params(demoOrg, prefix)
                .update();
    }

    void hq(boolean there) {
        branchCfg.retargetHq(there ? "http://localhost:" + port + "/api/v1" : AWAY);
    }

    Map<String, Object> customer(String id) {
        return new LinkedHashMap<>(Map.of("clientId", id, "id", id, "name", "Phone " + id.substring(0, 6)));
    }

    /** An op of the second phone. */
    JsonNode pushOther(String opId, String type, Map<String, Object> payload) {
        Map<String, Object> o = op(opId, type, payload);
        o.put("deviceSeq", ++otherSeq);
        String mine = tillToken;
        tillToken = otherToken;
        try {
            Res r = branch("POST", "/sync/push", Map.of("deviceId", otherTill, "ops", List.of(o)));
            assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
            return r.body().get("results").get(0);
        } finally {
            tillToken = mine;
        }
    }

    static String id() {
        return UUID.randomUUID().toString();
    }

    long hqCount(String sql, Object... params) {
        return jdbc.sql(sql).params(List.of(params)).query(Long.class).single();
    }

    long mirrored(String scope) {
        return branchDb.sql("SELECT count(*) FROM \"SyncBranchMirror\" WHERE scope = ? AND NOT deleted").param(scope)
                .query(Long.class).single();
    }

    void waitForRetry(String opId, String when) {
        branchDb.sql("UPDATE \"SyncRelayOutbox\" SET \"relayState\" = 'pending_hq', \"hqStatus\" = 'failed', attempts = 1,"
                + " \"nextAttemptAt\" = now() + ?::interval WHERE \"opId\" = ?").params(when, opId).update();
    }

    // ---------------------------------------------------------------- 3: the first download

    @Test
    @Order(1)
    @DisplayName("the first download comes scope by scope in checked pages; an interrupted one goes on where it stopped")
    void firstDownload() {
        int scopes = com.inventoryerp.sync.application.SyncBranchMirror.mirroredScopes().size();
        assertThat(hqCount("SELECT count(*) FROM \"SyncSnapshot\" WHERE \"deviceId\" = ? AND status = 'completed'"
                + " AND jsonb_array_length(scopes) = 1", branchDeviceId)).isEqualTo(scopes);
        assertThat(hqCount("SELECT count(*) FROM \"SyncSnapshotPage\" p JOIN \"SyncSnapshot\" s ON s.id = p.\"snapshotId\""
                + " WHERE s.\"deviceId\" = ? AND p.scope = 'partners'", branchDeviceId)).as("pages of 500")
                .isGreaterThanOrEqualTo(3);
        assertThat(mirrored("partners")).isEqualTo(hqCount("SELECT count(*) FROM \"Partner\" WHERE \"organizationId\" = ?"
                + " AND \"isCustomer\" AND \"deletedAt\" IS NULL", demoOrg)).isGreaterThanOrEqualTo(MANY);
        JsonNode pull = branch("GET", "/sync/pull", null).body();
        assertThat(pull.get("currency").isObject()).isTrue();

        // As if the connection broke before the customers were there.
        String cursor = branchDb.sql("SELECT \"hqCursor\" FROM \"SyncBranchState\"").query(String.class).single();
        JsonNode marks = mapper.readTree(new String(java.util.Base64.getUrlDecoder().decode(cursor),
                java.nio.charset.StandardCharsets.UTF_8));
        ((tools.jackson.databind.node.ObjectNode) marks).remove("partners");
        branchDb.sql("UPDATE \"SyncBranchState\" SET \"hqCursor\" = ?").param(java.util.Base64.getUrlEncoder()
                .withoutPadding().encodeToString(marks.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .update();
        branchDb.sql("DELETE FROM \"SyncBranchMirror\" WHERE scope = 'partners'").update();
        relay.pullMirror();
        assertThat(mirrored("partners")).isGreaterThanOrEqualTo(MANY);
        assertThat(hqCount("SELECT count(*) FROM \"SyncSnapshot\" WHERE \"deviceId\" = ?", branchDeviceId))
                .as("only the scope that was missing").isEqualTo(scopes + 1);
    }

    // ---------------------------------------------------------------- 5: lists longer than one answer

    @Test
    @Order(2)
    @DisplayName("a pull says which list it cut, a snapshot has all of it, and the inbox keeps the whole list")
    void longLists() throws Exception {
        Class<?> scopes = Class.forName("com.inventoryerp.sync.application.SyncSalesScopes");
        ReflectionTestUtils.setField(scopes, "customerLimit", 2);
        try {
            Map<String, String> token = Map.of("X-Device-Token", branchToken, "X-Sync-Protocol", "2.0");
            JsonNode cut = call("GET", "/sync/pull?scopes=customerCredit,paymentTerms", null, token).body();
            assertThat(cut.get("data").get("customerCredit").size()).isEqualTo(2);
            assertThat(cut.get("incomplete").toString()).isEqualTo("{\"customerCredit\":{\"sent\":2}}");

            JsonNode opened = call("POST", "/sync/snapshot", Map.of("scopes", "customerCredit"), token).body();
            assertThat(opened.get("pages").get("customerCredit").asInt()).isGreaterThanOrEqualTo(3);

            long before = mirrored("customerCredit");
            assertThat(before).isGreaterThanOrEqualTo(MANY);
            relay.pullMirror();
            assertThat(mirrored("customerCredit")).as("nothing dropped by the short answer").isEqualTo(before);
            JsonNode till = branch("GET", "/sync/pull?scopes=customerCredit", null).body();
            assertThat(till.get("data").get("customerCredit").size()).isEqualTo((int) before);
            assertThat(till.has("incomplete")).isFalse();
        } finally {
            ReflectionTestUtils.setField(scopes, "customerLimit", 5000);
        }
        JsonNode whole = call("GET", "/sync/pull?scopes=customerCredit", null, Map.of("X-Device-Token", branchToken))
                .body();
        assertThat(whole.has("incomplete")).isFalse();
    }

    // ---------------------------------------------------------------- 1: order

    @Test
    @Order(3)
    @DisplayName("what waits for a retry keeps back the later ops of its device and of its shift; another phone goes on")
    void order() {
        String first = id();
        hq(false);
        assertThat(pushToBranch(List.of(op(first, "customer.upsert", customer(first)))).get(0).get("relayState")
                .asString()).isIn("accepted_local", "pending_hq");
        hq(true);
        waitForRetry(first, "1 hour");
        relay.feed();

        String second = id();
        assertThat(pushToBranch(List.of(op(second, "customer.upsert", customer(second)))).get(0).get("relayState")
                .asString()).as("behind the first of this phone").isEqualTo("accepted_local");
        String other = id();
        assertThat(pushOther(other, "customer.upsert", customer(other)).get("relayState").asString())
                .as("another phone").isEqualTo("hq_posted");
        String dependent = id();
        assertThat(pushOther(dependent, "sale.checkout", Map.of("clientId", dependent, "partnerId", first, "lines",
                List.of(), "tenders", List.of())).get("relayState").asString())
                .as("another phone, but it names the customer that waits").isEqualTo("accepted_local");
        assertThat(status().get("waiting").get("opId").asString()).isEqualTo(first);

        waitForRetry(first, "-1 second");
        relay.relayPending(false, java.time.Duration.ofSeconds(5));
        assertThat(outboxState(first)).isEqualTo("hq_posted");
        assertThat(outboxState(second)).isEqualTo("hq_posted");
        assertThat(jdbc.sql("SELECT \"opId\" FROM \"SyncAppliedOp\" WHERE \"opId\" IN (?, ?) ORDER BY \"committedAt\","
                + " \"deviceSeq\"").params(first, second).query(String.class).list()).containsExactly(first, second);
        assertThat(status().get("waiting").isNull()).isTrue();
    }

    @Test
    @Order(4)
    @DisplayName("the main server keeps the order within one relay push; an op a person closed there is not sent again")
    void orderWithinOnePush() {
        String nameless = id();
        String behind = id();
        String later = id();
        hq(false);
        pushToBranch(List.of(op(nameless, "customer.upsert", Map.of("clientId", nameless, "id", nameless)),
                op(behind, "sale.checkout", Map.of("clientId", behind, "partnerId", nameless, "lines", List.of(),
                        "tenders", List.of())), op(later, "customer.upsert", customer(later))));
        hq(true);
        relay.cycle();
        assertThat(outboxState(nameless)).isEqualTo("hq_rejected");
        assertThat(outboxState(behind)).as("its customer failed: to be sent again").isEqualTo("pending_hq");
        assertThat(outboxState(later)).as("did not overtake").isEqualTo("pending_hq");
        assertThat(branchDb.sql("SELECT \"failureCode\" FROM \"SyncRelayOutbox\" WHERE \"opId\" = ?").param(later)
                .query(String.class).single()).isEqualTo("EARLIER_OPERATION_WAITING");
        assertThat(hqCount("SELECT count(*) FROM \"Partner\" WHERE id = ?", later)).isZero();

        waitForRetry(behind, "1 hour");
        for (String op : List.of(nameless, behind)) {
            String dl = jdbc.sql("SELECT id FROM \"SyncOpDeadLetter\" WHERE \"opId\" = ?").param(op).query(String.class)
                    .single();
            ok(201, "POST", "/sync/dead-letters/" + dl + "/resolve", Map.of("status", "discarded", "note", "Test"));
        }
        relay.feed();
        assertThat(outboxState(behind)).isEqualTo("hq_rejected");
        waitForRetry(later, "-1 second");
        relay.relayPending(false, java.time.Duration.ofSeconds(5));
        assertThat(outboxState(later)).isEqualTo("hq_posted");
    }

    // ---------------------------------------------------------------- 4: the shift report

    @Test
    @Order(5)
    @DisplayName("the shift report counts tabs, refunds and expenses paid in cash, and keeps other currencies apart")
    void shiftReport() {
        session = id();
        String sale = id();
        Map<String, Object> bill = sale(sale, null, 2);
        String bank = account("1200");
        Res fund = call("POST", "/accounts/cash-flow/deposit", Map.of("accountId", bank, "counterpartAccountId",
                account("3100"), "operationType", "owner_contribution", "amount", 1000, "description", "Float funding"),
                Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", id()));
        assertThat(fund.status()).as(fund.raw().body()).isEqualTo(200);
        JsonNode opened = pushToBranch(List.of(op(session, "cash_session.open", Map.of("clientId", session,
                "cashRegisterId", register, "openingFloat", 100, "openingSourceAccountId", bank, "notes", "Float")), op(sale, "sale.checkout", bill)));
        assertThat(opened.get(1).get("relayState").asString()).as(opened.toString()).isEqualTo("hq_posted");
        String expense = jdbc.sql("SELECT a.id FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\""
                + " WHERE a.\"organizationId\" = ? AND c.classification::text = 'expense' AND a.\"isPostable\" AND"
                + " a.\"isActive\" AND a.\"deletedAt\" IS NULL ORDER BY a.code LIMIT 1").param(demoOrg).query(String.class)
                .single();
        String refund = id();
        hq(false);
        Map<String, Object> tab = Map.of("clientId", id(), "cashSessionId", session, "tableId", "T1", "expectedTotal", 75,
                "tenders", List.of(Map.of("method", "cash", "amount", 45), Map.of("method", "mobile_money", "amount", 30)));
        Map<String, Object> dollars = Map.of("clientId", id(), "cashSessionId", session, "expectedTotal", 30, "lines",
                List.of(), "tenders", List.of(Map.of("method", "cash", "amount", 30, "tenderCurrency", "XTS",
                        "tenderAmount", 4)), "change", List.of(Map.of("currency", homeCurrency(), "amount", 10)));
        pushToBranch(List.of(op(id(), "tab.settle", tab), op(id(), "sale.checkout", dollars),
                op(refund, "sale.refund", Map.of("invoiceId", sale, "reason", "Sent back", "cashSessionId", session,
                        "overrideById", admin, "overridePin", managerPin, "stockDisposition", "no_return", "lines",
                        List.of(Map.of("lineNumber", 1, "quantity", 1)))),
                op(id(), "cash_session.movement", Map.of("sessionId", session, "movementType", "pay_out", "amount", 20,
                        "reason", "Expense: ice", "counterpartAccountId", expense)),
                op(id(), "expense.create", Map.of("title", "Fuel", "amount", 15, "paymentType", "CASH", "paymentMethod",
                        "cash", "accountId", "a-safe"))));
        JsonNode r = branch("GET", "/sync/branch/shift-report?cashSessionId=" + session, null).body();
        assertThat(r.get("cashSales").asString()).as("120 and the change of 10").isEqualTo("110");
        assertThat(r.get("cashTabs").asString()).isEqualTo("45");
        assertThat(r.get("cashRefunds").asString()).isEqualTo("60");
        assertThat(r.get("refundsEstimated").asInt()).isEqualTo(1);
        assertThat(r.get("payOuts").asString()).isEqualTo("20");
        assertThat(r.get("drawerExpenses").asString()).isEqualTo("20");
        assertThat(r.get("otherCashExpenses").asString()).isEqualTo("15");
        assertThat(r.get("expectedCash").asString()).as("100 + 110 + 45 - 60 - 20").isEqualTo("175");
        assertThat(r.get("otherCurrencies").toString()).isEqualTo("[{\"currency\":\"XTS\",\"expectedCash\":\"4\"}]");

        hq(true);
        relay.cycle();
        assertThat(outboxState(refund)).isEqualTo("hq_posted");
        JsonNode posted = branch("GET", "/sync/branch/shift-report?cashSessionId=" + session, null).body();
        assertThat(posted.get("refundsEstimated").asInt()).as("the main server said what it was").isZero();
        assertThat(new BigDecimal(posted.get("cashRefunds").asString())).isEqualByComparingTo("60");
        String shift = jdbc.sql("SELECT id FROM \"CashSession\" WHERE \"cashRegisterId\" = ? AND status = 'open'")
                .param(register).query(String.class).single();
        JsonNode atHq = ok(200, "GET", "/cash-sessions/" + shift, null);
        assertThat(atHq).isNotNull();
        assertThat(jdbc.sql("SELECT sum(amount) FROM \"CashMovement\" WHERE \"cashSessionId\" = ? AND"
                + " \"movementType\"::text = 'refund'").param(shift).query(BigDecimal.class).single())
                .isEqualByComparingTo("60");
    }

    String account(String code) {
        return jdbc.sql("SELECT id FROM \"Account\" WHERE \"organizationId\" = ? AND code = ?").params(demoOrg, code)
                .query(String.class).single();
    }

    String homeCurrency() {
        return jdbc.sql("SELECT \"currencyCode\" FROM \"Organization\" WHERE id = ?").param(demoOrg).query(String.class)
                .single();
    }

    // ---------------------------------------------------------------- 7: a price

    @Test
    @Order(6)
    @DisplayName("a price changed on a phone is in force when it arrives; one the shop changed meanwhile goes to a person")
    void price() {
        hq(false);
        String change = id();
        JsonNode kept = pushToBranch(List.of(op(change, "price.change", Map.of("productId", product, "price", "65",
                "was", "60")))).get(0);
        assertThat(kept.get("relayState").asString()).isIn("accepted_local", "pending_hq");
        hq(true);
        relay.cycle();
        assertThat(salesPrice()).isEqualByComparingTo("65");

        hq(false);
        String late = id();
        pushToBranch(List.of(op(late, "price.change", Map.of("productId", product, "price", "70", "was", "65"))));
        ok(200, "PATCH", "/products/" + product, Map.of("salesPrice", 67));
        hq(true);
        relay.cycle();
        assertThat(salesPrice()).as("the shop's price stays").isEqualByComparingTo("67");
        Map<String, Object> again = op(late, "price.change", Map.of("productId", product, "price", "70", "was", "65"));
        JsonNode refused = pushToBranch(List.of(again)).get(0);
        assertThat(refused.get("relayState").asString()).isEqualTo("hq_rejected");
        assertThat(refused.get("code").asString()).isEqualTo("PRICE_CONFLICT");
        assertThat(deadLetter(late)).isEqualTo("open");

        String corrected = id();
        Map<String, Object> next = op(corrected, "price.change", Map.of("productId", product, "price", "70", "was", "67"));
        next.put("supersedesOpId", late);
        assertThat(pushToBranch(List.of(next)).get(0).get("outcome").get("state").asString()).isEqualTo("changed");
        assertThat(salesPrice()).isEqualByComparingTo("70");
        assertThat(deadLetter(late)).isEqualTo("resolved");
        ok(200, "PATCH", "/products/" + product, Map.of("salesPrice", 60));
    }

    BigDecimal salesPrice() {
        return jdbc.sql("SELECT \"salesPrice\" FROM \"Product\" WHERE id = ?").param(product).query(BigDecimal.class)
                .single();
    }

    String deadLetter(String opId) {
        return jdbc.sql("SELECT status FROM \"SyncOpDeadLetter\" WHERE \"opId\" = ?").param(opId).query(String.class)
                .single();
    }

    // ---------------------------------------------------------------- 2: the main server came back from a backup

    @Test
    @Order(7)
    @DisplayName("a main server restored from a backup gets what it lost once more, in order, and nothing twice")
    void restoredMainServer() {
        String kept = id();
        String lost1 = id();
        String lost2 = id();
        pushToBranch(List.of(op(kept, "customer.upsert", customer(kept)), op(lost1, "customer.upsert", customer(lost1)),
                op(lost2, "customer.upsert", customer(lost2))));
        assertThat(outboxState(lost2)).isEqualTo("hq_posted");
        String gone = ok(201, "POST", "/products", Map.of("code", prefix + "-G", "name", "Made after the backup",
                "productType", "service", "trackInventory", false, "salesPrice", 5)).get("id").asString();
        relay.pullMirror();
        long invoices = hqCount("SELECT count(*) FROM \"Invoice\" WHERE \"organizationId\" = ?", demoOrg);

        // The backup is older than the last two customers and the product.
        hq(false);
        for (String op : List.of(lost1, lost2)) {
            jdbc.sql("DELETE FROM \"SyncAppliedOp\" WHERE \"opId\" = ?").param(op).update();
            jdbc.sql("DELETE FROM \"IdempotencyRecord\" WHERE key = ?").param(op).update();
            jdbc.sql("DELETE FROM \"Partner\" WHERE id = ?").param(op).update();
        }
        jdbc.sql("UPDATE \"Product\" SET \"deletedAt\" = now() - interval '1 day', \"updatedAt\" = now() - interval"
                + " '1 day' WHERE id = ?").param(gone).update();
        relay.cycle(); // the main server is away
        String fresh = id();
        pushToBranch(List.of(op(fresh, "customer.upsert", customer(fresh))));
        hq(true);
        relay.cycle();

        for (String op : List.of(kept, lost1, lost2, fresh)) {
            assertThat(outboxState(op)).isEqualTo("hq_posted");
            assertThat(hqCount("SELECT count(*) FROM \"Partner\" WHERE id = ?", op)).isEqualTo(1);
        }
        assertThat(jdbc.sql("SELECT \"opId\" FROM \"SyncAppliedOp\" WHERE \"opId\" IN (?, ?, ?) ORDER BY \"committedAt\","
                + " \"deviceSeq\"").params(lost1, lost2, fresh).query(String.class).list())
                .containsExactly(lost1, lost2, fresh);
        assertThat(hqCount("SELECT count(*) FROM \"Invoice\" WHERE \"organizationId\" = ?", demoOrg)).isEqualTo(invoices);
        assertThat(branchDb.sql("SELECT deleted FROM \"SyncBranchMirror\" WHERE scope = 'products' AND \"rowId\" = ?")
                .param(gone).query(Boolean.class).single()).as("the phones drop it too").isTrue();
        assertThat(mirrored("partners")).isGreaterThanOrEqualTo(MANY);
    }

    @Test
    @Order(8)
    @DisplayName("only a branch may ask which operations the main server knows")
    void knownIsForBranches() {
        assertThat(call("POST", "/sync/relay/known", Map.of("opIds", List.of("x")), Map.of("X-Device-Token", otherToken))
                .status()).isEqualTo(403);
        assertThat(call("POST", "/sync/relay/known", Map.of("opIds", List.of("x")), Map.of()).status()).isEqualTo(401);
        Res r = call("POST", "/sync/relay/known", Map.of("opIds", List.of("x")), Map.of("X-Device-Token", branchToken));
        assertThat(r.body().get("known").size()).isZero();
    }

    // ---------------------------------------------------------------- 6: the main server is away for long

    @Test
    @Order(9)
    @DisplayName("a phone in use goes on past its 30 days without the main server; revoking it there still ends it")
    void longAway() {
        assertThat(jdbc.sql("SELECT \"tokenExpiresAt\" IS NULL FROM \"PosDevice\" WHERE id = ?").param(branchDeviceId)
                .query(Boolean.class).single()).as("the inbox itself is ended by revoking it, not by time").isTrue();
        hq(false);
        branchDb.sql("UPDATE \"PosDevice\" SET \"tokenExpiresAt\" = now() + interval '1 hour' WHERE id = ?").param(tillId)
                .update();
        assertThat(branch("GET", "/sync/pull?scopes=taxes", null).status()).isEqualTo(200);
        assertThat(branchDb.sql("SELECT \"tokenExpiresAt\" > now() + interval '29 days' FROM \"PosDevice\" WHERE id = ?")
                .param(tillId).query(Boolean.class).single()).isTrue();
        branchDb.sql("UPDATE \"PosDevice\" SET \"tokenExpiresAt\" = now() - interval '1 hour' WHERE id = ?")
                .param(otherTill).update();
        String unused = id();
        assertThat(pushOther(unused, "customer.upsert", customer(unused)).get("code").asString())
                .as("one that was not used runs out").isEqualTo("DEVICE_TOKEN_EXPIRED");

        // The main server's own date for the phone has passed when the two meet again.
        jdbc.sql("UPDATE \"PosDevice\" SET \"tokenExpiresAt\" = now() - interval '5 days' WHERE id = ?").param(tillId)
                .update();
        String meanwhile = id();
        assertThat(pushToBranch(List.of(op(meanwhile, "customer.upsert", customer(meanwhile)))).get(0).get("status")
                .asString()).isEqualTo("applied");
        hq(true);
        relay.cycle();
        assertThat(outboxState(meanwhile)).isEqualTo("hq_posted");
        assertThat(branch("GET", "/sync/pull?scopes=taxes", null).status()).isEqualTo(200);

        ok(201, "POST", "/sync/devices/" + tillId + "/revoke", Map.of());
        relay.feed();
        assertThat(branch("GET", "/sync/pull?scopes=taxes", null).status()).isEqualTo(401);
        assertThat(branch("GET", "/sync/pull?scopes=taxes", null).status()).as("use does not renew it").isEqualTo(401);
    }
}
