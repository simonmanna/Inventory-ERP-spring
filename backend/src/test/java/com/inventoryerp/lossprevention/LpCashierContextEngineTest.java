package com.inventoryerp.lossprevention;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.lossprevention.application.LpCashierContextEngine;
import com.inventoryerp.lossprevention.application.LpEngine.Finding;
import com.inventoryerp.lossprevention.application.LpEngine.Input;
import com.inventoryerp.lossprevention.application.LpEngine.LedgerEvent;
import com.inventoryerp.lossprevention.application.LpEngine.RuleConfig;
import com.inventoryerp.lossprevention.application.LpRuleCatalog;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * AI-1 cashier rules in context (C12–C19): each fires on its seeded scenario and stays silent on the approved or
 * ordinary version of it.
 */
class LpCashierContextEngineTest {

    static final LocalDate DAY = LocalDate.of(2026, 11, 20);
    final LpCashierContextEngine engine = new LpCashierContextEngine();
    long seq;

    LedgerEvent ev(String type, String time, String actor, String tx, String order, String line, String session,
            Map<String, Object> payload) {
        seq++;
        return new LedgerEvent("e" + seq, seq, type, actor, tx, order, null, line, session, DAY,
                Instant.parse(DAY + "T" + time + "Z"), "order", "observed", payload);
    }

    static Map<String, RuleConfig> rules(Map<String, Map<String, Object>> overrides) {
        Map<String, RuleConfig> out = new LinkedHashMap<>();
        for (LpRuleCatalog.Definition d : LpRuleCatalog.definitions()) {
            Map<String, Object> params = new LinkedHashMap<>(d.params());
            boolean enabled = d.enabled();
            if (overrides.containsKey(d.code())) {
                params.putAll(overrides.get(d.code()));
                enabled = true;
            }
            out.put(d.code(), new RuleConfig(d.code(), 0, enabled, d.severity(), params));
        }
        return out;
    }

    List<Finding> run(List<LedgerEvent> events, boolean dayFinal, Map<String, Map<String, Object>> overrides) {
        return engine.evaluate(new Input("b1", DAY, dayFinal, events, rules(overrides)));
    }

    static List<Finding> only(List<Finding> f, String code) {
        return f.stream().filter(x -> code.equals(x.ruleCode())).toList();
    }

    LedgerEvent sale(String time, String actor, String tx, String session, String method) {
        return ev("sale.completed", time, actor, tx, "o-" + tx, null, session, Obj.of("total", 50, "payments",
                List.of(Obj.of("method", method, "amount", 50))));
    }

    LedgerEvent refund(String time, String actor, String tx, String session, String approver, String method) {
        Map<String, Object> p = new LinkedHashMap<>(Obj.of("amount", 50, "methods", List.of(method)));
        if (approver != null) {
            p.put("approvedById", approver);
        }
        return ev("refund.issued", time, actor, tx, "o-" + tx, null, session, p);
    }

    @Test
    @DisplayName("C12: the cashier refunds their own sale 10 minutes later in the same shift; approved or late: no")
    void c12() {
        List<LedgerEvent> e = List.of(sale("10:00:00", "ann", "t1", "s1", "card"),
                refund("10:10:00", "ann", "t1", "s1", null, "card"));
        assertThat(only(run(e, false, Map.of()), "C12")).hasSize(1);
        assertThat(only(run(List.of(sale("10:00:00", "ann", "t1", "s1", "card"),
                refund("10:10:00", "ann", "t1", "s1", "mgr", "card")), false, Map.of()), "C12")).isEmpty();
        assertThat(only(run(List.of(sale("10:00:00", "ann", "t1", "s1", "card"),
                refund("12:30:00", "ann", "t1", "s1", null, "card")), false, Map.of()), "C12")).isEmpty();
        assertThat(only(run(List.of(sale("10:00:00", "ann", "t1", "s1", "card"),
                refund("10:10:00", "bob", "t1", "s2", null, "card")), false, Map.of()), "C12")).isEmpty();
    }

    @Test
    @DisplayName("C13: a cart line removed with the bill printed, and an order line voided after the bill; else no")
    void c13() {
        List<LedgerEvent> e = new ArrayList<>();
        e.add(ev("sale.line_removed", "11:00:00", "ann", null, null, null, "s1", Obj.of("action", "removed",
                "billPrinted", true, "previousQuantity", 1, "newQuantity", 0, "amount", 9)));
        e.add(ev("sale.line_removed", "11:01:00", "ann", null, null, null, "s1", Obj.of("action", "removed",
                "billPrinted", false, "previousQuantity", 1, "newQuantity", 0)));
        e.add(ev("bill.printed", "12:00:00", "ann", "t9", "o9", null, "s1", Obj.of("document", "bill")));
        e.add(ev("sale.line_voided", "12:05:00", "ann", null, "o9", "l1", "s1", Obj.of("quantity", 1, "amount",
                15)));
        e.add(ev("sale.line_voided", "11:55:00", "ann", null, "o9", "l2", "s1", Obj.of("quantity", 1)));
        e.add(ev("sale.line_voided", "12:06:00", "ann", null, "o9", "l3", "s1", Obj.of("quantity", 1,
                "approvedById", "mgr")));
        List<Finding> f = only(run(e, false, Map.of()), "C13");
        assertThat(f).hasSize(2);
        assertThat(f).extracting(Finding::key).contains("l1");
    }

    @Test
    @DisplayName("C14: a reprint, then a refund of that sale within 30 minutes; a refund an hour later: no")
    void c14() {
        LedgerEvent reprint = ev("receipt.reprinted", "15:00:00", "mgr", "t2", "o-t2", null, "s1",
                Obj.of("reason", "customer copy"));
        assertThat(only(run(List.of(reprint, refund("15:10:00", "ann", "t2", "s1", null, "card")), false, Map.of()),
                "C14")).hasSize(1);
        assertThat(only(run(List.of(reprint, refund("16:10:00", "ann", "t2", "s1", null, "card")), false, Map.of()),
                "C14")).isEmpty();
    }

    @Test
    @DisplayName("C15: cash refunded for a card sale; cash for a cash sale: no")
    void c15() {
        assertThat(only(run(List.of(sale("09:00:00", "ann", "t3", "s1", "card"),
                refund("17:00:00", "bob", "t3", "s2", null, "cash")), false, Map.of()), "C15")).hasSize(1);
        assertThat(only(run(List.of(sale("09:00:00", "ann", "t3", "s1", "cash"),
                refund("17:00:00", "bob", "t3", "s2", null, "cash")), false, Map.of()), "C15")).isEmpty();
    }

    @Test
    @DisplayName("C16: four unapproved voids and removals in the last 30 minutes of a shift; three: no")
    void c16() {
        List<LedgerEvent> e = new ArrayList<>();
        e.add(ev("sale.line_voided", "21:40:00", "ann", null, "o1", "a", "s1", Obj.of("quantity", 1, "amount", 5)));
        e.add(ev("sale.line_removed", "21:45:00", "ann", null, null, null, "s1", Obj.of("action", "removed")));
        e.add(ev("sale.line_removed", "21:50:00", "ann", null, null, null, "s1", Obj.of("action", "removed")));
        e.add(ev("sale.line_voided", "21:52:00", "ann", null, "o1", "b", "s1", Obj.of("quantity", 1,
                "approvedById", "mgr")));
        e.add(ev("cash_session.closed", "22:00:00", "ann", null, null, null, "s1", Obj.of()));
        assertThat(only(run(e, false, Map.of()), "C16")).as("one approved void does not count").isEmpty();
        e.add(ev("sale.line_removed", "21:55:00", "ann", null, null, null, "s1", Obj.of("action", "cleared")));
        assertThat(only(run(e, false, Map.of()), "C16")).hasSize(1);
    }

    @Test
    @DisplayName("C17: tips paid out above tips taken in the shift, on the final day; equal: no")
    void c17() {
        LedgerEvent taken = ev("tip.recorded", "12:00:00", "ann", "t5", null, null, "s1", Obj.of("amount", 20));
        LedgerEvent paid = ev("tip.paid_out", "22:00:00", "mgr", null, null, null, "s1", Obj.of("amount", 35));
        assertThat(only(run(List.of(taken, paid), false, Map.of()), "C17")).as("waits for the day").isEmpty();
        List<Finding> f = only(run(List.of(taken, paid), true, Map.of()), "C17");
        assertThat(f).hasSize(1);
        assertThat(f.getFirst().delta()).isEqualByComparingTo("15");
        LedgerEvent fair = ev("tip.paid_out", "22:00:00", "mgr", null, null, null, "s1", Obj.of("amount", 20));
        assertThat(only(run(List.of(taken, fair), true, Map.of()), "C17")).isEmpty();
    }

    @Test
    @DisplayName("C18: a 30 % line discount nobody approved; approved or 10 %: no")
    void c18() {
        LedgerEvent big = ev("discount.applied", "13:00:00", "ann", "t6", null, null, "s1", Obj.of("lines",
                List.of(Obj.of("originalAmount", 100, "discountAmount", 30))));
        LedgerEvent approved = ev("discount.applied", "13:00:00", "ann", "t7", null, null, "s1", Obj.of("lines",
                List.of(Obj.of("originalAmount", 100, "discountAmount", 30, "approvedById", "mgr"))));
        LedgerEvent small = ev("discount.applied", "13:00:00", "ann", "t8", null, null, "s1", Obj.of("lines",
                List.of(Obj.of("originalAmount", 100, "discountAmount", 10))));
        List<Finding> f = only(run(List.of(big, approved, small), false, Map.of()), "C18");
        assertThat(f).hasSize(1);
        assertThat(f.getFirst().exposureAmount()).isEqualByComparingTo("30");
    }

    @Test
    @DisplayName("C19 is off by default; switched on, a dine-in sale without a service charge is found")
    void c19() {
        LedgerEvent s = ev("sale.completed", "19:00:00", "ann", "t9", "o9", null, "s1", Obj.of("total", 80,
                "orderType", "dine_in", "serviceCharge", 0));
        LedgerEvent charged = ev("sale.completed", "19:10:00", "ann", "t10", "o10", null, "s1", Obj.of("total", 88,
                "orderType", "dine_in", "serviceCharge", 8));
        assertThat(only(run(List.of(s, charged), false, Map.of()), "C19")).isEmpty();
        assertThat(only(run(List.of(s, charged), false, Map.of("C19", Map.of())), "C19")).hasSize(1);
    }
}
