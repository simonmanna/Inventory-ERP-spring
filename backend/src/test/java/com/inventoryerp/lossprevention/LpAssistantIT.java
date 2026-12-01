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
    String answer;

    LpAssistantService service() {
        AiHttp fake = (url, headers, body) -> {
            sent.add(body);
            return new AiHttp.Response(200, "{\"stop_reason\":\"end_turn\",\"content\":[{\"type\":\"text\",\"text\":"
                    + mapper.writeValueAsString(answer) + "}]}");
        };
        return new LpAssistantService(jdbc, cases, operations, encryption, mapper, audit, fake);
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
            assertThat(jdbc.sql("SELECT count(*) FROM \"LpAssistantSetting\" WHERE \"keyCiphertext\" LIKE ?")
                    .param("%" + secret + "%").query(Long.class).single()).isZero();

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

            List<String> statuses = jdbc.sql("SELECT status FROM \"LpAssistantLog\" WHERE \"organizationId\" = ? AND"
                    + " \"userId\" = ? ORDER BY \"createdAt\"").params(demoOrg, admin).query(String.class).list();
            assertThat(statuses).containsExactly("ok", "rejected", "rejected", "rejected", "ok");
            assertThat(jdbc.sql("SELECT count(*) FROM \"LpAssistantLog\" WHERE \"userId\" = ? AND prompt LIKE ?")
                    .params(admin, "%" + subject + "%").query(Long.class).single()).isZero();
        } finally {
            as(admin, () -> s.saveSettings(new SettingsInput(false, "anthropic", null, null, "")));
        }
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
