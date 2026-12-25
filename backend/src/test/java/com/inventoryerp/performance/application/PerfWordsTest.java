package com.inventoryerp.performance.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.performance.WebTexts;
import com.inventoryerp.performance.spi.KpiUnit;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The words of reports and printed scorecards. */
class PerfWordsTest {

    private static String status(String card, String progress, String achievement) {
        return PerfWords.status(card, progress, achievement == null ? null : new BigDecimal(achievement));
    }

    /** While the period runs a goal is ahead, on track, at risk or behind; afterwards it was met or missed. */
    @Test
    void statusDuringAndAfterThePeriod() {
        assertThat(status("active", "at_risk", "86")).isEqualTo("At risk");
        assertThat(status("active", "too_early", "0")).isEqualTo("Too early");
        assertThat(status("draft", null, null)).isEmpty();
        assertThat(status("review", "at_risk", "86.0")).isEqualTo("Missed");
        assertThat(status("evaluated", "on_track", "99.9")).isEqualTo("Missed");
        assertThat(status("closed", "on_track", "100.0")).isEqualTo("Met");
        assertThat(status("closed", "no_data", null)).isEqualTo("No data");
    }

    @Test
    void kpiWithItsLimits() {
        assertThat(PerfWords.kpi("Net sales", List.of(), "own", "team")).isEqualTo("Net sales");
        assertThat(PerfWords.kpi("Net sales", List.of("Kampala"), "company", "team")).isEqualTo(
                "Net sales (Kampala, whole company)");
        assertThat(PerfWords.kpi("Net sales", List.of(), "company", "company")).isEqualTo("Net sales");
    }

    /** Every word has an entry in the lists the web client translates. */
    @Test
    void everyWordCanBeTranslated() {
        Set<String> known = WebTexts.known();
        assertThat(known).containsAll(PerfWords.LEVELS.values()).containsAll(PerfWords.STATES.values()).containsAll(
                PerfWords.PROGRESS.values()).contains("Met", "Missed", "whole company", PerfWords.unit(KpiUnit.DAYS.value(),
                        null, "UGX"));
    }
}
