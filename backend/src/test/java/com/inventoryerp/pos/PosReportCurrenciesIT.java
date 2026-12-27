package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Owner request 2026-12-27: the POS reports can be read in each currency the company has a rate for. */
class PosReportCurrenciesIT extends PosTillCurrencyFixtures {

    JsonNode list(Till t, LocalDate toDate) {
        return okAs(t.b(), 200, "GET", "/pos/reports/currencies?toDate=" + toDate, null);
    }

    static JsonNode of(JsonNode list, String code) {
        List<JsonNode> found = list.get("currencies").valueStream().filter(c -> code.equals(c.get("code").asString()))
                .toList();
        assertThat(found).as(code + " in " + list).hasSize(1);
        return found.getFirst();
    }

    LocalDate today(Till t) {
        String zone = jdbc.sql("SELECT timezone FROM \"Organization\" WHERE id = ?").param(t.b().org()).query(String.class)
                .single();
        return LocalDate.ofInstant(Instant.now().minus(6, ChronoUnit.HOURS), ZoneId.of(zone));
    }

    @Test
    @DisplayName("the tills' rate comes first; for days before the first rate the one of now is named as such")
    void theTillRate() {
        Till t = till();
        JsonNode list = list(t, today(t));
        assertThat(list.get("baseCurrency").asString()).isEqualTo(t.base());
        assertThat(list.get("currencies").valueStream().map(c -> c.get("code").asString())).doesNotContain(t.base());
        JsonNode usd = of(list, t.usd());
        assertThat(usd.get("rate").asString()).isEqualTo("4500");
        assertThat(usd.get("decimals").asInt()).isEqualTo(2);
        assertThat(usd.get("current").asBoolean()).isFalse();

        JsonNode early = of(list(t, today(t).minusYears(3)), t.usd());
        assertThat(early.get("rate").asString()).isEqualTo("4500");
        assertThat(early.get("current").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("a currency the tills do not take has the company's rate of the report's last day; one without a rate is left out")
    void theRateOfTheLastDay() {
        Till t = till();
        String other = testCurrency();
        assertThat(list(t, today(t)).get("currencies").valueStream().map(c -> c.get("code").asString()))
                .doesNotContain(other);
        rate(t, other, 20, "4000.5");
        rate(t, other, 4, "4100");
        assertThat(of(list(t, today(t)), other).get("rate").asString()).isEqualTo("4100");
        assertThat(of(list(t, today(t).minusDays(10)), other).get("rate").asString()).isEqualTo("4000.5");
        assertThat(of(list(t, today(t).minusDays(10)), other).get("current").asBoolean()).isFalse();
        assertThat(of(list(t, today(t).minusDays(40)), other).get("current").asBoolean()).isTrue();
    }

    void rate(Till t, String code, int daysAgo, String rate) {
        okAs(t.b(), 201, "POST", "/currencies/rates", Map.of("fromCode", code, "toCode", t.base(), "asOf",
                Instant.now().minus(daysAgo, ChronoUnit.DAYS).toString(), "rate", new java.math.BigDecimal(rate)));
    }

    @Test
    @DisplayName("needs the right to the reports, and no right to the currencies")
    void rights() {
        String path = "/pos/reports/currencies?toDate=" + LocalDate.now();
        assertThat(call("GET", path, null, tokenHolding("pos:reports")).status()).isEqualTo(200);
        assertThat(call("GET", path, null, tokenHolding("currency:read")).status()).isEqualTo(403);
        assertThat(call("GET", "/pos/reports/currencies?toDate=31-12", null, tokenHolding("pos:reports")).status())
                .isEqualTo(400);
    }
}
