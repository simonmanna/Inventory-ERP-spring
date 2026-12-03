package com.inventoryerp.lossprevention;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.lossprevention.application.LpModelCatalog;
import com.inventoryerp.lossprevention.application.LpScope;
import com.inventoryerp.lossprevention.application.LpVisionModelService;
import com.inventoryerp.lossprevention.application.LpVisionModelService.EvaluationInput;
import com.inventoryerp.shared.web.ApiException;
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
 * AI-3 (ADR-S102): a catalog model is evaluated on the organization's footage, approved by someone else at precision
 * 0.90 or more, and retired; a registered draft or retired model is refused, an unregistered one still runs. The
 * service is built over a catalog made here, so the shared test context (empty catalog) is not forked.
 */
class LpVisionModelIT extends ApiTestSupport {

    @Autowired
    LpScope scope;
    @Autowired
    AuditService audit;
    @Autowired
    JsonMapper mapper;
    @Autowired
    PlatformTransactionManager tx;

    final String v = "yolox-ai3-" + UUID.randomUUID().toString().substring(0, 8);
    final String sha = "a".repeat(64);

    LpVisionModelService service() {
        String models = "[{\"version\":\"" + v + "\",\"url\":\"https://models.example/" + v + ".onnx\",\"sha256\":\""
                + sha + "\",\"signature\":\"sig\",\"classes\":[\"person\",\"bottle\"]},{\"version\":\"" + v
                + "-b\",\"url\":\"https://models.example/b.onnx\",\"sha256\":\"" + sha + "\",\"signature\":\"sig\"}]";
        return new LpVisionModelService(jdbc, new LpModelCatalog(models, "[]", "", mapper), scope, audit);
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

    @Test
    @DisplayName("evaluate, approve by a second person at 0.90 or more, retire; registered drafts never run")
    void registry() {
        LpVisionModelService s = service();
        String alice = createUser(demoOrg, "ai3-a-" + v + "@demo.test", "Ai3@12345", null);
        String bob = createUser(demoOrg, "ai3-b-" + v + "@demo.test", "Ai3@12345", null);

        assertThat(as(alice, () -> s.refusal(v))).as("unregistered: as before").isNull();
        assertThat(message(() -> as(alice, () -> s.evaluate("nope", new EvaluationInput(Map.of(), null)))))
                .isEqualTo("Unknown model version 'nope'");
        assertThat(message(() -> as(alice, () -> s.evaluate(v, new EvaluationInput(Map.of("precision", 1.2,
                "recall", 0.5, "samples", 10), null))))).isEqualTo("report.precision and report.recall must be"
                        + " numbers from 0 to 1");

        Map<String, Object> low = as(alice, () -> s.evaluate(v, new EvaluationInput(Map.of("precision", 0.85,
                "recall", 0.8, "samples", 400), "pilot week 1")));
        assertThat(low.get("state")).isEqualTo("draft");
        assertThat(as(alice, () -> s.refusal(v))).isEqualTo("Model '" + v + "' is not approved yet");
        assertThat(message(() -> as(bob, () -> s.approve(v))))
                .isEqualTo("A model is approved only with an evaluated precision of 0.90 or more");

        as(alice, () -> s.evaluate(v, new EvaluationInput(Map.of("precision", 0.93, "recall", 0.81, "samples", 900,
                "tool", "lp-edge-eval"), "pilot week 2")));
        assertThat(message(() -> as(alice, () -> s.approve(v))))
                .isEqualTo("The person who recorded the evaluation cannot approve it");
        Map<String, Object> approved = as(bob, () -> s.approve(v));
        assertThat(approved.get("state")).isEqualTo("approved");
        assertThat(as(alice, () -> s.refusal(v))).isNull();
        assertThat(message(() -> as(alice, () -> s.evaluate(v, new EvaluationInput(Map.of("precision", 0.95,
                "recall", 0.9, "samples", 5), null))))).isEqualTo("Only a draft model takes an evaluation");

        as(bob, () -> s.retire(v, "replaced"));
        assertThat(as(alice, () -> s.refusal(v))).isEqualTo("Model '" + v + "' is retired");
        assertThat(message(() -> as(bob, () -> s.retire(v, null)))).isEqualTo("The model is already retired");
        // Retiring an unregistered catalog model registers it as retired.
        as(bob, () -> s.retire(v + "-b", null));
        assertThat(as(alice, () -> s.refusal(v + "-b"))).isEqualTo("Model '" + v + "-b' is retired");

        @SuppressWarnings("unchecked")
        var listed = (java.util.List<Map<String, Object>>) as(alice, s::list).get("models");
        assertThat(listed).extracting(m -> m.get("state")).contains("retired");
        // Another organization does not see this organization's registry.
        assertThat(jdbc.sql("SELECT count(*) FROM \"LpVisionModel\" WHERE version = ? AND \"organizationId\" <> ?")
                .params(v, demoOrg).query(Long.class).single()).isZero();
    }

    @Test
    @DisplayName("the registry routes need lp:configure and refuse a version the catalog does not offer")
    void routes() {
        assertThat(ok(200, "GET", "/loss-prevention/vision/models", null).get("models").isArray()).isTrue();
        assertThat(as("POST", "/loss-prevention/vision/models/none/evaluation", Map.of("report", Map.of("precision",
                0.9, "recall", 0.9, "samples", 1))).status()).isEqualTo(400);
        assertThat(as("POST", "/loss-prevention/vision/models/none/approve", null).status()).isEqualTo(400);
        String viewer = tokenHolding(Permissions.LOSS_PREVENTION__VIEW, Permissions.LOSS_PREVENTION__EVIDENCE);
        assertThat(call("GET", "/loss-prevention/vision/models", null, viewer).status()).isEqualTo(403);
    }
}
