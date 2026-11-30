package com.inventoryerp.procurement.application;

import com.inventoryerp.shared.web.ApiException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * IIP E7 (not in Nest): serial numbers captured per goods-receipt line ({@code GoodsReceiptLine.serialNumbers}, V754).
 * They are stored with the draft and passed to the inventory engine when the receipt posts, where the serial policy
 * and the one-serial-per-base-unit rules apply.
 */
final class GrnSerials {

    static final int MAX_PER_LINE = 10_000;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private GrnSerials() {}

    /** The line's serial numbers from a request ({@code null} or absent = none); 400 when malformed or repeated. */
    static List<String> fromInput(Object raw, Object description) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw ApiException.badRequest("Receipt line \"" + description + "\": serialNumbers must be a list of texts");
        }
        List<String> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof String s) || s.isBlank()) {
                throw ApiException.badRequest("Receipt line \"" + description + "\": serialNumbers must be a list of"
                        + " texts");
            }
            out.add(s.trim());
        }
        check(out, description);
        return out;
    }

    /** 400 on more than {@value #MAX_PER_LINE} serials or a repeated one on the same line. */
    static void check(List<String> serials, Object description) {
        if (serials.size() > MAX_PER_LINE) {
            throw ApiException.badRequest("Receipt line \"" + description + "\": at most " + MAX_PER_LINE
                    + " serial numbers");
        }
        Set<String> seen = new HashSet<>();
        for (String s : serials) {
            if (!seen.add(s)) {
                throw ApiException.badRequest("Receipt line \"" + description + "\": serial number " + s
                        + " is listed twice");
            }
        }
    }

    /** Store the serials on a receipt line (no-op when empty). */
    static void store(JdbcClient jdbc, String lineId, String orgId, List<String> serials) {
        if (serials == null || serials.isEmpty()) {
            return;
        }
        jdbc.sql("UPDATE \"GoodsReceiptLine\" SET \"serialNumbers\" = ?::jsonb WHERE id = ? AND \"organizationId\" = ?")
                .params(JSON.writeValueAsString(serials), lineId, orgId).update();
    }

    /** The serials stored on a receipt line; empty when none. */
    static List<String> of(JdbcClient jdbc, String lineId, String orgId) {
        List<String> rows = jdbc.sql("SELECT COALESCE(\"serialNumbers\"::text, '') FROM \"GoodsReceiptLine\" WHERE id = ?"
                + " AND \"organizationId\" = ?").params(lineId, orgId).query(String.class).list();
        String raw = rows.isEmpty() ? null : rows.getFirst();
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return JSON.readValue(raw, new TypeReference<List<String>>() {});
    }
}
