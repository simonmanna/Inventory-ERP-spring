package com.inventoryerp.crm.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.crm.application.CrmMarketingSettingsService.Rules;
import com.inventoryerp.crm.application.MarketingSender.Outgoing;
import com.inventoryerp.shared.web.ApiException;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** How a message reads for one person, and the times at which nothing is sent (ADR-S109). */
class MarketingContentTest {

    static final Rules RULES = rules("20:00", "08:00", "https://shop.test");
    static final Map<String, Object> ANNA = Map.of("first_name", "Anna", "name", "Anna Example", "company", "",
            "salesperson", "");

    static Rules rules(String from, String to, String url) {
        return new Rules(url, "Kampala Drinks", "256", LocalTime.parse(from), LocalTime.parse(to), Map.of(), Map.of(),
                CrmMarketingSettingsService.DEFAULT_EMAIL_FOOTER, CrmMarketingSettingsService.DEFAULT_SMS_FOOTER);
    }

    static MarketingContent content(String channel, String body, String link) {
        return new MarketingContent(channel, "Offer for {{first_name}}", body, link, "See the offer", null, null, List.of());
    }

    @Test
    @DisplayName("an SMS ends with its link and the way to opt out; links lead through this system, by the person's token")
    void sms() {
        Outgoing o = content("sms", "Hello {{first_name}}, 10 % off.", "https://shop.test/offer").render("1", "+256772123456",
                "TOKEN", ANNA, RULES);
        assertThat(o.text()).isEqualTo("Hello Anna, 10 % off. https://shop.test/api/v1/public/go/TOKEN\nStop:"
                + " https://shop.test/u/TOKEN");
        assertThat(o.html()).isNull();
        assertThat(content("sms", "{{link}} until Friday. No more: {{opt_out_link}}", "https://shop.test/offer").render("1", "x",
                "T", ANNA, RULES).text()).isEqualTo("https://shop.test/api/v1/public/go/T until Friday. No more:"
                        + " https://shop.test/u/T");
    }

    @Test
    @DisplayName("an e-mail has a subject, a button, a footer and the address of the unsubscribe button")
    void email() {
        Outgoing o = content("email", "Hello {{first_name}}", "https://shop.test/offer").render("1", "a@b.test", "T", ANNA,
                RULES);
        assertThat(o.subject()).isEqualTo("Offer for Anna");
        assertThat(o.text()).contains("See the offer: https://shop.test/api/v1/public/go/T", "customer or contact of Kampala"
                + " Drinks", "https://shop.test/u/T");
        assertThat(o.html()).contains(">See the offer</a>", "href=\"https://shop.test/u/T\"");
        assertThat(o.unsubscribeUrl()).isEqualTo("https://shop.test/api/v1/public/crm/marketing/unsubscribe/T");
    }

    @Test
    @DisplayName("a test message opens the real link and an opt-out page that changes nothing")
    void test() {
        Outgoing o = content("sms", "Hi", "https://shop.test/offer").render("1", "x", MarketingContent.TEST_TOKEN, ANNA, RULES);
        assertThat(o.text()).isEqualTo("Hi https://shop.test/offer\nStop: https://shop.test/u/test");
    }

    @Test
    @DisplayName("WhatsApp: values in order, none empty, no line breaks; the text that is kept reads as the person saw it")
    void whatsApp() {
        MarketingContent c = new MarketingContent("whatsapp", null, "Hello {{1}}, from {{2}}", null, null, "t", "en", List.of(
                Map.of("name", "1", "value", "{{first_name}}\n  x"), Map.of("name", "2", "value", "{{salesperson}}")));
        Outgoing o = c.render("1", "+256772123456", "T", ANNA, RULES);
        assertThat(o.template().values()).containsExactly("Anna x", "Kampala Drinks");
        assertThat(o.template().names()).isEmpty();
        assertThat(o.text()).isEqualTo("Hello Anna x, from Kampala Drinks");
    }

    @Test
    @DisplayName("what is missing before a message can go out")
    void missing() {
        assertThat(content("sms", "Hi", null).missing(RULES)).isEmpty();
        assertThat(content("sms", " ", null).missing(RULES)).containsExactly("no_text");
        assertThat(content("email", "{{link}}", null).missing(RULES)).containsExactly("no_link");
        assertThat(content("email", "Hi", null).missing(rules("20:00", "08:00", null))).containsExactly("no_public_url");
        assertThat(new MarketingContent("whatsapp", null, null, null, null, null, null, List.of()).missing(rules("20:00",
                "08:00", null))).containsExactly("no_template");
        assertThat(new MarketingContent("whatsapp", null, null, null, null, "t", "en", List.of(Map.of("name", "1"))).missing(
                RULES)).containsExactly("no_values");
    }

    @Test
    @DisplayName("a request with an unknown placeholder, a script as a link or a bad template is refused")
    void read() {
        List<String> all = MarketingText.PLACEHOLDERS;
        assertThatThrownBy(() -> MarketingContent.read(Map.of("channel", "sms", "body", "{{fist_name}}"), null, all))
                .isInstanceOf(ApiException.class).hasMessageContaining("fist_name");
        for (String link : List.of("javascript:alert(1)", "https://user:pw@shop.test", "shop.test", "https://")) {
            assertThatThrownBy(() -> MarketingContent.read(Map.of("channel", "sms", "linkUrl", link), null, all)).as(link)
                    .isInstanceOf(ApiException.class);
        }
        assertThatThrownBy(() -> MarketingContent.read(Map.of("channel", "fax"), null, all)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> MarketingContent.read(Map.of("channel", "whatsapp", "templateName", "A b"), null, all))
                .isInstanceOf(ApiException.class);
        assertThat(MarketingContent.read(Map.of("body", "Hi {{1}}"), Map.of("channel", "whatsapp"), all)).containsEntry("body",
                "Hi {{1}}");
    }

    @ParameterizedTest(name = "{2} between {0} and {1}: quiet {3}")
    @CsvSource({"20:00, 08:00, 19:59, false", "20:00, 08:00, 20:00, true", "20:00, 08:00, 03:00, true",
        "20:00, 08:00, 08:00, false", "12:00, 14:00, 13:00, true", "12:00, 14:00, 14:00, false", "00:00, 00:00, 03:00, false"})
    void quietHours(String from, String to, String now, boolean quiet) {
        assertThat(rules(from, to, null).quiet(LocalTime.parse(now))).isEqualTo(quiet);
    }
}
