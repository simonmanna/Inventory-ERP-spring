package com.inventoryerp.decision.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class BaselineScopeTest {

    @Test
    @DisplayName("DC-SEC-3: a branch-limited user sees only baselines built inside their branches")
    void covers() {
        assertThat(BaselineService.covers(List.of(), List.of())).isTrue();
        assertThat(BaselineService.covers(List.of(), List.of("a"))).isTrue();
        assertThat(BaselineService.covers(List.of("a", "b"), List.of("a"))).isTrue();
        assertThat(BaselineService.covers(List.of("a"), List.of())).isFalse();
        assertThat(BaselineService.covers(List.of("a"), List.of("a", "b"))).isFalse();
    }
}
