package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.pos.application.PosReceiptsService;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * Owner request 2026-12-26: receipts and bills repeat their total in a second currency, chosen in Company Settings.
 */
class PosReceiptEquivalentIT extends PosTillCurrencyFixtures {

    @Autowired
    PosReceiptsService receipts;

    JsonNode choose(Till t, String code) {
        return okAs(t.b(), 200, "PUT", "/settings/company", Map.of("receiptCurrencyCode", code));
    }

    String paper(Till t, Supplier<String> text) {
        return inTenant(t.b().org(), t.b().ownerId(), text).replaceAll("[ ]+", " ");
    }

    String soldFor100000(Till t) {
        return checkout(t, List.of(tender("cash", 100000)), null).get("invoiceId").asString();
    }

    @Test
    @DisplayName("nothing is printed until a currency is chosen; then every paper has it under the total, until it is off")
    void chosenInCompanySettings() {
        Till t = till();
        String id = soldFor100000(t);
        assertThat(okAs(t.b(), 200, "GET", "/settings/company", null).get("receiptCurrencyCode").isNull()).isTrue();
        assertThat(paper(t, () -> receipts.buildTextReceipt(id))).doesNotContain(t.usd());
        assertThat(okAs(t.b(), 200, "GET", "/pos/settings", null).get("receipt").get("equivalent").isNull()).isTrue();

        assertThat(choose(t, t.usd()).get("receiptCurrencyCode").asString()).isEqualTo(t.usd());
        String second = soldFor100000(t);
        String row = "100,000\nIn " + t.usd() + " (at 4,500): " + t.usd() + " 22.22\n";
        assertThat(paper(t, () -> receipts.buildTextReceipt(second))).contains("TOTAL: " + t.base() + " " + row);
        assertThat(paper(t, () -> receipts.buildTextBill(second, false))).contains("TOTAL DUE: " + t.base() + " " + row);
        assertThat(paper(t, () -> receipts.buildHtmlReceipt(second))).contains(row.strip().replace("\n", "<br>"));
        JsonNode till = okAs(t.b(), 200, "GET", "/pos/settings", null).get("receipt").get("equivalent");
        assertThat(till.get("currency").asString()).isEqualTo(t.usd());
        assertThat(till.get("rate").asDouble()).isEqualTo(4500);
        assertThat(till.get("decimals").asInt()).isEqualTo(2);

        // another setting saved without this one leaves it alone
        okAs(t.b(), 200, "PUT", "/settings/company", Map.of("fiscalYearStartMonth", 1));
        assertThat(paper(t, () -> receipts.buildTextReceipt(second))).contains(row);
        assertThat(choose(t, "").get("receiptCurrencyCode").isNull()).isTrue();
        assertThat(paper(t, () -> receipts.buildTextReceipt(second))).doesNotContain(t.usd());
    }

    @Test
    @DisplayName("a phone gets the currency and its rate with every settings pull, and an empty row when there is none")
    void whatAPhoneGets() {
        Till t = till();
        String device = okAs(t.b(), 201, "POST", "/sync/devices/register", Map.of("name", "Phone", "platform", "android"))
                .get("deviceToken").asString();
        assertThat(pulled(device).isEmpty()).isTrue();
        choose(t, t.usd());
        JsonNode value = pulled(device);
        assertThat(value.get("currency").asString()).isEqualTo(t.usd());
        assertThat(value.get("rate").asDouble()).isEqualTo(4500);
        assertThat(value.get("decimals").asInt()).isEqualTo(2);
        choose(t, "");
        assertThat(pulled(device).isEmpty()).isTrue();
    }

    /** The value of the one row a phone is sent. */
    JsonNode pulled(String device) {
        Res r = call("GET", "/sync/pull?scopes=settings", null, Map.of("X-Device-Token", device));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        List<JsonNode> rows = r.body().get("data").get("settings").valueStream()
                .filter(x -> "pos.receiptEquivalent".equals(x.get("key").asString())).toList();
        assertThat(rows).hasSize(1);
        return rows.getFirst().get("value");
    }

    @Test
    @DisplayName("a reprint keeps the rate of the sale; the next sale has the new one")
    void theRateOfTheSale() {
        Till t = till();
        choose(t, t.usd());
        String before = soldFor100000(t);
        tillRate(t.b(), t.usd(), "5000", "5100");
        String after = soldFor100000(t);
        assertThat(paper(t, () -> receipts.buildTextReceipt(before, true, null))).contains("(at 4,500)", "22.22");
        assertThat(paper(t, () -> receipts.buildTextReceipt(after))).contains("(at 5,000)", "20.00");
    }

    @Test
    @DisplayName("a currency the tills do not take uses the company's exchange rate, and prints nothing without one")
    void theExchangeRate() {
        Till t = till();
        String other = testCurrency();
        choose(t, other);
        String early = soldFor100000(t);
        assertThat(paper(t, () -> receipts.buildTextReceipt(early))).doesNotContain(other);
        okAs(t.b(), 201, "POST", "/currencies/rates", Map.of("fromCode", other, "toCode", t.base(), "asOf",
                Instant.now().minus(2, ChronoUnit.DAYS).toString(), "rate", 4000.5));
        assertThat(paper(t, () -> receipts.buildTextReceipt(early))).contains("In " + other + " (at 4,000.5): " + other
                + " 25.00");
    }

    @Test
    @DisplayName("an unknown currency and the company's own are refused")
    void refusals() {
        Till t = till();
        assertThat(as(t.b(), "PUT", "/settings/company", Map.of("receiptCurrencyCode", "ZZZ")).raw().body())
                .contains("Unknown receipt currency ZZZ");
        assertThat(as(t.b(), "PUT", "/settings/company", Map.of("receiptCurrencyCode", t.base())).raw().body())
                .contains("must differ from the base currency");
    }

    @Test
    @DisplayName("a chosen currency that was switched off since does not stop the other settings from being saved")
    void switchedOffSince() {
        Till t = till();
        String other = testCurrency();
        choose(t, other);
        jdbc.sql("UPDATE \"Currency\" SET \"isActive\" = false WHERE code = ?").param(other).update();
        JsonNode saved = okAs(t.b(), 200, "PUT", "/settings/company", Map.of("receiptCurrencyCode", other,
                "fiscalYearStartMonth", 7));
        assertThat(saved.get("fiscalYearStartMonth").asInt()).isEqualTo(7);
        assertThat(choose(t, "").get("receiptCurrencyCode").isNull()).isTrue();
    }
}
