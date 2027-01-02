package com.inventoryerp.sync.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SyncOrderTest {

    @Test
    @DisplayName("same device, same shift, and what names the waiting op or what it creates wait; anything else goes on")
    void whoWaits() {
        SyncOrder order = new SyncOrder();
        assertThat(order.isEmpty()).isTrue();
        assertThat(order.mustWait("phone-1", Arrays.asList("shift", null))).isFalse();
        order.hold("phone-1", "op-1", "client-1", "shift");
        assertThat(order.mustWait("phone-1", List.of())).isTrue();
        assertThat(order.mustWait("phone-2", List.of("shift"))).isTrue();
        assertThat(order.mustWait("phone-2", List.of("op-1"))).isTrue();
        assertThat(order.mustWait("phone-2", List.of("client-1"))).isTrue();
        assertThat(order.mustWait("phone-2", Arrays.asList(null, "another", 5))).isFalse();
        assertThat(order.mustWait(null, List.of())).isFalse();
    }

    @Test
    @DisplayName("an op without a device or a shift holds only what names it")
    void nothingToMatch() {
        SyncOrder order = new SyncOrder();
        order.hold(null, "op-1", null, "");
        assertThat(order.mustWait(null, List.of(""))).isFalse();
        assertThat(order.mustWait("phone-1", List.of("op-1"))).isTrue();
    }
}
