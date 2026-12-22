package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.LedgerIntegrityService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S106 (MC-3.5): the reconciliation gate. The proofs of the ADR's gate table, each through the API: what tills
 * hold in other currencies is what the ledger holds; shifts reconcile per currency; refunds, exchange differences and
 * counts tie; drawers never go below zero when sales run side by side; a replayed sale is one sale.
 */
class PosTillCurrencyReconciliationIT extends PosTillCurrencyFixtures {

    JsonNode report(Till t) {
        return okAs(t.b(), 200, "GET", "/pos/reports/currency-reconciliation", null);
    }

    JsonNode integrity(Till t) {
        return okAs(t.b(), 200, "GET", "/reports/accounting/integrity/live", null);
    }

    static JsonNode check(JsonNode integrity, String key) {
        for (JsonNode c : integrity.get("checks")) {
            if (key.equals(c.get("key").asString())) {
                return c;
            }
        }
        throw new AssertionError("no check " + key);
    }

    static List<String> failing(JsonNode integrity) {
        List<String> out = new ArrayList<>();
        for (JsonNode c : integrity.get("checks")) {
            if (!c.get("ok").asBoolean()) {
                out.add(c.get("key").asString() + " " + c.get("rows"));
            }
        }
        return out;
    }

    JsonNode drawerOf(JsonNode report, String ccy) {
        for (JsonNode d : report.get("drawers")) {
            if (ccy.equals(d.get("currency").asString())) {
                return d;
            }
        }
        throw new AssertionError("no " + ccy + " drawer in " + report.get("drawers"));
    }

    JsonNode shiftOf(JsonNode report, String sessionId, String ccy) {
        for (JsonNode s : report.get("shifts").get("rows")) {
            if (sessionId.equals(s.get("cashSessionId").asString()) && ccy.equals(s.get("currency").asString())) {
                return s;
            }
        }
        throw new AssertionError("no " + ccy + " row of shift " + sessionId + " in " + report.get("shifts"));
    }

    String managerWithPin(Books b, String pin) {
        String role = inTenant(b.org(), b.ownerId(), () -> jdbc.sql("SELECT r.id FROM \"Role\" r JOIN \"_UserRoles\" ur"
                + " ON ur.\"A\" = r.id WHERE ur.\"B\" = ? LIMIT 1").param(b.ownerId()).query(String.class).single());
        String email = "mgr-" + sfx() + "@" + b.code() + ".test";
        String id = createUser(b.org(), email, "Mgr@12345", role);
        assertThat(call("POST", "/pos/override/pin", Map.of("pin", pin), login(b.code(), email, "Mgr@12345")).status())
                .isEqualTo(201);
        return id;
    }

    Res movement(Till t, String type, Object amount, String counterpart, String managerId, String pin) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", t.sessionId());
        body.put("movementType", type);
        body.put("currency", t.usd());
        body.put("amount", amount);
        body.put("reason", "Shift cash " + type);
        body.put("counterpartAccountId", counterpart);
        if (managerId != null) {
            body.put("approvedById", managerId);
            body.put("managerPin", pin);
        }
        return moneyAs(t.b(), "POST", "/cash-sessions/movement", body);
    }

    // ------------------------------------------------------------------ everything ties

    @Test
    @DisplayName("sales, change, a refund, movements, banking and a count with a difference: every section ties")
    void everythingTies() {
        Till t = till();
        allowAllRefundPolicies(t);
        String org = t.b().org();
        String manager = managerWithPin(t.b(), "5678");
        // example A: 10 USD + 20,000 UGX + 40,000 for 100,000 (change 9,000)
        checkout(t, List.of(tender(t, t.usd(), 45000, 10), tender(t, t.ugx(), 24000, 20000),
                tender(t, null, 31000, 40000)), null);
        // example B: 100 USD for 100,000, change 76 USD at the sell rate + 400: an exchange gain of 7,600
        baseSale(t);
        JsonNode b = checkout(t, List.of(tender(t, t.usd(), 100000, 100)), List.of(leg(t, t.usd(), 76),
                leg(t, t.base(), 400)));
        // example C, second policy: the 100,000 goes back as 22 USD at the original rate + 1,000
        JsonNode refunded = refund(t, b.get("invoiceId").asString(), "tender_original");
        assertThat(refunded.get("payoutLines")).as(refunded.toString()).isNotNull();
        // a pay-in, a pay-out and a deposit that is an exchange (46,000 received for 10 USD carried at 45,000)
        Res in = movement(t, "pay_in", 50, account(org, "3100"), null, null);
        assertThat(in.status()).as(in.raw().body()).isEqualTo(200);
        Res payOut = movement(t, "pay_out", 5, account(org, "5200"), manager, "5678");
        assertThat(payOut.status()).as(payOut.raw().body()).isEqualTo(200);
        String baseBank = cashAccount(t.b(), "bank", null);
        Map<String, Object> deposit = new LinkedHashMap<>();
        deposit.put("destinationAccountId", baseBank);
        deposit.put("amount", 10);
        deposit.put("bankName", "City Bank");
        deposit.put("currency", t.usd());
        deposit.put("receivedAmount", 46000);
        Res banked = moneyAs(t.b(), "POST", "/cash-sessions/" + t.sessionId() + "/banking", deposit);
        assertThat(banked.status()).as(banked.raw().body()).isEqualTo(200);

        // 10 + 100 - 76 - 22 + 50 - 5 - 10 = 47 USD, all taken in at 4,500
        JsonNode open = report(t);
        assertThat(open.get("issues")).as(open.toString()).isEmpty();
        assertThat(open.get("ok").asBoolean()).isTrue();
        JsonNode usd = drawerOf(open, t.usd());
        assertThat(usd.get("ledger").get("amount").asString()).isEqualTo("47");
        assertThat(usd.get("ledger").get("value").asString()).isEqualTo("211500");
        assertThat(usd.get("movementsRecorded").get("amount").asString()).isEqualTo("47");
        assertThat(usd.get("movementsTie").asBoolean()).isTrue();
        assertThat(usd.get("ledgerBySource").get("other").get("amount").asString()).as("nothing outside shifts")
                .isEqualTo("0");
        assertThat(drawerOf(open, t.ugx()).get("ledger").get("amount").asString()).isEqualTo("20000");
        JsonNode usdShift = shiftOf(open, t.sessionId(), t.usd());
        assertThat(usdShift.get("expected").asString()).isEqualTo("47");
        assertThat(usdShift.get("ledger").asString()).isEqualTo("47");
        assertThat(usdShift.get("ok").asBoolean()).isTrue();
        assertThat(open.get("payments").get("checked").asInt()).as("three tenders in another currency, one sale with"
                + " change in one").isGreaterThanOrEqualTo(3);
        assertThat(open.get("payments").get("failed").asInt()).isZero();
        assertThat(open.get("refunds").get("checked").asInt()).isPositive();
        assertThat(open.get("refunds").get("failed").asInt()).isZero();
        JsonNode fx = open.get("exchangeDifferences");
        assertThat(fx.get("expected").asString()).as("76 USD given at 4,600, carried at 4,500").isEqualTo("7600");
        assertThat(fx.get("recordedOnPayments").asString()).isEqualTo("7600");
        assertThat(fx.get("postedToExchangeAccounts").asString()).isEqualTo("7600");

        // the count: 1 USD short; the company's drawer holds 31,000 + 100,000 - 400 - 1,000
        Map<String, Object> close = new LinkedHashMap<>();
        close.put("sessionId", t.sessionId());
        close.put("closingCounted", 129600);
        close.put("closingCurrencies", List.of(Map.of("currency", t.usd(), "counted", 46), Map.of("currency", t.ugx(),
                "counted", 20000)));
        close.put("varianceReason", "One note short");
        Res closed = moneyAs(t.b(), "POST", "/cash-sessions/close", close);
        assertThat(closed.status()).as(closed.raw().body()).isEqualTo(200);
        assertThat(closed.body().get("status").asString()).isEqualTo("closed");

        JsonNode after = report(t);
        assertThat(after.get("issues")).as(after.toString()).isEmpty();
        JsonNode counted = shiftOf(after, t.sessionId(), t.usd());
        assertThat(counted.get("counted").asString()).isEqualTo("46");
        assertThat(counted.get("difference").asString()).isEqualTo("-1");
        assertThat(counted.get("postedDifference").asString()).isEqualTo("-1");
        assertThat(counted.get("postedDifferenceValue").asString()).isEqualTo("-4500");
        assertThat(drawerOf(after, t.usd()).get("ledger").get("amount").asString()).isEqualTo("46");
        assertThat(drawerOf(after, t.usd()).get("ledgerBySource").get("variance").get("amount").asString())
                .isEqualTo("-1");

        // the ledger's own checks: every entry balanced, the trial balance too, and the drawers of other currencies
        JsonNode integrity = integrity(t);
        assertThat(failing(integrity)).isEmpty();
        JsonNode drawers = check(integrity, LedgerIntegrityService.CURRENCY_DRAWERS);
        assertThat(drawers.get("skipped").asBoolean()).as("the company has drawers of other currencies").isFalse();
        assertThat(drawers.get("ok").asBoolean()).isTrue();
        // one register only
        JsonNode other = okAs(t.b(), 200, "GET", "/pos/reports/currency-reconciliation?cashRegisterId="
                + UUID.randomUUID(), null);
        assertThat(other.get("drawers")).isEmpty();
        assertThat(other.get("shifts").get("rows")).isEmpty();
    }

    // ------------------------------------------------------------------ what is wrong is found

    @Test
    @DisplayName("a drawer movement that never reached the ledger is found by the report and by the integrity check")
    void aMovementWithoutItsEntryIsFound() {
        Till t = till();
        checkout(t, List.of(tender(t, t.usd(), 45000, 10), tender(t, null, 55000, 55000)), null);
        assertThat(report(t).get("ok").asBoolean()).isTrue();
        assertThat(check(integrity(t), LedgerIntegrityService.CURRENCY_DRAWERS).get("ok").asBoolean()).isTrue();
        inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("INSERT INTO \"CashCurrencyMovement\" (id,"
                        + " \"organizationId\", \"cashSessionId\", \"currencyCode\", \"accountId\", \"movementType\","
                        + " amount, \"baseAmount\", reason) VALUES (?, ?, ?, ?, ?, 'pay_in', 5, 22500, 'never posted')")
                .params(UUID.randomUUID().toString(), t.b().org(), t.sessionId(), t.usd(), t.usdDrawer()).update());
        JsonNode broken = report(t);
        assertThat(broken.get("ok").asBoolean()).isFalse();
        assertThat(drawerOf(broken, t.usd()).get("movementsTie").asBoolean()).isFalse();
        JsonNode shift = shiftOf(broken, t.sessionId(), t.usd());
        assertThat(shift.get("ok").asBoolean()).isFalse();
        assertThat(shift.get("problem").asString()).isEqualTo("should hold 15, the ledger holds 10");
        assertThat(broken.get("issues").toString()).contains("its shift movements add up to 15");
        JsonNode drawers = check(integrity(t), LedgerIntegrityService.CURRENCY_DRAWERS);
        assertThat(drawers.get("ok").asBoolean()).isFalse();
        assertThat(drawers.get("rows").toString()).contains("movement differs from its journal entry");
        // the shift cannot be closed over it either
        JsonNode rec = okAs(t.b(), 200, "GET", "/cash-sessions/" + t.sessionId() + "/reconciliation", null);
        assertThat(rec.get("issues").toString()).contains("The " + t.usd() + " drawer movements differ from its ledger"
                + " balance");
    }

    // ------------------------------------------------------------------ side by side

    @Test
    @DisplayName("eight sales at once want 10 USD of change from a drawer that holds 30: three get it, none deadlocks")
    void parallelChangeNeverOverdrawsTheDrawer() throws Exception {
        Till t = till();
        Res in = movement(t, "pay_in", 30, account(t.b().org(), "3100"), null, null);
        assertThat(in.status()).as(in.raw().body()).isEqualTo(200);
        // 150,000 in the company's currency for a 100,000 bill: 50,000 back as 10 USD (46,000 at the sell rate) + 4,000
        Map<String, Object> body = sale(t, List.of(tender(t, null, 100000, 150000)), List.of(leg(t, t.usd(), 10),
                leg(t, t.base(), 4000)));
        int n = 8;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Res>> calls = new ArrayList<>();
        try {
            for (int i = 0; i < n; i++) {
                calls.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return moneyAs(t.b(), "POST", "/pos/checkout", body);
                }));
            }
            start.countDown();
            int sold = 0;
            List<String> refusals = new ArrayList<>();
            for (Future<Res> f : calls) {
                Res r = f.get(120, TimeUnit.SECONDS);
                if (r.status() == 200) {
                    sold++;
                } else {
                    assertThat(r.status()).as("refused, not collided or failed: " + r.raw().body()).isEqualTo(400);
                    refusals.add(r.body().get("message").asString());
                }
            }
            assertThat(sold).as("30 USD give change three times").isEqualTo(3);
            // refused when the till plans the change, or under the drawer's lock when two plans saw the same notes
            assertThat(refusals).hasSize(n - 3).allMatch(m -> m.contains("drawer holds only")
                    || m.contains("insufficient funds"));
        } finally {
            pool.shutdownNow();
        }
        assertThat(held(t, t.usdDrawer())[0]).as("empty, never below zero").isEqualByComparingTo("0");
        JsonNode report = report(t);
        assertThat(report.get("issues")).as(report.toString()).isEmpty();
        assertThat(drawerOf(report, t.usd()).get("negative").asBoolean()).isFalse();
        assertThat(failing(integrity(t))).isEmpty();
        reconciles(t);
    }

    // ------------------------------------------------------------------ replay

    @Test
    @DisplayName("a sale sent twice is one sale; replayed after the rate changed it keeps the rate of the till")
    void aReplayedSaleIsOneSale() {
        Till t = till();
        // online: the same Idempotency-Key twice
        Map<String, Object> online = sale(t, List.of(tender(t, t.usd(), 100000, 25)), null);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + t.b().token());
        headers.put("Idempotency-Key", UUID.randomUUID().toString());
        // 25 USD are worth 112,500: the change of 12,500 is given in the company's currency, so put some in first
        baseSale(t);
        Res first = call("POST", "/pos/checkout", online, headers);
        assertThat(first.status()).as(first.raw().body()).isEqualTo(200);
        Res again = call("POST", "/pos/checkout", online, headers);
        assertThat(again.status()).as(again.raw().body()).isEqualTo(200);
        assertThat(again.body().get("invoiceId").asString()).isEqualTo(first.body().get("invoiceId").asString());
        assertThat(usdPayments(t)).isEqualTo(1);

        // offline: a device queues a sale at the rate it had, the rate changes, and the queue is sent twice
        JsonNode device = okAs(t.b(), 201, "POST", "/sync/devices/register", Map.of("name", "Counter till " + sfx(),
                "platform", "android"));
        Map<String, String> deviceHeader = Map.of("X-Device-Token", device.get("deviceToken").asString());
        Map<String, Object> payload = sale(t, List.of(tender(t, t.usd(), 100000, 25)), null);
        String oldRate = rateId(t, t.usd(), "buy");
        tillRate(t.b(), t.usd(), "4700", "4800");
        assertThat(rateId(t, t.usd(), "buy")).as("a new rate is in force").isNotEqualTo(oldRate);
        // the till had not heard of the new rate when it sold
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("opId", "op-" + UUID.randomUUID());
        op.put("deviceSeq", 1);
        op.put("type", "sale.checkout");
        op.put("actorUserId", t.b().ownerId());
        op.put("occurredAt", Instant.now().toString());
        op.put("payload", payload);
        Map<String, Object> push = Map.of("deviceId", device.get("id").asString(), "ops", List.of(op));
        Res sent = call("POST", "/sync/push", push, deviceHeader);
        assertThat(sent.status()).as(sent.raw().body()).isEqualTo(201);
        JsonNode result = sent.body().get("results").get(0);
        assertThat(result.get("status").asString()).as(sent.raw().body()).isEqualTo("applied");
        Res resent = call("POST", "/sync/push", push, deviceHeader);
        assertThat(resent.status()).as(resent.raw().body()).isEqualTo(201);
        assertThat(resent.body().get("results").get(0).get("status").asString()).isEqualTo("replayed");
        assertThat(resent.body().get("results").get(0).get("mapping").get("invoiceId").asString())
                .isEqualTo(result.get("mapping").get("invoiceId").asString());
        assertThat(usdPayments(t)).as("one online, one from the device").isEqualTo(2);
        Map<String, Object> kept = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT p.\"tenderRate\","
                        + " p.\"tenderRateId\", p.\"tenderRateReview\" FROM \"Payment\" p JOIN \"PaymentAllocation\" a ON"
                        + " a.\"paymentId\" = p.id WHERE a.\"invoiceId\" = ? AND p.\"tenderCurrencyId\" = ?")
                .params(result.get("mapping").get("invoiceId").asString(), t.usd()).query().singleRow());
        assertThat(dec(kept.get("tenderRate"))).as("the rate the till had").isEqualByComparingTo("4500");
        assertThat(kept.get("tenderRateId")).isEqualTo(oldRate);
        assertThat(kept.get("tenderRateReview")).as("listed for review").isEqualTo(Boolean.TRUE);
        assertThat(held(t, t.usdDrawer())[0]).isEqualByComparingTo("50");
        JsonNode report = report(t);
        assertThat(report.get("issues")).as(report.toString()).isEmpty();
        reconciles(t);
    }

    long usdPayments(Till t) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT count(*) FROM \"Payment\" WHERE"
                + " \"cashSessionId\" = ? AND \"tenderCurrencyId\" = ?").params(t.sessionId(), t.usd())
                .query(Long.class).single());
    }

    // ------------------------------------------------------------------ authorization, tenancy

    @Test
    @DisplayName("the report needs pos:reports and shows one company only")
    void reportIsGuardedAndScoped() {
        Till t = till();
        checkout(t, List.of(tender(t, t.usd(), 45000, 10), tender(t, null, 55000, 55000)), null);
        assertThat(call("GET", "/pos/reports/currency-reconciliation", null, (String) null).status()).isEqualTo(401);
        Books other = freshBooks();
        JsonNode theirs = okAs(other, 200, "GET", "/pos/reports/currency-reconciliation", null);
        assertThat(theirs.get("drawers")).as("another company sees none of these drawers").isEmpty();
        assertThat(theirs.get("shifts").get("rows")).isEmpty();
        assertThat(theirs.get("ok").asBoolean()).isTrue();
        JsonNode mine = report(t);
        assertThat(mine.get("drawers")).hasSize(2);
        assertThat(mine.get("baseCurrency").asString()).isEqualTo(t.base());
    }
}
