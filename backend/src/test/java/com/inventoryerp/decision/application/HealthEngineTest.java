package com.inventoryerp.decision.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** DC-HLT-1..4 hand-worked cases. No Spring. */
class HealthEngineTest {

    @Test
    @DisplayName("Score line: 7.5 % net margin on 0–15 → 50; 10 % overdue on 50–5 → 88.9; clamped at 0 and 100")
    void scoreLine() {
        assertThat(HealthEngine.score(new BigDecimal("7.5"), BigDecimal.ZERO, new BigDecimal("15")))
                .isEqualByComparingTo("50.0");
        assertThat(HealthEngine.score(BigDecimal.TEN, new BigDecimal("50"), new BigDecimal("5")))
                .isEqualByComparingTo("88.9");
        assertThat(HealthEngine.score(new BigDecimal("-3"), BigDecimal.ZERO, new BigDecimal("15")))
                .isEqualByComparingTo("0.0");
        assertThat(HealthEngine.score(new BigDecimal("30"), BigDecimal.ZERO, new BigDecimal("15")))
                .isEqualByComparingTo("100.0");
    }

    @Test
    @DisplayName("Areas average their KPIs; a missing KPI is unavailable, not zero; overall is weighted with coverage")
    void areasAndOverall() {
        Map<String, BigDecimal> v = new HashMap<>();
        v.put("netMargin", new BigDecimal("7.5")); // 50
        v.put("runwayMonths", new BigDecimal("3.5")); // (3.5 − 1) ÷ 5 = 50
        v.put("grossMargin", new BigDecimal("25")); // 50
        v.put("revenueGrowth", new BigDecimal("10")); // 100
        v.put("dataQuality", new BigDecimal("75")); // 75; opexRatio missing
        List<HealthEngine.Area> areas = HealthEngine.areas(v, Map.of("opexRatio", "NO_REVENUE"));
        HealthEngine.Area fin = areas.stream().filter(a -> a.area().equals("financial")).findFirst().orElseThrow();
        HealthEngine.Area sales = areas.stream().filter(a -> a.area().equals("sales")).findFirst().orElseThrow();
        HealthEngine.Area ops = areas.stream().filter(a -> a.area().equals("operational")).findFirst().orElseThrow();
        assertThat(fin.score()).isEqualByComparingTo("50.0");
        assertThat(sales.score()).isEqualByComparingTo("75.0");
        assertThat(ops.score()).as("only data quality counts").isEqualByComparingTo("75.0");
        assertThat(ops.kpis()).anySatisfy(k -> {
            assertThat(k.key()).isEqualTo("opexRatio");
            assertThat(k.score()).isNull();
            assertThat(k.note()).isEqualTo("NO_REVENUE");
        });
        // default weights: financial 25, sales 20, operational 10 scored (55 of 100)
        // (50 × 25 + 75 × 20 + 75 × 10) ÷ 55 = 3500 ÷ 55 = 63.6
        HealthEngine.Overall o = HealthEngine.overall(areas, HealthEngine.DEFAULT_WEIGHTS);
        assertThat(o.score()).isEqualByComparingTo("63.6");
        assertThat(o.coverage()).isEqualByComparingTo("0.5500");
        assertThat(o.weakest()).containsExactly("financial", "operational");
        // weights changed: sales only → 75
        Map<String, Integer> w = new HashMap<>(HealthEngine.DEFAULT_WEIGHTS);
        w.replaceAll((k, x) -> 0);
        w.put("sales", 10);
        assertThat(HealthEngine.overall(areas, w).score()).isEqualByComparingTo("75.0");
        assertThat(HealthEngine.overall(areas, w).coverage()).isEqualByComparingTo("1.0000");
    }

    @Test
    @DisplayName("Default weights sum to 100 and cover every area")
    void defaults() {
        assertThat(HealthEngine.DEFAULT_WEIGHTS.values().stream().mapToInt(Integer::intValue).sum()).isEqualTo(100);
        assertThat(HealthEngine.DEFAULT_WEIGHTS.keySet()).containsExactlyElementsOf(HealthEngine.AREAS);
        assertThat(HealthEngine.DEFINITIONS.stream().map(HealthEngine.Definition::area).distinct().toList())
                .containsExactlyElementsOf(HealthEngine.AREAS);
    }
}
