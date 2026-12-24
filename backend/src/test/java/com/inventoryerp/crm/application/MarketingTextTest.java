package com.inventoryerp.crm.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.shared.web.ApiException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Text rules of marketing messages (ADR-S109). */
class MarketingTextTest {

    @ParameterizedTest(name = "{0} with {1} is {2}")
    @CsvSource(delimiter = '|', nullValues = "null", textBlock = """
            0772 123456          | 256  | +256772123456
            0772-123-456         | 256  | +256772123456
            772123456            | 256  | +256772123456
            +256 772 123456      | 256  | +256772123456
            256772123456         | 256  | +256772123456
            00256772123456       | 256  | +256772123456
            +256 (0) 772 123456  | 256  | +256772123456
            0772123456/0701000000 | 256 | +256772123456
            0772 123456 or 0701  | 256  | +256772123456
            +254 712 345678      | 256  | +254712345678
            +1 650 555 1234      | 256  | +16505551234
            0911 234567          | 251  | +251911234567
            +256772123456        | null | +256772123456
            0772123456           | null | null
            12345                | 256  | null
            no phone             | 256  | null
            """)
    @DisplayName("a phone number has one form, however it was typed")
    void phone(String raw, String country, String expected) {
        assertThat(MarketingText.phone(raw, country)).isEqualTo(expected);
    }

    @Test
    @DisplayName("an e-mail address is compared in lower case; anything else is none")
    void email() {
        assertThat(MarketingText.email("  Anna@Example.COM ")).isEqualTo("anna@example.com");
        assertThat(MarketingText.email("anna@example")).isNull();
        assertThat(MarketingText.email("anna@example.com, ben@example.com")).isNull();
        assertThat(MarketingText.email("Anna <anna@example.com>")).isNull();
        assertThat(MarketingText.email(" ")).isNull();
    }

    @Test
    @DisplayName("placeholders are filled, an empty one disappears, an unknown one is refused")
    void placeholders() {
        assertThat(MarketingText.fill("Hello {{ first_name }}, {{company}}{{salesperson}}!", Map.of("first_name", "Anna $1",
                "company", "Shop \\ Co"))).isEqualTo("Hello Anna $1, Shop \\ Co!");
        assertThat(MarketingText.used("{{link}} {{link}} {{name}}")).containsExactly("link", "name");
        MarketingText.checkPlaceholders("{{first_name}} {{opt_out_link}}", MarketingText.PLACEHOLDERS);
        assertThatThrownBy(() -> MarketingText.checkPlaceholders("Hi {{firstname}}", MarketingText.PLACEHOLDERS))
                .isInstanceOf(ApiException.class).hasMessageContaining("Unknown placeholder {{firstname}}");
        assertThatThrownBy(() -> MarketingText.checkPlaceholders("Hi {{Name}}", MarketingText.PLACEHOLDERS))
                .isInstanceOf(ApiException.class);
    }

    @Test
    @DisplayName("SMS parts: 160 and 153 letters, 70 and 67 with another alphabet, two places for brackets")
    void smsParts() {
        assertThat(MarketingText.smsParts("")).isZero();
        assertThat(MarketingText.smsParts("a".repeat(160))).isEqualTo(1);
        assertThat(MarketingText.smsParts("a".repeat(161))).isEqualTo(2);
        assertThat(MarketingText.smsParts("a".repeat(306))).isEqualTo(2);
        assertThat(MarketingText.smsParts("a".repeat(307))).isEqualTo(3);
        assertThat(MarketingText.smsParts("[" + "a".repeat(158))).isEqualTo(1);
        assertThat(MarketingText.smsParts("[" + "a".repeat(159))).isEqualTo(2);
        assertThat(MarketingText.smsParts("ሰ".repeat(70))).isEqualTo(1);
        assertThat(MarketingText.smsParts("ሰ".repeat(71))).isEqualTo(2);
        assertThat(MarketingText.smsParts("مرحبا " + "a".repeat(129))).isEqualTo(3);
    }

    @Test
    @DisplayName("e-mail HTML escapes what was typed, keeps lines and makes links work")
    void html() {
        String html = MarketingText.html("Hello <b>Anna</b> & co\nsecond line\n\nSee https://shop.test/a?b=1&c=2.",
                "https://shop.test/go\"onclick=x", "Buy <now>", "Stop: https://shop.test/u/abc");
        assertThat(html).contains("Hello &lt;b&gt;Anna&lt;/b&gt; &amp; co<br>second line")
                .contains("<a href=\"https://shop.test/a?b=1&amp;c=2\">https://shop.test/a?b=1&amp;c=2</a>.")
                .contains("href=\"https://shop.test/go&quot;onclick=x\"").contains("Buy &lt;now&gt;")
                .contains("<a href=\"https://shop.test/u/abc\">").doesNotContain("<b>").doesNotContain("<now>");
    }

    @Test
    @DisplayName("an address is shown without giving it away")
    void masked() {
        assertThat(MarketingText.masked("anna@example.com")).isEqualTo("an***@example.com");
        assertThat(MarketingText.masked("+256772123456")).isEqualTo("+25677***56");
        assertThat(MarketingText.masked(null)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"STOP", " stop. ", "Stop!", "Unsubscribe", "opt  out", "አቁም", "توقف", "Acha"})
    void stopReplies(String reply) {
        assertThat(MarketingText.wish(reply)).isEqualTo("stop");
    }

    @Test
    void ordinaryReplies() {
        assertThat(MarketingText.wish("Please stop by tomorrow with ten crates")).isNull();
        assertThat(MarketingText.wish("How much is it?")).isNull();
        assertThat(MarketingText.wish("start")).isEqualTo("start");
        assertThat(List.of("256", "254")).contains(MarketingText.callingCode("UGX"), MarketingText.callingCode("KES"));
        assertThat(MarketingText.callingCode("EUR")).isNull();
    }
}
