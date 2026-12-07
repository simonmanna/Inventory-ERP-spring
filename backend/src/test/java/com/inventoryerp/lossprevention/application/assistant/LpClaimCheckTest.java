package com.inventoryerp.lossprevention.application.assistant;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** AI-6 (ADR-S102, owner review 2026-12-01): a statement must be supported by the records it cites. */
class LpClaimCheckTest {

    static final Object CONTEXT = Map.of("id", "case-1", "ruleCode", "V-C1", "businessDate", "2026-11-08",
            "subjectUserId", "staff-1", "findings", List.of(Map.of("id", "f-1", "expected", "40.000000", "observed",
                    "0", "delta", "-40.000000", "exposureAmount", "12500.500000", "detail", Map.of("rate", 0.375))),
            "records", List.of(Map.of("id", "e-1", "type", "cash_drawer.opened", "occurredAt",
                    "2026-11-08T14:05:12Z", "actorId", "staff-1", "payload", Map.of("reason", "no_sale")),
                    Map.of("id", "e-2", "type", "sale.completed", "occurredAt", "2026-11-08T14:20:00Z", "actorId",
                            "staff-2")));

    static List<LpClaimCheck.Unsupported> check(String text) {
        return LpClaimCheck.check(text, LpClaimCheck.index(CONTEXT));
    }

    @Test
    @DisplayName("figures, times, aliases and codes found in the cited records pass")
    void supported() {
        assertThat(check("Rule V-C1 applies [ref:case-1]. It found 40 expected and none observed [ref:f-1]. The drawer opened at 14:05 with"
                + " staff-1 recorded, reason no sale [ref:e-1]. The exposure is 12,500.50 [ref:f-1]. That is 37.5% of"
                + " the period [ref:f-1]. The case is dated 2026-11-08 [ref:case-1].")).isEmpty();
    }

    @Test
    @DisplayName("a figure, time or alias the cited record does not show is unsupported, even with a citation")
    void unsupported() {
        assertThat(check("The drawer opened at 14:07 [ref:e-1].")).extracting(LpClaimCheck.Unsupported::token)
                .containsExactly("14:07");
        assertThat(check("The exposure is 13,000 [ref:f-1].")).extracting(LpClaimCheck.Unsupported::token)
                .containsExactly("13,000");
        // staff-2 is in e-2, not in the record cited.
        assertThat(check("The drawer was opened by staff-2 [ref:e-1].")).extracting(LpClaimCheck.Unsupported::token)
                .containsExactly("staff-2");
        // A true figure cited to the wrong record.
        assertThat(check("40 were expected [ref:e-2].")).extracting(LpClaimCheck.Unsupported::token)
                .containsExactly("40");
        // The digits inside an id are not a figure the record supports.
        assertThat(LpClaimCheck.check("7 voids [ref:x].", LpClaimCheck.index(Map.of("id", "x", "other",
                "0f7a2c3e-7b1d-4c2e-9a7f-1234567890ab")))).hasSize(1);
        // Nor are the digits of a date, a timestamp, a time, an alias or a rule code (a case dated the 7th).
        assertThat(LpClaimCheck.check("The case records 7 voids above peers [ref:x].", LpClaimCheck.index(Map.of("id",
                "x", "businessDate", "2026-12-07", "openedAt", "2026-07-17T07:07:07.007Z", "at", "7:07", "subject",
                "staff-7", "ruleCode", "C7")))).extracting(LpClaimCheck.Unsupported::token).containsExactly("7");
        // A real figure next to a date is still found.
        assertThat(LpClaimCheck.check("7 voids [ref:x].", LpClaimCheck.index(Map.of("id", "x", "businessDate",
                "2026-12-07", "voids", 7)))).isEmpty();
    }

    @Test
    @DisplayName("a statement naming a figure without any citation is unsupported; plain prose is not judged")
    void uncited() {
        assertThat(check("The exposure is 12,500.50.")).hasSize(1);
        assertThat(check("A reviewer could compare the footage with the till record.")).isEmpty();
        assertThat(check("Decimals such as 40.00 stay whole [ref:f-1]. Next sentence [ref:e-1].")).isEmpty();
    }
}
