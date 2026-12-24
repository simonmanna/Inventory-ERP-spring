package com.inventoryerp.decision.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.inventoryerp.decision.application.CapitalSplitEngine.Option;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** DC-OPT-1..4 hand-worked cases. No Spring. */
class CapitalSplitEngineTest {

    static List<double[]> curve(double... xy) {
        List<double[]> l = new java.util.ArrayList<>();
        for (int i = 0; i < xy.length; i += 2) {
            l.add(new double[] {xy[i], xy[i + 1]});
        }
        return l;
    }

    @Test
    @DisplayName("Concave: stock 0.5 then 0.2 per unit after 40; marketing 0.3 → 40 stock, 60 marketing, return 38")
    void concave() {
        Option stock = new Option("stock", curve(40, 20, 100, 32), 0, 100, 0.1);
        Option mkt = new Option("marketing", curve(100, 30), 0, 100, 0.5);
        CapitalSplitEngine.Result r = CapitalSplitEngine.allocate(List.of(stock, mkt), 100, 10, null);
        assertThat(r.status()).isEqualTo("optimal");
        assertThat(r.concave()).isTrue();
        assertThat(r.allocation()).containsEntry("stock", 40.0).containsEntry("marketing", 60.0);
        assertThat(r.expected()).isCloseTo(38, within(1e-9)); // 20 + 18
        assertThat(r.p10()).isCloseTo(27, within(1e-9)); // 20 × 0.9 + 18 × 0.5
        assertThat(r.binding()).isEqualTo("capital");
    }

    @Test
    @DisplayName("Not concave (equipment pays only from 60): DP finds 60 equipment + 40 marketing, not greedy's answer")
    void nonConcave() {
        Option equip = new Option("equipment", curve(59, 0, 60, 40, 100, 45), 0, 100, 0);
        Option mkt = new Option("marketing", curve(100, 30), 0, 100, 0);
        CapitalSplitEngine.Result r = CapitalSplitEngine.allocate(List.of(equip, mkt), 100, 10, null);
        assertThat(r.concave()).isFalse();
        assertThat(r.allocation()).containsEntry("equipment", 60.0).containsEntry("marketing", 40.0);
        assertThat(r.expected()).isCloseTo(52, within(1e-9));
    }

    @Test
    @DisplayName("P10 floor 30 moves money to the safer option; floor 50 is infeasible; minimum stock is respected")
    void riskAndMinimums() {
        Option stock = new Option("stock", curve(100, 30), 0, 100, 0.0);
        Option mkt = new Option("marketing", curve(100, 40), 0, 100, 0.5);
        CapitalSplitEngine.Result free = CapitalSplitEngine.allocate(List.of(stock, mkt), 100, 10, null);
        assertThat(free.allocation()).containsEntry("marketing", 100.0); // 40 expected, P10 20
        CapitalSplitEngine.Result safe = CapitalSplitEngine.allocate(List.of(stock, mkt), 100, 10, 30.0);
        assertThat(safe.allocation()).containsEntry("stock", 100.0);
        assertThat(safe.p10()).isCloseTo(30, within(1e-9));
        assertThat(safe.binding()).isEqualTo("risk_floor");
        assertThat(CapitalSplitEngine.allocate(List.of(stock, mkt), 100, 10, 50.0).status()).isEqualTo("infeasible");
        Option minStock = new Option("stock", curve(100, 30), 30, 100, 0.0);
        assertThat(CapitalSplitEngine.allocate(List.of(minStock, mkt), 100, 10, null).allocation())
                .containsEntry("stock", 30.0).containsEntry("marketing", 70.0);
    }

    @Test
    @DisplayName("Curves flat before the capital is used: the rest stays as cash")
    void leftover() {
        CapitalSplitEngine.Result r = CapitalSplitEngine.allocate(List.of(new Option("a", curve(30, 9), 0, 100, 0)), 100,
                10, null);
        assertThat(r.allocation()).containsEntry("a", 30.0);
        assertThat(r.unallocated()).isCloseTo(70, within(1e-9));
        assertThat(r.binding()).isEqualTo("curves");
    }
}
