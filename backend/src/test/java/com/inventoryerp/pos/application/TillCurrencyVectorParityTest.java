package com.inventoryerp.pos.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.accounting.application.TillTenderService;
import com.inventoryerp.invoicing.application.DocumentBuilderService;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * ADR-S106: the test cases server, web till and Android till share. {@code tools/till-currency-vectors/generate.py}
 * works the results out on its own; the others are {@code till-currency-vectors.test.ts} (web) and
 * {@code TillCurrencyEngineTest} (Android). An amount a till shows is so the amount the server books.
 */
class TillCurrencyVectorParityTest {

    private static final Path VECTORS = Path.of("..", "android", "app", "src", "test", "resources",
            "till-currency-vectors.json");
    private static JsonNode vectors;

    private final DocumentBuilderService builder = mock(DocumentBuilderService.class);
    private final PosSettingsService settings = mock(PosSettingsService.class);
    private final PostingService posting = mock(PostingService.class);
    private final PosRounding rounding = new PosRounding(builder, mock(AccountResolverService.class), settings, posting);

    @BeforeAll
    static void read() throws IOException {
        vectors = new ObjectMapper().readTree(Files.readString(VECTORS));
    }

    private static BigDecimal dec(JsonNode n) {
        return new BigDecimal(n.asString());
    }

    private static List<JsonNode> cases(String section) {
        List<JsonNode> out = new ArrayList<>();
        vectors.get(section).forEach(out::add);
        assertThat(out).as(section).isNotEmpty();
        return out;
    }

    private void rounded(JsonNode rule, int decimals) {
        when(builder.moneyScale()).thenReturn(decimals);
        when(settings.retail()).thenReturn(RetailSettings.of(rule.isNull() ? Map.of() : Map.of("cashRounding", Map.of(
                "increment", dec(rule.get("increment")), "mode", rule.get("mode").asString(), "appliesTo",
                rule.get("appliesTo").asString()))));
    }

    @Test
    @DisplayName("what an amount of another currency is worth")
    void values() {
        for (JsonNode c : cases("values")) {
            assertThat(TillTenderService.valueAt(dec(c.get("amount")), dec(c.get("rate")), c.get("baseDecimals").asInt()))
                    .as(c.toString()).isEqualByComparingTo(dec(c.get("value")));
        }
        for (JsonNode c : cases("bounds")) {
            // the bill is covered by the one amount, and the other is worth no more than it
            BigDecimal rate = dec(c.get("rate"));
            int scale = c.get("baseDecimals").asInt();
            assertThat(TillTenderService.valueAt(dec(c.get("covering")), rate, scale)).as(c.toString())
                    .isGreaterThanOrEqualTo(dec(c.get("value")));
            assertThat(TillTenderService.valueAt(dec(c.get("within")), rate, scale)).as(c.toString())
                    .isLessThanOrEqualTo(dec(c.get("value")));
        }
    }

    @Test
    @DisplayName("what a bill is due at, with cash rounded")
    void due() {
        when(posting.baseCurrency()).thenReturn("UGX");
        for (JsonNode c : cases("payments")) {
            rounded(c.get("rule"), c.get("baseDecimals").asInt());
            List<Map<String, Object>> tenders = new ArrayList<>();
            for (JsonNode t : c.get("tenders")) {
                Map<String, Object> m = new LinkedHashMap<>(Map.of("method", t.get("method").asString(), "amount",
                        dec(t.get("amount"))));
                if (t.get("foreign").asBoolean()) {
                    m.put("tenderCurrency", "USD");
                }
                tenders.add(m);
            }
            PosRounding.Paid paid = tenders.isEmpty() ? PosRounding.Paid.NO_CASH
                    : rounding.paid(Map.of("tenders", tenders));
            assertThat(rounding.target(dec(c.get("total")), paid)).as(c.toString())
                    .isEqualByComparingTo(dec(c.get("due")));
        }
    }

    @Test
    @DisplayName("the change a till suggests is the change the server books")
    void change() {
        for (JsonNode c : cases("changes")) {
            String base = c.get("base").get("code").asString();
            int scale = c.get("base").get("decimals").asInt();
            rounded(c.get("rule"), scale);
            Map<String, BigDecimal> sell = new LinkedHashMap<>();
            c.get("currencies").forEach(x -> sell.put(x.get("code").asString(), dec(x.get("sell"))));
            for (JsonNode s : c.get("suggestions")) {
                BigDecimal rest = dec(c.get("changeDue"));
                BigDecimal own = BigDecimal.ZERO;
                boolean foreign = c.get("paidInOther").asBoolean();
                for (JsonNode leg : s.get("legs")) {
                    if (leg.get("currency").asString().equals(base)) {
                        own = dec(leg.get("amount"));
                        continue;
                    }
                    foreign = true;
                    BigDecimal value = TillTenderService.valueAt(dec(leg.get("amount")),
                            sell.get(leg.get("currency").asString()), scale);
                    assertThat(value).as(c.toString()).isEqualByComparingTo(dec(leg.get("value")));
                    rest = rest.subtract(value);
                }
                // TillTenderService.changeGiven: what is left goes out in the company's currency, in steps of its cash
                assertThat(own).as(s + " of " + c).isEqualByComparingTo(foreign ? rounding.round(rest) : rest);
            }
        }
    }
}
