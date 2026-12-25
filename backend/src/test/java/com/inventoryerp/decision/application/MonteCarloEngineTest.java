package com.inventoryerp.decision.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.inventoryerp.decision.application.MonteCarloEngine.Variable;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** DC-MC-1..5. No Spring. */
class MonteCarloEngineTest {

    static Variable normal(String k, double mean, double sd) {
        return new Variable(k, "normal", null, null, null, mean, sd, null, null);
    }

    @Test
    @DisplayName("Same seed → same draws; another seed → different")
    void deterministic() {
        List<Variable> v = List.of(normal("a", 0, 1), new Variable("b", "triangular", 0d, 2d, 10d, null, null, null,
                null));
        double[][] x = MonteCarloEngine.draws(v, null, 500, 42);
        double[][] y = MonteCarloEngine.draws(v, null, 500, 42);
        double[][] z = MonteCarloEngine.draws(v, null, 500, 43);
        assertThat(x).isDeepEqualTo(y);
        assertThat(x[0][0]).isNotEqualTo(z[0][0]);
    }

    @Test
    @DisplayName("Correlation 0.7 is recovered within 0.02 on 10 000 draws; marginals keep mean and sd")
    void correlation() {
        double[][] c = {{1, 0.7}, {0.7, 1}};
        double[][] d = MonteCarloEngine.draws(List.of(normal("a", 10, 2), normal("b", -5, 3)), c, 10_000, 7);
        double ma = 0;
        double mb = 0;
        for (double[] r : d) {
            ma += r[0];
            mb += r[1];
        }
        ma /= d.length;
        mb /= d.length;
        double sab = 0;
        double saa = 0;
        double sbb = 0;
        for (double[] r : d) {
            sab += (r[0] - ma) * (r[1] - mb);
            saa += (r[0] - ma) * (r[0] - ma);
            sbb += (r[1] - mb) * (r[1] - mb);
        }
        assertThat(sab / Math.sqrt(saa * sbb)).isCloseTo(0.7, within(0.02));
        assertThat(ma).isCloseTo(10, within(0.1));
        assertThat(Math.sqrt(saa / d.length)).isCloseTo(2, within(0.06));
        assertThat(mb).isCloseTo(-5, within(0.15));
    }

    @Test
    @DisplayName("Contradictory correlations are refused; Cholesky of a valid matrix is exact")
    void cholesky() {
        assertThatThrownBy(() -> MonteCarloEngine.cholesky(new double[][] {{1, 0.9, -0.9}, {0.9, 1, 0.9},
            {-0.9, 0.9, 1}})).hasMessageContaining("positive semi-definite");
        assertThatThrownBy(() -> MonteCarloEngine.cholesky(new double[][] {{1, 0.5}, {0.4, 1}}))
                .hasMessageContaining("symmetric");
        double[][] l = MonteCarloEngine.cholesky(new double[][] {{1, 0.6}, {0.6, 1}});
        assertThat(l[1][0]).isCloseTo(0.6, within(1e-12));
        assertThat(l[1][1]).isCloseTo(0.8, within(1e-12));
        assertThat(MonteCarloEngine.cholesky(new double[][] {{1, 1}, {1, 1}})[1][1]).as("PSD, rank 1").isZero();
    }

    @Test
    @DisplayName("Quantiles: uniform 0–10 at 0.25 = 2.5; triangular 0/5/10 at 0.5 = 5; Φ⁻¹(0.975) = 1.95996")
    void quantiles() {
        assertThat(MonteCarloEngine.quantile(new Variable("u", "uniform", 0d, null, 10d, null, null, null, null), 0.25))
                .isCloseTo(2.5, within(1e-12));
        assertThat(MonteCarloEngine.quantile(new Variable("t", "triangular", 0d, 5d, 10d, null, null, null, null), 0.5))
                .isCloseTo(5, within(1e-12));
        assertThat(MonteCarloEngine.inverseNormal(0.975)).isCloseTo(1.959964, within(1e-5));
        assertThat(MonteCarloEngine.quantile(new Variable("d", "discrete", null, null, null, null, null,
                new double[] {1, 2, 3}, new double[] {0.2, 0.5, 0.3}), 0.6)).isEqualTo(2);
        assertThat(MonteCarloEngine.quantile(normal("n", 0, 1), 0.5)).isCloseTo(0, within(1e-6));
    }

    @Test
    @DisplayName("Model summary: metric = x on uniform −10..30 → P50 ≈ 10, chance of loss ≈ 25 %")
    void summary() {
        MonteCarloEngine.Stats s = MonteCarloEngine.run(List.of(new Variable("x", "uniform", -10d, null, 30d, null,
                null, null, null)), null, 10_000, 1, 0, x -> new MonteCarloEngine.Outcome(x[0], x[0]));
        assertThat(s.p50()).isCloseTo(10, within(0.8));
        assertThat(s.p10()).isCloseTo(-6, within(0.8));
        assertThat(s.chanceOfLoss()).isCloseTo(0.25, within(0.015));
        assertThat(s.chanceCashBelowMinimum()).isEqualTo(s.chanceOfLoss());
        assertThat(java.util.Arrays.stream(s.histogram()).sum()).isEqualTo(10_000);
        assertThatThrownBy(() -> MonteCarloEngine.run(List.of(), null, 50, 1, 0, x -> null))
                .hasMessageContaining("iterations");
    }
}
