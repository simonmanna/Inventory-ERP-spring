package com.inventoryerp.accounting;

import static com.inventoryerp.accounting.support.AccountingFixtures.JeLine.cr;
import static com.inventoryerp.accounting.support.AccountingFixtures.JeLine.dr;
import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.DeferralService;
import com.inventoryerp.accounting.application.GlAutomationJob;
import com.inventoryerp.accounting.application.LedgerIntegrityService;
import com.inventoryerp.accounting.application.RecurringJournalService;
import com.inventoryerp.accounting.support.AccountingFixtures;
import com.inventoryerp.kernel.health.JobMetrics;
import com.inventoryerp.kernel.notifications.NotificationsService;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;

/**
 * Accounting readiness Wave D, step D3 (owner decision S6): a ledger finding that stays open reminds its readers once
 * a day, by e-mail too when mail is configured; failures inside the nightly GL jobs reach the job-failure metric.
 */
class AcctD3IT extends AccountingFixtures {

    private static final String CASH = "1100";

    @Autowired
    NotificationsService notifications;

    @Autowired
    RecurringJournalService recurring;

    @Autowired
    DeferralService deferrals;

    @Autowired
    JobMetrics jobMetrics;

    @Autowired
    MeterRegistry meters;

    @Test
    @DisplayName("S6: an open finding is announced once, then reminds once a day until it is fixed; with mail"
            + " configured the reminder is e-mailed too")
    void openFindingReminds() {
        Books b = freshBooks();
        double openBefore = openFindings();
        // 500 on Goods Received Not Invoiced with no receipt behind it: check I22 fails.
        String grni = mappedCode(b.org(), "grni_accrued");
        postJe(b, today(), List.of(dr(CASH, 500), cr(grni, 500)));
        JsonNode first = run(b);
        assertThat(first.get("opened").toString()).contains(LedgerIntegrityService.GRNI);
        assertThat(openFindings() - openBefore).as("erp_ledger_integrity_open").isEqualTo(1.0);
        // an open inventory-to-GL tie-out variance (its own monitor's row) counts on the same gauge
        String variance = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"InventoryException\" (id, \"organizationId\", kind, reason) VALUES (?, ?,"
                + " 'gl_tieout_variance', 'D3 gauge')").params(variance, b.org()).update();
        assertThat(openFindings() - openBefore).isEqualTo(2.0);
        jdbc.sql("UPDATE \"InventoryException\" SET status = 'resolved' WHERE id = ?").param(variance).update();
        assertThat(openFindings() - openBefore).isEqualTo(1.0);
        assertThat(alerts(b, false)).as("the alert that announces a new finding").isEqualTo(1);
        assertThat(alerts(b, true)).as("no reminder on the day the finding opened").isZero();
        run(b);
        assertThat(alerts(b, true)).isZero();

        // The finding is two days old: one reminder today, however often the check runs.
        jdbc.sql("UPDATE \"LedgerIntegrityFinding\" SET \"firstSeenAt\" = now() - interval '2 days' WHERE"
                + " \"organizationId\" = ? AND status = 'open'").param(b.org()).update();
        run(b);
        run(b);
        assertThat(alerts(b, true)).isEqualTo(1);
        Map<String, Object> reminder = jdbc.sql("SELECT title, body FROM \"Notification\" WHERE \"organizationId\" = ?"
                + " AND channel = 'in_app' AND payload->>'reminder' = 'true'").param(b.org()).query().singleRow();
        assertThat((String) reminder.get("title")).isEqualTo("Ledger integrity: 1 check is still failing");
        assertThat((String) reminder.get("body")).contains(LedgerIntegrityService.GRNI + " (1, since "
                + LocalDate.now(ZoneOffset.UTC).minusDays(2) + ")");
        assertThat(emails(b)).as("no SMTP transport in the tests: nothing claims to have been e-mailed").isZero();

        // The next day (yesterday's reminder carries yesterday's key): reminded again, and e-mailed once mail is set up.
        jdbc.sql("UPDATE \"Notification\" SET payload = jsonb_set(payload, '{dedupeKey}', to_jsonb(?::text)) WHERE"
                + " \"organizationId\" = ? AND payload->>'reminder' = 'true'")
                .params("ledger_integrity:reminder:" + LocalDate.now(ZoneOffset.UTC).minusDays(1), b.org()).update();
        JavaMailSenderImpl unreachable = new JavaMailSenderImpl();
        unreachable.setHost("127.0.0.1");
        unreachable.setPort(1);
        ReflectionTestUtils.setField(notifications, "smtp", unreachable);
        try {
            assertThat(notifications.emailConfigured()).isTrue();
            run(b);
        } finally {
            ReflectionTestUtils.setField(notifications, "smtp", null);
        }
        assertThat(alerts(b, true)).isEqualTo(2);
        assertThat(emails(b)).as("one e-mail per user reminded (kept as a notification row; the test server refuses"
                + " the connection)").isEqualTo(1);

        // Fixed: the finding resolves and the reminders stop.
        postJe(b, today(), List.of(dr(grni, 500), cr(CASH, 500)));
        JsonNode fixed = run(b);
        assertThat(fixed.get("resolved").toString()).contains(LedgerIntegrityService.GRNI);
        jdbc.sql("UPDATE \"Notification\" SET payload = jsonb_set(payload, '{dedupeKey}', to_jsonb('old'::text)) WHERE"
                + " \"organizationId\" = ? AND payload->>'reminder' = 'true'").param(b.org()).update();
        run(b);
        assertThat(alerts(b, true)).isEqualTo(2);
    }

    @Test
    @DisplayName("a deferral slice that fails inside the nightly job counts as a job failure")
    void failedSliceCountsAsAJobFailure() {
        Books b = freshBooks();
        LocalDate m0 = LocalDate.now().withDayOfMonth(1).minusMonths(2);
        monthlyPeriods(b, m0, m0.plusMonths(1), m0.plusMonths(2));
        String revenueCode = accountCodeOfSection(b.org(), "revenue");
        String entry = postJe(b, m0.toString(), List.of(dr(mappedCode(b.org(), "default_bank"), 1200),
                cr(revenueCode, 1200)));
        String lineId = jdbc.sql("SELECT id FROM \"JournalLine\" WHERE \"journalEntryId\" = ? AND credit > 0")
                .param(entry).query(String.class).single();
        String id = okAs(b, 200, "POST", "/deferrals/from-journal-line", Map.of("journalLineId", lineId, "startDate",
                m0.toString(), "months", 12)).get("id").asString();
        Res approved = call("POST", "/deferrals/" + id + "/approve", null, secondAdmin(b));
        assertThat(approved.status()).as(approved.raw().body()).isEqualTo(200);
        // the engine refuses the slice: manual posting is off on its revenue account
        jdbc.sql("UPDATE \"Account\" SET \"allowManualPosting\" = false WHERE id = ?").param(account(b.org(),
                revenueCode)).update();

        // scheduled jobs are switched off in the tests (app.jobs.enabled=false): the job is built here, as Spring does
        GlAutomationJob glJob = new GlAutomationJob(jdbc, recurring, deferrals, jobMetrics);
        double before = failures("accounting-deferral-releases");
        glJob.deferralReleases();
        assertThat(jdbc.sql("SELECT count(*) FROM \"DeferralRelease\" WHERE \"scheduleId\" = ? AND \"lastError\" IS NOT"
                + " NULL").param(id).query(Long.class).single()).as("the slice kept its reason").isEqualTo(1);
        assertThat(failures("accounting-deferral-releases") - before).as("erp_job_failures_total").isGreaterThanOrEqualTo(1);
        // leave the schedule out of later runs of the job
        jdbc.sql("UPDATE \"DeferralSchedule\" SET status = 'cancelled' WHERE id = ?").param(id).update();
    }

    // ------------------------------------------------------------------ helpers

    /** The gauge behind the alert rule LedgerIntegrityFindingsOpen (all companies). */
    private double openFindings() {
        return meters.get("erp.ledger.integrity.open").gauge().value();
    }

    private double failures(String task) {
        return meters.counter("erp.job.failures", "task", task).count();
    }

    private JsonNode run(Books b) {
        return okAs(b, 200, "POST", "/reports/accounting/integrity/run", null);
    }

    /** In-app ledger-integrity notifications of the company: reminders, or the alerts that announce a finding. */
    private long alerts(Books b, boolean reminders) {
        return jdbc.sql("SELECT count(*) FROM \"Notification\" WHERE \"organizationId\" = ? AND channel = 'in_app' AND"
                + " payload->>'kind' = 'ledger_integrity' AND coalesce(payload->>'reminder', 'false') = ?")
                .params(b.org(), String.valueOf(reminders)).query(Long.class).single();
    }

    private long emails(Books b) {
        return jdbc.sql("SELECT count(*) FROM \"Notification\" WHERE \"organizationId\" = ? AND channel = 'email' AND"
                + " payload->>'kind' = 'ledger_integrity'").param(b.org()).query(Long.class).single();
    }

    private String secondAdmin(Books b) {
        String role = jdbc.sql("SELECT ur.\"A\" FROM \"_UserRoles\" ur WHERE ur.\"B\" = ? LIMIT 1").param(b.ownerId())
                .query(String.class).single();
        String email = "checker-" + UUID.randomUUID().toString().substring(0, 8) + "@" + b.code() + ".test";
        createUser(b.org(), email, "Checker@12345", role);
        return login(b.code(), email, "Checker@12345");
    }
}
