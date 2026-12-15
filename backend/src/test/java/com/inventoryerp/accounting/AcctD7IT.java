package com.inventoryerp.accounting;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.LedgerIntegrityService;
import com.inventoryerp.accounting.support.AccountingFixtures;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Accounting Wave D, step D7 (readiness review 2026-12-14): the Ledger integrity screen reads the report of the last
 * recorded run ({@code GET /reports/accounting/integrity}) instead of scanning the ledger on every request; the live
 * scan is its own route and needs the period-end permission.
 */
class AcctD7IT extends AccountingFixtures {

    private static final String STORED = "/reports/accounting/integrity";
    private static final String LIVE = "/reports/accounting/integrity/live";
    private static final String RUN = "/reports/accounting/integrity/run";

    @Test
    @DisplayName("GET /integrity serves the last recorded run: unchanged until the next run, one per company")
    void integrityReportIsTheLastRun() {
        Books b = freshBooks();

        // Before the first run there is nothing to serve, and nothing is computed.
        JsonNode never = okAs(b, 200, "GET", STORED, null);
        assertThat(never.get("checkedAt").isNull()).isTrue();
        assertThat(never.get("ok").isNull()).isTrue();
        assertThat(never.get("checks").size()).isZero();

        // A run records its report, in the shape of the live one.
        assertThat(okAs(b, 200, "POST", RUN, null).get("ok").asBoolean()).isTrue();
        JsonNode first = okAs(b, 200, "GET", STORED, null);
        JsonNode live = okAs(b, 200, "GET", LIVE, null);
        assertThat(first.get("ok").asBoolean()).isTrue();
        assertThat(first.get("checkedAt").asString()).isNotBlank();
        assertThat(first.get("rowLimit").asInt()).isEqualTo(200);
        assertThat(keys(first)).isEqualTo(keys(live)).hasSizeGreaterThan(20);
        assertThat(names(first.get("checks").get(0))).isEqualTo(names(live.get("checks").get(0)));

        // The ledger changes behind a bank statement: the live scan sees it, the stored report waits for a run.
        jdbc.sql("INSERT INTO \"BankReconciliationStatement\" (id, \"organizationId\", \"bankAccountId\","
                        + " \"statementDate\", \"closingBalance\", \"ledgerBalance\", \"outstandingBook\","
                        + " \"unrecordedStatement\", difference) VALUES (?, ?, ?, ?::timestamp, 75, 75, 0, 0, 0)")
                .params(UUID.randomUUID().toString(), b.org(), account(b.org(), "1100"), today() + " 23:59:59.999")
                .update();
        assertThat(check(okAs(b, 200, "GET", LIVE, null), LedgerIntegrityService.BANK_STATEMENTS).get("ok").asBoolean())
                .isFalse();
        JsonNode stale = okAs(b, 200, "GET", STORED, null);
        assertThat(stale.get("checkedAt").asString()).isEqualTo(first.get("checkedAt").asString());
        assertThat(stale.get("ok").asBoolean()).isTrue();

        // The next run replaces it (one row per company), with the rows of the failing check.
        assertThat(okAs(b, 200, "POST", RUN, null).get("ok").asBoolean()).isFalse();
        JsonNode second = okAs(b, 200, "GET", STORED, null);
        assertThat(second.get("ok").asBoolean()).isFalse();
        assertThat(second.get("checkedAt").asString()).isNotEqualTo(first.get("checkedAt").asString());
        JsonNode bank = check(second, LedgerIntegrityService.BANK_STATEMENTS);
        assertThat(bank.get("ok").asBoolean()).isFalse();
        assertThat(bank.get("failures").asLong()).isEqualTo(1);
        assertThat(new BigDecimal(bank.get("rows").get(0).get("difference").asString()).abs())
                .isEqualByComparingTo("75");
        assertThat(inTenant(b.org(), b.ownerId(), () -> jdbc.sql("SELECT count(*) FROM \"LedgerIntegrityRun\" WHERE"
                + " \"organizationId\" = ?").param(b.org()).query(Long.class).single())).isEqualTo(1);

        // Another company has its own (none yet).
        Books other = freshBooks();
        assertThat(okAs(other, 200, "GET", STORED, null).get("checkedAt").isNull()).isTrue();
    }

    @Test
    @DisplayName("the live scan needs the period-end permission; the stored report needs report:accounting only")
    void liveScanPermission() {
        Books b = freshBooks();
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, b.org(), "Reader " + role,
                new String[] {"report:accounting"}).update();
        String email = "reader-" + role.substring(0, 8) + "@" + b.code() + ".test";
        createUser(b.org(), email, "Reader@12345", role);
        String reader = login(b.code(), email, "Reader@12345");

        assertThat(call("GET", STORED, null, reader).status()).isEqualTo(200);
        assertThat(call("GET", LIVE, null, reader).status()).isEqualTo(403);
        assertThat(call("POST", RUN, null, reader).status()).isEqualTo(403);
    }

    private static List<String> keys(JsonNode report) {
        List<String> out = new ArrayList<>();
        report.get("checks").forEach(c -> out.add(c.get("key").asString()));
        return out;
    }

    private static List<String> names(JsonNode node) {
        return new ArrayList<>(node.propertyNames());
    }

    private static JsonNode check(JsonNode report, String key) {
        for (JsonNode c : report.get("checks")) {
            if (key.equals(c.get("key").asString())) {
                return c;
            }
        }
        throw new AssertionError("no check " + key);
    }
}
