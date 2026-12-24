package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.common.OfflineReplay;
import com.inventoryerp.pos.application.PosInvoiceService;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S106 through the sync: what a phone did at the till is booked as it happened, whether it knows of other currencies
 * or not. An older phone counts one drawer at the close and names no pay-out rule for a refund; neither may leave its
 * work unposted, nor book money that did not move.
 */
class PosTillCurrencySyncIT extends PosTillCurrencyFixtures {

    @Autowired
    PosInvoiceService billing;

    record Phone(String id, String token) {}

    int seq;

    Phone phone(Till t) {
        JsonNode d = okAs(t.b(), 201, "POST", "/sync/devices/register", Map.of("name", "Phone " + sfx(), "platform",
                "android"));
        return new Phone(d.get("id").asString(), d.get("deviceToken").asString());
    }

    JsonNode applied(Till t, Phone phone, String type, Map<String, Object> payload) {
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
        JsonNode result = r.body().get("results").get(0);
        assertThat(result.get("status").asString()).as(result.toString()).isEqualTo("applied");
        return result;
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
