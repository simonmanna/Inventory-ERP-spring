package com.inventoryerp.kernel.settings;

import static com.inventoryerp.accounting.support.AccountingFixtures.JeLine.cr;
import static com.inventoryerp.accounting.support.AccountingFixtures.JeLine.dr;
import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.support.AccountingFixtures;
import com.inventoryerp.kernel.common.BusinessZone;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * ADR-S105: a company may change its time zone, unless that moves a posted entry into or out of a closed period. The
 * entry used here is posted at 21:30 UTC on the last day of last month: 00:30 on the 1st in Kampala, still 23:30 on the
 * last day in Juba.
 */
class TimeZoneLockIT extends AccountingFixtures {

    private static final String KAMPALA = "Africa/Kampala";
    private static final String JUBA = "Africa/Juba";

    private final LocalDate thisMonth = lastAndThisMonth()[1];
    private final LocalDate lastMonth = lastAndThisMonth()[0];
    private final LocalDate lastDay = thisMonth.minusDays(1);

    private Res zone(Books b, String zone) {
        return as(b, "PATCH", "/organizations/me/settings", Map.of("timezone", zone));
    }

    private String storedZone(Books b) {
        return okAs(b, 200, "GET", "/organizations/me", null).get("timezone").asString();
    }

    private BigDecimal revenue(Books b, LocalDate from, LocalDate to) {
        return new BigDecimal(pnl(b, from.toString(), to.toString()).get("revenue").asString());
    }

    /** Books in Kampala with 100 in the middle of last month and 50 half an hour after midnight on the 1st. */
    private Books kampalaBooks() {
        Books b = freshBooks();
        assertThat(zone(b, KAMPALA).status()).isEqualTo(200);
        monthlyPeriods(b, lastMonth, thisMonth);
        String cash = mappedCode(b.org(), "default_cash");
        String revenue = accountCodeOfSection(b.org(), "revenue");
        postJe(b, lastMonth.plusDays(14).toString(), List.of(dr(cash, 100), cr(revenue, 100)));
        Instant halfPastMidnight = lastDay.atTime(21, 30).toInstant(ZoneOffset.UTC);
        inTenant(b.org(), b.ownerId(), () -> posting.post(PostingRequest.of("GEN", halfPastMidnight, "Half past midnight",
                "acc_tz", UUID.randomUUID().toString(), null, List.of(
                        new PostingRequest.Line(account(b.org(), cash), BigDecimal.valueOf(50), null, null, cash, null,
                                null, null),
                        new PostingRequest.Line(account(b.org(), revenue), null, BigDecimal.valueOf(50), null, revenue,
                                null, null, null)))));
        assertThat(revenue(b, lastMonth, lastDay)).isEqualByComparingTo("100");
        assertThat(revenue(b, thisMonth, thisMonth)).isEqualByComparingTo("50");
        return b;
    }

    @Test
    @DisplayName("[ADR-S105] a zone change that moves an entry into a closed period is refused, until it is reopened")
    void refusedWhileThePeriodIsClosed() {
        Books b = kampalaBooks();
        String period = periodFor(b.org(), lastDay.toString());
        closePeriod(b, lastDay.toString());

        Res refused = zone(b, JUBA);
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(409);
        assertThat(refused.body().get("message").asString()).isEqualTo("The time zone cannot change to Africa/Juba: 1"
                + " posted journal entry would move into or out of a closed period. Reopen the period first.");
        assertThat(storedZone(b)).isEqualTo(KAMPALA);
        assertThat(revenue(b, thisMonth, thisMonth)).as("nothing moved").isEqualByComparingTo("50");

        assertThat(zone(b, "Africa/Nairobi").status()).as("the same clock moves no entry").isEqualTo(200);
        okAs(b, 200, "POST", "/fiscal-periods/" + period + "/reopen", null);
        assertThat(zone(b, JUBA).status()).isEqualTo(200);
        assertThat(storedZone(b)).isEqualTo(JUBA);
        assertThat(revenue(b, lastMonth, lastDay)).as("the entry is now on the last day of last month")
                .isEqualByComparingTo("150");
        assertThat(revenue(b, thisMonth, thisMonth)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("[ADR-S105] the books lock date protects its figures in the same way")
    void refusedByTheBooksLock() {
        Books b = kampalaBooks();
        Map<String, Object> controls = new HashMap<>(Map.of("requireFiscalPeriod", false, "autoCreatePeriods", false,
                "futurePostingLimitDays", 366));
        controls.put("booksLockDate", lastDay.toString());
        okAs(b, 200, "PUT", "/fiscal-periods/controls", controls);
        assertThat(zone(b, JUBA).status()).isEqualTo(409);
        controls.put("booksLockDate", lastDay.minusDays(1).toString());
        okAs(b, 200, "PUT", "/fiscal-periods/controls", controls);
        assertThat(zone(b, JUBA).status()).as("the entry stays after the lock date").isEqualTo(200);
    }

    @Test
    @DisplayName("[ADR-S105] a new company starts in the zone of the installation, not in UTC")
    void newCompanyStartsInTheServerZone() {
        Res boot = call("POST", "/organizations/bootstrap", Map.of("organizationCode", "tz-" + UUID.randomUUID()
                .toString().substring(0, 8), "organizationName", "Zone Co", "adminEmail", "owner@zone.test",
                "adminFirstName", "Owner", "adminPassword", "Owner@12345"), (String) null);
        assertThat(boot.status()).as(boot.raw().body()).isEqualTo(201);
        assertThat(BusinessZone.server().getId()).isEqualTo(KAMPALA);
        assertThat(jdbc.sql("SELECT timezone FROM \"Organization\" WHERE id = ?")
                .param(boot.body().get("organization").get("id").asString()).query(String.class).single())
                .isEqualTo(KAMPALA);
    }
}
