package com.inventoryerp.accounting.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Accounting Wave D (D3): what the nightly GL automation job counts as failed in a job body's result. */
class GlAutomationJobTest {

    @Test
    @DisplayName("failures: the recurring-entry count and the deferral failure list both count; a clean run is zero")
    void failures() {
        assertThat(GlAutomationJob.failures(null)).isZero();
        assertThat(GlAutomationJob.failures(Map.of("generated", 3, "failed", 0))).isZero();
        assertThat(GlAutomationJob.failures(Map.of("generated", 1, "failed", 2))).isEqualTo(2);
        assertThat(GlAutomationJob.failures(Map.of("released", 4, "failures", List.of()))).isZero();
        assertThat(GlAutomationJob.failures(Map.of("released", 0, "failures", List.of(Map.of("scheduleId", "a"),
                Map.of("scheduleId", "b"), Map.of("scheduleId", "c"))))).isEqualTo(3);
    }
}
