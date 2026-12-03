package com.inventoryerp.lossprevention.assistant;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.lossprevention.application.assistant.AiHttp;
import com.inventoryerp.lossprevention.application.assistant.AiProvider;
import com.inventoryerp.lossprevention.application.assistant.AiProviderException;
import com.inventoryerp.lossprevention.application.assistant.AnthropicAiProvider;
import com.inventoryerp.lossprevention.application.assistant.OpenAiCompatibleProvider;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** AI-6: the provider adapters build the documented requests and read answers and refusals; no network. */
class LpAssistantProvidersTest {

    final JsonMapper mapper = JsonMapper.builder().build();

    static final class Fake implements AiHttp {
        String url;
        Map<String, String> headers = new HashMap<>();
        String body;
        Response answer;

        @Override
        public Response postJson(String url, Map<String, String> headers, String body) {
            this.url = url;
            this.headers = headers;
            this.body = body;
            return answer;
        }
    }

    @Test
    @DisplayName("Claude: Messages API, version header, default model, effort, no refusal fallback; text and refusal")
    void anthropic() throws Exception {
        Fake http = new Fake();
        http.answer = new AiHttp.Response(200, "{\"model\":\"claude-opus-5-5\",\"stop_reason\":\"end_turn\","
                + "\"content\":[{\"type\":\"text\",\"text\":\"A variance [ref:c1].\"}],"
                + "\"usage\":{\"input_tokens\":120,\"output_tokens\":9}}");
        AiProvider p = new AnthropicAiProvider(http, mapper);
        AiProvider.Completion c = p.complete(new AiProvider.Call(null, null, "k"), "sys", "user");
        assertThat(http.url).isEqualTo("https://api.anthropic.com/v1/messages");
        assertThat(http.headers).containsEntry("x-api-key", "k").containsEntry("anthropic-version", "2026-10-21")
                .doesNotContainKey("anthropic-beta");
        JsonNode sent = mapper.readTree(http.body);
        assertThat(sent.get("model").asString()).isEqualTo("claude-opus-5-5");
        assertThat(sent.get("system").asString()).isEqualTo("sys");
        assertThat(sent.get("output_config").get("effort").asString()).isEqualTo("medium");
        assertThat(sent.has("fallbacks")).as("a refusal is final: no fallback model").isFalse();
        assertThat(sent.has("thinking")).isFalse();
        assertThat(c.text()).isEqualTo("A variance [ref:c1].");
        assertThat(c.inputTokens()).isEqualTo(120);
        assertThat(c.refused()).isFalse();

        http.answer = new AiHttp.Response(200, "{\"stop_reason\":\"refusal\",\"content\":[]}");
        assertThat(p.complete(new AiProvider.Call("claude-sonnet-5-5", null, "k"), "s", "u").refused()).isTrue();
        http.answer = new AiHttp.Response(401, "{}");
        try {
            p.complete(new AiProvider.Call(null, null, "bad"), "s", "u");
            throw new AssertionError("expected a failure");
        } catch (AiProviderException expected) {
            assertThat(expected.getMessage()).isEqualTo("provider answered HTTP 401");
            assertThat(expected.transientFailure()).as("a bad key is not tried again").isFalse();
        }
        for (int status : new int[] {408, 429, 500, 502, 503, 504, 529}) {
            assertThat(AiProviderException.http(status).transientFailure()).as("HTTP " + status).isTrue();
        }
        for (int status : new int[] {400, 401, 403, 404, 413, 422}) {
            assertThat(AiProviderException.http(status).transientFailure()).as("HTTP " + status).isFalse();
        }
    }

    @Test
    @DisplayName("OpenAI-compatible: chat completions at the base URL with a bearer key; content filter is refused")
    void openAiCompatible() throws Exception {
        Fake http = new Fake();
        http.answer = new AiHttp.Response(200, "{\"model\":\"m1\",\"choices\":[{\"finish_reason\":\"stop\","
                + "\"message\":{\"content\":\"ok [ref:x]\"}}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":2}}");
        AiProvider p = new OpenAiCompatibleProvider(http, mapper);
        AiProvider.Completion c = p.complete(new AiProvider.Call("m1", "https://llm.example/v1/", "k"), "s", "u");
        assertThat(http.url).isEqualTo("https://llm.example/v1/chat/completions");
        assertThat(http.headers).containsEntry("authorization", "Bearer k");
        assertThat(mapper.readTree(http.body).get("messages").get(0).get("role").asString()).isEqualTo("system");
        assertThat(c.text()).isEqualTo("ok [ref:x]");
        assertThat(c.outputTokens()).isEqualTo(2);
        http.answer = new AiHttp.Response(200, "{\"choices\":[{\"finish_reason\":\"content_filter\"}]}");
        assertThat(p.complete(new AiProvider.Call("m1", "https://llm.example", "k"), "s", "u").refused()).isTrue();
    }
}
