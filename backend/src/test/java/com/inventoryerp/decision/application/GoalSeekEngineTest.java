package com.inventoryerp.decision.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** DC-GS-1..3 hand-worked cases. No Spring. */
class GoalSeekEngineTest {

    @Test
    @DisplayName("Linear: profit 1 000 + 50 per point; target 2 000 → 20 points")
    void linear() {
        GoalSeekEngine.Solution s = GoalSeekEngine.solve(x -> 1000 + 50 * x, 2000, -50, 100, 1e-6);
        assertThat(s.status()).isEqualTo("reached");
        assertThat(s.x()).isCloseTo(20, within(1e-5));
        assertThat(s.roots()).hasSize(1);
    }

    @Test
    @DisplayName("Not monotonic: profit 1 000 − (x − 10)² reaches 900 at 0 and 20; the smaller change (0) is chosen")
    void twoRoots() {
        GoalSeekEngine.Solution s = GoalSeekEngine.solve(x -> 1000 - (x - 10) * (x - 10), 900, -30, 50, 1e-7);
        assertThat(s.status()).isEqualTo("reached");
        assertThat(s.roots()).hasSize(2);
        assertThat(s.roots().get(0)).isCloseTo(0, within(1e-5));
        assertThat(s.roots().get(1)).isCloseTo(20, within(1e-5));
        assertThat(s.x()).isCloseTo(0, within(1e-5));
    }

    @Test
    @DisplayName("Out of reach: best at the upper bound (binding upper); hump below the target: best inside (interior)")
    void closest() {
        GoalSeekEngine.Solution up = GoalSeekEngine.solve(x -> 1000 + 10 * x, 5000, -50, 100, 1e-6);
        assertThat(up.status()).isEqualTo("closest");
        assertThat(up.x()).isEqualTo(100);
        assertThat(up.value()).isEqualTo(2000);
        assertThat(up.binding()).isEqualTo("upper");
        GoalSeekEngine.Solution hump = GoalSeekEngine.solve(x -> 1000 - (x - 12.3) * (x - 12.3), 2000, -30, 50, 1e-7);
        assertThat(hump.binding()).isEqualTo("interior");
        assertThat(hump.x()).isCloseTo(12.3, within(1e-4));
        assertThat(hump.value()).isCloseTo(1000, within(1e-6));
    }
}
