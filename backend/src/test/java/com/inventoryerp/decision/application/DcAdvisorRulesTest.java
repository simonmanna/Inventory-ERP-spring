package com.inventoryerp.decision.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** DC-ADV-1, DC-ADV-3 and DC-ADV-8 without Spring: routing, what may leave the server, the brief's PDF. */
class DcAdvisorRulesTest {

    @Test
    void routesQuestionsByFixedRules() {
        assertThat(DcAdvisorService.route("What should I do today?")).isEqualTo("actions");
        assertThat(DcAdvisorService.route("How long is our cash runway")).isEqualTo("cash");
        assertThat(DcAdvisorService.route("Forecast for next month")).isEqualTo("forecast");
        assertThat(DcAdvisorService.route("Which products will run out?")).isEqualTo("stock");
        assertThat(DcAdvisorService.route("Which customers pay late")).isEqualTo("customers");
        assertThat(DcAdvisorService.route("Show the decision register")).isEqualTo("decisions");
        assertThat(DcAdvisorService.route("Why did profit fall?")).isEqualTo("profit");
        assertThat(DcAdvisorService.route("How is the business doing")).isEqualTo("health");
        assertThat(DcAdvisorService.route("Tell me a joke")).isEqualTo("help");
    }

    static DcAdvisorService.Card card() {
        return new DcAdvisorService.Card("actions", "The most urgent: collect: Acme Ltd.", List.of(
                new DcAdvisorService.Fact("1. collect: Acme Ltd", new BigDecimal("1200"), "money", "customers",
                        "partner-uuid-1"),
                new DcAdvisorService.Fact("2. reorder: Blue Paint", new BigDecimal("300"), "money", "products",
                        "product-uuid-2"),
                new DcAdvisorService.Fact("3. protect cash", new BigDecimal("6000"), "money", "aggregates", null)),
                null, List.of(), "collect: Acme Ltd.", "high", List.of(), LocalDate.of(2026, 12, 1), null, "off",
                null, DcAdvisorService.VERSION);
    }

    @Test
    void namesOutsideTheAllowlistBecomeAliasesAndIdsNeverLeave() {
        String sent = DcHash.canonical(DcAdvisorService.payload(card(), List.of("aggregates")));
        assertThat(sent).doesNotContain("Acme", "Blue Paint", "partner-uuid-1", "product-uuid-2")
                .contains("customer-1", "product-1", "protect cash", "1200", "6000");
        // the deterministic sentences repeat the names: they stay home when anything was aliased
        assertThat(sent).doesNotContain("most urgent");
    }

    @Test
    void allowedCategoriesAreSentByName() {
        String sent = DcHash.canonical(DcAdvisorService.payload(card(), List.of("aggregates", "products",
                "customers")));
        assertThat(sent).contains("Acme Ltd", "Blue Paint", "most urgent").doesNotContain("partner-uuid-1");
        String some = DcHash.canonical(DcAdvisorService.payload(card(), List.of("aggregates", "products")));
        assertThat(some).contains("Blue Paint", "customer-1").doesNotContain("Acme");
    }

    @Test
    void briefRendersEveryCard() {
        byte[] pdf = DcBriefService.render("Test Co", LocalDate.of(2026, 12, 1), "UGX", List.of(card()));
        assertThat(new String(pdf, 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");
        assertThat(DcBriefService.value(new DcAdvisorService.Fact("x", new BigDecimal("74000"), "money",
                "aggregates", null))).isEqualTo("74,000.00");
        assertThat(DcBriefService.value(new DcAdvisorService.Fact("x", new BigDecimal("12.34"), "percent",
                "aggregates", null))).isEqualTo("12.3 %");
        assertThat(Map.of()).isEmpty();
    }

    @Test
    void answerAmountsReadLikeThePages() {
        assertThat(DcAdvisorService.money(new BigDecimal("31312068.01"))).isEqualTo("31,312,068");
        assertThat(DcAdvisorService.money(new BigDecimal("-1764000.50"))).isEqualTo("-1,764,001");
        assertThat(DcAdvisorService.money(null)).isEqualTo("—");
        // the claim check reads such amounts back as the same number
        assertThat(com.inventoryerp.kernel.ai.FigureCheck.numbers("Cash and bank are 31,312,068.")).contains(
                "31312068");
    }
}
