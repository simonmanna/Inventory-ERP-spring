package com.inventoryerp.decision.application;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

/**
 * Canonical text and SHA-256 of Decision Center inputs and results (DC-RULE-3). Its own mapper, so a change of the
 * API's JSON settings cannot change a stored hash: records in component order, maps as built (sorted by the
 * builders), decimals as plain strings without trailing zeros (so 10.50 and 10.5 hash alike), dates as ISO text.
 */
public final class DcHash {

    private static final JsonMapper CANONICAL = JsonMapper.builder()
            .addModule(new SimpleModule("dc-canonical").addSerializer(BigDecimal.class, new PlainDecimal()))
            .build();

    private DcHash() {}

    public static String canonical(Object value) {
        return CANONICAL.writeValueAsString(value);
    }

    public static <T> T read(String text, Class<T> type) {
        return CANONICAL.readValue(text, type);
    }

    public static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static final class PlainDecimal extends ValueSerializer<BigDecimal> {
        @Override
        public void serialize(BigDecimal value, JsonGenerator gen, SerializationContext ctx) {
            BigDecimal s = value.stripTrailingZeros();
            gen.writeString(s.scale() < 0 ? s.setScale(0).toPlainString() : s.toPlainString());
        }
    }
}
