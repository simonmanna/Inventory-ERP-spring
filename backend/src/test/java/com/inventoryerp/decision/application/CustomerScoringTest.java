package com.inventoryerp.decision.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.decision.application.CustomerScoring.Input;
import com.inventoryerp.decision.application.CustomerScoring.Open;
import com.inventoryerp.decision.application.CustomerScoring.Paid;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** DC-CUS-1..6 hand-worked cases. No Spring. */
class CustomerScoringTest {

    static final LocalDate AS_OF = LocalDate.of(2026, 12, 22);

    static Paid paid(String id, String due, String paid, int amount) {
        return new Paid(id, "document", id, LocalDate.parse(due), LocalDate.parse(paid), BigDecimal.valueOf(amount));
    }

    static Input input(List<Paid> paid, BigDecimal limit) {
        List<Open> open = List.of(new Open("o1", "document", "O1", LocalDate.parse("2026-09-01"), new BigDecimal("300")),
                new Open("o2", "document", "O2", LocalDate.parse("2027-01-10"), new BigDecimal("700")));
        List<LocalDate> days = List.of(LocalDate.parse("2026-01-10"), LocalDate.parse("2026-03-10"),
                LocalDate.parse("2026-05-10"), LocalDate.parse("2026-07-10"), LocalDate.parse("2026-09-10"));
        return new Input("c", AS_OF, paid, open, limit, new BigDecimal("1500"), new BigDecimal("1200"), days,
                new BigDecimal("4000"), new BigDecimal("1000"), 5);
    }

    static final List<Paid> FIVE = List.of(paid("p1", "2026-03-01", "2026-03-01", 100),
            paid("p2", "2026-05-01", "2026-05-21", 300), paid("p3", "2026-07-01", "2026-08-10", 100),
            paid("p4", "2026-11-01", "2026-12-21", 200), paid("p5", "2026-12-01", "2026-12-21", 100));

    @Test
    @DisplayName("DC-CUS-2: risk points 20 + 16 + 6 + 10 + 10 = 62, high")
    void riskPoints() {
        CustomerScoring.Risk r = CustomerScoring.risk(input(FIVE, null));
        // (0×100 + 20×300 + 40×100 + 50×200 + 20×100) ÷ 800 = 27.5 days → 20 points
        assertThat(r.avgDaysLate()).isEqualByComparingTo("27.5");
        assertThat(r.factors()).containsEntry("pointsAvgDaysLate", 20);
        // 4 of 5 late → 0.8 × 20 = 16
        assertThat(r.factors()).containsEntry("pointsLateShare", 16);
        // 300 of 1 000 open is overdue → 0.3 × 20 = 6; O1 is 112 days overdue → 10
        assertThat(r.factors()).containsEntry("pointsOverdue", 6);
        assertThat(r.factors()).containsEntry("pointsOver90", 10);
        // due in the last 90 days: 40.0 days late against 20.0 before → worsening, 10
        assertThat((BigDecimal) r.factors().get("recentAvgDaysLate")).isEqualByComparingTo("40.0");
        assertThat((BigDecimal) r.factors().get("earlierAvgDaysLate")).isEqualByComparingTo("20.0");
        assertThat(r.factors()).containsEntry("pointsWorsening", 10);
        assertThat(r.score()).isEqualTo(62);
        assertThat(r.band()).isEqualTo("high");
    }

    @Test
    @DisplayName("ADR-S108: an old balance without a due date is open, never overdue and never due soon")
    void oldBalanceWithoutDueDate() {
        Input base = input(FIVE, new BigDecimal("2000"));
        List<Open> open = new java.util.ArrayList<>(base.open());
        open.add(new Open("old", "document", "OB-1", null, new BigDecimal("500")));
        Input in = new Input(base.partnerId(), base.asOf(), base.paid(), open, base.creditLimit(), base.exposure(),
                base.sales3m(), base.purchaseDays(), base.revenue12m(), base.grossProfit12m(), base.purchases12m());
        CustomerScoring.Risk r = CustomerScoring.risk(in);
        assertThat(r.factors()).containsEntry("openAmount", new BigDecimal("1500.00"));
        assertThat(r.factors()).containsEntry("overdueAmount", new BigDecimal("300.00"));
        // 300 of 1 500 open is overdue → 0.2 × 20 = 4
        assertThat(r.factors()).containsEntry("pointsOverdue", 4);
        // nothing more falls due within 30 days: the projection stays 1 700
        assertThat(CustomerScoring.credit(in).projected30()).isEqualByComparingTo("1700.00");
    }

    @Test
    @DisplayName("DC-CUS-2: fewer than 3 paid invoices: no score")
    void insufficient() {
        CustomerScoring.Risk r = CustomerScoring.risk(input(FIVE.subList(0, 2), null));
        assertThat(r.score()).isNull();
        assertThat(r.band()).isEqualTo("insufficient");
    }

    @Test
    @DisplayName("DC-CUS-3: 1 500 + 1 200 ÷ 3 − 1 000 due within 30 days × 1/5 on time = 1 700")
    void creditProjection() {
        CustomerScoring.Credit c = CustomerScoring.credit(input(FIVE, new BigDecimal("2000")));
        assertThat(c.projected30()).isEqualByComparingTo("1700.00");
        assertThat(c.breach30()).isFalse();
        assertThat(CustomerScoring.credit(input(FIVE, new BigDecimal("1600"))).breach30()).isTrue();
        assertThat(CustomerScoring.credit(input(FIVE, BigDecimal.ZERO)).breach30()).as("0 = no limit").isFalse();
    }

    @Test
    @DisplayName("DC-CUS-4: gaps 59, 61, 61, 62 → median 61; 103 days since → 1.69, slipping; value 1 000 × 0.5")
    void churn() {
        CustomerScoring.Churn c = CustomerScoring.churn(input(FIVE, null));
        assertThat(c.medianIntervalDays()).isEqualByComparingTo("61.0");
        assertThat(c.recencyDays()).isEqualTo(103L);
        assertThat(c.ratio()).isEqualByComparingTo("1.69");
        assertThat(c.band()).isEqualTo("slipping");
        assertThat(c.value12m()).isEqualByComparingTo("500.00");
    }

    @Test
    @DisplayName("DC-CUS-5: RFM quintiles among five customers and the segments")
    void rfm() {
        long[] rec = {10, 50, 200, 30, 90};
        int[] fr = {8, 2, 1, 5, 3};
        BigDecimal[] mo = {new BigDecimal("5000"), new BigDecimal("800"), new BigDecimal("100"),
            new BigDecimal("2500"), new BigDecimal("900")};
        assertThat(CustomerScoring.rfm(10, 8, mo[0], rec, fr, mo)).containsExactly(5, 5, 5);
        assertThat(CustomerScoring.rfm(200, 1, mo[2], rec, fr, mo)).containsExactly(1, 1, 1);
        assertThat(CustomerScoring.rfm(50, 2, mo[1], rec, fr, mo)).containsExactly(3, 2, 2);
        assertThat(CustomerScoring.segment(5, 5, 5)).isEqualTo("champion");
        assertThat(CustomerScoring.segment(3, 4, 2)).isEqualTo("loyal");
        assertThat(CustomerScoring.segment(5, 1, 1)).isEqualTo("new");
        assertThat(CustomerScoring.segment(2, 3, 3)).isEqualTo("at_risk");
        assertThat(CustomerScoring.segment(1, 1, 1)).isEqualTo("lost");
        assertThat(CustomerScoring.segment(3, 2, 2)).isEqualTo("regular");
    }
}
