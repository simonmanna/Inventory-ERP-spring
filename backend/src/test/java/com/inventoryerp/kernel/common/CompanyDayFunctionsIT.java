package com.inventoryerp.kernel.common;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ADR-S105: the SQL functions of V864 and {@link BusinessZone} cut the same days. A report that filters in SQL and
 * labels in Java, or the other way round, would otherwise lose or repeat the records around midnight.
 */
class CompanyDayFunctionsIT extends ApiTestSupport {

    /** Stored zones a company may have: named ones, fixed offsets from before they were validated, and broken ones. */
    private static final List<String> STORED = List.of("Africa/Juba", "Africa/Kampala", "UTC", "America/New_York",
            "Asia/Kolkata", "Asia/Kathmandu", "Pacific/Kiritimati", "Etc/GMT+12", "+03:00", "-04:30", "Z", "",
            "Not/AZone");

    /** Moments around every midnight that matters: month and year ends, leap day, clock changes, Juba's new offset. */
    private static List<Instant> moments() {
        List<Instant> out = new ArrayList<>();
        for (String day : List.of("2026-06-30", "2026-07-01", "2025-12-31", "2026-01-01", "2028-02-29", "2026-03-08",
                "2026-11-01", "2021-01-31", "2021-02-01", "2026-12-19")) {
            Instant midnight = Instant.parse(day + "T00:00:00Z");
            for (int h = 0; h < 24; h++) {
                Instant hour = midnight.plus(h, ChronoUnit.HOURS);
                out.addAll(List.of(hour, hour.plusMillis(1), hour.plus(15, ChronoUnit.MINUTES),
                        hour.plus(30, ChronoUnit.MINUTES), hour.plusSeconds(3599).plusMillis(999)));
            }
        }
        return out;
    }

    private static Timestamp utc(Instant at) {
        return Timestamp.valueOf(at.atOffset(ZoneOffset.UTC).toLocalDateTime());
    }

    private <T> T inZone(String stored, java.util.function.Supplier<T> work) {
        return new TransactionTemplate(txm).execute(s -> {
            jdbc.sql("SELECT set_config('app.time_zone', postgres_zone(?), true)").param(stored).query(String.class)
                    .single();
            return work.get();
        });
    }

    @Test
    @DisplayName("[ADR-S105] company_day, company_day_start and company_between agree with BusinessZone in every zone")
    void sqlAndJavaCutTheSameDays() {
        List<Instant> moments = moments();
        String at = String.join(", ", java.util.Collections.nCopies(moments.size(), "(?::timestamp)"));
        List<Object> params = new ArrayList<>(moments.stream().map(CompanyDayFunctionsIT::utc).toList());
        for (String stored : STORED) {
            ZoneId zone = BusinessZone.parse(stored);
            List<Map<String, Object>> rows = inZone(stored, () -> jdbc.sql("SELECT v.at, company_day(v.at) AS day,"
                    + " company_day(v.at, company_zone()) AS \"dayOfZone\","
                    + " company_day_start(company_day(v.at)) AS start,"
                    + " company_between(v.at, company_day(v.at), company_day(v.at) + 1) AS inside,"
                    + " company_between(v.at, company_day(v.at) + 1, company_day(v.at) + 2) AS after,"
                    + " company_between(v.at, company_day(v.at) - 1, company_day(v.at)) AS before"
                    + " FROM (VALUES " + at + ") v(at)").params(params).query().listOfRows());
            assertThat(rows).hasSameSizeAs(moments);
            for (Map<String, Object> r : rows) {
                Instant moment = ((Timestamp) r.get("at")).toLocalDateTime().toInstant(ZoneOffset.UTC);
                String what = stored + " at " + moment;
                LocalDate day = ((java.sql.Date) r.get("day")).toLocalDate();
                assertThat(day).as(what).isEqualTo(BusinessZone.day(moment, zone));
                assertThat(((java.sql.Date) r.get("dayOfZone")).toLocalDate()).as(what + ", zone given").isEqualTo(day);
                assertThat(((Timestamp) r.get("start")).toLocalDateTime().toInstant(ZoneOffset.UTC))
                        .as(what + ", first instant of the day").isEqualTo(day.atStartOfDay(zone).toInstant());
                assertThat(r).as(what).containsEntry("inside", true).containsEntry("after", false)
                        .containsEntry("before", false);
            }
        }
    }

    @Test
    @DisplayName("[ADR-S105] a connection carries the zone of the company it works for, and the server's without one")
    void connectionCarriesTheCompanyZone() {
        String org = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Organization\" (id, code, name, timezone, \"updatedAt\") VALUES (?, ?, 'Zone Org', ?, now())")
                .params(org, "ZONE-" + org.substring(0, 8), "Africa/Juba").update();
        TenantContext.run(TenantStore.organization(org), () -> {
            assertThat(BusinessZone.get()).isEqualTo(ZoneId.of("Africa/Juba"));
            assertThat(jdbc.sql("SELECT company_zone()").query(String.class).single()).isEqualTo("Africa/Juba");
            assertThat(jdbc.sql("SELECT company_today()").query(LocalDate.class).single())
                    .isEqualTo(LocalDate.now(ZoneId.of("Africa/Juba")));
            assertThat(BusinessZone.start(LocalDate.of(2026, 7, 1))).isEqualTo("2026-06-30T22:00:00Z");
            assertThat(BusinessZone.end(LocalDate.of(2026, 7, 1))).isEqualTo("2026-07-01T22:00:00Z");
            assertThat(BusinessZone.start(LocalDate.of(2021, 1, 31))).as("Juba was UTC+3 until 1 February 2021")
                    .isEqualTo("2021-01-30T21:00:00Z");
        });
        assertThat(jdbc.sql("SELECT company_zone()").query(String.class).single())
                .isEqualTo(BusinessZone.server().getId());
        assertThat(BusinessZone.get()).isEqualTo(BusinessZone.server());
    }

    @Test
    @DisplayName("[ADR-S105] company_between holds the whole days of a range of any length, in every zone")
    void rangesHoldWholeDays() {
        List<Instant> moments = moments();
        String at = String.join(", ", java.util.Collections.nCopies(moments.size(), "(?::timestamp)"));
        for (String stored : java.util.stream.Stream.concat(STORED.stream(), java.util.stream.Stream.of("+18:00", "-18:00"))
                .toList()) {
            ZoneId zone = BusinessZone.parse(stored);
            for (int[] range : new int[][] {{-40, 40}, {-2, 2}, {-1, 1}, {0, 2}, {0, 30}, {-30, 0}, {-3, -1}, {1, 3}, {2, 9},
                    {1, 1}, {1, -1}}) {
                List<Object> params = new ArrayList<>(List.of(range[0], range[1]));
                params.addAll(moments.stream().map(CompanyDayFunctionsIT::utc).toList());
                // the dates of the range are numbers of days from each moment's own UTC date
                List<Boolean> inside = inZone(stored, () -> jdbc.sql("SELECT company_between(v.at, v.day + ?, v.day + ?)"
                        + " FROM (SELECT at, company_day(at, 'UTC') AS day FROM (VALUES " + at + ") x(at)) v").params(params)
                        .query(Boolean.class).list());
                for (int i = 0; i < moments.size(); i++) {
                    LocalDate utcDay = LocalDate.ofInstant(moments.get(i), ZoneId.of("Z"));
                    LocalDate day = BusinessZone.day(moments.get(i), zone);
                    assertThat(inside.get(i)).as(stored + " at " + moments.get(i) + ", days " + range[0] + " to " + range[1])
                            .isEqualTo(!day.isBefore(utcDay.plusDays(range[0])) && day.isBefore(utcDay.plusDays(range[1])));
                }
            }
        }
    }

    @Test
    @DisplayName("[ADR-S105] Postgres knows roughly how many rows company_between keeps, so it plans a report for them")
    void rangeCanBeEstimated() {
        Map<String, Integer> kept = Map.of("'2025-01-01', '2026-01-01'", 8760, "'2025-07-01', '2026-01-01'", 4416,
                "'2025-06-01', '2025-07-01'", 720);
        new TransactionTemplate(txm).executeWithoutResult(s -> {
            jdbc.sql("CREATE TEMP TABLE zone_estimate ON COMMIT DROP AS SELECT '2025-01-01'::timestamp + n * interval '1 hour'"
                    + " AS at FROM generate_series(0, 8759) n").update();
            jdbc.sql("ANALYZE zone_estimate").update();
            kept.forEach((range, rows) -> {
                String plan = jdbc.sql("EXPLAIN SELECT at FROM zone_estimate WHERE company_between(at, " + range + ")")
                        .query(String.class).list().getFirst();
                int guess = Integer.parseInt(plan.replaceAll("(?s).*rows=(\\d+).*", "$1"));
                assertThat(guess).as(range + ": " + plan).isBetween(rows / 4, rows * 2);
            });
        });
    }

    @Test
    @DisplayName("[ADR-S105] company_between uses an index on the date column")
    void rangeUsesTheIndex() {
        // A table of its own: which index the planner picks on a real table depends on the rows other tests left there.
        String plan = new TransactionTemplate(txm).execute(s -> {
            jdbc.sql("CREATE TEMP TABLE zone_range (at timestamp(3)) ON COMMIT DROP").update();
            jdbc.sql("CREATE INDEX ON zone_range (at)").update();
            jdbc.sql("SET LOCAL enable_seqscan = off").update();
            return String.join("\n", jdbc.sql("EXPLAIN SELECT at FROM zone_range WHERE company_between(at,"
                    + " '2026-07-01', '2026-08-01')").query(String.class).list());
        });
        assertThat(plan).as(plan).containsPattern("Index Cond: \\(\\(at >= .*AND \\(at < ");
    }
}
