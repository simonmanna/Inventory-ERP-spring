package com.inventoryerp.accounting.till;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.accounting.application.TillRateService;
import com.inventoryerp.accounting.support.AccountingFixtures;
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
 * ADR-S106 (MC-1): till rates. Two rates per currency, entered with a reason and decided together; a second person by
 * default; never overwritten; in force from the stated time or the approval, whichever is later.
 */
class TillRateIT extends AccountingFixtures {

    @Autowired
    TillRateService tillRates;

    record Shop(Books b, String base, String ccy) {}

    /** A fresh company with one till currency; without {@code secondPerson} a rate is in force as entered. */
    Shop shop(boolean secondPerson) {
        Books b = freshBooks();
        String ccy = testCurrency();
        if (!secondPerson) {
            okAs(b, 200, "PUT", "/pos/till-rates/policy", Map.of("requireApproval", false));
        }
        okAs(b, 200, "PUT", "/pos/till-currencies/" + ccy, Map.of());
        return new Shop(b, baseCurrency(b.org()), ccy);
    }

    Map<String, Object> rate(Shop s, Object buy, Object sell, String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("currencyCode", s.ccy());
        body.put("buyRate", buy);
        if (sell != null) {
            body.put("sellRate", sell);
        }
        if (reason != null) {
            body.put("reason", reason);
        }
        return body;
    }

    JsonNode enter(Shop s, Object buy, Object sell, String reason) {
        return okAs(s.b(), 201, "POST", "/pos/till-rates", rate(s, buy, sell, reason));
    }

    String refused(Shop s, int status, Map<String, Object> body) {
        Res r = as(s.b(), "POST", "/pos/till-rates", body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(status);
        return r.raw().body();
    }

    /** Another user with the owner's role (Administrator: every permission). */
    String secondAdmin(Books b) {
        String role = jdbc.sql("SELECT ur.\"A\" FROM \"_UserRoles\" ur WHERE ur.\"B\" = ? LIMIT 1").param(b.ownerId())
                .query(String.class).single();
        String email = "till-checker-" + UUID.randomUUID().toString().substring(0, 8) + "@" + b.code() + ".test";
        createUser(b.org(), email, "Checker@12345", role);
        return login(b.code(), email, "Checker@12345");
    }

    List<String> auditActions(Books b, String entityId) {
        return inTenant(b.org(), b.ownerId(), () -> jdbc.sql("SELECT action::text FROM \"AuditLog\" WHERE"
                + " \"organizationId\" = ? AND entity = 'CurrencyRate' AND \"entityId\" = ? ORDER BY"
                + " \"createdAt\", id").params(b.org(), entityId).query(String.class).list());
    }

    JsonNode tillCurrency(Shop s) {
        for (JsonNode c : okAs(s.b(), 200, "GET", "/pos/till-currencies", null).get("currencies")) {
            if (s.ccy().equals(c.get("currencyCode").asString())) {
                return c;
            }
        }
        return null;
    }

    static BigDecimal dec(JsonNode n) {
        return n == null || n.isNull() ? null : new BigDecimal(n.asString());
    }

    @Test
    @DisplayName("a rate for each direction is entered together and the till is told both, with their row ids")
    void buyAndSell() {
        Shop s = shop(false);
        assertThat(tillCurrency(s)).as("no rate yet: the till is not offered the currency").isNull();

        JsonNode r = enter(s, 4500, 4600, "Opening rate");
        assertThat(r.get("status").asString()).isEqualTo("approved");
        assertThat(r.get("baseCurrency").asString()).isEqualTo(s.base());

        JsonNode c = tillCurrency(s);
        assertThat(c).isNotNull();
        assertThat(dec(c.get("buy").get("rate"))).isEqualByComparingTo("4500");
        assertThat(dec(c.get("sell").get("rate"))).isEqualByComparingTo("4600");
        assertThat(c.get("buy").get("rateId").asString()).isEqualTo(r.get("buy").get("id").asString());
        assertThat(c.get("sell").get("rateId").asString()).isEqualTo(r.get("sell").get("id").asString());
        assertThat(c.get("rateMode").asString()).isEqualTo("buy_sell");
    }

    @Test
    @DisplayName("one rate for both directions: the sell side is the buy rate, and a different sell rate is refused")
    void singleRate() {
        Shop s = shop(false);
        okAs(s.b(), 200, "PUT", "/pos/till-currencies/" + s.ccy(), Map.of("rateMode", "single"));
        JsonNode r = enter(s, 4500, null, "One rate at this shop");
        assertThat(r.get("sell").isNull()).isTrue();
        JsonNode c = tillCurrency(s);
        assertThat(dec(c.get("sell").get("rate"))).isEqualByComparingTo("4500");
        assertThat(c.get("sell").get("rateId").asString()).isEqualTo(c.get("buy").get("rateId").asString());
        assertThat(refused(s, 400, rate(s, 4500, 4600, "Two rates"))).contains("uses one rate for both directions");

        // back to two rates: until a pair is entered, the buy rate still serves both directions
        okAs(s.b(), 200, "PUT", "/pos/till-currencies/" + s.ccy(), Map.of("rateMode", "buy_sell"));
        assertThat(dec(tillCurrency(s).get("sell").get("rate"))).isEqualByComparingTo("4500");
        assertThat(refused(s, 400, rate(s, 4500, null, "Forgot the sell rate"))).contains("sellRate");
    }

    @Test
    @DisplayName("by default a second person approves: pending is not used, the enterer cannot decide, both sides follow")
    void secondPerson() {
        Shop s = shop(true);
        assertThat(okAs(s.b(), 200, "GET", "/pos/till-rates/policy", null).get("requireApproval").asBoolean()).isTrue();
        JsonNode r = enter(s, 4500, 4600, "Opening rate");
        assertThat(r.get("status").asString()).isEqualTo("pending");
        assertThat(tillCurrency(s)).as("a pending rate is not in force").isNull();
        String buyId = r.get("buy").get("id").asString();

        Res self = as(s.b(), "POST", "/currencies/rates/" + buyId + "/approve", null);
        assertThat(self.status()).as(self.raw().body()).isEqualTo(403);
        assertThat(self.raw().body()).contains("You cannot approve or reject an exchange rate you entered");

        String checker = secondAdmin(s.b());
        Res ok = call("POST", "/currencies/rates/" + buyId + "/approve", null, checker);
        assertThat(ok.status()).as(ok.raw().body()).isEqualTo(200);

        JsonNode history = okAs(s.b(), 200, "GET", "/pos/till-rates/history?currencyCode=" + s.ccy(), null);
        assertThat(history).hasSize(2);
        for (JsonNode h : history) {
            assertThat(h.get("status").asString()).as("the rate entered with it is decided with it").isEqualTo("approved");
            assertThat(h.get("enteredBy").asString()).isEqualTo(s.b().ownerId());
            assertThat(h.get("approvedBy").asString()).isNotEqualTo(s.b().ownerId());
            Instant from = Instant.parse(h.get("effectiveAt").asString());
            Instant since = Instant.parse(h.get("inForceSince").asString());
            assertThat(since).as("in force from the approval, which came after the stated time").isAfterOrEqualTo(from);
            assertThat(since).isEqualTo(Instant.parse(h.get("approvedAt").asString()));
        }
        JsonNode c = tillCurrency(s);
        assertThat(dec(c.get("buy").get("rate"))).isEqualByComparingTo("4500");
        assertThat(dec(c.get("sell").get("rate"))).isEqualByComparingTo("4600");

        // the audit log has the entry and the decision of both rows
        String sellId = r.get("sell").get("id").asString();
        for (String id : new String[] {buyId, sellId}) {
            assertThat(auditActions(s.b(), id)).as("audit of " + id).containsExactly("create", "approve");
        }
    }

    @Test
    @DisplayName("an older pending rate cannot be approved over a newer approved one; it can be rejected")
    void olderPending() {
        Shop s = shop(true);
        String checker = secondAdmin(s.b());
        String first = enter(s, 4500, 4600, "Morning rate").get("buy").get("id").asString();
        String second = enter(s, 4700, 4800, "Rate after the bank moved").get("sell").get("id").asString();
        assertThat(call("POST", "/currencies/rates/" + second + "/approve", null, checker).status()).isEqualTo(200);

        Res late = call("POST", "/currencies/rates/" + first + "/approve", null, checker);
        assertThat(late.status()).as(late.raw().body()).isEqualTo(409);
        assertThat(late.raw().body()).contains("A newer rate for " + s.ccy() + " is already approved");
        assertThat(call("POST", "/currencies/rates/" + first + "/reject", null, checker).status()).isEqualTo(200);
        assertThat(dec(tillCurrency(s).get("buy").get("rate"))).isEqualByComparingTo("4700");
    }

    @Test
    @DisplayName("history keeps every rate with the one it replaced, who and why; a till rate cannot be edited or deleted")
    void neverOverwritten() {
        Shop s = shop(false);
        enter(s, 4500, 4600, "Opening rate");
        enter(s, 4700, 4800, "Market moved");
        JsonNode h = okAs(s.b(), 200, "GET", "/pos/till-rates/history?currencyCode=" + s.ccy(), null);
        assertThat(h).hasSize(4);
        assertThat(h.get(0).get("side").asString()).isEqualTo("buy");
        assertThat(dec(h.get(0).get("rate"))).isEqualByComparingTo("4700");
        assertThat(dec(h.get(0).get("previousRate"))).isEqualByComparingTo("4500");
        assertThat(h.get(0).get("reason").asString()).isEqualTo("Market moved");
        assertThat(h.get(0).get("enteredBy").asString()).isEqualTo(s.b().ownerId());
        assertThat(h.get(0).get("enteredAt").isNull()).isFalse();
        assertThat(dec(h.get(1).get("rate"))).isEqualByComparingTo("4800");
        assertThat(dec(h.get(1).get("previousRate"))).isEqualByComparingTo("4600");
        assertThat(dec(h.get(2).get("rate"))).isEqualByComparingTo("4500");
        assertThat(h.get(2).get("previousRate").isNull()).as("the first rate replaced nothing").isTrue();
        assertThat(dec(tillCurrency(s).get("buy").get("rate"))).isEqualByComparingTo("4700");

        String id = h.get(2).get("id").asString();
        assertThatThrownBy(() -> inTenant(s.b().org(), s.b().ownerId(),
                () -> jdbc.sql("UPDATE \"CurrencyRate\" SET rate = 1 WHERE id = ?").param(id).update()))
                .hasMessageContaining("is a till rate and cannot be updated; enter a new rate instead");
        assertThatThrownBy(() -> inTenant(s.b().org(), s.b().ownerId(),
                () -> jdbc.sql("DELETE FROM \"CurrencyRate\" WHERE id = ?").param(id).update()))
                .hasMessageContaining("is a till rate and cannot be deleted; enter a new rate instead");

        // the general rate route, which replaces a row with the same pair, time and type, refuses the till types
        Res general = as(s.b(), "POST", "/currencies/rates", Map.of("fromCode", s.ccy(), "toCode", s.base(), "asOf",
                today(), "rate", 1, "rateType", "till_buy"));
        assertThat(general.status()).as(general.raw().body()).isEqualTo(400);
        assertThat(okAs(s.b(), 200, "GET", "/pos/till-rates/history?currencyCode=" + s.ccy(), null)).hasSize(4);
    }

    @Test
    @DisplayName("a rate applies from its stated time: a later one is not in force yet, and none can start in the past")
    void effectiveTime() {
        Shop s = shop(false);
        Instant later = Instant.now().plusSeconds(3600);
        Map<String, Object> body = rate(s, 4500, 4600, "From the next hour");
        body.put("effectiveAt", later.toString());
        okAs(s.b(), 201, "POST", "/pos/till-rates", body);
        assertThat(tillCurrency(s)).as("not in force before its time").isNull();
        TillRateService.Pair then = inTenant(s.b().org(), s.b().ownerId(),
                () -> tillRates.inForce(s.ccy(), later.plusSeconds(60), false));
        assertThat(then).isNotNull();
        assertThat(then.buy().rate()).isEqualByComparingTo("4500");
        assertThat(then.sell().rate()).isEqualByComparingTo("4600");

        Map<String, Object> past = rate(s, 4400, 4500, "Yesterday's rate");
        past.put("effectiveAt", Instant.now().minusSeconds(3600).toString());
        assertThat(refused(s, 400, past)).contains("A till rate cannot start in the past");
        Map<String, Object> garbled = rate(s, 4400, 4500, "Not a time");
        garbled.put("effectiveAt", "next tuesday");
        assertThat(refused(s, 400, garbled)).contains("effectiveAt must be a valid ISO 8601 date string");
    }

    @Test
    @DisplayName("refused: a sell rate below the buy rate, no reason, a zero rate, the company's own currency, an unknown one")
    void validation() {
        Shop s = shop(false);
        assertThat(refused(s, 400, rate(s, 4600, 4500, "Wrong way round")))
                .contains("The rate for giving change (4500) cannot be lower than the rate for taking payment (4600)");
        assertThat(refused(s, 400, rate(s, 4500, 4600, null))).contains("reason should not be empty");
        assertThat(refused(s, 400, rate(s, 4500, 4600, "ok"))).contains("Give the reason for the new rate");
        assertThat(refused(s, 400, rate(s, 0, 4600, "Zero"))).contains("buyRate must be greater than zero");
        assertThat(refused(s, 400, rate(s, new BigDecimal("4500.123456789"), 4600, "Too fine")))
                .contains("buyRate takes at most 8 decimals");

        Map<String, Object> own = rate(s, 1, 1, "Own currency");
        own.put("currencyCode", s.base());
        assertThat(refused(s, 400, own)).contains("is not one of the company's till currencies");
        Map<String, Object> other = rate(s, 10, 11, "Not a till currency");
        other.put("currencyCode", testCurrency());
        assertThat(refused(s, 400, other)).contains("is not one of the company's till currencies; add it first");
        assertThat(okAs(s.b(), 200, "GET", "/pos/till-rates/history", null)).isEmpty();
    }

    @Test
    @DisplayName("a company sees and decides only its own till rates")
    void tenantIsolation() {
        Shop a = shop(true);
        Shop b = shop(true);
        String id = enter(a, 4500, 4600, "Company A's rate").get("buy").get("id").asString();
        assertThat(okAs(b.b(), 200, "GET", "/pos/till-rates/history", null)).isEmpty();
        assertThat(okAs(b.b(), 200, "GET", "/pos/till-rates/history?currencyCode=" + a.ccy(), null)).isEmpty();
        Res r = as(b.b(), "POST", "/currencies/rates/" + id + "/approve", null);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(404);
        okAs(b.b(), 200, "PUT", "/pos/till-rates/policy", Map.of("requireApproval", false));
        assertThat(okAs(a.b(), 200, "GET", "/pos/till-rates/policy", null).get("requireApproval").asBoolean())
                .as("another company's policy never applies").isTrue();
    }
}
