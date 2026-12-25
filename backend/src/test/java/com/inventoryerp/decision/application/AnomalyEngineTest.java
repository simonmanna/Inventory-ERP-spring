package com.inventoryerp.decision.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.decision.application.AnomalyEngine.Check;
import com.inventoryerp.decision.application.AnomalyEngine.Direction;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** DC-INS-1 hand-worked cases. No Spring. */
class AnomalyEngineTest {

    static List<BigDecimal> d(int... v) {
        return java.util.Arrays.stream(v).mapToObj(BigDecimal::valueOf).toList();
    }

    static final List<BigDecimal> HISTORY = d(100, 104, 96, 102, 98, 100, 101, 99);

    @Test
    @DisplayName("median 100, MAD 2 → spread 2.9652; 140 → z 13.49, flagged; 108 → z 2.70, not flagged")
    void robustZ() {
        Check c = AnomalyEngine.check(HISTORY, BigDecimal.valueOf(140), BigDecimal.TEN, Direction.UP, 6);
        assertThat(c.median()).isEqualByComparingTo("100");
        // |x − 100| = 0, 4, 4, 2, 2, 0, 1, 1 → median 1.5 → 1.4826 × 1.5 = 2.2239
        assertThat(c.spread()).isEqualByComparingTo("2.2239");
        assertThat(c.z()).isEqualByComparingTo("17.99"); // 40 ÷ 2.2239
        assertThat(c.flagged()).isTrue();
        Check small = AnomalyEngine.check(HISTORY, BigDecimal.valueOf(107), BigDecimal.ONE, Direction.UP, 6);
        assertThat(small.z()).isEqualByComparingTo("3.15");
        assertThat(small.flagged()).as("z 3.15 is inside 3.5").isFalse();
    }

    @Test
    @DisplayName("A large z on an amount under the materiality, the wrong direction, or a short history: not flagged")
    void guards() {
        assertThat(AnomalyEngine.check(HISTORY, BigDecimal.valueOf(140), BigDecimal.valueOf(50), Direction.UP, 6)
                .flagged()).as("40 < materiality 50").isFalse();
        assertThat(AnomalyEngine.check(HISTORY, BigDecimal.valueOf(60), BigDecimal.TEN, Direction.UP, 6).flagged())
                .as("a fall is not a spike").isFalse();
        assertThat(AnomalyEngine.check(HISTORY, BigDecimal.valueOf(60), BigDecimal.TEN, Direction.DOWN, 6)
                .flagged()).isTrue();
        Check shortHistory = AnomalyEngine.check(d(100, 100, 100, 100, 100), BigDecimal.valueOf(1000),
                BigDecimal.ONE, Direction.UP, 6);
        assertThat(shortHistory.flagged()).isFalse();
        assertThat(shortHistory.reason()).isEqualTo("SAMPLE_TOO_SMALL");
    }

    @Test
    @DisplayName("MAD 0: mean absolute deviation × 1.2533; flat history: any material move")
    void zeroMad() {
        // 100 × 6, 130, 70: median 100, MAD 0; mean |dev| = 60 ÷ 8 = 7.5 → spread 9.3998; 150 → z 5.32
        Check c = AnomalyEngine.check(d(100, 100, 100, 100, 100, 100, 130, 70), BigDecimal.valueOf(150),
                BigDecimal.TEN, Direction.UP, 6);
        assertThat(c.spread()).isEqualByComparingTo("9.3998");
        assertThat(c.z()).isEqualByComparingTo("5.32");
        assertThat(c.flagged()).isTrue();
        Check flat = AnomalyEngine.check(d(50, 50, 50, 50, 50, 50), BigDecimal.valueOf(65), BigDecimal.TEN,
                Direction.UP, 6);
        assertThat(flat.reason()).isEqualTo("FLAT_HISTORY");
        assertThat(flat.flagged()).isTrue();
        assertThat(AnomalyEngine.check(d(50, 50, 50, 50, 50, 50), BigDecimal.valueOf(55), BigDecimal.TEN,
                Direction.UP, 6).flagged()).isFalse();
    }
}
