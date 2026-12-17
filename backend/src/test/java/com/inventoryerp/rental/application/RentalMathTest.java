package com.inventoryerp.rental.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The pure rental arithmetic, with the JavaScript semantics of the Nest services. */
class RentalMathTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    private static Map<String, Object> band(String id, int min, Integer max) {
        Map<String, Object> b = new HashMap<>();
        b.put("id", id);
        b.put("minUnits", min);
        b.put("maxUnits", max);
        return b;
    }

    private static String status(long collected, long applied, long refunded, long forfeited) {
        return RentalMath.depositStatus(BigDecimal.valueOf(collected), BigDecimal.valueOf(applied),
                BigDecimal.valueOf(refunded), BigDecimal.valueOf(forfeited));
    }

    @Test
    @DisplayName("rate bands: first band (priority order) containing the unit count, open-ended max, no match")
    void pickBand() {
        // Already ordered like the query: priority ASC, minUnits DESC.
        List<Map<String, Object>> bands = List.of(band("weekly", 7, null), band("three-plus", 3, 6),
                band("single", 1, 2));
        assertThat(RentalMath.pickBand(bands, 1).get("id")).isEqualTo("single");
        assertThat(RentalMath.pickBand(bands, 2).get("id")).isEqualTo("single");
        assertThat(RentalMath.pickBand(bands, 3).get("id")).isEqualTo("three-plus");
        assertThat(RentalMath.pickBand(bands, 6).get("id")).isEqualTo("three-plus");
        assertThat(RentalMath.pickBand(bands, 40).get("id")).isEqualTo("weekly");
        assertThat(RentalMath.pickBand(bands, 0)).isNull();
        assertThat(RentalMath.pickBand(bands, 2.5)).isNull();
        assertThat(RentalMath.pickBand(List.of(), 1)).isNull();
    }

    @Test
    @DisplayName("calcUnits: ceil per period, at least one unit, month = 30 days, unknown period = day")
    void calcUnits() {
        assertThat(RentalMath.calcUnits(T0, T0.plus(Duration.ofHours(25)), "day")).isEqualTo(2);
        assertThat(RentalMath.calcUnits(T0, T0.plus(Duration.ofDays(2)), "day")).isEqualTo(2);
        assertThat(RentalMath.calcUnits(T0, T0.plusMillis(1), "day")).isEqualTo(1);
        assertThat(RentalMath.calcUnits(T0, T0, "day")).isEqualTo(1);
        assertThat(RentalMath.calcUnits(T0, T0.plus(Duration.ofMinutes(61)), "hour")).isEqualTo(2);
        assertThat(RentalMath.calcUnits(T0, T0.plus(Duration.ofDays(8)), "week")).isEqualTo(2);
        assertThat(RentalMath.calcUnits(T0, T0.plus(Duration.ofDays(30)), "month")).isEqualTo(1);
        assertThat(RentalMath.calcUnits(T0, T0.plus(Duration.ofDays(31)), "month")).isEqualTo(2);
        assertThat(RentalMath.calcUnits(T0, T0.plus(Duration.ofDays(3)), "fortnight")).isEqualTo(3);
    }

    @Test
    @DisplayName("late days: started days past due, never negative; late fee = days × fee × quantity")
    void lateFees() {
        assertThat(RentalMath.lateDays(T0, T0.plus(Duration.ofDays(1)))).isZero();
        assertThat(RentalMath.lateDays(T0, T0)).isZero();
        assertThat(RentalMath.lateDays(T0.plusSeconds(1), T0)).isEqualTo(1);
        assertThat(RentalMath.lateDays(T0.plus(Duration.ofHours(49)), T0)).isEqualTo(3);
        assertThat(RentalMath.lateFee(3, 50, 2)).isEqualByComparingTo("300");
        assertThat(RentalMath.lateFee(0, 50, 2)).isEqualByComparingTo("0");
        assertThat(RentalMath.lateFee(4, 0, 1)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("Wave D11: the deposit requirement and the late fee are exact decimals, not binary floating point")
    void exactDecimals() {
        // 7 % of 100,000 is 7,000. As a double, 100000 * 0.07 = 7000.000000000001, which rounded up to 7,001.
        List<Map<String, Object>> lines = List.of(Map.of("lineTotal", new BigDecimal("100000")));
        assertThat(RentalMath.computeDeposit(lines, Map.of("mode", "percent", "percent", 7))).isEqualByComparingTo("7000");
        // three line totals that add up to 100 exactly; 10 % of them is 10
        List<Map<String, Object>> thirds = List.of(Map.of("lineTotal", new BigDecimal("33.30")),
                Map.of("lineTotal", new BigDecimal("33.30")), Map.of("lineTotal", new BigDecimal("33.40")));
        assertThat(RentalMath.computeDeposit(thirds, null)).isEqualByComparingTo("10");
        // 3 days at 0.1 a day is 0.3; as doubles 3 * 0.1 = 0.30000000000000004
        assertThat(RentalMath.lateFee(3, 0.1, 1)).isEqualByComparingTo("0.3");
        // 3 days at 0.145 a day is 0.435, which a two-decimal column stores as 0.44; the double is 0.43499999999999994
        assertThat(RentalMath.lateFee(3, 0.145, 1)).isEqualByComparingTo("0.435");
        assertThat(RentalMath.times(0.1, 3)).isEqualByComparingTo("0.3");
        // a setting that is not a number asks for no deposit (its NaN compared false with everything)
        assertThat(RentalMath.computeDeposit(lines, Map.of("mode", "percent", "percent", "abc"))).isEqualByComparingTo("0");
        // a request value that is not a number is refused like a decimal write of it
        assertThatThrownBy(() -> RentalMath.lateFee(2, 50, Double.NaN)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Expected decimal, provided NaN");
    }

    @Test
    @DisplayName("Wave D11: the deposit applied at settlement is min(available, charges, cap), with the cap read the JS way")
    void depositAppliedAtSettlement() {
        BigDecimal available = new BigDecimal("50.00");
        BigDecimal charges = new BigDecimal("30.30");
        assertThat(RentalReturnService.applied(available, charges, Double.POSITIVE_INFINITY)).isEqualByComparingTo("30.30");
        assertThat(RentalReturnService.applied(new BigDecimal("20"), charges, Double.POSITIVE_INFINITY))
                .isEqualByComparingTo("20");
        assertThat(RentalReturnService.applied(available, charges, 10.1)).isEqualByComparingTo("10.1");
        assertThat(RentalReturnService.applied(available, charges, 0)).isEqualByComparingTo("0");
        // a negative cap is kept, as Math.min kept it: nothing is applied and the charges are billed in full
        assertThat(RentalReturnService.applied(available, charges, -5)).isEqualByComparingTo("-5");
        // not a number: no decimal; the settlement refuses it when it writes the agreement
        assertThat(RentalReturnService.applied(available, charges, Double.NaN)).isNull();
        assertThat(RentalReturnService.applied(available, charges, Double.NEGATIVE_INFINITY)).isNull();
    }

    @Test
    @DisplayName("Wave D11: what came back on a return line is quantity less missing, exact, never negative")
    void physicallyBack() {
        assertThat(RentalReturnService.physicallyBack(new BigDecimal("0.3"), new BigDecimal("0.1"), false))
                .isEqualByComparingTo("0.2");
        assertThat(RentalReturnService.physicallyBack(new BigDecimal("2"), new BigDecimal("-1"), false))
                .isEqualByComparingTo("2");
        assertThat(RentalReturnService.physicallyBack(new BigDecimal("1"), new BigDecimal("3"), false))
                .isEqualByComparingTo("0");
        assertThat(RentalReturnService.physicallyBack(new BigDecimal("2"), BigDecimal.ZERO, true)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("deposit requirement: fixed amount, percent of line totals rounded up, 10 % default")
    void computeDeposit() {
        List<Map<String, Object>> lines = List.of(Map.of("lineTotal", "150"), Map.of("lineTotal", "55.5"));
        assertThat(RentalMath.computeDeposit(lines, null)).isEqualByComparingTo("21");
        assertThat(RentalMath.computeDeposit(lines, Map.of("mode", "percent", "percent", 20))).isEqualByComparingTo("42");
        assertThat(RentalMath.computeDeposit(lines, Map.of("mode", "fixed", "fixedAmount", 75))).isEqualByComparingTo("75");
        // fixed mode without a (truthy) fixed amount falls back to the percentage
        assertThat(RentalMath.computeDeposit(lines, Map.of("mode", "fixed", "fixedAmount", 0))).isEqualByComparingTo("21");
        Map<String, Object> noPercent = new LinkedHashMap<>();
        noPercent.put("mode", "replacement");
        assertThat(RentalMath.computeDeposit(lines, noPercent)).isEqualByComparingTo("21");
        assertThat(RentalMath.computeDeposit(List.of(), null)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("deposit status: held, partially applied, refunded / forfeited only when exclusive, else applied")
    void depositStatus() {
        assertThat(status(0, 0, 0, 0)).isEqualTo("held");
        assertThat(status(100, 0, 0, 0)).isEqualTo("partially_applied");
        assertThat(status(100, 30, 0, 0)).isEqualTo("partially_applied");
        assertThat(status(100, 0, 100, 0)).isEqualTo("refunded");
        assertThat(status(100, 0, 0, 100)).isEqualTo("forfeited");
        assertThat(status(100, 40, 60, 0)).isEqualTo("applied");
        assertThat(status(100, 0, 50, 50)).isEqualTo("applied");
        assertThat(status(100, 100, 0, 0)).isEqualTo("applied");
    }

    @Test
    @DisplayName("score: capped penalties, lost items uncapped, unpaid balance per started 100k, bands")
    void score() {
        assertThat(RentalMath.score(0, 0, 0, 0, 0)).isEqualTo(100);
        assertThat(RentalMath.score(1, 0, 0, 0, 0)).isEqualTo(95);
        assertThat(RentalMath.score(10, 0, 0, 0, 0)).isEqualTo(70);
        assertThat(RentalMath.score(0, 1, 0, 0, 0)).isEqualTo(85);
        assertThat(RentalMath.score(0, 5, 0, 0, 0)).isEqualTo(70);
        assertThat(RentalMath.score(0, 0, 2, 0, 0)).isEqualTo(60);
        assertThat(RentalMath.score(0, 0, 0, 9, 0)).isEqualTo(90);
        assertThat(RentalMath.score(0, 0, 0, 0, 1)).isEqualTo(98);
        assertThat(RentalMath.score(0, 0, 0, 0, 250_000)).isEqualTo(94);
        assertThat(RentalMath.score(0, 0, 0, 0, 10_000_000)).isEqualTo(90);
        assertThat(RentalMath.score(10, 5, 6, 9, 1_000_000)).isZero();
        assertThat(RentalMath.band(100)).isEqualTo("good");
        assertThat(RentalMath.band(80)).isEqualTo("good");
        assertThat(RentalMath.band(79)).isEqualTo("caution");
        assertThat(RentalMath.band(50)).isEqualTo("caution");
        assertThat(RentalMath.band(49)).isEqualTo("blocked");
    }
}
