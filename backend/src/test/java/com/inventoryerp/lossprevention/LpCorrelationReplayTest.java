package com.inventoryerp.lossprevention;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.lossprevention.application.LpCashierVisionEngine;
import com.inventoryerp.lossprevention.application.LpCorrelationReplayService;
import com.inventoryerp.lossprevention.application.LpCorrelationReplayService.DayComparison;
import com.inventoryerp.lossprevention.application.LpEngine.Input;
import com.inventoryerp.lossprevention.application.LpEngine.LedgerEvent;
import com.inventoryerp.lossprevention.application.LpEngine.RuleConfig;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * AI-4 replay regression (ADR-S102 §8) on synthetic vision days: a day is identical only when the engine's findings,
 * the recomputed correlations and the stored correlations agree; the verdict passes only when every day does and
 * something was observed.
 */
class LpCorrelationReplayTest {

    static final LocalDate DAY = LocalDate.parse("2026-11-10");
    static final String TILL = "till-1";
    final LpCashierVisionEngine engine = new LpCashierVisionEngine();
    int seq;

    static Instant at(String time) {
        return Instant.parse(DAY + "T" + time + "Z");
    }

    LedgerEvent pos(String type, String time, String actor, String session, Map<String, Object> payload) {
        seq++;
        return new LedgerEvent("p" + seq, seq, type, actor, "t" + seq, null, null, null, session, DAY, at(time),
                "order", "observed", payload, null, null);
    }

    LedgerEvent seen(String id, String type, String time, String zone, Map<String, Object> payload) {
        seq++;
        return new LedgerEvent(id, seq, type, null, null, null, null, null, null, DAY, at(time), "zone", "observed",
                payload, zone, new BigDecimal("0.9"));
    }

    static final Map<String, Object> CONTEXT = Obj.of("timeZone", "UTC",
            "zones", List.of(
                    Obj.of("id", "zd", "cameraId", "c1", "agentId", "a1", "zoneType", "cash_drawer", "linkedType",
                            "till", "linkedId", TILL, "enabled", true, "createdAt", "2026-11-01T00:00:00Z"),
                    Obj.of("id", "zc", "cameraId", "c1", "agentId", "a1", "zoneType", "checkout", "linkedType",
                            "till", "linkedId", TILL, "enabled", true, "createdAt", "2026-11-01T00:00:00Z")),
            "cameras", List.of(Obj.of("id", "c1", "observedThrough", "2026-11-11T00:30:00Z")),
            "agents", List.of(Obj.of("id", "a1", "observedThrough", "2026-11-11T00:30:00Z")));

    /** A day with one unexplained drawer opening (V-C1), one explained, and one unrecorded service (V-C3). */
    List<LedgerEvent> day() {
        return List.of(
                pos("cash_session.opened", "08:00:00", "cashier-1", "s1", Obj.of("tillId", TILL, "openingFloat", 100)),
                seen("drawer-1", "vision.state_changed", "10:00:00", "zd", Obj.of("cameraId", "c1", "object",
                        "cash_drawer", "from", "closed", "to", "open")),
                pos("sale.completed", "11:00:30", "cashier-1", "s1", Obj.of("total", 12, "tillId", TILL)),
                seen("drawer-2", "vision.state_changed", "11:00:00", "zd", Obj.of("cameraId", "c1", "object",
                        "cash_drawer", "from", "closed", "to", "open")),
                seen("dwell-1", "vision.dwell", "13:02:00", "zc", Obj.of("cameraId", "c1", "class", "person",
                        "startedAt", "2026-11-10T13:00:00Z", "endedAt", "2026-11-10T13:02:00Z")));
    }

    Input input(List<LedgerEvent> events, Map<String, RuleConfig> rules) {
        return new Input("b1", DAY, false, events, rules, CONTEXT);
    }

    static Map<String, RuleConfig> withOff(String code) {
        Map<String, RuleConfig> r = new LinkedHashMap<>(LpEnginesTest.rules(Map.of()));
        RuleConfig c = r.get(code);
        r.put(code, new RuleConfig(c.code(), c.version(), false, c.severity(), c.params()));
        return r;
    }

    @Test
    @DisplayName("engine, recomputed and stored correlations agree: identical; the verdict passes")
    void identical() {
        DayComparison d = LpCorrelationReplayService.compareDay(engine, input(day(), LpEnginesTest.rules(Map.of())),
                Set.of("drawer_open|drawer-1", "service|dwell-1"));
        assertThat(d.engine()).containsExactly("V-C1|drawer-1", "V-C3|dwell-1");
        assertThat(d.status()).isEqualTo("identical");
        assertThat(d.onlyEngine()).isEmpty();
        assertThat(d.onlyCorrelation()).isEmpty();
        assertThat(d.storedDrift()).isFalse();
        assertThat(LpCorrelationReplayService.verdict(List.of(d))).isEqualTo("pass");
    }

    @Test
    @DisplayName("a stored run that misses a finding or adds one differs, and the verdict fails")
    void storedDrift() {
        Map<String, RuleConfig> rules = LpEnginesTest.rules(Map.of());
        DayComparison missing = LpCorrelationReplayService.compareDay(engine, input(day(), rules),
                Set.of("drawer_open|drawer-1"));
        assertThat(missing.status()).isEqualTo("differs");
        assertThat(missing.storedDrift()).isTrue();
        DayComparison extra = LpCorrelationReplayService.compareDay(engine, input(day(), rules),
                Set.of("drawer_open|drawer-1", "service|dwell-1", "drawer_open|drawer-2"));
        assertThat(extra.status()).isEqualTo("differs");
        assertThat(extra.onlyCorrelation()).containsExactly("V-C1|drawer-2");
        assertThat(LpCorrelationReplayService.verdict(List.of(missing, extra))).isEqualTo("fail");
    }

    @Test
    @DisplayName("a day with observations but nothing stored is not_correlated and cannot pass")
    void notCorrelated() {
        DayComparison d = LpCorrelationReplayService.compareDay(engine, input(day(), LpEnginesTest.rules(Map.of())),
                null);
        assertThat(d.status()).isEqualTo("not_correlated");
        assertThat(LpCorrelationReplayService.verdict(List.of(d))).isEqualTo("fail");
    }

    @Test
    @DisplayName("a rule switched off is left out on both sides, so the day stays identical")
    void ruleOff() {
        DayComparison d = LpCorrelationReplayService.compareDay(engine, input(day(), withOff("V-C1")),
                Set.of("drawer_open|drawer-1", "service|dwell-1"));
        assertThat(d.engine()).containsExactly("V-C3|dwell-1");
        assertThat(d.correlated()).containsExactly("V-C3|dwell-1");
        assertThat(d.status()).isEqualTo("identical");
    }

    @Test
    @DisplayName("nothing observed, or no day at all: no_data, never a pass")
    void noData() {
        DayComparison empty = LpCorrelationReplayService.compareDay(engine, input(List.of(),
                LpEnginesTest.rules(Map.of())), null);
        assertThat(empty.status()).isEqualTo("identical");
        assertThat(empty.observations()).isZero();
        assertThat(LpCorrelationReplayService.verdict(List.of(empty))).isEqualTo("no_data");
        assertThat(LpCorrelationReplayService.verdict(List.of())).isEqualTo("no_data");
    }
}
