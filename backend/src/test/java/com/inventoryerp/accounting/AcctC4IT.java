package com.inventoryerp.accounting;

import static com.inventoryerp.accounting.support.AccountingFixtures.JeLine.cr;
import static com.inventoryerp.accounting.support.AccountingFixtures.JeLine.dr;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.accounting.application.AccountingDay;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.support.AccountingFixtures;
import com.inventoryerp.kernel.common.BusinessZone;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Accounting readiness Wave C, step C4: deferral slices of a closed month post into the open period and keep their
 * failure; refused offline sales hold the close and can be re-dated; organisation time zones are IANA names and a
 * stored fixed offset still works; strict posting defaults for new organisations.
 */
class AcctC4IT extends AccountingFixtures {

    @org.springframework.beans.factory.annotation.Autowired
    com.inventoryerp.core.application.OrganizationsService organizations;

    @Test
    @DisplayName("deferral: a slice of a closed month posts today, an open month's on its last day; a failed slice"
            + " keeps its reason and shows on the close checklist")
    void deferralReleaseDating() {
        Books b = freshBooks();
        LocalDate m0 = LocalDate.now().withDayOfMonth(1).minusMonths(2);
        List<String> periods = monthlyPeriods(b, m0, m0.plusMonths(1), m0.plusMonths(2));
        String revenueCode = accountCodeOfSection(b.org(), "revenue");
        String revenue = account(b.org(), revenueCode);
        String entry = postJe(b, m0.toString(), List.of(dr(mappedCode(b.org(), "default_bank"), 1200),
                cr(revenueCode, 1200)));
        String lineId = jdbc.sql("SELECT id FROM \"JournalLine\" WHERE \"journalEntryId\" = ? AND credit > 0")
                .param(entry).query(String.class).single();
        String id = okAs(b, 200, "POST", "/deferrals/from-journal-line", Map.of("journalLineId", lineId,
                "startDate", m0.toString(), "months", 12)).get("id").asString();
        Res approved = call("POST", "/deferrals/" + id + "/approve", null, secondAdmin(b));
        assertThat(approved.status()).as(approved.raw().body()).isEqualTo(200);
        closePeriod(b, m0.toString());

        LocalDate m1End = m0.plusMonths(2).minusDays(1);
        JsonNode run = okAs(b, 200, "POST", "/deferrals/run", Map.of("asOf", m1End.toString()));
        assertThat(run.get("failures")).as(run.toString()).isEmpty();
        assertThat(run.get("released").asInt()).isEqualTo(2);
        List<LocalDate> days = jdbc.sql("SELECT \"postingDate\" FROM \"JournalEntry\" WHERE \"organizationId\" = ? AND"
                + " \"sourceType\" = 'deferral_release' ORDER BY \"entryNumber\"").param(b.org())
                .query((rs, i) -> rs.getTimestamp(1).toLocalDateTime().toLocalDate()).list();
        // The fresh organisation's zone is UTC: postingDate is the UTC instant.
        // Entry numbers carry the year, so their order is not the order of the slices when the two days differ in it.
        assertThat(days).containsExactlyInAnyOrder(LocalDate.now(ZoneOffset.UTC), m1End);

        // A slice the engine refuses (manual posting off on its revenue account) keeps the reason.
        jdbc.sql("UPDATE \"Account\" SET \"allowManualPosting\" = false WHERE id = ?").param(revenue).update();
        LocalDate m2End = m0.plusMonths(3).minusDays(1);
        JsonNode failed = okAs(b, 200, "POST", "/deferrals/run", Map.of("asOf", m2End.toString()));
        assertThat(failed.get("failures")).hasSize(1);
        Map<String, Object> slice = jdbc.sql("SELECT \"lastError\", \"lastFailedAt\" FROM \"DeferralRelease\" WHERE"
                + " \"scheduleId\" = ? AND \"periodIndex\" = 3").param(id).query().singleRow();
        assertThat((String) slice.get("lastError")).isNotBlank();
        assertThat(slice.get("lastFailedAt")).isNotNull();
        JsonNode checklist = okAs(b, 200, "GET", "/fiscal-periods/" + periods.get(2) + "/close-checklist", null);
        assertThat(item(checklist, "deferral_releases").get("count").asLong()).isEqualTo(1);
        assertThat(item(checklist, "deferral_releases").get("blocking").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("sync: a refused offline sale up to the period end holds the close; re-date is only for sales refused"
            + " by a closed or locked period")
    void refusedOfflineSalesHoldTheClose() {
        Books b = freshBooks();
        List<String> periods = monthlyPeriods(b, lastAndThisMonth());
        LocalDate lastMonth = lastAndThisMonth()[0];
        String sale = deadLetter(b, "sale.checkout", lastMonth.plusDays(3),
                "Fiscal period 'P " + lastMonth + "' is closed; reopen or post to a different period");
        Res held = as(b, "POST", "/fiscal-periods/" + periods.getFirst() + "/close", null);
        assertThat(held.status()).as(held.raw().body()).isEqualTo(400);
        assertThat(held.body().get("message").asString()).contains("recorded offline").contains("Sync dead letters");
        JsonNode checklist = okAs(b, 200, "GET", "/fiscal-periods/" + periods.getFirst() + "/close-checklist", null);
        assertThat(item(checklist, "sync_money_dead_letters").get("count").asLong()).isEqualTo(1);
        assertThat(item(checklist, "sync_money_dead_letters").get("blocking").asBoolean()).isTrue();

        // Re-date: refused for another op type and for a refusal that is not about the period.
        String tax = deadLetter(b, "tax.upsert", lastMonth.plusDays(3), "Fiscal period 'x' is closed; reopen or post"
                + " to a different period");
        Res wrongType = as(b, "POST", "/sync/dead-letters/" + tax + "/redate", Map.of("note", "closed month"));
        assertThat(wrongType.status()).isEqualTo(400);
        assertThat(wrongType.body().get("message").asString()).contains("Only an offline sale");
        String price = deadLetter(b, "sale.checkout", lastMonth.plusDays(4), "The price has changed.");
        Res wrongReason = as(b, "POST", "/sync/dead-letters/" + price + "/redate", Map.of("note", "closed month"));
        assertThat(wrongReason.status()).isEqualTo(400);
        assertThat(wrongReason.body().get("message").asString()).contains("closed or locked");
        assertThat(as(b, "POST", "/sync/dead-letters/" + sale + "/redate", Map.of("note", " ")).status())
                .isEqualTo(400);

        // Discarded, the period closes.
        jdbc.sql("UPDATE \"SyncOpDeadLetter\" SET status = 'discarded' WHERE \"organizationId\" = ?").param(b.org())
                .update();
        okAs(b, 200, "POST", "/fiscal-periods/" + periods.getFirst() + "/close", null);
    }

    @Test
    @DisplayName("time zone: only IANA names are saved; a stored whole-hour offset reads as its Etc/GMT region and the"
            + " SQL conversions use interval arithmetic for other offsets")
    void timeZones() {
        Books b = freshBooks();
        assertThat(as(b, "PATCH", "/organizations/me/settings", Map.of("timezone", "+03:00")).status()).isEqualTo(400);
        assertThat(as(b, "PATCH", "/organizations/me/settings", Map.of("timezone", "Mars/Olympus")).status())
                .isEqualTo(400);
        Res ok = as(b, "PATCH", "/organizations/me/settings", Map.of("timezone", "Africa/Kampala"));
        assertThat(ok.status()).as(ok.raw().body()).isLessThan(300);

        assertThat(BusinessZone.region(ZoneId.of("+03:00"))).isEqualTo(ZoneId.of("Etc/GMT-3"));
        assertThat(BusinessZone.region(ZoneId.of("-05:00"))).isEqualTo(ZoneId.of("Etc/GMT+5"));
        assertThat(BusinessZone.region(ZoneId.of("Africa/Kampala"))).isEqualTo(ZoneId.of("Africa/Kampala"));
        ZoneId india = ZoneId.of("+05:30");
        assertThat(BusinessZone.region(india)).isEqualTo(india);
        String sql = AccountingDay.sqlFromWallClock("x", india);
        assertThat(sql).isEqualTo("(x - interval '19800 seconds')");
        Instant wall = Instant.parse("2026-03-31T23:59:59Z");
        Instant utc = jdbc.sql("SELECT " + AccountingDay.sqlFromWallClock("CAST(? AS timestamp)", india))
                .param(java.sql.Timestamp.valueOf("2026-03-31 23:59:59"))
                .query((rs, i) -> rs.getTimestamp(1).toLocalDateTime().toInstant(ZoneOffset.UTC)).single();
        assertThat(utc).isEqualTo(AccountingDay.fromWallClock(wall, india));

        // A Kampala organisation (fixed +03:00 stored before validation) still posts and reports.
        jdbc.sql("UPDATE \"Organization\" SET timezone = '+03:00' WHERE id = ?").param(b.org()).update();
        assertThat(AccountingDay.zone(jdbc, b.org())).isEqualTo(ZoneId.of("Etc/GMT-3"));
    }

    @Test
    @DisplayName("defaults: a new organisation requires a fiscal period and refuses a reused posting key")
    void strictDefaults() {
        Books b;
        org.springframework.test.util.ReflectionTestUtils.setField(organizations, "strictPosting", true);
        try {
            b = freshBooks();
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(organizations, "strictPosting", false);
        }
        assertThat(jdbc.sql("SELECT \"requireFiscalPeriod\" FROM \"Organization\" WHERE id = ?").param(b.org())
                .query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql("SELECT value #>> '{}' FROM \"Setting\" WHERE \"organizationId\" = ? AND key ="
                + " 'accounting.postingKeyReuse'").param(b.org()).query(String.class).single()).isEqualTo("refuse");
        // A day no period covers is refused (a past one: Wave D5 refuses a day more than 366 days ahead first).
        Instant next = Instant.parse((LocalDate.now().getYear() - 3) + "-06-15T09:00:00Z");
        String cash = account(b.org(), "1100");
        String rev = account(b.org(), accountCodeOfSection(b.org(), "revenue"));
        assertThatThrownBy(() -> inTenant(b.org(), b.ownerId(), () -> posting.post(PostingRequest.of("GEN", next,
                "outside", "c4_it", UUID.randomUUID().toString(), null, List.of(
                        PostingRequest.Line.debit(cash, 5, "Dr"), PostingRequest.Line.credit(rev, 5, "Cr"))))))
                .hasMessageContaining("posting requires an open period");
    }

    private String deadLetter(Books b, String opType, LocalDate occurredOn, String error) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"SyncOpDeadLetter\" (id, \"organizationId\", \"deviceId\", \"opId\", \"deviceSeq\","
                + " \"opType\", \"occurredAt\", payload, error, \"httpStatus\", \"failureCode\") VALUES (?, ?, ?, ?, 1, ?,"
                + " ?::timestamp, '{}'::jsonb, ?, 400, 'BUSINESS_RULE')").params(id, b.org(), UUID.randomUUID()
                .toString(), "op-" + id, opType, occurredOn + " 10:00:00", error).update();
        return id;
    }

    private String secondAdmin(Books b) {
        String role = jdbc.sql("SELECT ur.\"A\" FROM \"_UserRoles\" ur WHERE ur.\"B\" = ? LIMIT 1").param(b.ownerId())
                .query(String.class).single();
        String email = "checker-" + UUID.randomUUID().toString().substring(0, 8) + "@" + b.code() + ".test";
        createUser(b.org(), email, "Checker@12345", role);
        return login(b.code(), email, "Checker@12345");
    }

    private static JsonNode item(JsonNode checklist, String key) {
        for (JsonNode c : checklist.get("checks")) {
            if (key.equals(c.get("key").asString())) {
                return c;
            }
        }
        throw new AssertionError("no checklist item " + key + " in " + checklist);
    }
}
