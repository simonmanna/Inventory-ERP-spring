package com.inventoryerp.accounting;

import static com.inventoryerp.accounting.support.AccountingFixtures.JeLine.cr;
import static com.inventoryerp.accounting.support.AccountingFixtures.JeLine.dr;
import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.support.AccountingFixtures;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Accounting readiness Wave C, step C6: the account ledger pages, and each page's running balance carries over. */
class AcctC6IT extends AccountingFixtures {

    private static final String CASH = "1100";

    @Test
    @DisplayName("account ledger: pages in a stable order; a page's running balance starts where the last one ended;"
            + " the closing balance is the range's; bad paging is refused")
    void pagedAccountLedger() {
        Books b = freshBooks();
        String revenue = accountCodeOfSection(b.org(), "revenue");
        for (int i = 1; i <= 7; i++) {
            postJe(b, today(), List.of(dr(CASH, 10 * i), cr(revenue, 10 * i)));
        }
        String cash = account(b.org(), CASH);
        String base = "/reports/accounting/account-ledger/" + cash;
        JsonNode all = okAs(b, 200, "GET", base, null);
        int total = all.get("lines").size();
        assertThat(total).isGreaterThanOrEqualTo(7);
        assertThat(all.has("page")).as("unpaged answer keeps its shape").isFalse();

        List<String> ids = new ArrayList<>();
        List<String> balances = new ArrayList<>();
        BigDecimal carried = null;
        for (int page = 1; page <= (total + 2) / 3; page++) {
            JsonNode p = okAs(b, 200, "GET", base + "?page=" + page + "&pageSize=3", null);
            assertThat(p.get("total").asLong()).isEqualTo(total);
            assertThat(p.get("closingBalance").asString()).isEqualTo(all.get("closingBalance").asString());
            if (carried != null) {
                assertThat(new BigDecimal(p.get("pageOpeningBalance").asString())).isEqualByComparingTo(carried);
            }
            for (JsonNode l : p.get("lines")) {
                ids.add(l.get("id").asString());
                balances.add(l.get("balance").asString());
                carried = new BigDecimal(l.get("balance").asString());
            }
        }
        List<String> allIds = new ArrayList<>();
        List<String> allBalances = new ArrayList<>();
        all.get("lines").forEach(l -> {
            allIds.add(l.get("id").asString());
            allBalances.add(l.get("balance").asString());
        });
        assertThat(ids).isEqualTo(allIds);
        assertThat(balances).isEqualTo(allBalances);

        // Wave D (D7, the page is one pass now): a page past the last line has no lines, and the balance it starts
        // from carries every line before it.
        JsonNode past = okAs(b, 200, "GET", base + "?page=" + ((total + 2) / 3 + 5) + "&pageSize=3", null);
        assertThat(past.get("lines").size()).isZero();
        assertThat(past.get("total").asLong()).isEqualTo(total);
        assertThat(past.get("pageOpeningBalance").asString()).isEqualTo(all.get("closingBalance").asString());
        assertThat(past.get("closingBalance").asString()).isEqualTo(all.get("closingBalance").asString());

        assertThat(as(b, "GET", base + "?page=0", null).status()).isEqualTo(400);
        assertThat(as(b, "GET", base + "?pageSize=5000", null).status()).isEqualTo(400);
    }
}
