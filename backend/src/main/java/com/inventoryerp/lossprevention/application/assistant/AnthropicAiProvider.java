package com.inventoryerp.lossprevention.application.assistant;

import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Claude through the Messages API ({@code POST /v1/messages}), raw HTTPS: the stack admits no new SDK without an
 * ADR. Default model {@value #DEFAULT_MODEL}; thinking stays at the model's default (adaptive) with effort
 * {@code medium}; server-side refusal fallback on ({@code fallbacks: "default"}). A {@code refusal} stop reason
 * is reported as refused.
 */
public class AnthropicAiProvider implements AiProvider {

    public static final String DEFAULT_MODEL = "claude-opus-5-5";
    static final String URL = "https://api.anthropic.com/v1/messages";

    private final AiHttp http;
    private final JsonMapper mapper;

    public AnthropicAiProvider(AiHttp http, JsonMapper mapper) {
        this.http = http;
        this.mapper = mapper;
    }

    @Override
    public String name() {
        return "anthropic";
    }

    @Override
    public Completion complete(Call call, String system, String user) throws Exception {
        String model = call.model() == null || call.model().isBlank() ? DEFAULT_MODEL : call.model();
        Map<String, Object> body = Map.of("model", model, "max_tokens", 16000, "system", system,
                "messages", List.of(Map.of("role", "user", "content", user)),
                "output_config", Map.of("effort", "medium"), "fallbacks", "default");
        AiHttp.Response r = http.postJson(URL, Map.of("x-api-key", call.apiKey(), "anthropic-version", "2026-10-21",
                "anthropic-beta", "server-side-fallback-2026-07-01"), mapper.writeValueAsString(body));
        if (r.status() < 200 || r.status() >= 300) {
            throw new IllegalStateException("provider answered HTTP " + r.status());
        }
        JsonNode j = mapper.readTree(r.body());
        String served = j.path("model").asString(model);
        Integer in = j.path("usage").has("input_tokens") ? j.path("usage").path("input_tokens").asInt() : null;
        Integer out = j.path("usage").has("output_tokens") ? j.path("usage").path("output_tokens").asInt() : null;
        if ("refusal".equals(j.path("stop_reason").asString(""))) {
            return new Completion(null, true, served, in, out);
        }
        StringBuilder text = new StringBuilder();
        for (JsonNode block : j.path("content")) {
            if ("text".equals(block.path("type").asString(""))) {
                text.append(block.path("text").asString(""));
            }
        }
        return new Completion(text.toString(), false, served, in, out);
    }
}
