package com.inventoryerp.fixedasset;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.fixedasset.application.DepreciationCalculator;
import com.inventoryerp.fixedasset.application.DepreciationCalculator.State;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ADR-S103: one month of depreciation from the carrying amount (replaces the cost-based schedule ported from
 * {@code asset-depreciation.strategy.ts}; the cases keep its intent where the rule is unchanged).
 */
class DepreciationCalculatorTest {

    static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    static State s(String book, String residual, int life, int used) {
        return new State(d(book), d(residual), life, used, null, null);
    }

    static State u(String book, String residual, int used, String total, String unitsUsed) {
        return new State(d(book), d(residual), 12, used, d(total), d(unitsUsed));
    }

    static BigDecimal m(String method, State s) {
        return DepreciationCalculator.monthly(method, s, null, null);
    }

    @Test
    void straightLineSpreadsBookValueLessResidualOverTheMonthsLeft() {
        assertThat(m("straight_line", s("1000", "100", 60, 0))).isEqualByComparingTo("15");
        // A revaluation, impairment or change of estimate applies prospectively: 600 over the 10 months left.
        assertThat(m("straight_line", s("600", "0", 12, 2))).isEqualByComparingTo("60");
        assertThat(s("1000", "100", 60, 0).after(d("15"), null).bookValue()).isEqualByComparingTo("985");
        assertThat(s("1000", "100", 60, 0).after(d("15"), null).monthsUsed()).isEqualTo(1);
    }

    @Test
    void theLastMonthTakesWhatIsLeftAndNothingGoesBelowTheResidual() {
        assertThat(m("straight_line", s("110", "100", 60, 59))).isEqualByComparingTo("10");
        assertThat(m("straight_line", s("70", "50", 12, 11))).as("never below residual").isEqualByComparingTo("20");
        assertThat(m("straight_line", s("100", "100", 60, 30)).signum()).isZero();
        assertThat(m("straight_line", s("110", "100", 60, 75))).as("life over, headroom left")
                .isEqualByComparingTo("10");
        assertThat(DepreciationCalculator.exhausted("straight_line", s("100", "100", 60, 60))).isTrue();
        assertThat(DepreciationCalculator.exhausted("straight_line", s("100", "100", 60, 30))).isFalse();
        assertThat(DepreciationCalculator.exhausted("straight_line", s("110", "100", 60, 60))).isFalse();
    }

    @Test
    void decliningBalanceUsesTheFactorOverYearsOfBookValue() {
        // 5 years -> 40 % a year -> 1000 * 0.4 / 12; straight line would be 1000 / 60 = 16.67.
        assertThat(m("declining_balance", s("1000", "0", 60, 0))).isEqualByComparingTo("33.33");
        // ACC-5 (B11): double-declining = 2 × straight-line rate (Nest used 4 ×).
        assertThat(m("double_declining", s("1000", "0", 60, 0))).isEqualByComparingTo("33.33");
    }

    @Test
    void shortLivesUseAtLeastOneYearUnknownMethodsAreStraightLineAndManualNeverDepreciates() {
        assertThat(m("declining_balance", s("1200", "0", 6, 0))).isEqualByComparingTo("200");
        assertThat(m("something_else", s("1200", "0", 12, 0))).as("unknown methods are straight line")
                .isEqualByComparingTo("100");
        assertThat(m("manual", s("700", "0", 12, 5)).signum()).isZero();
    }

    @Test
    void decliningBalanceUsesTheConfiguredFactorAndDoubleDecliningStaysTwo() {
        State in = s("1200", "0", 60, 0);
        // 1.5 / 5 years = 30 % a year -> 1200 * 0.3 / 12 = 30
        assertThat(DepreciationCalculator.monthly("declining_balance", in, d("1.5"), null)).isEqualByComparingTo("30");
        // Default (and null / non-positive) factor: 2 -> 40.
        assertThat(DepreciationCalculator.monthly("declining_balance", in, null, null)).isEqualByComparingTo("40");
        assertThat(DepreciationCalculator.monthly("declining_balance", in, d("0"), null)).isEqualByComparingTo("40");
        // Double declining ignores the factor.
        assertThat(DepreciationCalculator.monthly("double_declining", in, d("1.5"), null)).isEqualByComparingTo("40");
        // On an impaired carrying amount: 600 * (1.5 / 5) / 12 = 15 and 600 * 0.4 / 12 = 20.
        assertThat(DepreciationCalculator.monthly("declining_balance", s("600", "0", 60, 10), d("1.5"), null))
                .isEqualByComparingTo("15");
        assertThat(DepreciationCalculator.monthly("double_declining", s("600", "0", 60, 10), d("1.5"), null))
                .isEqualByComparingTo("20");
    }

    @Test
    void decliningBalanceSwitchesToStraightLineWhenThatChargesMore() {
        // 6 months left: declining 100 * 0.4 / 12 = 3.33 < straight line 100 / 6 = 16.67.
        assertThat(m("declining_balance", s("100", "0", 60, 54))).isEqualByComparingTo("16.67");
        assertThat(m("double_declining", s("10", "0", 60, 59))).isEqualByComparingTo("10");
    }

    @Test
    void bothMethodsReachTheResidualValueExactlyAtTheEndOfTheLife() {
        for (String method : List.of("straight_line", "declining_balance", "double_declining")) {
            State st = s("1000", "100", 24, 0);
            for (int month = 0; month < 200; month++) {
                BigDecimal charge = m(method, st);
                st = st.after(charge, null);
                assertThat(st.bookValue()).as(method + " month " + month).isGreaterThanOrEqualTo(d("100"));
                if (month == 23) {
                    assertThat(st.bookValue()).as(method + " at the end of the life").isEqualByComparingTo("100");
                }
            }
            assertThat(DepreciationCalculator.exhausted(method, st)).isTrue();
        }
    }

    @Test
    void chargesAreRoundedToTheBaseCurrency() {
        assertThat(DepreciationCalculator.monthly("straight_line", s("1000", "0", 7, 0), null, null, 0))
                .isEqualByComparingTo("143");
        assertThat(DepreciationCalculator.monthly("straight_line", s("1000", "0", 7, 0), null, null, 2))
                .isEqualByComparingTo("142.86");
        // A residual value finer than the currency is never rounded through.
        assertThat(DepreciationCalculator.monthly("straight_line", s("100", "99.4", 12, 11), null, null, 0).signum())
                .isZero();
        // UGX (0 decimals): 1,000,000 over 7 months reaches exactly 0.
        State st = s("1000000", "0", 7, 0);
        for (int i = 0; i < 7; i++) {
            BigDecimal c = DepreciationCalculator.monthly("straight_line", st, null, null, 0);
            assertThat(c.scale()).isZero();
            st = st.after(c, null);
        }
        assertThat(st.bookValue()).isEqualByComparingTo("0");
    }

    @Test
    void unitsOfProductionChargesBookValueLessResidualPerUnitLeft() {
        // (1100 - 100) * 1500 / 10000 = 150
        assertThat(DepreciationCalculator.monthly("units_of_production", u("1100", "100", 0, "10000", "0"), null,
                d("1500"))).isEqualByComparingTo("150");
        assertThat(DepreciationCalculator.monthly("units_of_production", u("1100", "100", 0, "10000", "0"), null,
                d("0")).signum()).as("no units, no charge").isZero();
        // Impaired: carrying 600, residual 100, 4000 of 10000 used: 500 * 1000 / 6000.
        assertThat(DepreciationCalculator.monthly("units_of_production", u("600", "100", 3, "10000", "4000"), null,
                d("1000"))).isEqualByComparingTo("83.33");
        // Usage beyond the estimate takes the rest of the headroom, never more.
        assertThat(DepreciationCalculator.monthly("units_of_production", u("600", "100", 3, "10000", "4000"), null,
                d("7000"))).isEqualByComparingTo("500");
        assertThat(DepreciationCalculator.monthly("units_of_production", u("100", "100", 6, "10000", "10000"), null,
                d("10")).signum()).isZero();
    }

    @Test
    void unitsOfProductionNeverFallsBackToStraightLine() {
        State noTotal = s("1200", "0", 12, 0);
        assertThat(DepreciationCalculator.monthly("units_of_production", noTotal, null, d("10"))).isNull();
        assertThat(DepreciationCalculator.monthly("units_of_production", u("1200", "0", 0, "100", "0"), null, null))
                .isNull();
        assertThat(DepreciationCalculator.monthly("units_of_production", u("1200", "0", 0, "0", "0"), null, d("10")))
                .isNull();
        assertThat(DepreciationCalculator.monthly("units_of_production", u("1200", "0", 0, "100", "0"), null,
                d("-1"))).isNull();
        assertThat(DepreciationCalculator.byUnits("units_of_production")).isTrue();
        assertThat(DepreciationCalculator.exhausted("units_of_production", u("100", "100", 3, "100", "100")))
                .isTrue();
        assertThat(DepreciationCalculator.exhausted("units_of_production", u("100", "100", 3, "100", "50")))
                .isFalse();
    }
}
