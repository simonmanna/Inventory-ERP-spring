package com.inventoryerp.lossprevention;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.auth.EncryptionService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.lossprevention.application.LpCaseService;
import com.inventoryerp.lossprevention.application.LpOperationsService;
import com.inventoryerp.lossprevention.application.assistant.AiHttp;
import com.inventoryerp.lossprevention.application.assistant.LpAssistantService;
import com.inventoryerp.lossprevention.application.assistant.LpAssistantService.SettingsInput;
import com.inventoryerp.shared.web.ApiException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * AI-6 (ADR-S102): the assistant is off by default; switching it on needs a key, stored encrypted; a draft is shown
 * only with valid citations and no language of guilt; people are pseudonymised before the prompt leaves; every call
 * is logged; routes need their permissions. The service is built here over a fake HTTP client (no network, no
 * forked context).
 */
class LpAssistantIT extends ApiTestSupport {

    @Autowired
    LpCaseService cases;
    @Autowired
    LpOperationsService operations;
    @Autowired
    EncryptionService encryption;
    @Autowired
    JsonMapper mapper;
    @Autowired
    AuditService audit;
    @Autowired
    PlatformTransactionManager tx;

    final String tag = UUID.randomUUID().toString().substring(0, 8);
    final List<String> sent = new ArrayList<>();
    final List<String> keysSent = new ArrayList<>();
    /** Scripted answers taken first: an HTTP status, "refusal", or "io" for a dropped connection. */
    final java.util.Deque<String> script = new java.util.ArrayDeque<>();
    final List<Long> waits = new ArrayList<>();
    String answer;

    /** The class shares one instance across its tests (as every API test does): start each one clean. */
    @org.junit.jupiter.api.BeforeEach
    void clean() {
        sent.clear();
        keysSent.clear();
        script.clear();
        waits.clear();
    }

    AiHttp fake() {
        return (url, headers, body) -> {
            sent.add(body);
            keysSent.add(headers.get("x-api-key"));
            String next = script.poll();
            if ("io".equals(next)) {
                throw new java.net.http.HttpTimeoutException("request timed out");
            }
            if ("refusal".equals(next)) {
                return new AiHttp.Response(200, "{\"stop_reason\":\"refusal\",\"content\":[]}");
            }
            if (next != null) {
                return new AiHttp.Response(Integer.parseInt(next), "{\"error\":{\"message\":\"secret detail\"}}");
            }
            return new AiHttp.Response(200, "{\"stop_reason\":\"end_turn\",\"content\":[{\"type\":\"text\",\"text\":"
                    + mapper.writeValueAsString(answer) + "}]}");
        };
    }

    LpAssistantService service() {
        return service(100);
    }

    LpAssistantService service(int dailyLimit) {
        return new LpAssistantService(jdbc, cases, operations, encryption, mapper, audit, fake(), waits::add,
                dailyLimit);
    }

    List<String> statuses(String user) {
        return in(demoOrg, () -> jdbc.sql("SELECT status FROM \"LpAssistantLog\" WHERE \"organizationId\" = ? AND \"userId\" = ? ORDER"
                + " BY \"createdAt\", id").params(demoOrg, user).query(String.class).list());
    }

    String lastReason(String user) {
        return in(demoOrg, () -> jdbc.sql("SELECT reason FROM \"LpAssistantLog\" WHERE \"organizationId\" = ? AND \"userId\" = ? ORDER"
                + " BY \"createdAt\" DESC LIMIT 1").params(demoOrg, user).query(String.class).single());
    }

    <T> T as(String user, Supplier<T> body) {
        Object[] out = new Object[1];
        TenantContext.run(TenantContext.TenantStore.user(demoOrg, user),
                () -> out[0] = new TransactionTemplate(tx).execute(s -> body.get()));
        @SuppressWarnings("unchecked")
        T t = (T) out[0];
        return t;
    }

    static String message(Runnable r) {
        try {
            r.run();
        } catch (ApiException e) {
            return e.getMessage();
        }
        throw new AssertionError("expected an ApiException");
    }

    String insertCase(String subject) {
        String id = UUID.randomUUID().toString();
        int seq = 700_000_000 + (int) (Math.random() * 99_000_000);
        String branch = jdbc.sql("SELECT id FROM \"Branch\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL"
                + " ORDER BY id LIMIT 1").param(demoOrg).query(String.class).single();
        jdbc.sql("INSERT INTO \"LpCase\" (id, \"organizationId\", \"caseSeq\", \"caseNumber\", fingerprint, engine,"
                + " \"ruleCode\", \"branchId\", \"businessDate\", title, severity, state, \"subjectUserId\","
                + " \"updatedAt\") VALUES (?, ?, ?, ?, ?, 'cashier', 'C01', ?, ?, 'Voids above peers', 'warning',"
                + " 'open', ?, now())").params(id, demoOrg, seq, "LPA-" + seq, "fp-ai6-" + tag, branch,
                        java.sql.Date.valueOf(LocalDate.now()), subject).update();
        return id;
    }

    @Test
    @DisplayName("off by default; key required and encrypted; checks on every draft; pseudonymised; logged")
    void assistant() {
        LpAssistantService s = service();
        String admin = createUser(demoOrg, "ai6-a-" + tag + "@demo.test", "Ai6@12345", null);
        String subject = createUser(demoOrg, "ai6-s-" + tag + "@demo.test", "Ai6@12345", null);
        String caseId = insertCase(subject);
        try {
            as(admin, () -> s.saveSettings(new SettingsInput(false, "anthropic", null, null, "")));
            assertThat(message(() -> as(admin, () -> s.caseNarrative(caseId))))
                    .isEqualTo("The AI assistant is not switched on for this organization");
            assertThat(message(() -> as(admin, () -> s.saveSettings(new SettingsInput(true, null, null, null,
                    null))))).isEqualTo("Store an API key before switching the assistant on");
            assertThat(message(() -> as(admin, () -> s.saveSettings(new SettingsInput(false, "openai_compatible",
                    "http://llm.local", "m", null))))).isEqualTo("An OpenAI-compatible provider needs an https base URL");

            String secret = "sk-test-" + tag;
            Map<String, Object> on = as(admin, () -> s.saveSettings(new SettingsInput(true, "anthropic", null, null,
                    secret)));
            assertThat(on).containsEntry("enabled", true).containsEntry("keyConfigured", true);
            assertThat(on.toString()).doesNotContain(secret);
            assertThat(in(demoOrg, () -> jdbc.sql("SELECT count(*) FROM \"LpAssistantSetting\" WHERE \"keyCiphertext\" LIKE ?")
                    .param("%" + secret + "%").query(Long.class).single())).isZero();

            answer = "The case concerns voids above peers on the day [ref:" + caseId + "]. A reviewer could"
                    + " compare the voided lines with the approvals.";
            Map<String, Object> ok = as(admin, () -> s.caseNarrative(caseId));
            assertThat(ok.get("status")).isEqualTo("ok");
            assertThat(ok.get("citedIds")).isEqualTo(List.of(caseId));
            String prompt = sent.getLast();
            assertThat(prompt).doesNotContain(subject).contains("staff-1");

            answer = "staff-1 stole from the till [ref:" + caseId + "].";
            Map<String, Object> guilt = as(admin, () -> s.caseNarrative(caseId));
            assertThat(guilt.get("status")).isEqualTo("rejected");
            assertThat(guilt.get("text")).isNull();
            assertThat(guilt.get("message").toString()).contains("uses the word 'stole'");

            answer = "Voids rose [ref:not-a-record].";
            assertThat(as(admin, () -> s.caseNarrative(caseId)).get("status")).isEqualTo("rejected");
            answer = "Voids rose.";
            assertThat(as(admin, () -> s.caseNarrative(caseId)).get("message").toString()).contains("cites no record");

            answer = "A quiet day [ref:briefing:sales].";
            assertThat(as(admin, () -> s.dailySummary(null, null)).get("status")).isEqualTo("ok");

            // Supported by the record it cites, not merely cited: a figure, a date or an alias the record lacks.
            answer = "The case records 7 voids above peers [ref:" + caseId + "].";
            Map<String, Object> made = as(admin, () -> s.caseNarrative(caseId));
            assertThat(made.get("status")).isEqualTo("rejected");
            assertThat(made.get("message").toString()).contains("states '7' that the records it cites do not show");
            answer = "The case is dated 1999-01-01 and concerns staff-1 [ref:" + caseId + "].";
            assertThat(as(admin, () -> s.caseNarrative(caseId)).get("message").toString()).contains("'1999-01-01'");
            answer = "Rule C01 opened the case on " + LocalDate.now() + " about staff-1 [ref:" + caseId + "].";
            assertThat(as(admin, () -> s.caseNarrative(caseId)).get("status")).isEqualTo("ok");
            answer = "The day had 12345 sales.";
            assertThat(as(admin, () -> s.dailySummary(null, null)).get("message").toString())
                    .as("a figure with no citation").contains("states '12345'");

            assertThat(statuses(admin)).containsExactly("ok", "rejected", "rejected", "rejected", "ok", "rejected",
                    "rejected", "ok", "rejected");
            assertThat(in(demoOrg, () -> jdbc.sql("SELECT count(*) FROM \"LpAssistantLog\" WHERE \"userId\" = ? AND prompt LIKE ?")
                    .params(admin, "%" + subject + "%").query(Long.class).single())).isZero();
            // The key goes in the provider's header only: never in a prompt, the log, the audit trail or an answer.
            assertThat(keysSent).isNotEmpty().allMatch(secret::equals);
            assertThat(sent).noneMatch(b -> b.contains(secret));
            assertThat(in(demoOrg, () -> jdbc.sql("SELECT count(*) FROM \"LpAssistantLog\" WHERE \"organizationId\" = ? AND"
                    + " (prompt LIKE ? OR coalesce(response, '') LIKE ?)").params(demoOrg, "%" + secret + "%", "%"
                            + secret + "%").query(Long.class).single())).isZero();
            assertThat(in(demoOrg, () -> jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE entity = 'LpAssistantSetting' AND"
                    + " (coalesce(\"newValues\"::text, '') LIKE ? OR coalesce(\"oldValues\"::text, '') LIKE ?)")
                    .params("%" + secret + "%", "%" + secret + "%").query(Long.class).single())).isZero();
        } finally {
            as(admin, () -> s.saveSettings(new SettingsInput(false, "anthropic", null, null, "")));
        }
    }

    @Test
    @DisplayName("transient failures are tried again (at most 3 in all); a refusal or a bad key is final")
    void retries() {
        LpAssistantService s = service();
        String admin = createUser(demoOrg, "ai6-r-" + tag + "@demo.test", "Ai6@12345", null);
        try {
            as(admin, () -> s.saveSettings(new SettingsInput(true, "anthropic", null, null, "sk-r-" + tag)));
            answer = "A quiet day [ref:briefing:sales].";

            script.addAll(List.of("503", "io"));
            sent.clear();
            assertThat(as(admin, () -> s.dailySummary(null, null)).get("status")).isEqualTo("ok");
            assertThat(sent).hasSize(3);
            assertThat(waits).containsExactly(1_000L, 4_000L);

            script.add("refusal");
            sent.clear();
            assertThat(as(admin, () -> s.dailySummary(null, null)).get("status")).isEqualTo("refused");
            assertThat(sent).as("a refusal is not retried, and no other model is asked").hasSize(1);
            assertThat(mapper.readTree(sent.get(0)).has("fallbacks")).isFalse();

            script.add("401");
            sent.clear();
            assertThat(as(admin, () -> s.dailySummary(null, null))).containsEntry("status", "error")
                    .containsEntry("message", "The AI provider did not answer; nothing was changed.");
            assertThat(sent).hasSize(1);
            assertThat(lastReason(admin)).isEqualTo("provider answered HTTP 401 (attempt 1 of 3)");

            script.addAll(List.of("529", "529", "529", "529"));
            sent.clear();
            assertThat(as(admin, () -> s.dailySummary(null, null))).containsEntry("status", "error")
                    .containsEntry("message", "The AI provider did not answer; nothing was changed.");
            assertThat(sent).hasSize(3);
            assertThat(lastReason(admin)).isEqualTo("provider answered HTTP 529 (attempt 3 of 3)")
                    .doesNotContain("secret detail");
            script.clear();
            assertThat(statuses(admin)).containsExactly("ok", "refused", "error", "error");
        } finally {
            as(admin, () -> s.saveSettings(new SettingsInput(false, "anthropic", null, null, "")));
        }
    }

    @Test
    @DisplayName("keys: rotated in place, bound to the organization, unreadable when tampered; removal switches off")
    void keys() {
        LpAssistantService s = service();
        String admin = createUser(demoOrg, "ai6-k-" + tag + "@demo.test", "Ai6@12345", null);
        String other = createUser(otherOrg, "ai6-o-" + tag + "@other.test", "Ai6@12345", null);
        try {
            as(admin, () -> s.saveSettings(new SettingsInput(true, "anthropic", null, null, "sk-one-" + tag)));
            String first = in(demoOrg, () -> jdbc.sql("SELECT \"keyCiphertext\" FROM \"LpAssistantSetting\" WHERE \"organizationId\" = ?")
                    .param(demoOrg).query(String.class).single());
            // Rotation: a new key replaces the old one; the old one is never sent again.
            Map<String, Object> rotated = as(admin, () -> s.saveSettings(new SettingsInput(null, null, null, null,
                    "sk-two-" + tag)));
            assertThat(rotated).containsEntry("enabled", true).containsEntry("keyConfigured", true);
            Map<String, Object> row = in(demoOrg, () -> jdbc.sql("SELECT \"keyCiphertext\", \"keyIv\", \"keyTag\" FROM"
                    + " \"LpAssistantSetting\" WHERE \"organizationId\" = ?").param(demoOrg).query().singleRow());
            assertThat(row.get("keyCiphertext")).isNotEqualTo(first);
            answer = "A quiet day [ref:briefing:sales].";
            keysSent.clear();
            as(admin, () -> s.dailySummary(null, null));
            assertThat(keysSent).containsExactly("sk-two-" + tag);
            assertThat(in(demoOrg, () -> jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE entity = 'LpAssistantSetting' AND"
                    + " \"entityId\" = ? AND \"newValues\"::text LIKE '%keyChanged%true%'").param(demoOrg)
                    .query(Long.class).single())).isGreaterThanOrEqualTo(2);

            // Another organization: sees no key and no log of this one; a copied ciphertext is refused there.
            assertThat(as2(other, () -> s.settings())).containsEntry("keyConfigured", false);
            assertThat(as2(other, () -> s.logPage(200)).get("rows").toString()).doesNotContain(admin);
            in(otherOrg, () -> jdbc.sql("INSERT INTO"
                    + " \"LpAssistantSetting\" (\"organizationId\", enabled, provider, \"keyCiphertext\", \"keyIv\","
                    + " \"keyTag\", \"updatedAt\") VALUES (?, true, 'anthropic', ?, ?, ?, now())").params(otherOrg,
                            row.get("keyCiphertext"), row.get("keyIv"), row.get("keyTag")).update());
            keysSent.clear();
            assertThat(message(() -> as2(other, () -> s.dailySummary(null, null)))).isEqualTo("The stored API key"
                    + " does not belong to this organization; store the key again");
            assertThat(keysSent).isEmpty();

            // A ciphertext that no longer decrypts (tampered, or the server secret changed) is refused clearly.
            in(demoOrg, () -> jdbc.sql("UPDATE \"LpAssistantSetting\" SET \"keyTag\" = ? WHERE \"organizationId\" = ?").params(
                    java.util.Base64.getEncoder().encodeToString(new byte[16]), demoOrg).update());
            assertThat(message(() -> as(admin, () -> s.dailySummary(null, null)))).startsWith("The stored API key"
                    + " can no longer be read");

            // Removing the key switches the assistant off.
            Map<String, Object> removed = as(admin, () -> s.saveSettings(new SettingsInput(null, null, null, null,
                    "")));
            assertThat(removed).containsEntry("enabled", false).containsEntry("keyConfigured", false);
        } finally {
            as(admin, () -> s.saveSettings(new SettingsInput(false, "anthropic", null, null, "")));
            in(otherOrg, () -> jdbc.sql("DELETE FROM"
                    + " \"LpAssistantSetting\" WHERE \"organizationId\" = ?").param(otherOrg).update());
        }
    }

    @Test
    @DisplayName("at most the daily limit of drafts per organization; then 429")
    void dailyLimit() {
        String admin = createUser(demoOrg, "ai6-l-" + tag + "@demo.test", "Ai6@12345", null);
        LpAssistantService open = service();
        try {
            as(admin, () -> open.saveSettings(new SettingsInput(true, "anthropic", null, null, "sk-l-" + tag)));
            long today = as(admin, () -> (jdbc.sql("SELECT count(*) FROM \"LpAssistantLog\" WHERE \"organizationId\""
                    + " = ? AND \"createdAt\" >= date_trunc('day', CURRENT_TIMESTAMP AT TIME ZONE 'UTC')")
                    .param(demoOrg).query(Long.class).single()));
            LpAssistantService s = service((int) today + 1);
            answer = "A quiet day [ref:briefing:sales].";
            assertThat(as(admin, () -> s.dailySummary(null, null)).get("status")).isEqualTo("ok");
            try {
                as(admin, () -> s.dailySummary(null, null));
                throw new AssertionError("expected the limit");
            } catch (ApiException e) {
                assertThat(e.status().value()).isEqualTo(429);
                assertThat(e.getMessage()).isEqualTo("The assistant's daily limit of " + (today + 1)
                        + " drafts is reached for this organization");
            }
        } finally {
            as(admin, () -> open.saveSettings(new SettingsInput(false, "anthropic", null, null, "")));
        }
    }

    /** A read or write in the organization's tenant transaction: the tables are under row-level security. */
    <T> T in(String org, Supplier<T> body) {
        Object[] out = new Object[1];
        TenantContext.run(TenantContext.TenantStore.organization(org),
                () -> out[0] = new TransactionTemplate(tx).execute(st -> body.get()));
        @SuppressWarnings("unchecked")
        T t = (T) out[0];
        return t;
    }

    <T> T as2(String user, Supplier<T> body) {
        Object[] out = new Object[1];
        TenantContext.run(TenantContext.TenantStore.user(otherOrg, user),
                () -> out[0] = new TransactionTemplate(tx).execute(st -> body.get()));
        @SuppressWarnings("unchecked")
        T t = (T) out[0];
        return t;
    }

    @Test
    @DisplayName("routes: settings and log need lp:configure, narrative lp:investigate, summary lp:view; off by default")
    void routes() {
        assertThat(ok(200, "GET", "/loss-prevention/assistant/settings", null).get("enabled").asBoolean()).isFalse();
        var off = as("POST", "/loss-prevention/assistant/summary", Map.of());
        assertThat(off.status()).isEqualTo(400);
        assertThat(off.body().get("message").asString())
                .isEqualTo("The AI assistant is not switched on for this organization");
        assertThat(ok(200, "GET", "/loss-prevention/assistant/log", null).get("rows").isArray()).isTrue();
        String viewer = tokenHolding(Permissions.LOSS_PREVENTION__VIEW);
        assertThat(call("GET", "/loss-prevention/assistant/settings", null, viewer).status()).isEqualTo(403);
        assertThat(call("PUT", "/loss-prevention/assistant/settings", Map.of("enabled", false), viewer).status())
                .isEqualTo(403);
        assertThat(call("GET", "/loss-prevention/assistant/log", null, viewer).status()).isEqualTo(403);
        assertThat(call("POST", "/loss-prevention/assistant/cases/x/narrative", null, viewer).status())
                .isEqualTo(403);
        assertThat(call("POST", "/loss-prevention/assistant/summary", Map.of(), tokenHolding(Permissions.ALERTS__READ))
                .status()).isEqualTo(403);
    }
}
