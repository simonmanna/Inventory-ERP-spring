package com.inventoryerp.hr.application;

import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.performance.spi.KpiPeople;
import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Who counts for a department or a team in a period (docs/spec/performance.md, ORG-5): everybody employed on at least
 * one day of it, for the department and the teams they were in last during that period. Somebody who left still counts
 * for their last team.
 */
@Component
class HrPeople implements KpiPeople {

    /** Somebody employed in the period, with the department and the teams their results count for. */
    record Person(String id, String userId, String departmentId, List<String> teamIds) {}

    private final JdbcClient jdbc;

    HrPeople(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** For the performance module, which measures departments and teams but holds no employee records. */
    @Override
    public List<Member> members(LocalDate from, LocalDate to) {
        return of(from, to).values().stream()
                .map(p -> new Member(p.id(), p.userId(), p.departmentId(), p.teamIds())).toList();
    }

    /**
     * The people of a period by employee id. The department at the end of the period is read from the transfers after it;
     * a department changed without a transfer has no date, so the current one counts.
     */
    Map<String, Person> of(LocalDate from, LocalDate to) {
        Map<String, List<String>> teams = teams(from, to);
        Map<String, Person> out = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT e.id, e."userId", CASE WHEN later.id IS NULL THEN e."departmentId"
                               ELSE later."fromDepartmentId" END AS "departmentId"
                          FROM "HrEmployee" e
                          LEFT JOIN LATERAL (
                               SELECT t.id, t."fromDepartmentId" FROM "HrEmployeeTransfer" t
                                WHERE t."organizationId" = e."organizationId" AND t."employeeId" = e.id
                                  AND t."fromDepartmentId" IS DISTINCT FROM t."toDepartmentId"
                                  AND company_day(t."effectiveDate") > :to
                                ORDER BY t."effectiveDate", t."createdAt", t.id LIMIT 1) later ON true
                         WHERE e."organizationId" = :org AND e."deletedAt" IS NULL
                           AND (e."hireDate" IS NULL OR company_day(e."hireDate") <= :to)
                           AND (e."terminationDate" IS NULL OR company_day(e."terminationDate") >= :from)
                         ORDER BY e."employeeCode", e.id""")
                .param("org", TenantContext.organizationId())
                .param("from", Date.valueOf(from))
                .param("to", Date.valueOf(to))
                .query((rs, n) -> new Person(rs.getString(1), rs.getString(2), rs.getString(3),
                        teams.getOrDefault(rs.getString(1), List.of())))
                .list()
                .forEach(p -> out.put(p.id(), p));
        return out;
    }

    /** The teams each employee was in last during the period: those of their last day in any team. */
    private Map<String, List<String>> teams(LocalDate from, LocalDate to) {
        Map<String, List<String>> out = new HashMap<>();
        Map<String, LocalDate> last = new HashMap<>();
        jdbc.sql("""
                        SELECT "employeeId", "teamId", LEAST(COALESCE("endDate", :to), :to) AS last
                          FROM "HrTeamMember"
                         WHERE "organizationId" = :org AND COALESCE("startDate", :from) <= :to
                           AND COALESCE("endDate", :to) >= :from
                         ORDER BY last DESC, "teamId\"""")
                .param("org", TenantContext.organizationId())
                .param("from", Date.valueOf(from))
                .param("to", Date.valueOf(to))
                .query(rs -> {
                    String employeeId = rs.getString(1);
                    LocalDate day = rs.getDate(3).toLocalDate();
                    if (last.computeIfAbsent(employeeId, k -> day).equals(day)) {
                        List<String> teams = out.computeIfAbsent(employeeId, k -> new ArrayList<>());
                        if (!teams.contains(rs.getString(2))) {
                            teams.add(rs.getString(2));
                        }
                    }
                });
        return out;
    }
}
