package com.inventoryerp.performance.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Trends (docs/spec/performance.md section 12) with the numbers of the specification. */
class PerfTrendTest {

    /** Results of periods in a row, the oldest first; "-" is a period without a closed scorecard. */
    static PerfTrend of(String... results) {
        return PerfTrend.of(results(results), 3, BigDecimal.valueOf(5));
    }

    static List<BigDecimal> results(String... results) {
        return Arrays.stream(results).map(r -> "-".equals(r) ? null : new BigDecimal(r)).toList();
    }

    @ParameterizedTest
    @DisplayName("TRD-6: after 78, 82 and 80 (average 80), 86 is improving, 75 is declining and 83 is steady")
    @CsvSource({"86,improving,6", "75,declining,-5", "83,steady,3", "85,improving,5", "84.9,steady,4.9", "75.1,steady,-4.9"})
    void direction(String latest, String direction, String change) {
        PerfTrend t = of("78", "82", "80", latest);
        assertThat(t.before()).isEqualByComparingTo("80");
        assertThat(t.direction()).isEqualTo(direction);
        assertThat(t.change()).isEqualByComparingTo(change);
    }

    @Test
    @DisplayName("TRD-6: only the three periods right before the newest result are compared")
    void averaged() {
        assertThat(of("20", "78", "82", "80", "86").before()).isEqualByComparingTo("80");
        assertThat(of("78", "82", "80").direction()).isNull(); // two earlier results are not enough
        assertThat(of("78", "-", "82", "80", "86").direction()).isNull(); // nor are three with a gap between them
        // a period that is not closed yet says nothing: the newest result is the one before it
        PerfTrend open = of("78", "82", "80", "86", "-");
        assertThat(open.latest()).isEqualByComparingTo("86");
        assertThat(open.direction()).isEqualTo("improving");
        // the average is compared as it is shown, with one decimal: 80.04 is 80.0
        assertThat(of("80.0", "80.0", "80.1", "85.0").direction()).isEqualTo("improving");
    }

    @Test
    @DisplayName("TRD-5: below 100 % in three periods in a row is consistently under target; a missing period ends the run")
    void consistentlyUnder() {
        assertThat(of("92.2", "99.9", "80")).satisfies(t -> {
            assertThat(t.under()).isEqualTo(3);
            assertThat(t.consistentlyUnder()).isTrue();
        });
        assertThat(of("92.2", "100", "80", "70")).satisfies(t -> {
            assertThat(t.under()).isEqualTo(2);
            assertThat(t.consistentlyUnder()).isFalse();
        });
        assertThat(of("90", "90", "-", "80", "70").consistentlyUnder()).isFalse();
        assertThat(of("90", "90", "80", "105").under()).isZero();
        // the number of periods is a setting
        assertThat(PerfTrend.of(results("101", "90", "80"), 2, BigDecimal.TEN).consistentlyUnder()).isTrue();
    }

    @Test
    @DisplayName("nothing closed: no latest result, no statement")
    void nothing() {
        assertThat(of("-", "-", "-").json()).containsEntry("latest", null).containsEntry("direction", null)
                .containsEntry("consistentlyUnder", false);
        assertThat(of().latest()).isNull();
    }
}
