package com.inventoryerp.accounting.till;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.TillCurrencySwitch;
import com.inventoryerp.accounting.support.AccountingFixtures;
import com.inventoryerp.kernel.security.Permissions;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S106 (MC-1): the set-up of tills that take other currencies: accepted currencies, drawer accounts per register,
 * notes and coins, the refund pay-out setting and the installation's release switch. Nothing here moves money.
 */
class TillCurrencySetupIT extends AccountingFixtures {

    @Autowired
    TillCurrencySwitch gate;

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 6);
    }

    String refused(Books b, int status, String method, String path, Object body) {
        Res r = as(b, method, path, body);
        assertThat(r.status()).as(path + " " + r.raw().body()).isEqualTo(status);
        return r.raw().body();
    }

    /** A cash-flow account of {@code b}'s company; {@code ccy} null = the company's own currency. */
    String cashAccount(Books b, String type, String ccy) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "19" + sfx());
        body.put("name", "Till " + type + " " + sfx());
        body.put("accountType", type);
        if (ccy != null) {
            body.put("currencyId", ccy);
        }
        Res r = moneyAs(b, "POST", "/accounts/cash-flow", body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body().get("id").asString();
    }

    String register(Books b) {
        String s = sfx();
        return okAs(b, 201, "POST", "/cash-registers", Map.of("code", "MC-" + s, "name", "MC till " + s)).get("id")
                .asString();
    }

    static List<BigDecimal> faces(JsonNode list) {
        List<BigDecimal> out = new ArrayList<>();
        for (JsonNode n : list) {
            out.add(new BigDecimal((n.isObject() ? n.get("faceValue") : n).asString()));
        }
        return out;
    }

    static JsonNode byCode(JsonNode list, String code) {
        for (JsonNode n : list) {
            if (code.equals(n.get("currencyCode").asString())) {
                return n;
            }
        }
        return null;
    }

    void noRateApproval(Books b) {
        okAs(b, 200, "PUT", "/pos/till-rates/policy", Map.of("requireApproval", false));
    }

    @Test
    @DisplayName("a till currency starts active with two rates and change allowed; it is offered once it has a rate")
    void addCurrency() {
        Books b = freshBooks();
        String base = baseCurrency(b.org());
        String usd = testCurrency();
        String ugx = testCurrency();

        JsonNode till = okAs(b, 200, "GET", "/pos/till-currencies", null);
        assertThat(till.get("enabled").asBoolean()).isTrue();
        assertThat(till.get("baseCurrency").get("currencyCode").asString()).isEqualTo(base);
        assertThat(till.get("baseCurrency").get("denominations")).isNotEmpty();
        assertThat(till.get("currencies")).isEmpty();

        JsonNode saved = okAs(b, 200, "PUT", "/pos/till-currencies/" + usd, Map.of());
        assertThat(saved.get("currencyCode").asString()).isEqualTo(usd);
        assertThat(saved.get("isActive").asBoolean()).isTrue();
        assertThat(saved.get("rateMode").asString()).isEqualTo("buy_sell");
        assertThat(saved.get("allowChange").asBoolean()).isTrue();
        assertThat(saved.get("sortOrder").asInt()).isZero();
        assertThat(saved.get("ready").asBoolean()).as("no rate yet").isFalse();
        assertThat(saved.get("buy").isNull()).isTrue();
        assertThat(okAs(b, 200, "PUT", "/pos/till-currencies/" + ugx.toLowerCase(), Map.of("allowChange", false))
                .get("sortOrder").asInt()).as("the next currency goes after the first").isEqualTo(1);

        JsonNode setup = okAs(b, 200, "GET", "/pos/till-currencies/setup", null);
        assertThat(setup.get("requireRateApproval").asBoolean()).isTrue();
        assertThat(setup.get("currencies")).hasSize(2);
        assertThat(setup.get("currencies").get(0).get("currencyCode").asString()).isEqualTo(usd);
        assertThat(byCode(setup.get("currencies"), ugx).get("allowChange").asBoolean()).isFalse();
        assertThat(okAs(b, 200, "GET", "/pos/till-currencies", null).get("currencies"))
                .as("without a rate a currency is not offered to the till").isEmpty();

        // a rate, then a field left out of a later save keeps its value
        noRateApproval(b);
        okAs(b, 201, "POST", "/pos/till-rates", Map.of("currencyCode", usd, "buyRate", 4500, "sellRate", 4600,
                "reason", "Opening rate"));
        assertThat(okAs(b, 200, "PUT", "/pos/till-currencies/" + ugx, Map.of("sortOrder", 5)).get("allowChange")
                .asBoolean()).isFalse();
        JsonNode offered = okAs(b, 200, "GET", "/pos/till-currencies", null).get("currencies");
        assertThat(offered).hasSize(1);
        assertThat(offered.get(0).get("currencyCode").asString()).isEqualTo(usd);
        assertThat(offered.get(0).get("denominations")).isNotEmpty();
        assertThat(offered.get(0).has("hasDrawer")).as("no register was named").isFalse();
        assertThat(byCode(okAs(b, 200, "GET", "/pos/till-currencies/setup", null).get("currencies"), usd).get("ready")
                .asBoolean()).isTrue();

        // switched off for the company: kept in the set-up, no longer offered
        okAs(b, 200, "PUT", "/pos/till-currencies/" + usd, Map.of("isActive", false));
        assertThat(okAs(b, 200, "GET", "/pos/till-currencies", null).get("currencies")).isEmpty();
        assertThat(okAs(b, 200, "GET", "/pos/till-currencies/setup", null).get("currencies")).hasSize(2);
    }

    @Test
    @DisplayName("refused: the company's own currency, a currency not in the list, an unknown rate mode")
    void addCurrencyRefusals() {
        Books b = freshBooks();
        String ccy = testCurrency();
        assertThat(refused(b, 400, "PUT", "/pos/till-currencies/" + baseCurrency(b.org()), Map.of()))
                .contains("is the company's own currency; a till currency is another currency");
        assertThat(refused(b, 404, "PUT", "/pos/till-currencies/ZZ9", Map.of()))
                .contains("Currency ZZ9 is not in the currency list");
        assertThat(refused(b, 400, "PUT", "/pos/till-currencies/" + ccy, Map.of("rateMode", "floating")))
                .contains("rateMode");
        assertThat(refused(b, 400, "PUT", "/pos/till-currencies/" + ccy, Map.of("sortOrder", -1)))
                .contains("sortOrder must not be less than 0");
        assertThat(okAs(b, 200, "GET", "/pos/till-currencies/setup", null).get("currencies")).isEmpty();
    }

    @Test
    @DisplayName("a register's drawer for a currency is a cash account held in that currency")
    void drawers() {
        Books b = freshBooks();
        String usd = testCurrency();
        String other = testCurrency();
        String reg = register(b);
        String drawer = cashAccount(b, "cash", usd);
        String path = "/pos/till-currencies/" + usd + "/drawers/" + reg;

        assertThat(refused(b, 400, "PUT", path, Map.of("accountId", drawer)))
                .contains("is not one of the company's till currencies; add it first");
        okAs(b, 200, "PUT", "/pos/till-currencies/" + usd, Map.of());

        assertThat(refused(b, 400, "PUT", path, Map.of("accountId", cashAccount(b, "cash", null))))
                .contains("is not held in " + usd);
        assertThat(refused(b, 400, "PUT", path, Map.of("accountId", cashAccount(b, "cash", other))))
                .contains("is not held in " + usd);
        assertThat(refused(b, 400, "PUT", path, Map.of("accountId", cashAccount(b, "bank", usd))))
                .contains("A drawer account must be a cash account");
        assertThat(refused(b, 404, "PUT", path, Map.of("accountId", UUID.randomUUID().toString())))
                .contains("Account not found");
        assertThat(refused(b, 404, "PUT", "/pos/till-currencies/" + usd + "/drawers/" + UUID.randomUUID(),
                Map.of("accountId", drawer))).contains("Cash register not found");
        assertThat(refused(b, 400, "PUT", path, Map.of())).contains("accountId should not be empty");

        JsonNode set = okAs(b, 200, "PUT", path, Map.of("accountId", drawer));
        assertThat(set.get("cashRegisterId").asString()).isEqualTo(reg);
        assertThat(set.get("currencyCode").asString()).isEqualTo(usd);
        assertThat(set.get("accountId").asString()).isEqualTo(drawer);
        assertThat(okAs(b, 200, "PUT", path, Map.of("accountId", drawer)).get("id").asString())
                .as("saving the same account again changes nothing").isEqualTo(set.get("id").asString());
        assertThat(okAs(b, 200, "GET", "/pos/till-currencies/drawers", null)).hasSize(1);
        assertThat(okAs(b, 200, "GET", "/pos/till-currencies/drawers?cashRegisterId=" + register(b), null)).isEmpty();
        assertThat(byCode(okAs(b, 200, "GET", "/pos/till-currencies/setup", null).get("currencies"), usd)
                .get("drawerAccounts").asInt()).isEqualTo(1);

        // the till is told whether the register it runs on has a drawer for the currency
        noRateApproval(b);
        okAs(b, 201, "POST", "/pos/till-rates", Map.of("currencyCode", usd, "buyRate", 4500, "sellRate", 4600,
                "reason", "Opening rate"));
        assertThat(okAs(b, 200, "GET", "/pos/till-currencies?cashRegisterId=" + reg, null).get("currencies").get(0)
                .get("hasDrawer").asBoolean()).isTrue();
        assertThat(okAs(b, 200, "GET", "/pos/till-currencies?cashRegisterId=" + register(b), null).get("currencies")
                .get(0).get("hasDrawer").asBoolean()).isFalse();

        // an empty drawer account can be swapped; one that holds money of the currency cannot
        String second = cashAccount(b, "petty_cash", usd);
        assertThat(okAs(b, 200, "PUT", path, Map.of("accountId", second)).get("accountId").asString()).isEqualTo(second);
        String code = jdbc.sql("SELECT code FROM \"Account\" WHERE id = ?").param(second).query(String.class).single();
        postJe(b, "GEN", today(), usd, 4500, null, null, List.of(JeLine.dr(code, 25),
                JeLine.cr(accountCodeOfSection(b.org(), "revenue"), 25)));
        assertThat(refused(b, 400, "PUT", path, Map.of("accountId", drawer)))
                .contains("Drawer account " + code + " still holds " + usd + " 25; bank it before changing the account");
        assertThat(okAs(b, 200, "GET", "/pos/till-currencies/drawers?cashRegisterId=" + reg, null).get(0)
                .get("accountId").asString()).isEqualTo(second);
    }

    @Test
    @DisplayName("notes and coins are data: a starter list until saved, then the company's own list")
    void denominations() {
        Books b = freshBooks();
        String ccy = testCurrency();
        JsonNode starter = okAs(b, 200, "GET", "/pos/denominations/" + ccy, null);
        assertThat(starter.get("starter").asBoolean()).isTrue();
        assertThat(starter.get("decimals").asInt()).isEqualTo(2);
        assertThat(faces(starter.get("denominations"))).first().isEqualTo(new BigDecimal("1000"));
        long stored = inTenant(b.org(), b.ownerId(), () -> jdbc.sql("SELECT count(*) FROM \"CurrencyDenomination\" WHERE"
                + " \"organizationId\" = ?").param(b.org()).query(Long.class).single());
        assertThat(stored).as("reading the starter list stores nothing").isZero();

        String path = "/pos/denominations/" + ccy;
        JsonNode saved = okAs(b, 200, "PUT", path, Map.of("denominations", List.of(
                Map.of("faceValue", 100, "kind", "note"), Map.of("faceValue", 50, "kind", "note"),
                Map.of("faceValue", 0.25, "kind", "coin"), Map.of("faceValue", 2, "isActive", false))));
        assertThat(saved.get("starter").asBoolean()).isFalse();
        assertThat(faces(saved.get("denominations"))).containsExactly(new BigDecimal("100"), new BigDecimal("50"),
                new BigDecimal("2"), new BigDecimal("0.25"));
        assertThat(saved.get("denominations").get(0).get("kind").asString()).isEqualTo("note");
        assertThat(saved.get("denominations").get(2).get("isActive").asBoolean()).isFalse();

        // the saved list replaces the stored one
        JsonNode replaced = okAs(b, 200, "PUT", path, Map.of("denominations", List.of(Map.of("faceValue", 20),
                Map.of("faceValue", 100))));
        assertThat(faces(replaced.get("denominations"))).containsExactly(new BigDecimal("100"), new BigDecimal("20"));
        assertThat(replaced.get("denominations").get(0).get("kind").isNull()).isTrue();

        assertThat(refused(b, 400, "PUT", path, Map.of("denominations", List.of(Map.of("faceValue", 0.001)))))
                .contains(ccy + " amounts take at most 2 decimals");
        assertThat(refused(b, 400, "PUT", path, Map.of("denominations", List.of(Map.of("faceValue", 5),
                Map.of("faceValue", 5.0))))).contains("Face value 5 is listed twice");
        assertThat(refused(b, 400, "PUT", path, Map.of("denominations", List.of(Map.of("faceValue", 0)))))
                .contains("faceValue must be greater than zero");
        assertThat(refused(b, 400, "PUT", path, Map.of("denominations", List.of(Map.of("faceValue", 5, "isActive",
                false))))).contains("Keep at least one note or coin of " + ccy + " active");
        assertThat(refused(b, 400, "PUT", path, Map.of("denominations", List.of(Map.of("faceValue", 5, "kind",
                "token"))))).contains("kind");
        assertThat(refused(b, 400, "PUT", path, Map.of("denominations", List.of()))).contains("should not be empty");
        assertThat(refused(b, 404, "GET", "/pos/denominations/ZZ9", null)).contains("is not in the currency list");
        assertThat(faces(okAs(b, 200, "GET", path, null).get("denominations")))
                .as("a refused save changes nothing").containsExactly(new BigDecimal("100"), new BigDecimal("20"));

        // another company still has the starter list
        Books other = freshBooks();
        assertThat(okAs(other, 200, "GET", path, null).get("starter").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("adding a till currency stores editable starter notes for it and for the company's own currency")
    void starterRowsOnAdd() {
        Books b = freshBooks();
        String base = baseCurrency(b.org());
        String ccy = testCurrency();
        okAs(b, 200, "PUT", "/pos/denominations/" + ccy, Map.of("denominations", List.of(Map.of("faceValue", 7))));
        okAs(b, 200, "PUT", "/pos/till-currencies/" + ccy, Map.of());
        assertThat(faces(okAs(b, 200, "GET", "/pos/denominations/" + ccy, null).get("denominations")))
                .as("a list the company already saved is kept").containsExactly(new BigDecimal("7"));
        JsonNode own = okAs(b, 200, "GET", "/pos/denominations/" + base, null);
        assertThat(own.get("starter").asBoolean()).isFalse();
        assertThat(own.get("denominations")).isNotEmpty();

        // only active notes reach the till
        noRateApproval(b);
        okAs(b, 201, "POST", "/pos/till-rates", Map.of("currencyCode", ccy, "buyRate", 10, "sellRate", 11, "reason",
                "Opening rate"));
        okAs(b, 200, "PUT", "/pos/denominations/" + ccy, Map.of("denominations", List.of(Map.of("faceValue", 7),
                Map.of("faceValue", 3, "isActive", false))));
        assertThat(faces(okAs(b, 200, "GET", "/pos/till-currencies", null).get("currencies").get(0)
                .get("denominations"))).containsExactly(new BigDecimal("7"));
    }

    @Test
    @DisplayName("refund pay-out policies: base currency only until the company allows more; the default is one of them")
    void refundPolicySetting() {
        Books b = freshBooks();
        JsonNode mc = okAs(b, 200, "GET", "/pos/settings", null).get("multiCurrency");
        assertThat(mc.get("defaultRefundPolicy").asString()).isEqualTo("base_original");
        assertThat(mc.get("refundPolicies")).hasSize(1);

        okAs(b, 200, "PATCH", "/pos/settings", Map.of("multiCurrency", Map.of("refundPolicies",
                List.of("tender_original", "base_original"))));
        mc = okAs(b, 200, "GET", "/pos/settings", null).get("multiCurrency");
        assertThat(mc.get("refundPolicies").get(0).asString()).isEqualTo("base_original");
        assertThat(mc.get("refundPolicies").get(1).asString()).isEqualTo("tender_original");
        assertThat(mc.get("defaultRefundPolicy").asString()).isEqualTo("base_original");

        // a patch that names only the default keeps the allowed list
        okAs(b, 200, "PATCH", "/pos/settings", Map.of("multiCurrency", Map.of("defaultRefundPolicy",
                "tender_original")));
        mc = okAs(b, 200, "GET", "/pos/settings", null).get("multiCurrency");
        assertThat(mc.get("refundPolicies")).hasSize(2);
        assertThat(mc.get("defaultRefundPolicy").asString()).isEqualTo("tender_original");

        assertThat(refused(b, 400, "PATCH", "/pos/settings", Map.of("multiCurrency", Map.of("defaultRefundPolicy",
                "tender_current")))).contains("must be one of the allowed refund policies: base_original, tender_original");
        assertThat(refused(b, 400, "PATCH", "/pos/settings", Map.of("multiCurrency", Map.of("refundPolicies",
                List.of("market_rate"))))).contains("refundPolicies");
        assertThat(refused(b, 400, "PATCH", "/pos/settings", Map.of("multiCurrency", Map.of("refundPolicies",
                List.of())))).contains("multiCurrency.refundPolicies should not be empty");
        assertThat(okAs(b, 200, "GET", "/pos/settings", null).get("multiCurrency").get("defaultRefundPolicy")
                .asString()).as("a refused patch changes nothing").isEqualTo("tender_original");
    }

    @Test
    @DisplayName("after how many hours a till calls a rate old: 24 until the company says else, 0 for never")
    void rateGetsOld() {
        Books b = freshBooks();
        assertThat(okAs(b, 200, "GET", "/pos/settings", null).get("multiCurrency").get("rateOldAfterHours").asInt())
                .isEqualTo(24);
        okAs(b, 200, "PATCH", "/pos/settings", Map.of("multiCurrency", Map.of("refundPolicies",
                List.of("base_original", "tender_original"))));
        for (int hours : new int[] {12, 0}) {
            okAs(b, 200, "PATCH", "/pos/settings", Map.of("multiCurrency", Map.of("rateOldAfterHours", hours)));
            JsonNode mc = okAs(b, 200, "GET", "/pos/settings", null).get("multiCurrency");
            assertThat(mc.get("rateOldAfterHours").asInt()).isEqualTo(hours);
            assertThat(mc.get("refundPolicies")).as("the other settings stay").hasSize(2);
        }
        for (int hours : new int[] {-1, 721}) {
            assertThat(refused(b, 400, "PATCH", "/pos/settings", Map.of("multiCurrency", Map.of("rateOldAfterHours",
                    hours)))).contains("multiCurrency.rateOldAfterHours must not be");
        }
        assertThat(okAs(b, 200, "GET", "/pos/settings", null).get("multiCurrency").get("rateOldAfterHours").asInt())
                .as("a refused patch changes nothing").isZero();
    }

    @Test
    @DisplayName("a company's till currencies, drawers and notes are its own")
    void tenantIsolation() {
        Books a = freshBooks();
        Books b = freshBooks();
        String ccy = testCurrency();
        okAs(a, 200, "PUT", "/pos/till-currencies/" + ccy, Map.of());
        String reg = register(a);
        String drawer = cashAccount(a, "cash", ccy);
        okAs(a, 200, "PUT", "/pos/till-currencies/" + ccy + "/drawers/" + reg, Map.of("accountId", drawer));

        assertThat(okAs(b, 200, "GET", "/pos/till-currencies/setup", null).get("currencies")).isEmpty();
        assertThat(okAs(b, 200, "GET", "/pos/till-currencies/drawers", null)).isEmpty();
        okAs(b, 200, "PUT", "/pos/till-currencies/" + ccy, Map.of());
        assertThat(refused(b, 404, "PUT", "/pos/till-currencies/" + ccy + "/drawers/" + reg, Map.of("accountId",
                cashAccount(b, "cash", ccy)))).contains("Cash register not found");
        assertThat(refused(b, 404, "PUT", "/pos/till-currencies/" + ccy + "/drawers/" + register(b),
                Map.of("accountId", drawer))).contains("Account not found");
        assertThat(okAs(a, 200, "GET", "/pos/till-currencies/drawers", null)).hasSize(1);
    }

    @Test
    @DisplayName("only the right permission sets tills up: a cashier reads the till view and nothing else")
    void permissions() {
        String cashier = tokenHolding(Permissions.POS__CHECKOUT);
        assertThat(call("GET", "/pos/till-currencies", null, cashier).status()).isEqualTo(200);
        assertThat(call("GET", "/pos/till-currencies/setup", null, cashier).status()).isEqualTo(403);
        assertThat(call("GET", "/pos/till-rates/history", null, cashier).status()).isEqualTo(403);
        assertThat(call("POST", "/pos/till-rates", Map.of("currencyCode", "USD", "buyRate", 1, "reason",
                "A cashier's rate"), cashier).status()).isEqualTo(403);
        assertThat(call("PUT", "/pos/till-rates/policy", Map.of("requireApproval", false), cashier).status())
                .isEqualTo(403);
        assertThat(call("PUT", "/pos/till-currencies/USD", Map.of(), cashier).status()).isEqualTo(403);
        assertThat(call("PUT", "/pos/denominations/USD", Map.of("denominations", List.of(Map.of("faceValue", 1))),
                cashier).status()).isEqualTo(403);
        // entering a rate does not carry the right to approve one, nor to switch the second person off
        String rateClerk = tokenHolding(Permissions.CURRENCY__UPDATE, Permissions.CURRENCY__READ);
        assertThat(call("POST", "/currencies/rates/" + UUID.randomUUID() + "/approve", null, rateClerk).status())
                .isEqualTo(403);
        assertThat(call("PUT", "/pos/till-rates/policy", Map.of("requireApproval", false), rateClerk).status())
                .isEqualTo(403);
    }

    @Test
    @DisplayName("release switch off: nothing can be set up and tills are told of no currency")
    void switchedOff() {
        Books b = freshBooks();
        String ccy = testCurrency();
        String reg = register(b);
        String drawer = cashAccount(b, "cash", ccy);
        noRateApproval(b);
        okAs(b, 200, "PUT", "/pos/till-currencies/" + ccy, Map.of());
        okAs(b, 201, "POST", "/pos/till-rates", Map.of("currencyCode", ccy, "buyRate", 10, "sellRate", 11, "reason",
                "Opening rate"));
        assertThat(okAs(b, 200, "GET", "/pos/till-currencies", null).get("currencies")).hasSize(1);

        gate.set(false);
        try {
            String off = "Taking payment in other currencies is not switched on for this installation";
            JsonNode till = okAs(b, 200, "GET", "/pos/till-currencies", null);
            assertThat(till.get("enabled").asBoolean()).isFalse();
            assertThat(till.get("currencies")).isEmpty();
            assertThat(till.get("baseCurrency").get("currencyCode").asString()).isEqualTo(baseCurrency(b.org()));
            assertThat(okAs(b, 200, "GET", "/pos/till-currencies/setup", null).get("enabled").asBoolean()).isFalse();
            assertThat(refused(b, 409, "PUT", "/pos/till-currencies/" + ccy, Map.of("isActive", true))).contains(off);
            assertThat(refused(b, 409, "POST", "/pos/till-rates", Map.of("currencyCode", ccy, "buyRate", 12,
                    "sellRate", 13, "reason", "While switched off"))).contains(off);
            assertThat(refused(b, 409, "PUT", "/pos/till-currencies/" + ccy + "/drawers/" + reg, Map.of("accountId",
                    drawer))).contains(off);
        } finally {
            gate.set(true);
        }
        assertThat(okAs(b, 200, "GET", "/pos/till-currencies", null).get("currencies")).hasSize(1);
    }
}
