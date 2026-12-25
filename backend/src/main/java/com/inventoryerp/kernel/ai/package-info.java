/**
 * Outbound text completion from an external model (ADR-S102, ADR-S107 DC-7): the provider interface, the HTTPS
 * client seam and the Anthropic / OpenAI-compatible implementations. Stateless: settings and key are passed on every
 * call; each feature that uses it keeps its own activation, key storage, data rules, checks and logs.
 */
@org.springframework.modulith.NamedInterface("ai")
package com.inventoryerp.kernel.ai;
