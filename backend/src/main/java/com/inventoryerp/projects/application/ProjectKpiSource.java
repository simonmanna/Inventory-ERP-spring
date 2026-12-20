package com.inventoryerp.projects.application;

import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.performance.spi.KpiDescriptor;
import com.inventoryerp.performance.spi.KpiFilter;
import com.inventoryerp.performance.spi.KpiMethod;
import com.inventoryerp.performance.spi.KpiOwner;
import com.inventoryerp.performance.spi.KpiParts;
import com.inventoryerp.performance.spi.KpiQuery;
import com.inventoryerp.performance.spi.KpiShare;
import com.inventoryerp.performance.spi.KpiSource;
import com.inventoryerp.performance.spi.KpiUnit;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The project figures of the performance module (docs/spec/performance.md section 8). Something that is due today and
 * still open counts from tomorrow: until the day is over it is neither on time nor late.
 */
@Component
class ProjectKpiSource implements KpiSource {

    static final String MILESTONES = "projects.milestones_on_time";
    static final String TASKS = "projects.tasks_on_time";

    /** Projects that were started; templates, drafts and cancelled projects hold no results. */
    private static final String RUNNING = " AND NOT p.\"isTemplate\" AND p.status NOT IN ('draft', 'cancelled')"
            + " AND (:project::text IS NULL OR p.id = :project)";

    private final JdbcClient jdbc;

    ProjectKpiSource(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<KpiDescriptor> kpis() {
        return List.of(
                kpi(MILESTONES, "Milestones on time", "Milestones reached by their deadline as a share of the milestones due in"
                        + " the period. They count for the project manager.", Permissions.PROJECT__READ, "Projects",
                        "/projects"),
                kpi(TASKS, "Tasks on time", "Project tasks closed by their deadline as a share of the tasks due in the period."
                        + " Cancelled tasks and personal to-dos are left out.", Permissions.PROJECT_TASK__READ, "Tasks",
                        "/projects/my-tasks"));
    }

    private static KpiDescriptor kpi(String key, String name, String description, String permission, String report,
            String route) {
        return new KpiDescriptor(key, "projects", name, description, KpiMethod.RATIO, KpiUnit.PERCENT, false, true, true,
                Set.of(KpiFilter.PROJECT), Set.of(), "week", Set.of(permission), report, route);
    }

    @Override
    public Map<String, KpiParts> measure(KpiQuery q) {
        return switch (q.key()) {
            case MILESTONES -> KpiShare.perOwner(q.owners(), milestones(q), true);
            case TASKS -> tasks(q);
            default -> throw new IllegalArgumentException("Unknown project KPI " + q.key());
        };
    }

    private JdbcClient.StatementSpec sql(String sql, KpiQuery q) {
        return jdbc.sql(sql).param("org", TenantContext.organizationId()).param("from", q.from()).param("to", q.to())
                .param("project", q.filter(KpiFilter.PROJECT));
    }

    private List<KpiShare> milestones(KpiQuery q) {
        return sql("""
                SELECT p."managerId",
                       count(*) FILTER (WHERE m."isReached"
                                          AND company_day(COALESCE(m."reachedAt", m."updatedAt")) <= m.deadline), count(*)
                  FROM "ProjectMilestone" m JOIN "Project" p ON p.id = m."projectId"
                 WHERE m."organizationId" = :org AND m.deadline BETWEEN :from AND :to
                   AND (m."isReached" OR m.deadline < company_today())""" + RUNNING + " GROUP BY 1", q)
                .query((rs, n) -> new KpiShare(rs.getString(1), rs.getBigDecimal(2), rs.getBigDecimal(3))).list();
    }

    /** One due task: whether it was closed in time, and everybody it was given to. */
    private record Task(boolean onTime, List<String> assignees) {}

    /** A task that two people of a team share counts once for the team (ORG-6). */
    private Map<String, KpiParts> tasks(KpiQuery q) {
        List<Task> due = sql("""
                SELECT t."isClosed" AND company_day(COALESCE(t."closedAt", t."updatedAt")) <= t.deadline,
                       ARRAY(SELECT a."userId" FROM "ProjectTaskAssignee" a WHERE a."taskId" = t.id)
                  FROM "ProjectTask" t
                  JOIN "Project" p ON p.id = t."projectId"
                  LEFT JOIN "ProjectTaskStage" s ON s.id = t."stageId"
                 WHERE t."organizationId" = :org AND t."deletedAt" IS NULL AND t.deadline BETWEEN :from AND :to
                   AND s.kind IS DISTINCT FROM 'cancelled'
                   AND (t."isClosed" OR t.deadline < company_today())""" + RUNNING, q)
                .query((rs, n) -> new Task(rs.getBoolean(1), List.of((String[]) rs.getArray(2).getArray()))).list();
        Map<String, KpiParts> out = new LinkedHashMap<>();
        for (KpiOwner o : q.owners()) {
            Set<String> own = o.userIds();
            List<Task> tasks = o.wholeCompany() ? due
                    : due.stream().filter(t -> t.assignees().stream().anyMatch(own::contains)).toList();
            out.put(o.key(), KpiParts.of(BigDecimal.valueOf(tasks.stream().filter(Task::onTime).count()),
                    BigDecimal.valueOf(tasks.size())));
        }
        return out;
    }
}
