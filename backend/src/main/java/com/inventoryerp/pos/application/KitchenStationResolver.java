package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.org;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Which kitchen station cooks an order line (menu item override, then the product / recipe / combo stations, then the
 * default station). Shared by the KDS fire path and the paper KOT routing (ADR-S096), so both agree on the station.
 * Moved unchanged out of {@link PosOrdersService}.
 */
@Component
public class KitchenStationResolver {

    private final JdbcClient jdbc;
    private final PosModifiersService modifiers;

    public KitchenStationResolver(PosDb db, PosModifiersService modifiers) {
        this.jdbc = db.jdbc();
        this.modifiers = modifiers;
    }

    public String stationForOrderItem(Map<String, Object> it, Map<String, String> cache) {
        String override = explicitStationFor(it, cache);
        if (!override.isEmpty()) {
            return override;
        }
        String orgId = org();
        if (PosSql.truthy(it.get("comboId"))) {
            String key = "c:" + it.get("comboId");
            if (cache.containsKey(key)) {
                return cache.get(key);
            }
            Map<String, Object> combo = modifiers.getCombo((String) it.get("comboId"));
            List<String> stations = new ArrayList<>();
            if (combo != null) {
                for (Object o : PosSql.list(combo.get("items"))) {
                    String s = jdbc.sql("SELECT station FROM \"Product\" WHERE id = ? AND \"organizationId\" = ?"
                            + " AND \"deletedAt\" IS NULL").params(PosSql.map(o).get("productId"), orgId)
                            .query(String.class).optional().orElse(null);
                    if (s != null && !s.isEmpty()) {
                        stations.add(s);
                    }
                }
            }
            String station = stations.isEmpty() ? defaultStationCode(cache) : pickPrimaryStation(stations);
            cache.put(key, station);
            return station;
        }
        if (PosSql.truthy(it.get("menuItemId"))) {
            String key = "m:" + it.get("menuItemId");
            if (cache.containsKey(key)) {
                return cache.get(key);
            }
            List<String> stations = new ArrayList<>();
            for (String s : jdbc.sql("SELECT p.station FROM \"MenuProduct\" mp LEFT JOIN \"Product\" p ON p.id = mp.\"productId\""
                    + " WHERE mp.\"menuItemId\" = ? AND mp.\"organizationId\" = ?").params(it.get("menuItemId"), orgId)
                    .query(String.class).list()) {
                if (s != null && !s.isEmpty()) {
                    stations.add(s);
                }
            }
            String st = stations.isEmpty() ? defaultStationCode(cache) : pickPrimaryStation(stations);
            cache.put(key, st);
            return st;
        }
        if (PosSql.truthy(it.get("productId"))) {
            String key = "p:" + it.get("productId");
            if (cache.containsKey(key)) {
                return cache.get(key);
            }
            String s = jdbc.sql("SELECT station FROM \"Product\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL")
                    .params(it.get("productId"), orgId).query(String.class).optional().orElse(null);
            String st = s != null && !s.isEmpty() ? s : defaultStationCode(cache);
            cache.put(key, st);
            return st;
        }
        return defaultStationCode(cache);
    }

    public String explicitStationFor(Map<String, Object> it, Map<String, String> cache) {
        if (!PosSql.truthy(it.get("menuItemId"))) {
            return "";
        }
        String key = "mo:" + it.get("menuItemId");
        String cached = cache.get(key);
        if (cached != null) {
            return cached;
        }
        String code = jdbc.sql("SELECT \"stationCode\" FROM \"MenuItem\" WHERE id = ? AND \"organizationId\" = ?"
                        + " AND \"deletedAt\" IS NULL").params(it.get("menuItemId"), org())
                .query(String.class).optional().orElse(null);
        String c = code == null ? "" : code;
        cache.put(key, c);
        return c;
    }

    String defaultStationCode(Map<String, String> cache) {
        String cached = cache.get("__default__");
        if (cached != null) {
            return cached;
        }
        String code = jdbc.sql("SELECT code FROM \"KitchenStation\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL"
                + " AND \"isDefault\" = true LIMIT 1").param(org()).query(String.class).optional().orElse("cafe");
        cache.put("__default__", code);
        return code;
    }

    static String pickPrimaryStation(List<String> stations) {
        if (stations.isEmpty()) {
            return "cafe";
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String s : stations) {
            counts.merge(s, 1, Integer::sum);
        }
        String best = stations.getFirst();
        int bestCount = -1;
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            if (e.getValue() > bestCount) {
                best = e.getKey();
                bestCount = e.getValue();
            }
        }
        return best;
    }

}
