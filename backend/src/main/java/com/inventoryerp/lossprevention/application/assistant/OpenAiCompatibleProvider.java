package com.inventoryerp.lossprevention.application.assistant;

import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Any server speaking the OpenAI-compatible {@code /chat/completions} shape (a self-hosted model, a gateway), at
 * the organization's https base URL. The model is required: there is no sensible default.
 */
public class OpenAiCompatibleProvider implements AiProvider {

    private final AiHttp http;
    private final JsonMapper mapper;

    public OpenAiCompatibleProvider(AiHttp http, JsonMapper mapper) {
        this.http = http;
        this.mapper = mapper;
    }

    @Override
    public String name() {
        return "openai_compatible";
    }

    @Override
    public Completion complete(Call call, String system, String user) throws Exception {
        String url = call.baseUrl().replaceAll("/+$", "") + "/chat/completions";
        Map<String, Object> body = Map.of("model", call.model(), "messages", List.of(Map.of("role", "system",
                "content", system), Map.of("role", "user", "content", user)));
        AiHttp.Response r = http.postJson(url, Map.of("authorization", "Bearer " + call.apiKey()),
                mapper.writeValueAsString(body));
        if (r.status() < 200 || r.status() >= 300) {
            throw new IllegalStateException("provider answered HTTP " + r.status());
        }
        JsonNode j = mapper.readTree(r.body());
        JsonNode choice = j.path("choices").path(0);
        Integer in = j.path("usage").has("prompt_tokens") ? j.path("usage").path("prompt_tokens").asInt() : null;
        Integer out = j.path("usage").has("completion_tokens") ? j.path("usage").path("completion_tokens").asInt()
                : null;
        if ("content_filter".equals(choice.path("finish_reason").asString(""))) {
            return new Completion(null, true, call.model(), in, out);
        }
        return new Completion(choice.path("message").path("content").asString(""), false,
                j.path("model").asString(call.model()), in, out);
    }
}
