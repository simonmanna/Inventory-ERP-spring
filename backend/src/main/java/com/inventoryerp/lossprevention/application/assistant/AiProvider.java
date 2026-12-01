package com.inventoryerp.lossprevention.application.assistant;

/**
 * AI-6 (ADR-S102): one text completion from an external model. Implementations hold no state; the organization's
 * provider settings and key are passed on every call. Never given tools: the service gathers the read-only context.
 */
public interface AiProvider {

    /** A provider's answer. {@code refused} when the model declined; {@code text} is then null. */
    record Completion(String text, boolean refused, String model, Integer inputTokens, Integer outputTokens) {}

    /** Settings of one call: the model (null for the provider default), the base URL (where relevant), the key. */
    record Call(String model, String baseUrl, String apiKey) {}

    String name();

    Completion complete(Call call, String system, String user) throws Exception;
}
