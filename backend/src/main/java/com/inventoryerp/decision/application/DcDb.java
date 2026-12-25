package com.inventoryerp.decision.application;

import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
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

/**
 * Row access for the module's own tables. Every insert is bound to the current company; a query states
 * {@code "organizationId"} itself. Reads of other modules' tables happen only for data-quality counts
 * ({@link DataQualityService}) and never write.
 */
@Component
class DcDb {

    private final JdbcClient jdbc;

    DcDb(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    static String org() {
        return TenantContext.organizationId();
    }

    static String user() {
        return TenantContext.userId();
    }

    List<Map<String, Object>> rows(String sql, Object... params) {
        return SqlRows.list(jdbc.sql(sql).params(values(params)));
    }

    Map<String, Object> row(String sql, Object... params) {
        List<Map<String, Object>> rows = rows(sql, params);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    long count(String sql, Object... params) {
        Long n = jdbc.sql(sql).params(values(params)).query(Long.class).single();
        return n == null ? 0 : n;
    }

    int update(String sql, Object... params) {
        return jdbc.sql(sql).params(values(params)).update();
    }

    /** Inserts a row of the current company with a new id unless {@code data} has one; returns the id. */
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

    /** A JSON text as a {@code jsonb} parameter. */
    static PGobject jsonb(String text) {
        try {
            PGobject o = new PGobject();
            o.setType("jsonb");
            o.setValue(text);
            return o;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    static BigDecimal dec(Object v) {
        return v == null ? BigDecimal.ZERO : v instanceof BigDecimal b ? b : new BigDecimal(v.toString());
    }

    static String str(Object v) {
        return v == null ? null : v.toString();
    }

    private static List<Object> values(Object[] params) {
        List<Object> out = new ArrayList<>(params.length);
        for (Object p : params) {
            out.add(switch (p) {
                case null -> null;
                case Instant i -> SqlRows.ts(i);
                case LocalDate d -> java.sql.Date.valueOf(d);
                case Collection<?> c -> c.stream().map(String::valueOf).toArray(String[]::new);
                default -> p;
            });
        }
        return out;
    }
}
