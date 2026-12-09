package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.util.ArrayList;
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
 * POS readiness 2026-12-08, findings 5 and 6 (owner decision 2026-12-08): a payment on a customer's tab is real money.
 * It is a payment in the cashier's open shift, it pays the customer's unpaid on-account sales first, it posts to the
 * ledger, it counts in the drawer's expected cash, and a retry with the same key takes the money once.
 */
class PosTabPaymentIT extends ApiTestSupport {

    String sfx;
    String productId;
    final List<String> registers = new ArrayList<>();

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        productId = ok(201, "POST", "/products", Map.of("code", "TAB-" + sfx, "name", "Lunch " + sfx, "productType",
                "service", "salesPrice", 1000)).get("id").asString();
    }

    @AfterAll
    void cleanup() {
        releaseHeldOrders();
        forceCloseSessions(registers);
    }

    Res keyed(String method, String path, Object body, String key, String token) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + token);
        h.put("Idempotency-Key", key);
        return call(method, path, body, h);
    }

    Res keyed(String method, String path, Object body) {
        return keyed(method, path, body, UUID.randomUUID().toString(), adminToken);
    }

    String customer() {
        String c = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        String id = ok(201, "POST", "/partners", Map.of("code", "TAB-C-" + c, "name", "Regular " + c, "isCustomer",
                true)).get("id").asString();
        jdbc.sql("UPDATE \"Partner\" SET \"creditLimit\" = 100000 WHERE id = ?").param(id).update();
        return id;
    }

    String openShift() {
        String register = ok(201, "POST", "/cash-registers", Map.of("code", "TAB-" + sfx + registers.size(), "name",
                "Tab till " + sfx + registers.size())).get("id").asString();
        registers.add(register);
        Res opened = keyed("POST", "/cash-sessions/open", Map.of("cashRegisterId", register, "openingFloat", 0));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        return opened.body().get("id").asString();
    }

    /** A sale of {@code qty} lunches on the customer's account; returns the invoice id. */
    String creditSale(String customerId, String sessionId, int qty) {
        Res sale = keyed("POST", "/pos/checkout", Map.of("partnerId", customerId, "cashSessionId", sessionId,
                "settleMode", "credit", "lines", List.of(Map.of("productId", productId, "description", "Lunch",
                        "quantity", qty, "unitPrice", 1000))));
        assertThat(sale.status()).as(sale.raw().body()).isEqualTo(200);
        return sale.body().get("invoiceId").asString();
    }

    BigDecimal expectedCash(String sessionId) {
        return new BigDecimal(ok(200, "GET", "/cash-sessions/" + sessionId + "/expected", null).get("expectedCash")
                .asString());
    }

    BigDecimal residual(String invoiceId) {
        return jdbc.sql("SELECT \"amountResidual\" FROM \"Invoice\" WHERE id = ?").param(invoiceId)
                .query(BigDecimal.class).single();
    }

    BigDecimal tabBalance(String customerId) {
        return jdbc.sql("SELECT balance FROM \"CustomerTab\" WHERE \"partnerId\" = ?").param(customerId)
                .query(BigDecimal.class).single();
    }

    @Test
    @DisplayName("a tab payment is a payment in the shift: on-account sales are paid first, the rest is a receipt on"
            + " the customer's account; drawer, payments and ledger agree and the shift closes at its expected cash")
    void tabPaymentIsRealMoney() {
        String c = customer();
        String session = openShift();
        String invoiceId = creditSale(c, session, 5);
        ok(201, "POST", "/pos/loyalty/tab/open", Map.of("partnerId", c, "creditLimit", 0));
        ok(201, "POST", "/pos/loyalty/tab/charge", Map.of("partnerId", c, "documentId", invoiceId, "amount", 5000));
        ok(201, "POST", "/pos/loyalty/tab/charge", Map.of("partnerId", c, "documentId", "bar-" + c, "amount", 3000.5));
        BigDecimal cashBefore = expectedCash(session);

        Res paid = keyed("POST", "/pos/loyalty/tab/settle", Map.of("partnerId", c, "amount", 6000, "cashSessionId",
                session));
        assertThat(paid.status()).as(paid.raw().body()).isEqualTo(201);
        JsonNode body = paid.body();
        assertThat(new BigDecimal(body.get("balance").asString())).isEqualByComparingTo("2000.5");
        assertThat(tabBalance(c)).as("exact decimals on the tab").isEqualByComparingTo("2000.5");
        assertThat(residual(invoiceId)).as("the on-account sale is paid first").isEqualByComparingTo("0");
        assertThat(body.get("applied").get(0).get("invoiceId").asString()).isEqualTo(invoiceId);
        assertThat(new BigDecimal(body.get("onAccount").asString())).isEqualByComparingTo("1000");

        List<String> paymentIds = new ArrayList<>();
        body.get("paymentIds").forEach(n -> paymentIds.add(n.asString()));
        assertThat(paymentIds).hasSize(2);
        BigDecimal payments = BigDecimal.ZERO;
        BigDecimal ledgerDebit = BigDecimal.ZERO;
        for (String p : paymentIds) {
            Map<String, Object> row = jdbc.sql("SELECT amount, \"cashSessionId\", \"paymentMethod\"::text AS method,"
                    + " \"partnerId\" FROM \"Payment\" WHERE id = ?").param(p).query().singleRow();
            assertThat(row.get("cashSessionId")).as("in the cashier's shift").isEqualTo(session);
            assertThat(row.get("method")).isEqualTo("cash");
            assertThat(row.get("partnerId")).isEqualTo(c);
            payments = payments.add((BigDecimal) row.get("amount"));
            List<Map<String, Object>> lines = jdbc.sql("SELECT l.debit, l.credit FROM \"JournalLine\" l JOIN"
                    + " \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE e.\"sourceId\" = ?").param(p).query()
                    .listOfRows();
            assertThat(lines).as("payment %s posted to the ledger", p).isNotEmpty();
            BigDecimal debit = lines.stream().map(l -> (BigDecimal) l.get("debit")).reduce(BigDecimal.ZERO,
                    BigDecimal::add);
            BigDecimal credit = lines.stream().map(l -> (BigDecimal) l.get("credit")).reduce(BigDecimal.ZERO,
                    BigDecimal::add);
            assertThat(debit).as("balanced entry").isEqualByComparingTo(credit);
            ledgerDebit = ledgerDebit.add(debit);
        }
        assertThat(payments).isEqualByComparingTo("6000");
        assertThat(ledgerDebit).isEqualByComparingTo("6000");
        assertThat(expectedCash(session).subtract(cashBefore)).as("the cash is in the drawer's expected count")
                .isEqualByComparingTo("6000");
        assertThat(jdbc.sql("SELECT \"paymentId\" FROM \"CustomerTabLedger\" l JOIN \"CustomerTab\" t ON t.id ="
                + " l.\"tabId\" WHERE t.\"partnerId\" = ? AND l.delta < 0").param(c).query(String.class).single())
                .as("the tab's ledger row names the payment").isIn(paymentIds);

        // More than the customer owes on the tab is refused and takes nothing.
        Res over = keyed("POST", "/pos/loyalty/tab/settle", Map.of("partnerId", c, "amount", 2001, "cashSessionId",
                session));
        assertThat(over.status()).as(over.raw().body()).isEqualTo(400);
        assertThat(over.body().get("message").asString()).contains("more than the tab balance");
        assertThat(expectedCash(session).subtract(cashBefore)).isEqualByComparingTo("6000");

        // The shift closes at its expected cash: payments, drawer movements and journals agree.
        Res closed = keyed("POST", "/cash-sessions/close", withUncountedTenders(Map.of("sessionId", session,
                "closingCounted", expectedCash(session), "pendingSyncCount", 0)));
        assertThat(closed.status()).as(closed.raw().body()).isEqualTo(200);
    }

    @Test
    @DisplayName("retry-safe: the same Idempotency-Key takes the money once; no key is refused")
    void replayTakesTheMoneyOnce() {
        String c = customer();
        String session = openShift();
        ok(201, "POST", "/pos/loyalty/tab/open", Map.of("partnerId", c, "creditLimit", 0));
        ok(201, "POST", "/pos/loyalty/tab/charge", Map.of("partnerId", c, "documentId", "t-" + c, "amount", 4000));
        // a card payment names the account its money lands in (as the payment dialog does)
        String bank = jdbc.sql("SELECT id FROM \"AccountCategory\" WHERE key = 'bank'").query(String.class).single();
        String cardAccount = ok(201, "POST", "/accounts", Map.of("code", "TAB-CARD-" + c.substring(0, 6), "name",
                "Tab card acquirer " + c.substring(0, 6), "categoryId", bank)).get("id").asString();
        Map<String, Object> pay = Map.of("partnerId", c, "amount", 1500, "method", "card", "reference", "SLIP-1",
                "cashSessionId", session, "accountId", cardAccount);

        Res noKey = call("POST", "/pos/loyalty/tab/settle", pay, Map.of("Authorization", "Bearer " + adminToken,
                NO_IDEMPOTENCY_KEY, "1"));
        assertThat(noKey.status()).as(noKey.raw().body()).isEqualTo(400);

        String key = UUID.randomUUID().toString();
        Res first = keyed("POST", "/pos/loyalty/tab/settle", pay, key, adminToken);
        Res again = keyed("POST", "/pos/loyalty/tab/settle", pay, key, adminToken);
        assertThat(first.status()).as(first.raw().body()).isEqualTo(201);
        assertThat(again.status()).as(again.raw().body()).isEqualTo(201);
        assertThat(again.body().get("paymentIds").toString()).isEqualTo(first.body().get("paymentIds").toString());
        assertThat(tabBalance(c)).isEqualByComparingTo("2500");
        assertThat(jdbc.sql("SELECT count(*) FROM \"Payment\" WHERE \"partnerId\" = ? AND \"paymentMethod\"::text ="
                + " 'card'").param(c).query(Long.class).single()).as("one card payment").isEqualTo(1L);
    }

    @Test
    @DisplayName("a tab payment needs an open shift")
    void needsAnOpenShift() {
        String c = customer();
        ok(201, "POST", "/pos/loyalty/tab/open", Map.of("partnerId", c, "creditLimit", 0));
        ok(201, "POST", "/pos/loyalty/tab/charge", Map.of("partnerId", c, "documentId", "n-" + c, "amount", 900));
        String cashier = tokenHolding("pos:read", "pos:checkout", "partner:read");
        Res refused = keyed("POST", "/pos/loyalty/tab/settle", Map.of("partnerId", c, "amount", 900),
                UUID.randomUUID().toString(), cashier);
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(400);
        assertThat(refused.body().get("message").asString()).isEqualTo("Open a register shift before taking a tab payment");
        assertThat(tabBalance(c)).isEqualByComparingTo("900");
    }

    @Test
    @DisplayName("store credit taken off outside a sale posts its journal: the liability account follows the balances")
    void storeCreditAdjustmentPosts() {
        String c = customer();
        String funding = jdbc.sql("SELECT a.id FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\""
                + " WHERE a.\"organizationId\" = ? AND c.key IN ('bank', 'operating_expense') AND a.\"isPostable\" = true"
                + " AND a.\"isActive\" = true AND a.\"deletedAt\" IS NULL AND a.id NOT IN (SELECT \"defaultAccountId\""
                + " FROM \"CashRegister\" WHERE \"defaultAccountId\" IS NOT NULL) ORDER BY a.code LIMIT 1")
                .param(demoOrg).query(String.class).single();
        ok(200, "PUT", "/settings/pos.storeCreditIssueLimit", Map.of("value", 50000));
        ok(201, "POST", "/pos/loyalty/credit/issue", Map.of("partnerId", c, "amount", 1000, "source", "gift_card",
                "fundingAccountId", funding));
        ok(201, "POST", "/pos/loyalty/credit/redeem", Map.of("partnerId", c, "amount", 400));
        String creditId = jdbc.sql("SELECT id FROM \"StoreCredit\" WHERE \"partnerId\" = ?").param(c).query(String.class)
                .single();
        BigDecimal issued = jdbc.sql("SELECT coalesce(sum(l.credit - l.debit), 0) FROM \"JournalLine\" l JOIN"
                + " \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE e.\"sourceId\" = ? AND l.\"accountId\" <> ?"
                + " AND e.\"sourceType\" IN ('store_credit_issue', 'store_credit_write_off') AND l.\"accountId\" IN"
                + " (SELECT l2.\"accountId\" FROM \"JournalLine\" l2 JOIN \"JournalEntry\" e2 ON e2.id ="
                + " l2.\"journalEntryId\" WHERE e2.\"sourceId\" = ? AND e2.\"sourceType\" = 'store_credit_issue'"
                + " AND l2.credit > 0)").params(creditId, funding, creditId).query(BigDecimal.class).single();
        assertThat(issued).as("store-credit liability = the customer's balance (1000 issued − 400 taken off)")
                .isEqualByComparingTo("600");
        assertThat(jdbc.sql("SELECT balance FROM \"StoreCredit\" WHERE id = ?").param(creditId).query(BigDecimal.class)
                .single()).isEqualByComparingTo("600");
    }
}
