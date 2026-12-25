package com.inventoryerp.decision;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.decision.application.BusinessState;
import com.inventoryerp.decision.application.BusinessState.Aging;
import com.inventoryerp.decision.application.BusinessState.Cash;
import com.inventoryerp.decision.application.BusinessState.OpenItem;
import com.inventoryerp.decision.application.BusinessState.OpenSide;
import com.inventoryerp.decision.application.BusinessState.Pnl;
import com.inventoryerp.decision.application.BusinessState.Stock;
import com.inventoryerp.decision.application.CostClasses;
import com.inventoryerp.decision.application.DataQuality;
import com.inventoryerp.decision.application.DcHash;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Plain unit tests of the DC-0 rules: canonical hash, grade, cost-class defaults (no Spring). */
class DecisionMathTest {

    static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    static Pnl pnl(String rev) {
        BigDecimal r = d(rev);
        return new Pnl(r, BigDecimal.ZERO, r, BigDecimal.ZERO, BigDecimal.ZERO, r, BigDecimal.ZERO, BigDecimal.ZERO,
                r);
    }

    static BusinessState state(String scale) {
        TreeMap<String, Pnl> pnl = new TreeMap<>(Map.of("2026-11", pnl("100" + scale), "2026-12", pnl("50" + scale)));
        OpenSide side = new OpenSide(d("10" + scale), new Aging(d("10"), d("0"), d("0"), d("0"), d("0")), 1,
                List.of(new OpenItem("i1", "sales_invoice", "p1", null, LocalDate.of(2026, 12, 1),
                        LocalDate.of(2026, 12, 31), d("10"))));
        return new BusinessState(1, LocalDate.of(2026, 12, 22), "Africa/Kampala", "UGX", List.of(),
                List.of("2026-11", "2026-12"), pnl, new TreeMap<>(), List.of(), List.of(), new Cash(d("5"), List.of()),
                side, side, new Stock(d("7")));
    }

    @Test
    @DisplayName("DC-RULE-3: canonical text survives a round trip and ignores trailing zeros")
    void canonicalHash() {
        BusinessState a = state("");
        BusinessState b = state(".00");
        String text = DcHash.canonical(a);
        assertThat(DcHash.canonical(b)).isEqualTo(text);
        assertThat(DcHash.sha256(text)).hasSize(64).isEqualTo(DcHash.sha256(DcHash.canonical(b)));
        BusinessState back = DcHash.read(text, BusinessState.class);
        assertThat(DcHash.canonical(back)).isEqualTo(text);
        assertThat(back.pnl().get("2026-11").netRevenue()).isEqualByComparingTo("100");
        BusinessState changed = state("");
        changed.pnl().put("2026-12", pnl("51"));
        assertThat(DcHash.sha256(DcHash.canonical(changed))).isNotEqualTo(DcHash.sha256(text));
    }

    @Test
    @DisplayName("DC-DQ-9: one critical gives D, two warnings C, one warning B, infos alone A")
    void grade() {
        DataQuality.Finding crit = new DataQuality.Finding("X", "critical", "", 1, List.of());
        DataQuality.Finding warn = new DataQuality.Finding("W", "warning", "", 1, List.of());
        DataQuality.Finding info = new DataQuality.Finding("I", "info", "", 1, List.of());
        assertThat(new DataQuality(gradeOf(List.of(crit, info)), 0, List.of()).grade()).isEqualTo("D");
        assertThat(gradeOf(List.of(warn, warn))).isEqualTo("C");
        assertThat(gradeOf(List.of(warn, info))).isEqualTo("B");
        assertThat(gradeOf(List.of(info, info))).isEqualTo("A");
        assertThat(gradeOf(List.of())).isEqualTo("A");
    }

    private static String gradeOf(List<DataQuality.Finding> findings) {
        try {
            var m = DataQuality.class.getDeclaredMethod("grade", List.class);
            m.setAccessible(true);
            return (String) m.invoke(null, findings);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("DC-COST-2: defaults follow the report section; income is not a cost")
    void costDefaults() {
        assertThat(CostClasses.defaultFor("cogs").behaviour()).isEqualTo("variable_unit");
        assertThat(CostClasses.defaultFor("cogs").directness()).isEqualTo("direct");
        assertThat(CostClasses.defaultFor("contra_revenue").behaviour()).isEqualTo("variable_revenue");
        assertThat(CostClasses.defaultFor("operating_expense").behaviour()).isEqualTo("fixed");
        assertThat(CostClasses.defaultFor("operating_expense").directness()).isEqualTo("indirect");
        assertThat(CostClasses.defaultFor("other_expense").behaviour()).isEqualTo("fixed");
        assertThat(CostClasses.defaultFor("revenue").behaviour()).isEqualTo("income");
    }
}
