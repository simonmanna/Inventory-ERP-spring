package com.inventoryerp.kernel.common;

import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import jakarta.annotation.PreDestroy;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The one time zone that cuts business days (ADR-S105): the zone of the company the current work runs for
 * ({@code Organization.timezone}). Reports, due dates, receipts, jobs and "today" all use it, like the ledger
 * (ADR-S070). Work without a company (startup, install-wide jobs) uses the server default {@code APP_TIMEZONE}, which is
 * also the zone a new company starts with.
 *
 * <p>The JVM and the database keep UTC wall time (see {@code Application#main}); the zone only decides which calendar
 * day an instant belongs to and how it is shown. SQL cuts days with the same zone through {@code company_day},
 * {@code company_today} and {@code company_between} (V864), never with {@code ::date} or {@code CURRENT_DATE}.
 */
@Component
public class BusinessZone {

    private static final List<BusinessZone> LIVE = new CopyOnWriteArrayList<>();
    private static volatile ZoneId server = ZoneId.of("UTC");

    private final ObjectProvider<JdbcClient> jdbc;

    @Autowired
    public BusinessZone(@Value("${app.timezone:UTC}") String timezone, ObjectProvider<JdbcClient> jdbc) {
        server(timezone);
        this.jdbc = jdbc;
        LIVE.add(this);
    }

    /** The server default only, without a database: for unit tests. */
    public BusinessZone(String timezone) {
        server(timezone);
        this.jdbc = null;
    }

    private static void server(String timezone) {
        server = ZoneId.of(timezone == null || timezone.isBlank() ? "UTC" : timezone.trim());
    }

    @PreDestroy
    void close() {
        LIVE.remove(this);
    }

    /** The zone of the current company, or the server default when the work runs for no company. */
    public static ZoneId get() {
        TenantStore store = TenantContext.current().orElse(null);
        if (store == null || store.organizationId() == null || store.organizationId().isEmpty() || LIVE.isEmpty()) {
            return server;
        }
        return store.zone(LIVE.getLast()::lookUp);
    }

    /** {@code APP_TIMEZONE}: the zone of work without a company, and of a new company. */
    public static ZoneId server() {
        return server;
    }

    /** Today's date for the current company. */
    public static LocalDate today() {
        return LocalDate.now(get());
    }

    /**
     * The company's calendar day of a stored timestamp, as {@code company_day} in SQL: exactly midnight UTC is a date
     * that was typed without a time and keeps its date in every zone.
     */
    public static LocalDate day(Instant at) {
        return day(at, get());
    }

    /** {@link #day(Instant)} in a given zone, as {@code company_day(at, tz)} in SQL. */
    public static LocalDate day(Instant at, ZoneId zone) {
        return at.atZone(dateOnly(at) ? ZoneOffset.UTC : zone).toLocalDate();
    }

    /** Whether a stored timestamp is a date without a time: exactly midnight UTC. */
    public static boolean dateOnly(Instant at) {
        return at.getEpochSecond() % 86_400 == 0 && at.getNano() == 0;
    }

    /** First instant of a calendar day of the current company. */
    public static Instant start(LocalDate day) {
        return day.atStartOfDay(get()).toInstant();
    }

    /** First instant after a calendar day of the current company: the end of a range, exclusive. */
    public static Instant end(LocalDate day) {
        return start(day.plusDays(1));
    }

    /** The lower bound a filter asks for: a bare date starts with the company's day, a full timestamp is taken as is. */
    public static Instant from(Instant at) {
        return dateOnly(at) ? start(day(at)) : at;
    }

    /**
     * The upper bound a filter asks for, inclusive: a bare date, or the end of a typed day ({@link #typedEnd}), ends with
     * the company's day; any other timestamp is taken as is.
     */
    public static Instant until(Instant at) {
        return dateOnly(at) || typedEnd(at) ? end(at.atOffset(ZoneOffset.UTC).toLocalDate()).minusMillis(1) : at;
    }

    /**
     * The calendar day a date text means: a bare date as it is, a full timestamp as the company's day of that moment.
     * The end of a typed day ({@link #typedEnd}) and wall time without an offset keep the date they are written with.
     */
    public static LocalDate date(String iso) {
        if (iso.length() <= 10) {
            return LocalDate.parse(iso);
        }
        try {
            Instant at = OffsetDateTime.parse(iso).toInstant();
            return typedEnd(at) ? at.atOffset(ZoneOffset.UTC).toLocalDate() : day(at);
        } catch (DateTimeParseException e) {
            return LocalDate.parse(iso.substring(0, 10));
        }
    }

    /**
     * The last second of a UTC day: how screens write the end of a typed day ({@code 2026-12-31T23:59:59.999Z}) and how
     * fiscal periods store theirs (ADR-S070). It means that date in every zone, not the next morning east of UTC.
     */
    private static boolean typedEnd(Instant at) {
        return Math.floorMod(at.getEpochSecond(), 86_400L) == 86_399;
    }

    /** Calendar days from one stored timestamp to another: 0 on the same day of the company, negative before it. */
    public static long daysBetween(Instant from, Instant to) {
        return ChronoUnit.DAYS.between(day(from), day(to));
    }

    private ZoneId lookUp(String organizationId) {
        return parse(jdbc.getObject().sql("SELECT timezone FROM \"Organization\" WHERE id = ?").param(organizationId)
                .query(String.class).optional().orElse(null));
    }

    /** The zone a company has stored; UTC when it is empty or no longer a valid name. */
    public static ZoneId parse(String timezone) {
        if (timezone == null || timezone.isEmpty()) {
            return ZoneOffset.UTC;
        }
        try {
            return region(ZoneId.of(timezone));
        } catch (DateTimeException e) {
            return ZoneOffset.UTC;
        }
    }

    /**
     * Wave C (C4): a whole-hour fixed offset stored before time zones were validated (e.g. {@code +03:00}) as the
     * equivalent {@code Etc/GMT} region (sign inverted by IANA convention: +03:00 is Etc/GMT-3), so SQL that inlines the
     * zone id gets a name Postgres reads correctly. Any other zone is returned as is.
     */
    public static ZoneId region(ZoneId zone) {
        if (zone.normalized() instanceof ZoneOffset offset) {
            int seconds = offset.getTotalSeconds();
            if (seconds == 0) {
                return ZoneOffset.UTC;
            }
            if (seconds % 3600 == 0 && seconds >= -12 * 3600 && seconds <= 14 * 3600) {
                int hours = seconds / 3600;
                return ZoneId.of("Etc/GMT" + (hours > 0 ? "-" : "+") + Math.abs(hours));
            }
        }
        return zone;
    }
}
