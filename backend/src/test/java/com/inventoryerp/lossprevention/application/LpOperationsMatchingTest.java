package com.inventoryerp.lossprevention.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.lossprevention.application.LpOperationsService.Wait;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** AI-5 (ADR-S102): one sale serves one wait, earliest deadline first, whatever order the waits come in. */
class LpOperationsMatchingTest {

    static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z");

    static Wait span(long fromSeconds, long toSeconds) {
        return new Wait("w" + fromSeconds + "-" + toSeconds, T0.plusSeconds(fromSeconds), T0.plusSeconds(toSeconds),
                null);
    }

    @Test
    @DisplayName("the short wait takes the shared sale so the long one can take the later sale")
    void earliestDeadlineFirst() {
        Wait shortWait = span(0, 60);
        Wait longWait = span(0, 600);
        List<Instant> sales = List.of(T0.plusSeconds(720), T0.plusSeconds(120));
        assertThat(LpOperationsService.matchServed(List.of(longWait, shortWait), sales, 5)).isEqualTo(2);
        assertThat(LpOperationsService.matchServed(List.of(shortWait, longWait), sales, 5)).isEqualTo(2);
    }

    @Test
    @DisplayName("one sale for two people serves one; a sale before the wait or after the grace serves nobody")
    void bounds() {
        assertThat(LpOperationsService.matchServed(List.of(span(0, 60), span(30, 90)), List.of(T0.plusSeconds(100)),
                5)).isEqualTo(1);
        assertThat(LpOperationsService.matchServed(List.of(span(0, 60)), List.of(T0.minusSeconds(1)), 5)).isZero();
        assertThat(LpOperationsService.matchServed(List.of(span(0, 60)), List.of(T0.plusSeconds(361)), 5)).isZero();
        assertThat(LpOperationsService.matchServed(List.of(span(0, 60)), List.of(T0.plusSeconds(360)), 5))
                .as("exactly at the grace limit").isEqualTo(1);
        assertThat(LpOperationsService.matchServed(List.of(), List.of(T0), 5)).isZero();
    }
}
