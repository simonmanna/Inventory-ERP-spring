package com.inventoryerp.accounting;

import static com.inventoryerp.accounting.support.AccountingFixtures.JeLine.cr;
import static com.inventoryerp.accounting.support.AccountingFixtures.JeLine.dr;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.accounting.support.AccountingFixtures;
import com.inventoryerp.core.application.OrganizationsService;
import com.inventoryerp.kernel.approvals.SegregationOfDutiesService;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;

/**
 * Accounting readiness Wave C, step C5: split period-end permissions, finance separation-of-duties pairs on by default
 * for new organisations, the audit trail of manual journals and rates, evidence guards and the CurrencyRate policies.
 */
class AcctC5IT extends AccountingFixtures {

    private static final String CASH = "1100";

    @Autowired
    OrganizationsService organizations;

    /** A fresh organisation created with the production SoD defaults (the test suite turns most of them off). */
    private Books booksWithProductionSod() {
        Object before = ReflectionTestUtils.getField(organizations, "sodDefaults");
        ReflectionTestUtils.setField(organizations, "sodDefaults",
                Arrays.stream(SegregationOfDutiesService.NEW_ORG_DEFAULTS.split(",")).map(String::trim).toList());
        try {
            return freshBooks();
        } finally {
            ReflectionTestUtils.setField(organizations, "sodDefaults", before);
        }
    }

    private String userWith(Books b, String... permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, b.org(), "C5 " + role, permissions).update();
        String email = "c5-" + role.substring(0, 8) + "@" + b.code() + ".test";
        createUser(b.org(), email, "C5user@12345", role);
        return login(b.code(), email, "C5user@12345");
    }

    private String secondAdmin(Books b) {
        String role = jdbc.sql("SELECT ur.\"A\" FROM \"_UserRoles\" ur WHERE ur.\"B\" = ? LIMIT 1").param(b.ownerId())
                .query(String.class).single();
        String email = "checker-" + UUID.randomUUID().toString().substring(0, 8) + "@" + b.code() + ".test";
        createUser(b.org(), email, "Checker@12345", role);
        return login(b.code(), email, "Checker@12345");
    }

    private long audits(Books b, String entity, String entityId, String action) {
        return jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE \"organizationId\" = ? AND entity = ? AND \"entityId\" ="
                + " ? AND action::text = ?").params(b.org(), entity, entityId, action).query(Long.class).single();
    }

    @Test
    @DisplayName("permissions: closing and locking a period need fiscal_period:close / :lock, not fiscal_period:update;"
            + " finance role templates are seeded")
    void periodPermissions() {
        Books b = freshBooks();
        List<String> periods = monthlyPeriods(b, lastAndThisMonth());
        String updater = userWith(b, "fiscal_period:read", "fiscal_period:update");
        Res refused = call("POST", "/fiscal-periods/" + periods.getFirst() + "/close", null, updater);
        assertThat(refused.status()).isEqualTo(403);
        assertThat(refused.body().get("message").asString()).contains("fiscal_period:close");
        String closer = userWith(b, "fiscal_period:read", "fiscal_period:close");
        Res closed = call("POST", "/fiscal-periods/" + periods.getFirst() + "/close", null, closer);
        assertThat(closed.status()).as(closed.raw().body()).isEqualTo(200);
        assertThat(call("POST", "/fiscal-periods/" + periods.getFirst() + "/lock", null, closer).status())
                .isEqualTo(403);
        String locker = userWith(b, "fiscal_period:read", "fiscal_period:lock");
        assertThat(call("POST", "/fiscal-periods/" + periods.getFirst() + "/lock", null, locker).status())
                .isBetween(200, 204);

        List<String> roles = jdbc.sql("SELECT name FROM \"Role\" WHERE \"organizationId\" = ? AND name IN"
                + " ('Bookkeeper', 'Accountant', 'Finance Manager')").param(b.org()).query(String.class).list();
        assertThat(roles).containsExactlyInAnyOrder("Bookkeeper", "Accountant", "Finance Manager");
    }

    @Test
    @DisplayName("the Bookkeeper template is enough to write a journal entry and a bill: the lists its forms load, then"
            + " the draft; it does not post it, the Accountant template does")
    void bookkeeperDraftsAnEntry() {
        Books b = freshBooks();
        String bookkeeper = holderOf(b, "Bookkeeper");
        for (String list : List.of("/accounts", "/partners", "/products", "/taxes", "/vendor-bills", "/invoices")) {
            assertThat(call("GET", list, null, bookkeeper).status()).as(list).isEqualTo(200);
        }
        Res journals = call("GET", "/journals?pageSize=100", null, bookkeeper);
        assertThat(journals.status()).as(journals.raw().body()).isEqualTo(200);
        assertThat(journals.body().get("data").findValuesAsString("code")).contains("GEN");
        Res draft = call("POST", "/journal-entries", Map.of("journalCode", "GEN", "date", today(), "description",
                "Bank charges", "lines", List.of(
                        Map.of("accountId", account(b.org(), accountCodeOfSection(b.org(), "revenue")), "credit", 40),
                        Map.of("accountId", account(b.org(), CASH), "debit", 40))), keyed(bookkeeper));
        assertThat(draft.status()).as(draft.raw().body()).isEqualTo(200);
        String post = "/journal-entries/" + draft.body().get("id").asString() + "/post";
        assertThat(call("POST", post, null, keyed(bookkeeper)).status()).isEqualTo(403);
        Res posted = call("POST", post, null, keyed(holderOf(b, "Accountant")));
        assertThat(posted.status()).as(posted.raw().body()).isEqualTo(200);
    }

    private String holderOf(Books b, String template) {
        String role = jdbc.sql("SELECT id FROM \"Role\" WHERE \"organizationId\" = ? AND name = ?")
                .params(b.org(), template).query(String.class).single();
        String email = template.toLowerCase().replace(' ', '-') + "@" + b.code() + ".test";
        createUser(b.org(), email, "C5user@12345", role);
        return login(b.code(), email, "C5user@12345");
    }

    private static Map<String, String> keyed(String bearer) {
        return Map.of("Authorization", "Bearer " + bearer, "Idempotency-Key", UUID.randomUUID().toString());
    }

    @Test
    @DisplayName("SoD: a new organisation starts with the finance pairs on; the author of a journal or a VAT"
            + " settlement cannot reverse it, another user can")
    void financeSodDefaults() {
        Books b = booksWithProductionSod();
        List<String> pairs = jdbc.sql("SELECT \"pairKey\" FROM \"SodRule\" WHERE \"organizationId\" = ? AND"
                + " \"isActive\"").param(b.org()).query(String.class).list();
        assertThat(pairs).contains(SegregationOfDutiesService.DOCUMENT_REVERSAL,
                SegregationOfDutiesService.JOURNAL_REVERSAL, SegregationOfDutiesService.VAT_SETTLEMENT,
                SegregationOfDutiesService.BANK_STATEMENT_SIGNOFF);

        String entry = postManualJe(b, today(), List.of(dr(CASH, 40), cr(accountCodeOfSection(b.org(), "revenue"),
                40)));
        Res own = moneyAs(b, "POST", "/journal-entries/" + entry + "/reverse", null);
        assertThat(own.status()).as(own.raw().body()).isEqualTo(403);
        assertThat(own.body().get("message").asString()).contains("Separation of duties");
        String checker = secondAdmin(b);
        Res other = call("POST", "/journal-entries/" + entry + "/reverse", null,
                Map.of("Authorization", "Bearer " + checker, "Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(other.status()).as(other.raw().body()).isEqualTo(200);
        assertThat(audits(b, "JournalEntry", entry, "cancel")).isEqualTo(1);

        String settlement = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"TaxSettlement\" (id, \"organizationId\", \"periodFrom\", \"periodTo\", \"outputTax\","
                + " \"inputTax\", \"netPayable\", \"settledBy\") VALUES (?, ?, ?::timestamp, ?::timestamp, 0, 0, 0, ?)")
                .params(settlement, b.org(), LocalDate.now().minusMonths(2).withDayOfMonth(1) + " 00:00:00",
                        LocalDate.now().withDayOfMonth(1).minusDays(1) + " 23:59:59.999", b.ownerId()).update();
        Res ownVat = moneyAs(b, "POST", "/tax-settlements/" + settlement + "/reverse", null);
        assertThat(ownVat.status()).as(ownVat.raw().body()).isEqualTo(403);
        Res otherVat = call("POST", "/tax-settlements/" + settlement + "/reverse", null,
                Map.of("Authorization", "Bearer " + checker, "Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(otherVat.status()).as(otherVat.raw().body()).isEqualTo(200);
    }

    @Test
    @DisplayName("audit: a manual journal posted through the API and a currency rate are audited")
    void auditTrail() {
        Books b = freshBooks();
        String revenue = account(b.org(), accountCodeOfSection(b.org(), "revenue"));
        Res draft = moneyAs(b, "POST", "/journal-entries", Map.of("journalCode", "GEN", "date", today(), "description",
                "C5 manual", "lines", List.of(Map.of("accountId", account(b.org(), CASH), "debit", 25, "credit", 0),
                        Map.of("accountId", revenue, "debit", 0, "credit", 25))));
        assertThat(draft.status()).as(draft.raw().body()).isBetween(200, 201);
        String id = draft.body().get("id").asString();
        if (!"posted".equals(draft.body().get("status").asString())) {
            Res posted = call("POST", "/journal-entries/" + id + "/post", null,
                    Map.of("Authorization", "Bearer " + secondAdmin(b), "Idempotency-Key",
                            UUID.randomUUID().toString()));
            assertThat(posted.status()).as(posted.raw().body()).isBetween(200, 201);
            assertThat(audits(b, "JournalEntry", id, "post")).isEqualTo(1);
        }

        String ccy = testCurrency();
        assertThat(rate(b, ccy, baseCurrency(b.org()), today(), "1.25").status()).isBetween(200, 201);
        assertThat(jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE \"organizationId\" = ? AND entity = 'CurrencyRate'"
                + " AND action::text = 'create' AND \"newValues\"->>'fromCode' = ?").params(b.org(), ccy)
                .query(Long.class).single()).isEqualTo(1);
    }

    @Test
    @DisplayName("evidence: a reversed VAT settlement, an FX revaluation and a document reversal cannot be edited;"
            + " CurrencyRate writes are limited to the company's own rows")
    void evidenceGuards() {
        Books b = freshBooks();
        String settlement = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"TaxSettlement\" (id, \"organizationId\", \"periodFrom\", \"periodTo\", \"outputTax\","
                + " \"inputTax\", \"netPayable\", \"settledBy\") VALUES (?, ?, now() - interval '40 days',"
                + " now() - interval '10 days', 0, 0, 0, ?)").params(settlement, b.org(), b.ownerId()).update();
        assertThatThrownBy(() -> jdbc.sql("UPDATE \"TaxSettlement\" SET \"netPayable\" = 5 WHERE id = ?")
                .param(settlement).update()).hasMessageContaining("settlement evidence");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM \"TaxSettlement\" WHERE id = ?").param(settlement).update())
                .hasMessageContaining("settlement evidence");
        // The one change allowed: being undone, once.
        jdbc.sql("UPDATE \"TaxSettlement\" SET \"reversedAt\" = now(), \"reversedBy\" = ? WHERE id = ?")
                .params(b.ownerId(), settlement).update();
        assertThatThrownBy(() -> jdbc.sql("UPDATE \"TaxSettlement\" SET \"reversedAt\" = NULL WHERE id = ?")
                .param(settlement).update()).hasMessageContaining("settlement evidence");

        for (String trigger : List.of("FxRevaluation_evidence", "DocumentReversal_append_only")) {
            String table = trigger.substring(0, trigger.indexOf('_'));
            assertThat(jdbc.sql("SELECT count(*) FROM pg_trigger WHERE tgrelid = ?::regclass AND tgname = ?")
                    .params("\"" + table + "\"", trigger).query(Long.class).single()).isEqualTo(1);
        }

        Map<String, Object> write = jdbc.sql("SELECT qual, with_check FROM pg_policies WHERE tablename = 'CurrencyRate'"
                + " AND policyname = 'tenant_isolation'").query().singleRow();
        assertThat(String.valueOf(write.get("qual"))).doesNotContain("IS NULL");
        assertThat(jdbc.sql("SELECT string_agg(policyname || ':' || cmd, ',' ORDER BY policyname) FROM pg_policies"
                + " WHERE tablename = 'CurrencyRate'").query(String.class).single())
                .isEqualTo("currency_rate_read:SELECT,tenant_isolation:ALL");
    }
}
