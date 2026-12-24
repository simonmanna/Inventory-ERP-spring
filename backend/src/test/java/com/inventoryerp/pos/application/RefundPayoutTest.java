package com.inventoryerp.pos.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.pos.application.RefundPayout.Share;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** How a refund is divided over the payments of its bill, and how the cash of it is rounded. */
class RefundPayoutTest {

    static final UnaryOperator<BigDecimal> TO_100 = v -> v.divide(new BigDecimal(100), 0, RoundingMode.HALF_UP)
            .multiply(new BigDecimal(100));

    static Map<String, Object> paid(String method, long amount, long refunded, String currencyId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("paymentMethod", method);
        m.put("amount", BigDecimal.valueOf(amount));
        m.put("refundedAmount", BigDecimal.valueOf(refunded));
        m.put("tenderCurrencyId", currencyId);
        return m;
    }

    static List<Long> amounts(RefundPayout p) {
        return p.shares().stream().map(s -> s.amount().longValueExact()).toList();
    }

    @Test
    @DisplayName("the cash of one refund is rounded once: 4,830 for the dollars and 4,837 in shillings are 9,700")
    void roundedOnce() {
        RefundPayout plan = RefundPayout.of(List.of(paid("cash", 48300, 0, "usd"), paid("cash", 48370, 0, null)),
                new BigDecimal(9667), 0);
        assertThat(amounts(plan)).containsExactly(4830L, 4837L);
        assertThat(plan.withCash(TO_100, true).total()).isEqualByComparingTo("9700");
        // the dollars go back in dollars: only the shillings are rounded here
        assertThat(amounts(plan.withCash(TO_100, false))).containsExactly(4830L, 4800L);
    }

    @Test
    @DisplayName("mobile money goes back to the shilling next to round cash")
    void onlyTheCash() {
        RefundPayout plan = RefundPayout.of(List.of(paid("mobile_money", 50250, 0, null), paid("cash", 78000, 0, null)),
                new BigDecimal(12833), 0);
        assertThat(amounts(plan)).containsExactly(5028L, 7805L);
        assertThat(amounts(plan.withCash(TO_100, true))).containsExactly(5028L, 7800L);
    }

    @Test
    @DisplayName("a payment never gives back more than is left of it, nor nothing at all")
    void withinWhatIsLeft() {
        RefundPayout tight = new RefundPayout(List.of(new Share(paid("cash", 4840, 0, "usd"), new BigDecimal(4840),
                new BigDecimal(4830)), new Share(paid("cash", 9000, 0, null), new BigDecimal(9000), new BigDecimal(4837))));
        assertThat(amounts(tight.withCash(TO_100, true))).as("10 on the dollars, 23 on the shillings")
                .containsExactly(4840L, 4860L);

        RefundPayout full = RefundPayout.of(List.of(paid("cash", 4860, 0, null)), new BigDecimal(4860), 0);
        assertThat(full.withCash(TO_100, true)).as("no 4,900 out of 4,860").isSameAs(full);

        RefundPayout small = new RefundPayout(List.of(new Share(paid("cash", 5000, 0, "usd"), new BigDecimal(5000),
                new BigDecimal(20)), new Share(paid("cash", 9000, 0, null), new BigDecimal(9000), new BigDecimal(110))));
        assertThat(amounts(small.withCash(TO_100, true))).as("130 are 100: the 20 are gone").containsExactly(100L);
    }

    @Test
    @DisplayName("a refund without cash stays as it is, and so does one with a single cash payment that is round")
    void nothingToRound() {
        RefundPayout card = RefundPayout.of(List.of(paid("card", 12833, 0, null)), new BigDecimal(12833), 0);
        assertThat(amounts(card.withCash(TO_100, true))).containsExactly(12833L);
        RefundPayout cash = RefundPayout.of(List.of(paid("cash", 12800, 0, null)), new BigDecimal(9700), 0);
        assertThat(amounts(cash.withCash(TO_100, true))).containsExactly(9700L);
    }

    @Test
    @DisplayName("over many divisions the cash handed out is a round amount within half a step of its share")
    void sweep() {
        List<String> wrong = new ArrayList<>();
        for (long usd = 3750; usd <= 97500; usd += 3750) {
            for (long shillings = 100; shillings <= 90000; shillings += 4300) {
                for (long back = 137; back < (usd + shillings) / 2; back += 3331) {
                    RefundPayout plan = RefundPayout.of(List.of(paid("cash", usd, 0, "usd"), paid("cash", shillings, 0,
                            null)), BigDecimal.valueOf(back), 0);
                    BigDecimal out = plan.withCash(TO_100, true).total();
                    if (out.remainder(new BigDecimal(100)).signum() != 0
                            || out.subtract(BigDecimal.valueOf(back)).abs().compareTo(new BigDecimal(50)) > 0) {
                        wrong.add(back + " of " + usd + " + " + shillings + " → " + out);
                    }
                }
            }
        }
        assertThat(wrong).isEmpty();
    }
}
