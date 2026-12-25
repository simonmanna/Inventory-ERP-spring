package com.inventoryerp.kernel.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import org.junit.jupiter.api.Test;

class FigureCheckTest {

    @Test
    void readsNumbersWithSeparatorsSignsAndDecimals() {
        assertThat(FigureCheck.numbers("Cash is 74,000.00, down -1,250.50 or 3 %; month 2026-11"))
                .containsExactly("74000", "-1250.5", "3", "2026", "11");
    }

    @Test
    void acceptsFiguresOfTheDataAsGivenOrRounded() {
        Set<String> ok = FigureCheck.allowed("{\"value\":74000.00,\"pct\":12.3456,\"loss\":-2500}");
        assertThat(FigureCheck.unsupported("Cash is 74,000 and margin 12.35 % (12.3 rounded); a loss of 2,500.",
                ok)).isEmpty();
    }

    @Test
    void refusesInventedOrRecomputedFigures() {
        Set<String> ok = FigureCheck.allowed("{\"revenue\":10000,\"profit\":2000}");
        assertThat(FigureCheck.unsupported("Revenue 10,000 and profit 2,000 give a margin of 20 %.", ok))
                .containsExactly("20");
        assertThat(FigureCheck.unsupported("Profit could reach 2,400 next month.", ok)).containsExactly("2400");
    }
}
