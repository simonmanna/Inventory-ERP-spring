package com.inventoryerp.decision;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.decision.application.DcAdvisorService;
import com.inventoryerp.decision.application.DcAdvisorTestFactory;
import com.inventoryerp.decision.web.DecisionAdvisorController;
import com.inventoryerp.kernel.ai.AiHttp;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * DC-7 gate (ADR-S107) with a fake provider on a company with known books (6 months: revenue 10 000, cost of sales
 * 6 000, salaries 2 000; cash 62 000): the deterministic card works with the advisor off and never calls out;
 * switching on needs a key, the provider's terms and an acknowledgement; a narrative with an invented figure is
 * refused; what left the server is logged with the exact payload's hash; the question, ids and names outside the
 * allowlist never leave; the daily limit; the key is bound to its company; the brief; tenancy and permissions.
 */
class DecisionAdvisorIT extends ApiTestSupport {

    @Autowired
    PostingService posting;

    @Autowired
    AccountResolverService accountResolver;

    @Autowired
    ApplicationContext context;

    record Company(String org, String token, String code) {}

    Company co;

    /** What the fake provider answers next (a status, or text) and every request body it saw. */
    final Deque<String> answers = new ArrayDeque<>();
    final List<String> sent = new ArrayList<>();
    final List<String> urls = new ArrayList<>();

    AiHttp fake() {
        return (url, headers, body) -> {
            urls.add(url);
            sent.add(body);
            String next = answers.isEmpty() ? "text:Nothing to add." : answers.poll();
            if (next.startsWith("status:")) {
                return new AiHttp.Response(Integer.parseInt(next.substring(7)), "{}");
            }
            if (next.equals("refusal")) {
                return new AiHttp.Response(200, "{\"stop_reason\":\"refusal\",\"content\":[]}");
            }
            return new AiHttp.Response(200, mapper.writeValueAsString(Map.of("model", "fake-model", "stop_reason",
                    "end_turn", "usage", Map.of("input_tokens", 100, "output_tokens", 20), "content", List.of(Map.of(
                            "type", "text", "text", next.substring(5))))));
        };
    }

    @BeforeAll
    void company() {
        co = bootstrap("Advisor Co");
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        YearMonth start = YearMonth.from(today).minusMonths(6);
        Map<String, String> acc = accounts(co.org());
        post(co.org(), acc, start.atDay(1), "cash", "eq", 50_000);
        for (int i = 0; i < 6; i++) {
            YearMonth m = start.plusMonths(i);
            post(co.org(), acc, m.atDay(5), "cash", "rev", 10_000);
            post(co.org(), acc, m.atDay(6), "cogs", "cash", 6_000);
            post(co.org(), acc, m.atDay(7), "salary", "cash", 2_000);
        }
    }

    Company bootstrap(String name) {
        String code = "dc7-" + UUID.randomUUID().toString().substring(0, 8);
        Res boot = call("POST", "/organizations/bootstrap", Map.of("organizationCode", code, "organizationName", name,
                "adminEmail", "owner@" + code + ".test", "adminFirstName", "Owner", "adminPassword", "Owner@12345",
                "timezone", "UTC"), (String) null);
        assertThat(boot.status()).as(boot.raw().body()).isEqualTo(201);
        return new Company(boot.body().get("organization").get("id").asString(), login(code, "owner@" + code
                + ".test", "Owner@12345"), code);
    }

    Map<String, String> accounts(String o) {
        return TenantContext.run(TenantContext.TenantStore.organization(o), () -> {
            Map<String, String> m = new HashMap<>();
            m.put("cash", accountResolver.ensureByCode("1105", "Test cash", "cash", null));
            m.put("eq", accountResolver.ensureByCode("3950", "Test capital", "equity", null));
            m.put("rev", accountResolver.ensureByCode("4950", "Test revenue", "revenue", null));
            m.put("cogs", accountResolver.ensureByCode("5050", "Test cost of sales", "cost_of_goods_sold", null));
            m.put("salary", accountResolver.ensureByCode("6940", "Test salaries", "operating_expense", null));
            return m;
        });
    }

    void post(String o, Map<String, String> a, LocalDate day, String debit, String credit, int amount) {
        Instant at = day.atTime(12, 0).toInstant(ZoneOffset.UTC);
        List<Line> lines = List.of(new Line(a.get(debit), amount, null, null, "dr", null, null, null),
                new Line(a.get(credit), null, amount, null, "cr", null, null, null));
        TenantContext.run(TenantContext.TenantStore.organization(o), () -> posting.post(new PostingRequest("GEN", at,
                "dc7", null, null, "test", UUID.randomUUID().toString(), null, null, null, null, null, lines)));
    }

    String user(Company c, String label, String... perms) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\") VALUES"
                + " (?, ?, ?, false, ?, now())").params(role, c.org(), "DC " + label, perms).update();
        String email = label + "-" + UUID.randomUUID().toString().substring(0, 6) + "@" + c.code() + ".test";
        createUser(c.org(), email, "Person@12345", role);
        return login(c.code(), email, "Person@12345");
    }

    /** The advisor with the fake provider, as a user holding every Decision Center permission of {@code c}. */
    <T> T asOwner(Company c, Supplier<T> body) {
        TenantContext.TenantStore store = TenantContext.TenantStore.organization(c.org());
        store.setPermissions(List.of(Permissions.DECISION__VIEW, Permissions.DECISION__FINANCE,
                Permissions.DECISION__CUSTOMERS, Permissions.DECISION__ADVISOR, Permissions.DECISION__CONFIGURE));
        return TenantContext.run(store, () -> new TransactionTemplate(txm).execute(s -> body.get()));
    }

    DcAdvisorService advisor() {
        return DcAdvisorTestFactory.withHttp(context, fake());
    }

    long rows(String table, String org) {
        return TenantContext.run(TenantContext.TenantStore.organization(org), () -> new TransactionTemplate(txm)
                .execute(s -> jdbc.sql("SELECT count(*) FROM \"" + table + "\" WHERE \"organizationId\" = ?")
                        .param(org).query(Long.class).single()));
    }

    long booksRows() {
        return jdbc.sql("SELECT (SELECT count(*) FROM \"JournalEntry\") + (SELECT count(*) FROM \"JournalLine\")"
                + " + (SELECT count(*) FROM \"InventoryLedger\") + (SELECT count(*) FROM \"Payment\")"
                + " + (SELECT count(*) FROM \"Budget\")").query(Long.class).single();
    }

    static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(
                java.nio.charset.StandardCharsets.UTF_8)));
    }

    /** The facts block of the user message the fake provider received. */
    String facts(String body) {
        String user = mapper.readTree(body).get("messages").get(0).get("content").asString();
        return user.substring(user.indexOf("<facts>\n") + 8, user.indexOf("\n</facts>"));
    }

    void enable(Company c, String... extra) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("enabled", true);
        b.put("apiKey", "sk-test-" + c.code());
        b.put("retentionNote", "Test provider: no retention, no training (test only).");
        b.put("acknowledge", true);
        for (int i = 0; i + 1 < extra.length; i += 2) {
            b.put(extra[i], extra[i + 1].matches("\\d+") ? Integer.valueOf(extra[i + 1]) : extra[i + 1]);
        }
        Res r = call("PUT", "/decision/advisor/settings", b, c.token());
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
    }

    @Test
    @DisplayName("DC-ADV-1/2: off → the deterministic card from the books, nothing leaves, the question is logged")
    void deterministicWhenOff() {
        Company c = bootstrap("Advisor Off Co");
        Map<String, String> acc = accounts(c.org());
        post(c.org(), acc, YearMonth.now(ZoneOffset.UTC).minusMonths(2).atDay(3), "cash", "eq", 30_000);
        long books = booksRows();
        Res r = call("POST", "/decision/advisor/ask", Map.of("question", "How is cash?"), c.token());
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        JsonNode card = r.body();
        assertThat(card.get("intent").asString()).isEqualTo("cash");
        assertThat(card.get("narrativeStatus").asString()).isEqualTo("off");
        assertThat(card.get("narrative").isNull()).isTrue();
        assertThat(card.get("answer").asString()).startsWith("Cash and bank are 30,000");
        assertThat(new java.math.BigDecimal(card.get("data").get(0).get("value").asString())).isEqualByComparingTo("30000");
        assertThat(card.get("links").size()).isGreaterThan(0);
        // walkthrough: before the first scores run the card says so instead of reporting zeros as findings
        JsonNode stock = call("POST", "/decision/advisor/ask", Map.of("question", "Which products will run out?"),
                c.token()).body();
        assertThat(stock.get("answer").asString()).startsWith("These figures have not been worked out yet");
        assertThat(stock.get("confidence").asString()).isEqualTo("none");
        // a question the rules do not know gets the help card, never a guess
        JsonNode help = call("POST", "/decision/advisor/ask", Map.of("question", "Write me a poem"), c.token()).body();
        assertThat(help.get("intent").asString()).isEqualTo("help");
        assertThat(rows("DcAdvisorLog", c.org())).isEqualTo(3);
        assertThat(rows("DcOutboundDataLog", c.org())).isZero();
        assertThat(booksRows()).isEqualTo(books);
        // the fake-provider service answers the same way while the company has it off: the provider is never called
        sent.clear();
        DcAdvisorService.Card same = asOwner(c, () -> advisor().ask("How is cash?"));
        assertThat(same.narrativeStatus()).isEqualTo("off");
        assertThat(sent).isEmpty();
        // validation
        assertThat(call("POST", "/decision/advisor/ask", Map.of("question", ""), c.token()).status()).isEqualTo(400);
    }

    @Test
    @DisplayName("DC-ADV-5: switching on needs a key, the provider's terms and an acknowledgement; audited without key")
    void activation() {
        Company c = bootstrap("Advisor Settings Co");
        Res noKey = call("PUT", "/decision/advisor/settings", Map.of("enabled", true), c.token());
        assertThat(noKey.status()).isEqualTo(400);
        assertThat(noKey.body().get("message").asString()).isEqualTo("Store an API key before switching the advisor on");
        Res noNote = call("PUT", "/decision/advisor/settings", Map.of("enabled", true, "apiKey", "sk-x"), c.token());
        assertThat(noNote.body().get("message").asString()).isEqualTo("Record the provider's data retention and"
                + " privacy terms before switching the advisor on");
        Res noAck = call("PUT", "/decision/advisor/settings", Map.of("enabled", true, "apiKey", "sk-x",
                "retentionNote", "No retention."), c.token());
        assertThat(noAck.body().get("message").asString()).isEqualTo("Confirm that the listed data may be sent to the"
                + " provider to switch the advisor on");
        Res badCats = call("PUT", "/decision/advisor/settings", Map.of("categories", List.of("customers")), c.token());
        assertThat(badCats.body().get("message").asString()).isEqualTo("categories must include aggregates and may add"
                + " products and customers");
        Res http = call("PUT", "/decision/advisor/settings", Map.of("provider", "openai_compatible", "baseUrl",
                "http://plain.example", "model", "m"), c.token());
        assertThat(http.body().get("message").asString()).isEqualTo("An OpenAI-compatible provider needs an https base"
                + " URL");
        // nothing was stored by the refused calls
        assertThat(call("GET", "/decision/advisor/settings", null, c.token()).body().get("keyConfigured").asBoolean())
                .isFalse();

        enable(c);
        JsonNode s = call("GET", "/decision/advisor/settings", null, c.token()).body();
        assertThat(s.get("enabled").asBoolean()).isTrue();
        assertThat(s.get("keyConfigured").asBoolean()).isTrue();
        assertThat(s.has("apiKey")).isFalse();
        assertThat(s.get("categories").toString()).isEqualTo("[\"aggregates\"]");
        assertThat(s.get("acknowledgedAt").isNull()).isFalse();
        String stored = TenantContext.run(TenantContext.TenantStore.organization(c.org()),
                () -> new TransactionTemplate(txm).execute(st -> jdbc.sql("SELECT \"keyCiphertext\" FROM"
                        + " \"DcAdvisorSetting\" WHERE \"organizationId\" = ?").param(c.org()).query(String.class)
                        .single()));
        assertThat(stored).doesNotContain("sk-test");
        String audit = TenantContext.run(TenantContext.TenantStore.organization(c.org()),
                () -> new TransactionTemplate(txm).execute(st -> jdbc.sql("SELECT string_agg(detail::text, ' ') FROM"
                        + " \"DcAuditEvent\" WHERE \"organizationId\" = ? AND \"entityType\" = 'DcAdvisorSetting'")
                        .param(c.org()).query(String.class).single()));
        assertThat(audit).contains("keyChanged").doesNotContain("sk-test");
        // removing the key switches it off
        assertThat(call("PUT", "/decision/advisor/settings", Map.of("apiKey", ""), c.token()).body().get("enabled")
                .asBoolean()).isFalse();
    }

    @Test
    @DisplayName("DC-ADV-3/4/6/7: narrative checked against the payload; the outbound log holds the payload's hash")
    void narrativeAndOutboundLog() throws Exception {
        enable(co, "dailyLimit", "5");
        long books = booksRows();
        String month = YearMonth.now(ZoneOffset.UTC).minusMonths(1).toString();

        // a narrative using only figures of the facts is shown
        sent.clear();
        urls.clear();
        answers.add("text:In " + month + " net revenue was 10,000 and net profit 2,000.");
        DcAdvisorService.Card ok = asOwner(co, () -> advisor().ask("Why did profit change?"));
        assertThat(ok.intent()).isEqualTo("profit");
        assertThat(ok.narrativeStatus()).as(String.valueOf(ok.narrativeNote())).isEqualTo("ok");
        assertThat(ok.narrative()).contains("10,000");
        assertThat(urls).containsExactly("https://api.anthropic.com/v1/messages");
        String payload = facts(sent.getFirst());
        // the person's question, record ids and the company never leave the server
        assertThat(sent.getFirst()).doesNotContain("Why did profit change", co.org(), co.code(), "Advisor Co");
        JsonNode out = call("GET", "/decision/advisor/outbound", null, co.token()).body();
        assertThat(out.size()).isEqualTo(1);
        assertThat(out.get(0).get("payloadSha256").asString()).isEqualTo(sha256(payload));
        assertThat(out.get(0).get("bytes").asInt()).isEqualTo(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8)
                .length);
        assertThat(out.get(0).get("host").asString()).isEqualTo("api.anthropic.com");
        assertThat(out.get(0).get("categories").toString()).isEqualTo("[\"aggregates\"]");
        assertThat(out.get(0).get("status").asString()).isEqualTo("ok");

        // an invented figure is refused: the card stays, the narrative is not shown
        answers.add("text:Net profit was 2,000 and will reach 2,400 next month.");
        DcAdvisorService.Card bad = asOwner(co, () -> advisor().ask("Why did profit change?"));
        assertThat(bad.narrativeStatus()).isEqualTo("rejected");
        assertThat(bad.narrative()).isNull();
        assertThat(bad.answer()).isEqualTo(ok.answer());
        assertThat(bad.data()).isEqualTo(ok.data());
        String reason = TenantContext.run(TenantContext.TenantStore.organization(co.org()),
                () -> new TransactionTemplate(txm).execute(st -> jdbc.sql("SELECT reason FROM \"DcAdvisorLog\" WHERE"
                        + " \"organizationId\" = ? AND status = 'rejected'").param(co.org()).query(String.class)
                        .single()));
        assertThat(reason).isEqualTo("states 2400, which is not in the data");

        // a transient failure is tried once more; a refusal is final; a bad key is not retried
        answers.add("status:503");
        answers.add("text:Cash and bank are 62,000.");
        sent.clear();
        DcAdvisorService.Card retried = asOwner(co, () -> advisor().ask("How is cash?"));
        assertThat(retried.narrativeStatus()).isEqualTo("ok");
        assertThat(sent).hasSize(2);
        answers.add("refusal");
        assertThat(asOwner(co, () -> advisor().ask("How is cash?")).narrativeStatus()).isEqualTo("refused");
        answers.add("status:401");
        sent.clear();
        DcAdvisorService.Card failed = asOwner(co, () -> advisor().ask("How is cash?"));
        assertThat(failed.narrativeStatus()).isEqualTo("error");
        assertThat(failed.data()).isNotEmpty();
        assertThat(sent).hasSize(1);

        // DC-ADV-7: the daily limit (5 narratives) → the card alone, no call
        sent.clear();
        DcAdvisorService.Card limited = asOwner(co, () -> advisor().ask("How is cash?"));
        assertThat(limited.narrativeStatus()).isEqualTo("limit");
        assertThat(sent).isEmpty();
        assertThat(rows("DcOutboundDataLog", co.org())).isEqualTo(5);
        assertThat(booksRows()).isEqualTo(books);
        enable(co, "dailyLimit", "50");
    }

    @Test
    @DisplayName("DC-ADV-5/9: the key is bound to its company; another company sees no settings, logs or narrative")
    void tenancy() {
        Company other = bootstrap("Advisor Other Co");
        enable(co);
        // copy this company's encrypted key into the other company's row: refused there
        Map<String, Object> key = TenantContext.run(TenantContext.TenantStore.organization(co.org()),
                () -> new TransactionTemplate(txm).execute(st -> jdbc.sql("SELECT \"keyCiphertext\", \"keyIv\","
                        + " \"keyTag\" FROM \"DcAdvisorSetting\" WHERE \"organizationId\" = ?").param(co.org())
                        .query().singleRow()));
        TenantContext.run(TenantContext.TenantStore.organization(other.org()), () -> new TransactionTemplate(txm)
                .execute(st -> jdbc.sql("INSERT INTO \"DcAdvisorSetting\" (\"organizationId\", enabled,"
                        + " \"keyCiphertext\", \"keyIv\", \"keyTag\", \"retentionNote\", \"acknowledgedAt\") VALUES"
                        + " (?, true, ?, ?, ?, 'x', now())").params(other.org(), key.get("keyCiphertext"), key.get(
                                "keyIv"), key.get("keyTag")).update()));
        sent.clear();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> asOwner(other, () -> advisor().ask("How is cash?")))
                .hasMessageContaining("does not belong to this company");
        assertThat(sent).isEmpty();
        assertThat(rows("DcOutboundDataLog", other.org())).isZero();
        assertThat(call("GET", "/decision/advisor/outbound", null, other.token()).body().size()).isZero();
        assertThat(call("GET", "/decision/advisor/settings", null, other.token()).body().get("retentionNote")
                .asString()).isEqualTo("x");
    }

    @Test
    @DisplayName("DC-ADV-2: each tool keeps its page's permission; the advisor permission alone shows no figures")
    void permissions() {
        String advisorOnly = user(co, "adv", Permissions.DECISION__VIEW, Permissions.DECISION__ADVISOR);
        JsonNode cash = call("POST", "/decision/advisor/ask", Map.of("question", "How is cash?"), advisorOnly).body();
        assertThat(cash.get("intent").asString()).isEqualTo("cash");
        assertThat(cash.get("data").size()).isZero();
        assertThat(cash.get("answer").asString()).startsWith("You do not have access");
        assertThat(call("POST", "/decision/advisor/ask", Map.of("question", "Which customers pay late?"),
                advisorOnly).body().get("data").size()).isZero();
        String viewer = user(co, "view", Permissions.DECISION__VIEW);
        assertThat(call("POST", "/decision/advisor/ask", Map.of("question", "How is cash?"), viewer).status())
                .isEqualTo(403);
        assertThat(call("GET", "/decision/brief/pdf", null, viewer).status()).isEqualTo(403);
        assertThat(call("GET", "/decision/advisor/settings", null, advisorOnly).status()).isEqualTo(403);
        assertThat(assertAuthorizationMatrix(DecisionAdvisorController.class)).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("DC-ADV-8: the executive brief — six deterministic sections as cards and as a PDF, audited")
    void brief() {
        JsonNode cards = call("GET", "/decision/brief", null, co.token()).body();
        assertThat(cards.size()).isEqualTo(6);
        assertThat(cards.get(1).get("intent").asString()).isEqualTo("profit");
        assertThat(new java.math.BigDecimal(cards.get(1).get("data").get(0).get("value").asString())).isEqualByComparingTo("10000");
        assertThat(new java.math.BigDecimal(cards.get(2).get("data").get(0).get("value").asString())).isEqualByComparingTo("62000");
        java.net.http.HttpResponse<byte[]> pdf;
        try {
            pdf = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost:" + port
                    + "/api/v1/decision/brief/pdf")).header("Authorization", "Bearer " + co.token()).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofByteArray());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        assertThat(pdf.statusCode()).isEqualTo(200);
        assertThat(pdf.headers().firstValue("Content-Type")).hasValue("application/pdf");
        assertThat(new String(pdf.body(), 0, 5, java.nio.charset.StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        long exports = TenantContext.run(TenantContext.TenantStore.organization(co.org()),
                () -> new TransactionTemplate(txm).execute(st -> jdbc.sql("SELECT count(*) FROM \"DcAuditEvent\""
                        + " WHERE \"organizationId\" = ? AND \"entityType\" = 'DcBrief'").param(co.org())
                        .query(Long.class).single()));
        assertThat(exports).isEqualTo(1);
    }
}
