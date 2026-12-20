package com.inventoryerp.hr.application;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.sql.Date;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.modulith.NamedInterface;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Keeps the organisation team of a sales team in step with it (docs/spec/performance.md, ORG-4). Sales teams are edited
 * on the Sales Teams screen only; every save there calls {@link #saved} in its own transaction. Sales teams hold user
 * ids, organisation teams hold employees: a member without an employee record is left out until they have one.
 *
 * <p>The Sales Teams screen knows no dates. The people of a new sales team count since the beginning, somebody added
 * later from that day, and somebody taken off until the day before.
 */
@Service
@NamedInterface("sales-teams")
public class HrSalesTeamLink {

    private final JdbcClient jdbc;

    public HrSalesTeamLink(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Creates or updates the organisation team of a sales team that was just written. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void saved(String salesTeamId) {
        String org = TenantContext.organizationId();
        boolean known = jdbc.sql("""
                        UPDATE "HrTeam" h SET name = t.name, "departmentId" = d.id, "leaderId" = l.id,
                               "isActive" = t."isActive", "updatedAt" = CURRENT_TIMESTAMP, "updatedBy" = :me
                          FROM "CrmTeam" t
                          LEFT JOIN "HrDepartment" d ON d.id = t."departmentId" AND d."organizationId" = t."organizationId"
                          LEFT JOIN "HrEmployee" l ON l."userId" = t."leaderId"
                               AND l."organizationId" = t."organizationId" AND l."deletedAt" IS NULL
                         WHERE t.id = :team AND t."organizationId" = :org AND h."crmTeamId" = t.id""")
                .param("me", TenantContext.userId()).param("team", salesTeamId).param("org", org).update() > 0;
        if (!known) {
            jdbc.sql("""
                            INSERT INTO "HrTeam" (id, "organizationId", code, name, "departmentId", "leaderId", "crmTeamId",
                                                  "isActive", "createdBy")
                            SELECT gen_random_uuid()::text, t."organizationId", :code, t.name, d.id, l.id, t.id, t."isActive",
                                   :me
                              FROM "CrmTeam" t
                              LEFT JOIN "HrDepartment" d ON d.id = t."departmentId"
                                   AND d."organizationId" = t."organizationId"
                              LEFT JOIN "HrEmployee" l ON l."userId" = t."leaderId"
                                   AND l."organizationId" = t."organizationId" AND l."deletedAt" IS NULL
                             WHERE t.id = :team AND t."organizationId" = :org""")
                    .param("code", HrTeamService.nextCode(jdbc, "ST-")).param("me", TenantContext.userId())
                    .param("team", salesTeamId).param("org", org).update();
        }
        String teamId = jdbc.sql("SELECT id FROM \"HrTeam\" WHERE \"crmTeamId\" = ? AND \"organizationId\" = ?")
                .params(salesTeamId, org).query(String.class).single();
        Set<String> wanted = new HashSet<>(jdbc.sql("""
                        SELECT e.id FROM "CrmTeam" t JOIN "HrEmployee" e ON e."organizationId" = t."organizationId"
                               AND e."deletedAt" IS NULL
                               AND (e."userId" = t."leaderId" OR e."userId" = ANY (t."memberIds"))
                         WHERE t.id = ? AND t."organizationId" = ?""").params(salesTeamId, org).query(String.class).list());
        List<String> open = jdbc.sql("SELECT \"employeeId\" FROM \"HrTeamMember\" WHERE \"teamId\" = ?"
                + " AND \"organizationId\" = ? AND \"endDate\" IS NULL").params(teamId, org).query(String.class).list();
        LocalDate today = BusinessZone.today();
        for (String employeeId : open) {
            if (!wanted.remove(employeeId)) {
                leave(org, teamId, employeeId, today.minusDays(1));
            }
        }
        for (String employeeId : wanted) {
            join(org, teamId, employeeId, known ? today : null);
        }
    }

    /** Ends the open membership with this last day; somebody added and taken off again never was a member. */
    private void leave(String org, String teamId, String employeeId, LocalDate lastDay) {
        String row = " WHERE \"teamId\" = ? AND \"organizationId\" = ? AND \"employeeId\" = ? AND \"endDate\" IS NULL";
        int ended = jdbc.sql("UPDATE \"HrTeamMember\" SET \"endDate\" = ?" + row
                        + " AND (\"startDate\" IS NULL OR \"startDate\" <= ?)")
                .params(Date.valueOf(lastDay), teamId, org, employeeId, Date.valueOf(lastDay)).update();
        if (ended == 0) {
            jdbc.sql("DELETE FROM \"HrTeamMember\"" + row).params(teamId, org, employeeId).update();
        }
    }

    /** Adds a member; somebody taken off yesterday or today goes on where they stopped. */
    private void join(String org, String teamId, String employeeId, LocalDate firstDay) {
        int resumed = firstDay == null ? 0 : jdbc.sql("UPDATE \"HrTeamMember\" SET \"endDate\" = NULL WHERE id = (SELECT id"
                        + " FROM \"HrTeamMember\" WHERE \"teamId\" = ? AND \"organizationId\" = ? AND \"employeeId\" = ?"
                        + " AND \"endDate\" >= ? ORDER BY \"endDate\" DESC LIMIT 1)")
                .params(teamId, org, employeeId, Date.valueOf(firstDay.minusDays(1))).update();
        if (resumed == 0) {
            jdbc.sql("INSERT INTO \"HrTeamMember\" (id, \"organizationId\", \"teamId\", \"employeeId\", \"startDate\","
                            + " \"createdBy\") VALUES (gen_random_uuid()::text, ?, ?, ?, ?, ?)")
                    .params(org, teamId, employeeId, firstDay == null ? null : Date.valueOf(firstDay),
                            TenantContext.userId()).update();
        }
    }

    /** A sales team is about to be deleted: its organisation team stays for the past, inactive and no longer linked. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void deleted(String salesTeamId) {
        jdbc.sql("UPDATE \"HrTeam\" SET \"isActive\" = false, \"crmTeamId\" = NULL, \"updatedAt\" = CURRENT_TIMESTAMP,"
                        + " \"updatedBy\" = ? WHERE \"crmTeamId\" = ? AND \"organizationId\" = ?")
                .params(TenantContext.userId(), salesTeamId, TenantContext.organizationId()).update();
    }

    /** An employee got or lost this login: the sales teams of the login follow. */
    @Transactional(propagation = Propagation.MANDATORY)
    void loginChanged(String userId) {
        jdbc.sql("SELECT id FROM \"CrmTeam\" WHERE \"organizationId\" = ? AND (\"leaderId\" = ? OR ? = ANY (\"memberIds\"))"
                        + " ORDER BY id").params(TenantContext.organizationId(), userId, userId).query(String.class).list()
                .forEach(this::saved);
    }
}
