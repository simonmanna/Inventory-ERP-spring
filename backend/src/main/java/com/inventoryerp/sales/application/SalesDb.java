package com.inventoryerp.sales.application;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Plain-SQL row access for the sales tables (ADR-S011). Every statement is bound to the current
 * organization; rows come back as JSON-ready maps (numerics as JS numbers, timestamps as {@link Instant}, dates as
 * {@link LocalDate}, {@code text[]} as lists).
 */
@Component
public class SalesDb {

    static final String NOW = "date_trunc('milliseconds', clock_timestamp())::timestamp(3)";

    private static final int REPORT_SECONDS = 60;

    /** SQLSTATE of a statement that ran into its time limit. */
    private static final String CANCELLED = "57014";

    private final JdbcClient jdbc;

    public SalesDb(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    JdbcClient jdbc() {
        return jdbc;
    }

    /**
     * Postgres settings for the report queries of this transaction. Such a query is one long statement over all the sales
     * of a period: compiling it takes longer than running it ({@code jit}), a plan kept for any period expects a handful
     * of rows and joins them one by one, for minutes ({@code plan_cache_mode}), its sorts and hash tables outgrow the 4 MB
     * meant for small statements ({@code work_mem}), and a merge join on the product alone, when the document is part of
     * the key as well, reads the rows of a product again for each of its sales ({@code enable_mergejoin}).
     *
     * <p>In a read-only transaction a statement ends after {@value #REPORT_SECONDS} seconds: whoever asked for it has left
     * by then, and it would hold on to one of the few database connections the tills need too. Outside a transaction this
     * does nothing.
     */
    void forReports() {
        jdbc.sql("SELECT set_config('jit', 'off', true), set_config('plan_cache_mode', 'force_custom_plan', true),"
                + " set_config('work_mem', '32MB', true), set_config('enable_mergejoin', 'off', true)").query().singleRow();
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            limit(REPORT_SECONDS + "s");
        }
    }

    static String org() {
        return TenantContext.organizationId();
    }

    static String user() {
        return TenantContext.userId();
    }

    static String newId() {
        return UUID.randomUUID().toString();
    }

    /** Rows of {@code sql} with JSON-ready values. */
    List<Map<String, Object>> rows(String sql, Collection<?> params) {
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            for (Map<String, Object> r : jdbc.sql(sql).params(params.stream().map(SalesDb::param).toList()).query()
                    .listOfRows()) {
                out.add(json(r));
            }
        } catch (DataAccessException e) {
            if (e.getMostSpecificCause() instanceof SQLException s && CANCELLED.equals(s.getSQLState())) {
                throw ApiException.badRequest("There are too many records for this. Choose a shorter period or more filters.");
            }
            throw e;
        }
        return out;
    }

    List<Map<String, Object>> rows(String sql, Object... params) {
        return rows(sql, java.util.Arrays.asList(params));
    }

    /**
     * {@link #rows} of one report statement in a transaction that does other things as well: with the settings of
     * {@link #forReports} and never longer than {@value #REPORT_SECONDS} seconds, the limit for this statement only.
     */
    List<Map<String, Object>> rowsInTime(String sql, Collection<?> params) {
        forReports();
        String usual = jdbc.sql("SELECT current_setting('statement_timeout')").query(String.class).single();
        limit(REPORT_SECONDS + "s");
        List<Map<String, Object>> out = rows(sql, params);
        limit(usual);
        return out;
    }

    private void limit(String time) {
        jdbc.sql("SELECT set_config('statement_timeout', ?, true)").param(time).query().singleRow();
    }

    Map<String, Object> row(String sql, Object... params) {
        List<Map<String, Object>> r = rows(sql, params);
        return r.isEmpty() ? null : r.getFirst();
    }

    long count(String sql, Collection<?> params) {
        Long n = jdbc.sql(sql).params(new ArrayList<>(params)).query(Long.class).single();
        return n == null ? 0 : n;
    }

    int update(String sql, Object... params) {
        return jdbc.sql(sql).params(java.util.Arrays.stream(params).map(SalesDb::param).toList()).update();
    }

    /** Org row of {@code table} by id or 404. */
    Map<String, Object> require(String table, String id, String message) {
        Map<String, Object> r = id == null ? null
                : row("SELECT * FROM \"" + table + "\" WHERE id = ? AND \"organizationId\" = ?", id, org());
        if (r == null) {
            throw ApiException.notFound(message);
        }
        return r;
    }

    /**
     * Audit P-1: {@code variantId} (blank = none) after checking it is a live variant of {@code productId} in this
     * organisation; 400 "Variant not found" otherwise.
     */
    String variantOf(Object variantId, Object productId) {
        String v = variantId == null || variantId.toString().isBlank() ? null : variantId.toString();
        if (v == null) {
            return null;
        }
        if (productId == null || row("SELECT id FROM \"ProductVariant\" WHERE id = ? AND \"productId\" = ? AND"
                + " \"organizationId\" = ? AND \"deletedAt\" IS NULL", v, productId.toString(), org()) == null) {
            throw ApiException.badRequest("Variant not found");
        }
        return v;
    }

    boolean exists(String table, String id) {
        return id != null && count("SELECT count(*) FROM \"" + table + "\" WHERE id = ? AND \"organizationId\" = ?",
                List.of(id, org())) > 0;
    }

    /** The customer a new sales document is for must exist and be active. */
    /** A JSON array column as rows, whichever form the driver handed it over in. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> jsonList(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (raw instanceof List<?> l) {
            return (List<Map<String, Object>>) l;
        }
        try {
            return new tools.jackson.databind.ObjectMapper().readValue(raw.toString(), List.class);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    void requireActivePartner(String partnerId) {
        Map<String, Object> p = partnerId == null ? null : row("SELECT status::text AS status, \"deletedAt\","
                + " \"suspendedAt\", \"suspendedReason\", \"mergedIntoPartnerId\" FROM \"Partner\" WHERE id = ? AND"
                + " \"organizationId\" = ?", partnerId, org());
        if (p == null) {
            throw ApiException.notFound("Partner not found");
        }
        if (p.get("mergedIntoPartnerId") != null) {
            throw ApiException.badRequest("This customer was merged into another record; use that record");
        }
        if (p.get("suspendedAt") != null) {
            throw ApiException.badRequest("This customer is suspended: " + p.get("suspendedReason"));
        }
        if (!"active".equals(p.get("status")) || p.get("deletedAt") != null) {
            throw ApiException.badRequest("This customer is not active");
        }
    }

    /**
     * Insert {@code data} (null values skipped) into {@code table}; {@code id} and {@code organizationId} default.
     * Returns the inserted row.
     */
    Map<String, Object> insert(String table, Map<String, Object> data) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("id", newId());
        d.put("organizationId", org());
        d.putAll(data);
        StringBuilder names = new StringBuilder();
        StringBuilder vals = new StringBuilder();
        List<Object> params = new ArrayList<>();
        for (Map.Entry<String, Object> e : d.entrySet()) {
            if (e.getValue() == null) {
                continue;
            }
            if (!names.isEmpty()) {
                names.append(", ");
                vals.append(", ");
            }
            names.append('"').append(e.getKey()).append('"');
            vals.append('?');
            params.add(param(e.getValue()));
        }
        return json(SqlRows.normalize(jdbc.sql("INSERT INTO \"" + table + "\" (" + names + ") VALUES (" + vals
                + ") RETURNING *").params(params).query().listOfRows().getFirst()));
    }

    /**
     * Update the org row {@code id} of {@code table}; null values write NULL. {@code touch} also sets
     * {@code updatedAt}. Returns the row or null when absent.
     */
    Map<String, Object> patch(String table, String id, Map<String, Object> data, boolean touch) {
        StringBuilder set = new StringBuilder();
        List<Object> params = new ArrayList<>();
        for (Map.Entry<String, Object> e : data.entrySet()) {
            if (!set.isEmpty()) {
                set.append(", ");
            }
            set.append('"').append(e.getKey()).append("\" = ");
            if (e.getValue() == null) {
                set.append("NULL");
            } else {
                set.append('?');
                params.add(param(e.getValue()));
            }
        }
        if (touch) {
            set.append(set.isEmpty() ? "" : ", ").append("\"updatedAt\" = ").append(NOW);
        }
        if (set.isEmpty()) {
            return row("SELECT * FROM \"" + table + "\" WHERE id = ? AND \"organizationId\" = ?", id, org());
        }
        params.add(id);
        params.add(org());
        List<Map<String, Object>> out = jdbc.sql("UPDATE \"" + table + "\" SET " + set + " WHERE id = ? AND"
                + " \"organizationId\" = ? RETURNING *").params(params).query().listOfRows();
        return out.isEmpty() ? null : json(SqlRows.normalize(out.getFirst()));
    }

    /** JDBC parameter of a Java value (timestamps / dates / lists). */
    static Object param(Object v) {
        if (v instanceof Instant i) {
            return SqlRows.ts(i);
        }
        if (v instanceof LocalDate d) {
            return java.sql.Date.valueOf(d);
        }
        if (v instanceof Collection<?> c) {
            return c.stream().map(String::valueOf).toArray(String[]::new);
        }
        return v;
    }

    /** JSON-ready copy of a raw row. */
    static Map<String, Object> json(Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        raw.forEach((k, v) -> {
            Object val = SqlRows.value(v);
            if (val instanceof BigDecimal b) {
                val = JsNumbers.js(b);
            }
            out.put(k, val);
        });
        return out;
    }

    // ------------------------------------------------------------------ value helpers

    static BigDecimal dec(Object v) {
        if (v == null || v.toString().isBlank()) {
            return BigDecimal.ZERO;
        }
        return v instanceof BigDecimal b ? b : new BigDecimal(v.toString());
    }

    static BigDecimal decOrNull(Object v) {
        return v == null || v.toString().isBlank() ? null : dec(v);
    }

    static String str(Object v) {
        return v == null ? null : v.toString();
    }

    static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    static Instant instant(String iso) {
        if (blank(iso)) {
            return null;
        }
        try {
            return iso.length() == 10 ? LocalDate.parse(iso).atStartOfDay().toInstant(java.time.ZoneOffset.UTC)
                    : com.inventoryerp.kernel.crud.EntityPatch.toInstant(iso);
        } catch (RuntimeException e) {
            throw ApiException.badRequest("Invalid date: " + iso);
        }
    }

    static LocalDate date(String iso) {
        if (blank(iso)) {
            return null;
        }
        try {
            return BusinessZone.date(iso);
        } catch (RuntimeException e) {
            throw ApiException.badRequest("Invalid date: " + iso);
        }
    }

    @SuppressWarnings("unchecked")
    static List<String> strings(Object v) {
        if (v == null) {
            return List.of();
        }
        if (v instanceof Collection<?> c) {
            return c.stream().map(String::valueOf).toList();
        }
        return List.of(v.toString());
    }

    private static final tools.jackson.databind.json.JsonMapper MAPPER =
            tools.jackson.databind.json.JsonMapper.builder().build();

    /** JSON text of a value (for {@code ?::jsonb} parameters). */
    static String toJson(Object v) {
        return MAPPER.writeValueAsString(v);
    }

    /** The object in a {@code jsonb} column as a row holds it. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> fromJson(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : MAPPER.readValue(String.valueOf(v), Map.class);
    }

    /** A {@code jsonb} parameter of a value (insert / patch maps). */
    static Object jsonb(Object v) {
        try {
            org.postgresql.util.PGobject o = new org.postgresql.util.PGobject();
            o.setType("jsonb");
            o.setValue(toJson(v));
            return o;
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    static int parseInt(String v, int fallback) {
        try {
            return blank(v) ? fallback : Integer.parseInt(v);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** {@code "a", "b"} placeholders for an IN list. */
    static String marks(int n) {
        return String.join(", ", java.util.Collections.nCopies(Math.max(1, n), "?"));
    }
}
