package com.inventoryerp.accounting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.accounting.support.AccountingFixtures;
import com.inventoryerp.accounting.support.AccountingFixtures.JeLine;
import com.inventoryerp.core.application.OrganizationsService;
import com.inventoryerp.kernel.approvals.SegregationOfDutiesService;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;

/**
 * Accounting readiness Wave D, step D6 (controls): the close checklist is signed with its own permission, the POS
 * write-off pairs start switched on for a new organisation, and the database itself refuses a journal line on another
 * organisation's account and a posted entry in closed books (V861), whatever writes the row.
 */
class AcctD6IT extends AccountingFixtures {

    private static final String CASH = "1100";
    private static final ZoneId KAMPALA = ZoneId.of("Africa/Kampala");

    @Autowired
    OrganizationsService organizations;

    private String userWith(Books b, String... permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, b.org(), "D6 " + role, permissions).update();
        String email = "d6-" + role.substring(0, 8) + "@" + b.code() + ".test";
        createUser(b.org(), email, "D6user@12345", role);
        return login(b.code(), email, "D6user@12345");
    }

    /** A journal entry written by a raw statement, the way a seeder or a repair script would. */
    private void insertEntry(Books b, String id, String status, Instant postingDate) {
        String journal = jdbc.sql("SELECT id FROM \"Journal\" WHERE \"organizationId\" = ? AND code = 'GEN'")
                .param(b.org()).query(String.class).single();
        jdbc.sql("INSERT INTO \"JournalEntry\" (id, \"organizationId\", \"journalId\", \"entryNumber\","
                        + " \"postingDate\", status, \"postedAt\", description, \"updatedAt\") VALUES (?, ?, ?, ?, ?,"
                        + " ?::\"JournalEntryStatus\", now(), 'D6 guard test', now())")
                .params(id, b.org(), journal, "D6-" + id.substring(0, 8),
                        Timestamp.valueOf(LocalDateTime.ofInstant(postingDate, ZoneOffset.UTC)), status).update();
    }

    private void insertLine(String org, String entryId, String accountId, String debit, String credit, int lineNumber) {
        jdbc.sql("INSERT INTO \"JournalLine\" (id, \"organizationId\", \"journalEntryId\", \"accountId\", debit,"
                        + " credit, \"baseDebit\", \"baseCredit\", \"lineNumber\") VALUES (?, ?, ?, ?, ?::numeric,"
                        + " ?::numeric, ?::numeric, ?::numeric, ?)")
                .params(UUID.randomUUID().toString(), org, entryId, accountId, debit, credit, debit, credit, lineNumber)
                .update();
    }

    /** A balanced entry with two lines, inserted as {@code status} in one transaction of the organisation. */
    private String rawEntry(Books b, String status, Instant postingDate) {
        String id = UUID.randomUUID().toString();
        String cash = account(b.org(), CASH);
        String revenue = account(b.org(), accountCodeOfSection(b.org(), "revenue"));
        inTenant(b.org(), b.ownerId(), () -> {
            insertEntry(b, id, status, postingDate);
            insertLine(b.org(), id, cash, "10", "0", 1);
            insertLine(b.org(), id, revenue, "0", "10", 2);
        });
        return id;
    }

    private long entries(String id) {
        return jdbc.sql("SELECT count(*) FROM \"JournalEntry\" WHERE id = ?").param(id).query(Long.class).single();
    }

    private String status(String entryId) {
        return jdbc.sql("SELECT status::text FROM \"JournalEntry\" WHERE id = ?").param(entryId).query(String.class)
                .single();
    }

    // ------------------------------------------------------------------ checklist sign-off permission

    @Test
    @DisplayName("permission: signing a close-checklist step needs fiscal_period:sign_off, not fiscal_period:update; the"
            + " Finance Manager template and every role that held fiscal_period:update hold it")
    void checklistSignOffPermission() {
        Books b = freshBooks();
        String period = monthlyPeriods(b, lastAndThisMonth()).getLast();
        String path = "/fiscal-periods/" + period + "/close-checklist/bank_reconciled";
        Map<String, Object> sign = new LinkedHashMap<>();
        sign.put("signed", true);
        sign.put("note", "Agreed to the statements");

        String updater = userWith(b, "fiscal_period:read", "fiscal_period:update");
        Res refused = call("PUT", path, sign, updater);
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(403);
        assertThat(refused.body().get("message").asString()).contains("fiscal_period:sign_off");

        String signer = userWith(b, "fiscal_period:read", "fiscal_period:sign_off");
        Res signed = call("PUT", path, sign, signer);
        assertThat(signed.status()).as(signed.raw().body()).isEqualTo(200);
        assertThat(inTenant(b.org(), b.ownerId(), () -> jdbc.sql("SELECT count(*) FROM \"PeriodCloseSignOff\" WHERE"
                + " \"periodId\" = ?").param(period).query(Long.class).single())).isEqualTo(1);

        assertThat(jdbc.sql("SELECT permissions @> ARRAY['fiscal_period:sign_off'] FROM \"Role\" WHERE"
                + " \"organizationId\" = ? AND name = 'Finance Manager'").param(b.org()).query(Boolean.class).single())
                .as("the Finance Manager template").isTrue();
        // V860: nobody lost the sign-off. Roles other tests made after the migration are theirs to shape.
        assertThat(jdbc.sql("SELECT count(*) FROM \"Role\" WHERE name IN ('Administrator', 'Finance Manager') AND"
                + " \"deletedAt\" IS NULL AND permissions @> ARRAY['fiscal_period:update'] AND NOT permissions @>"
                + " ARRAY['fiscal_period:sign_off']").query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM \"Permission\" WHERE key = 'fiscal_period:sign_off'")
                .query(Long.class).single()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ separation of duties

    @Test
    @DisplayName("SoD: the catalogue lists the two POS write-off pairs; a new organisation starts with them on")
    void posWriteOffPairsOnByDefault() {
        assertThat(Arrays.stream(SegregationOfDutiesService.NEW_ORG_DEFAULTS.split(",")).map(String::trim).toList())
                .contains(SegregationOfDutiesService.POS_WRITE_OFF, SegregationOfDutiesService.STORED_VALUE_WRITE_OFF);
        Object before = ReflectionTestUtils.getField(organizations, "sodDefaults");
        ReflectionTestUtils.setField(organizations, "sodDefaults",
                Arrays.stream(SegregationOfDutiesService.NEW_ORG_DEFAULTS.split(",")).map(String::trim).toList());
        Books b;
        try {
            b = freshBooks();
        } finally {
            ReflectionTestUtils.setField(organizations, "sodDefaults", before);
        }
        assertThat(jdbc.sql("SELECT \"pairKey\" FROM \"SodRule\" WHERE \"organizationId\" = ? AND \"isActive\"")
                .param(b.org()).query(String.class).list())
                .contains(SegregationOfDutiesService.POS_WRITE_OFF, SegregationOfDutiesService.STORED_VALUE_WRITE_OFF);
        JsonNode rules = okAs(b, 200, "GET", "/approval-controls/sod-rules", null);
        for (String pair : List.of(SegregationOfDutiesService.POS_WRITE_OFF,
                SegregationOfDutiesService.STORED_VALUE_WRITE_OFF)) {
            JsonNode rule = null;
            for (JsonNode r : rules) {
                if (pair.equals(r.get("pairKey").asString())) {
                    rule = r;
                }
            }
            assertThat(rule).as(pair).isNotNull();
            assertThat(rule.get("isActive").asBoolean()).isTrue();
            assertThat(rule.get("alwaysOn").asBoolean()).as("can be switched off").isFalse();
        }
    }

    @Test
    @DisplayName("SoD: whoever ran the auto-match of a bank statement cannot sign its reconciliation off; another user can")
    void bankSignOffAfterAutoMatch() {
        Object before = ReflectionTestUtils.getField(organizations, "sodDefaults");
        ReflectionTestUtils.setField(organizations, "sodDefaults",
                Arrays.stream(SegregationOfDutiesService.NEW_ORG_DEFAULTS.split(",")).map(String::trim).toList());
        Books b;
        try {
            b = freshBooks();
        } finally {
            ReflectionTestUtils.setField(organizations, "sodDefaults", before);
        }
        String day = LocalDate.now().minusDays(1).toString();
        String bankCode = mappedCode(b.org(), "default_bank");
        String bank = account(b.org(), bankCode);
        postJe(b, day, List.of(JeLine.dr(bankCode, 500), JeLine.cr("3100", 500)));
        okAs(b, 200, "POST", "/bank-reconciliation/import", Map.of("bankAccountId", bank, "currencyCode",
                baseCurrency(b.org()), "lines", List.of(Map.of("postedAt", day, "externalRef", "D6-TRF", "description",
                        "Transfer in", "amount", 500))));
        JsonNode run = okAs(b, 200, "POST", "/bank-reconciliation/match?bankAccountId=" + bank, Map.of());
        assertThat(run.get("matched").asInt()).isEqualTo(1);

        Map<String, Object> statement = Map.of("bankAccountId", bank, "asOf", day, "closingBalance", 500);
        Res own = as(b, "POST", "/bank-reconciliation/statement", statement);
        assertThat(own.status()).as(own.raw().body()).isEqualTo(403);
        assertThat(own.body().get("message").asString()).contains("Separation of duties")
                .contains("Bank reconciliation sign-off");

        String role = jdbc.sql("SELECT ur.\"A\" FROM \"_UserRoles\" ur WHERE ur.\"B\" = ? LIMIT 1").param(b.ownerId())
                .query(String.class).single();
        String email = "checker-" + UUID.randomUUID().toString().substring(0, 8) + "@" + b.code() + ".test";
        createUser(b.org(), email, "Checker@12345", role);
        Res other = call("POST", "/bank-reconciliation/statement", statement, login(b.code(), email, "Checker@12345"));
        assertThat(other.status()).as(other.raw().body()).isLessThan(300);
    }

    // ------------------------------------------------------------------ database guards (V861)

    @Test
    @DisplayName("guard: a journal line cannot use another organisation's account, nor carry another organisation than"
            + " its entry, even on a draft")
    void lineStaysInItsCompany() {
        Books a = freshBooks();
        Books other = freshBooks();
        String own = account(a.org(), CASH);
        String foreign = account(other.org(), CASH);
        String draft = UUID.randomUUID().toString();
        inTenant(a.org(), a.ownerId(), () -> insertEntry(a, draft, "draft", Instant.now()));

        assertThatThrownBy(() -> inTenant(a.org(), a.ownerId(), () -> insertLine(a.org(), draft, foreign, "10", "0", 1)))
                .hasStackTraceContaining("uses an account of another organization");
        assertThatThrownBy(() -> inTenant(other.org(), other.ownerId(),
                () -> insertLine(other.org(), draft, foreign, "10", "0", 1)))
                .hasStackTraceContaining("belongs to another organization than the entry");
        assertThat(lines(draft)).isEmpty();

        // its own account goes in, and cannot be repointed afterwards
        inTenant(a.org(), a.ownerId(), () -> insertLine(a.org(), draft, own, "10", "0", 1));
        assertThatThrownBy(() -> inTenant(a.org(), a.ownerId(), () -> jdbc.sql("UPDATE \"JournalLine\" SET \"accountId\" = ?"
                + " WHERE \"journalEntryId\" = ?").params(foreign, draft).update()))
                .hasStackTraceContaining("uses an account of another organization");
        assertThat(lines(draft)).hasSize(1);
        inTenant(a.org(), a.ownerId(), () -> jdbc.sql("DELETE FROM \"JournalLine\" WHERE \"journalEntryId\" = ?")
                .param(draft).update());
    }

    @Test
    @DisplayName("guard: a posted entry cannot be written into a closed period, a draft there cannot be posted; an open"
            + " period takes both")
    void noPostingIntoClosedPeriod() {
        Books b = freshBooks();
        LocalDate[] months = lastAndThisMonth();
        monthlyPeriods(b, months);
        closePeriod(b, months[0].plusDays(9).toString());
        Instant closedDay = months[0].plusDays(9).atTime(10, 0).toInstant(ZoneOffset.UTC);
        Instant openDay = months[1].atTime(10, 0).toInstant(ZoneOffset.UTC);

        assertThatThrownBy(() -> rawEntry(b, "posted", closedDay)).hasStackTraceContaining("is closed; journal entry");
        String draft = rawEntry(b, "draft", closedDay);
        assertThatThrownBy(() -> inTenant(b.org(), b.ownerId(), () -> jdbc.sql("UPDATE \"JournalEntry\" SET status ="
                + " 'posted' WHERE id = ?").param(draft).update())).hasStackTraceContaining("is closed; journal entry");
        assertThat(status(draft)).isEqualTo("draft");
        inTenant(b.org(), b.ownerId(), () -> {
            jdbc.sql("DELETE FROM \"JournalLine\" WHERE \"journalEntryId\" = ?").param(draft).update();
            jdbc.sql("DELETE FROM \"JournalEntry\" WHERE id = ?").param(draft).update();
        });

        String posted = rawEntry(b, "posted", openDay);
        assertThat(status(posted)).isEqualTo("posted");
        String openDraft = rawEntry(b, "draft", openDay);
        inTenant(b.org(), b.ownerId(), () -> jdbc.sql("UPDATE \"JournalEntry\" SET status = 'posted' WHERE id = ?")
                .param(openDraft).update());
        assertThat(status(openDraft)).isEqualTo("posted");

        // A locked period is closed for the database too; the API role cannot switch the guard off.
        Res locked = as(b, "POST", "/fiscal-periods/" + periodFor(b.org(), months[0].plusDays(9).toString()) + "/lock",
                null);
        assertThat(locked.status()).as(locked.raw().body()).isBetween(200, 204);
        assertThatThrownBy(() -> rawEntry(b, "posted", closedDay)).hasStackTraceContaining("is locked; journal entry");
        String refused = UUID.randomUUID().toString();
        assertThatThrownBy(() -> inTenant(b.org(), b.ownerId(), () -> {
            jdbc.sql("SET LOCAL app.evidence_purge = 'on'").update();
            insertEntry(b, refused, "posted", closedDay);
        })).hasStackTraceContaining("is locked; journal entry");
        assertThat(entries(refused)).isZero();
    }

    @Test
    @DisplayName("guard: the books lock date closes the database too; the day after it is open")
    void noPostingBehindTheBooksLock() {
        Books b = freshBooks();
        LocalDate lock = LocalDate.now().minusDays(20);
        jdbc.sql("UPDATE \"Organization\" SET \"booksLockDate\" = ? WHERE id = ?")
                .params(Timestamp.valueOf(lock.atTime(23, 59, 59, 999_000_000)), b.org()).update();
        assertThatThrownBy(() -> rawEntry(b, "posted", lock.atTime(12, 0).toInstant(ZoneOffset.UTC)))
                .hasStackTraceContaining("Books are locked through " + lock);
        String after = rawEntry(b, "posted", lock.plusDays(1).atTime(0, 30).toInstant(ZoneOffset.UTC));
        assertThat(status(after)).isEqualTo("posted");
    }

    @Test
    @DisplayName("guard: the period is read on the organisation's wall clock (Africa/Kampala), like the application's check")
    void closedPeriodOnTheLocalDay() {
        Books b = freshBooks();
        jdbc.sql("UPDATE \"Organization\" SET timezone = ? WHERE id = ?").params(KAMPALA.getId(), b.org()).update();
        LocalDate[] months = lastAndThisMonth();
        monthlyPeriods(b, months);
        closePeriod(b, months[0].plusDays(9).toString());

        // 00:30 on the 1st of the open month in Kampala is 21:30 UTC on the last day of the closed month: open.
        Instant firstHalfHour = months[1].atTime(0, 30).atZone(KAMPALA).toInstant();
        assertThat(LocalDate.ofInstant(firstHalfHour, ZoneOffset.UTC)).isEqualTo(months[1].minusDays(1));
        assertThat(status(rawEntry(b, "posted", firstHalfHour))).isEqualTo("posted");
        // ... and the application agrees.
        String cash = account(b.org(), CASH);
        String revenue = account(b.org(), accountCodeOfSection(b.org(), "revenue"));
        Map<String, Object> viaApp = inTenant(b.org(), b.ownerId(), () -> posting.post(
                com.inventoryerp.accounting.application.PostingRequest.of("GEN", firstHalfHour, "D6 first half hour",
                        "acc0", UUID.randomUUID().toString(), null, List.of(
                                com.inventoryerp.accounting.application.PostingRequest.Line.debit(cash, "5", "D6"),
                                com.inventoryerp.accounting.application.PostingRequest.Line.credit(revenue, "5", "D6")))));
        assertThat(status((String) viaApp.get("id"))).isEqualTo("posted");

        // 01:00 on the 1st of the closed month in Kampala is 22:00 UTC the day before, a day no period covers: closed.
        Instant firstHour = months[0].atTime(1, 0).atZone(KAMPALA).toInstant();
        assertThat(LocalDate.ofInstant(firstHour, ZoneOffset.UTC)).isEqualTo(months[0].minusDays(1));
        assertThatThrownBy(() -> rawEntry(b, "posted", firstHour)).hasStackTraceContaining("is closed; journal entry");
        assertThatThrownBy(() -> inTenant(b.org(), b.ownerId(), () -> posting.post(
                com.inventoryerp.accounting.application.PostingRequest.of("GEN", firstHour, "D6 first hour", "acc0",
                        UUID.randomUUID().toString(), null, List.of(
                                com.inventoryerp.accounting.application.PostingRequest.Line.debit(cash, "5", "D6"),
                                com.inventoryerp.accounting.application.PostingRequest.Line.credit(revenue, "5", "D6"))))))
                .hasStackTraceContaining("is closed; reopen or post to a different period");
    }
}
