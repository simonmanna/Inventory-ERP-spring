package com.inventoryerp.performance.application;

import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.EntityJson;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.postgresql.util.PGobject;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Row access for the module's tables. Figures stay {@link BigDecimal} until they are written as JSON ({@link #json}),
 * because the API sends numbers and a bare decimal would go out as text. Every insert and patch is bound to the current
 * company; a query states {@code "organizationId"} itself.
 */
@Component
class PerfDb {

    static final String NOW = "date_trunc('milliseconds', clock_timestamp())::timestamp(3)";

    private final JdbcClient jdbc;

    PerfDb(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    static String org() {
        return TenantContext.organizationId();
    }

    static String user() {
        return TenantContext.userId();
    }

    static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    List<Map<String, Object>> rows(String sql, Object... params) {
        return SqlRows.list(jdbc.sql(sql).params(values(params)));
    }

    /** The first row, or null. */
    Map<String, Object> row(String sql, Object... params) {
        List<Map<String, Object>> rows = rows(sql, params);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    long count(String sql, Object... params) {
        return jdbc.sql(sql).params(values(params)).query(Long.class).single();
    }

    boolean exists(String sql, Object... params) {
        return jdbc.sql("SELECT EXISTS (" + sql + ")").params(values(params)).query(Boolean.class).single();
    }

    List<String> strings(String sql, Object... params) {
        return jdbc.sql(sql).params(values(params)).query(String.class).list();
    }

    int update(String sql, Object... params) {
        return jdbc.sql(sql).params(values(params)).update();
    }

    /** Inserts a row of the current company, with a new id unless {@code data} has one, and returns its id. */
    String insert(String table, Map<String, Object> data) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", UUID.randomUUID().toString());
        row.put("organizationId", org());
        row.putAll(data);
        List<String> names = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        row.forEach((k, v) -> {
            if (v != null) {
                names.add('"' + k + '"');
                params.add(v);
            }
        });
        update("INSERT INTO \"" + table + "\" (" + String.join(", ", names) + ") VALUES ("
                + String.join(", ", Collections.nCopies(names.size(), "?")) + ")", params.toArray());
        return (String) row.get("id");
    }

    /** Writes {@code data} (null clears a column) and the change stamp to one row; returns how many rows changed. */
    int patch(String table, String id, Map<String, Object> data) {
        StringBuilder set = new StringBuilder();
        List<Object> params = new ArrayList<>();
        data.forEach((k, v) -> {
            set.append('"').append(k).append("\" = ").append(v == null ? "NULL" : "?").append(", ");
            if (v != null) {
                params.add(v);
            }
        });
        params.add(id);
        params.add(org());
        return update("UPDATE \"" + table + "\" SET " + set + "\"updatedAt\" = " + NOW
                + " WHERE id = ? AND \"organizationId\" = ?", params.toArray());
    }

    private static List<Object> values(Object[] params) {
        List<Object> out = new ArrayList<>(params.length);
        for (Object p : params) {
            out.add(value(p));
        }
        return out;
    }

    private static Object value(Object v) {
        return switch (v) {
            case null -> null;
            case Instant i -> SqlRows.ts(i);
            case LocalDate d -> java.sql.Date.valueOf(d);
            case Collection<?> c -> c.stream().map(String::valueOf).toArray(String[]::new);
            case Map<?, ?> m -> jsonb(m);
            case JsonNode n -> jsonb(n); // a jsonb column as it was read from another row
            default -> v;
        };
    }

    private static PGobject jsonb(Object v) {
        try {
            PGobject o = new PGobject();
            o.setType("jsonb");
            o.setValue(EntityJson.toJson(v));
            return o;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A list or map as the text of a {@code jsonb} parameter; null stays null. */
    static String jsonText(Object v) {
        return v == null ? null : EntityJson.toJson(v);
    }

    static String str(Object v) {
        return v == null ? null : v.toString();
    }

    static BigDecimal dec(Object v) {
        return v == null ? null : v instanceof BigDecimal b ? b : new BigDecimal(v.toString());
    }

    /** A row as the API sends it: decimals as numbers. */
    static Map<String, Object> json(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        row.forEach((k, v) -> out.put(k, v instanceof BigDecimal b ? JsNumbers.js(b) : v));
        return out;
    }
}
