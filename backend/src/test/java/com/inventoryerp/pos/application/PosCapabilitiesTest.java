package com.inventoryerp.pos.application;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** What a POS mode means; the web mirrors it in {@code features/pos/capabilities.ts} (same cases in its test). */
class PosCapabilitiesTest {

    @Test
    @DisplayName("only retail tills are a counter shop; an unset or unknown mode is not")
    void counterShop() {
        assertThat(PosCapabilities.MODES.stream().filter(PosCapabilities::counterShop)).containsExactly("retail");
        assertThat(PosCapabilities.counterShop(null)).isFalse();
        assertThat(PosCapabilities.counterShop("shop")).isFalse();
    }
}
