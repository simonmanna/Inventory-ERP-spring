package com.inventoryerp.kernel.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.shared.web.ApiException;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PinRulesTest {

    @Test
    @DisplayName("one digit over and over and digits in a row are refused, up and down, at every length")
    void easyOnes() {
        assertThat(List.of("0000", "1111", "99999999", "1234", "0123", "4321", "87654321", "3456789")).allSatisfy(
                pin -> assertThat(PinRules.weak(pin)).as(pin).isTrue());
        assertThatThrownBy(() -> PinRules.refuseWeak("1234")).isInstanceOf(ApiException.class)
                .hasMessageContaining("too easy to guess");
    }

    @Test
    @DisplayName("any other PIN is accepted")
    void others() {
        assertThat(List.of("1357", "2580", "1235", "1123", "9012", "739164", "4826")).allSatisfy(
                pin -> assertThat(PinRules.weak(pin)).as(pin).isFalse());
        PinRules.refuseWeak("4826");
    }
}
