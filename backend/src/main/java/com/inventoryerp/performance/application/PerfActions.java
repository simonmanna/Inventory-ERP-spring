package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.performance.application.PerfAccess.Condition;
import com.inventoryerp.performance.application.PerfAccess.Viewer;
import com.inventoryerp.performance.application.PerfActionService.Filter;
import com.inventoryerp.performance.spi.PerformanceFacts;
import com.inventoryerp.shared.web.PageResult;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Reads corrective actions (EVA-5) for the screens. Somebody sees their own and those of scorecards they may open. What is
 * agreed while an evaluation is written belongs to it, so people who see that evaluation only once it is approved see its
 * actions then too (SEC-2). Their own action is shown without the scorecard when they may not open that (SEC-3).
 */
@Component
class PerfActions {

    private static final String ROWS = "SELECT a.*, g.name AS \"goalName\", " + PerfAccess.name("w") + " AS \"actionOwner\", "
            + PerfScorecards.user("f") + " AS \"finishedBy\", " + PerfScorecards.user("c") + " AS \"createdByName\", s.level,"
            + " s.\"ownerId\" AS \"cardOwnerId\", s.\"ownerName\", s.\"periodType\", s.\"startDate\", s.\"endDate\", s.status AS"
            + " \"cardStatus\" FROM \"PerfAction\" a JOIN \"PerfGoal\" g ON g.id = a.\"goalId\" JOIN \"HrEmployee\" w ON w.id ="
            + " a.\"ownerId\" LEFT JOIN \"User\" f ON f.id = a.\"finishedById\" LEFT JOIN \"User\" c ON c.id = a.\"createdBy\""
            + " JOIN (" + PerfScorecards.NAMES + " WHERE s.\"organizationId\" = ?) s ON s.id = a.\"scorecardId\" WHERE"
            + " a.\"organizationId\" = ?";

    private final PerfDb db;
    private final PerfAccess access;

    PerfActions(PerfDb db, PerfAccess access) {
        this.db = db;
        this.access = access;
    }

    /** {@link #ROWS} with what one reader may see, and more conditions. */
    private final class Query {
        private final StringBuilder sql = new StringBuilder(ROWS);
        private final List<Object> params = new ArrayList<>(List.of(org(), org()));

        Query(Viewer viewer, boolean withOwn) {
            Condition above = access.above(viewer);
            Condition own = access.own(viewer);
            sql.append(" AND (").append(above.sql()).append(" OR s.status NOT IN ('review', 'evaluated') AND ").append(
                    own.sql());
            params.addAll(above.params());
            params.addAll(own.params());
            if (withOwn) {
                sql.append(" OR a.\"ownerId\" = ?");
                params.add(viewer.employeeId());
            }
            sql.append(")");
        }

        Query and(String condition, Object... values) {
            sql.append(" AND ").append(condition);
            params.addAll(java.util.Arrays.asList(values));
            return this;
        }

        long count() {
            return db.count("SELECT count(*) FROM (" + sql + ") x", params.toArray());
        }

        /** The ones due first on top, finished ones at the end. */
        List<Map<String, Object>> rows(int limit, long offset) {
            List<Object> all = new ArrayList<>(params);
            all.add(limit);
            all.add(offset);
            return db.rows(sql + " ORDER BY a.status <> 'open', a.\"dueDate\", a.title, a.id LIMIT ? OFFSET ?", all.toArray());
        }
    }

    PageResult<Map<String, Object>> list(Filter f, Viewer viewer, int page, int pageSize) {
        Query q = new Query(viewer, true);
        if ("overdue".equals(f.status())) {
            q.and("a.status = 'open' AND a.\"dueDate\" < ?", BusinessZone.today());
        } else if (f.status() != null) {
            q.and("a.status = ?", f.status());
        }
        if (f.mine()) {
            q.and("a.\"ownerId\" = ?", viewer.employeeId());
        }
        if (f.ownerId() != null) {
            q.and("a.\"ownerId\" = ?", f.ownerId());
        }
        if (f.search() != null && !f.search().isBlank()) {
            q.and("concat_ws(' ', a.title, w.\"firstName\", w.\"lastName\") ILIKE ?", "%" + f.search().trim().replace("\\",
                    "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        }
        return PageResult.of(json(q.rows(pageSize, (long) (page - 1) * pageSize), viewer), page, pageSize, q.count());
    }

    /** For the report centre: due between the days of the filter; {@code employeeId} has to do it or is the one concerned. */
    List<Map<String, Object>> report(PerformanceFacts.Filter f, PerfSelection cards, Viewer viewer, int limit) {
        Query q = new Query(viewer, true);
        Condition chosen = cards.condition();
        q.and(chosen.sql(), chosen.params().toArray());
        q.and("a.\"dueDate\" BETWEEN ? AND ?", f.from(), f.to());
        if ("overdue".equals(f.state())) {
            q.and("a.status = 'open' AND a.\"dueDate\" < ?", BusinessZone.today());
        } else if (f.state() != null && !f.state().isBlank()) {
            q.and("a.status = ?", f.state());
        }
        if (f.employeeId() != null && !f.employeeId().isBlank()) {
            q.and("(a.\"ownerId\" = ? OR s.\"employeeId\" = ?)", f.employeeId(), f.employeeId());
        }
        if (f.kpiId() != null && !f.kpiId().isBlank()) {
            q.and("g.\"kpiId\" = ?", f.kpiId());
        }
        return json(q.rows(limit, 0), viewer);
    }

    /** Null when it does not exist for this reader. */
    Map<String, Object> one(String id, Viewer viewer) {
        return json(new Query(viewer, true).and("a.id = ?", id).rows(1, 0), viewer).stream().findFirst().orElse(null);
    }

    List<Map<String, Object>> ofScorecard(Map<String, Object> card, Viewer viewer) {
        return json(new Query(viewer, true).and("s.id = ?", card.get("id")).rows(200, 0), viewer);
    }

    /** What is still open from the same owner's earlier scorecards: it is shown on the next one. */
    List<Map<String, Object>> earlier(Map<String, Object> card, Viewer viewer) {
        return json(new Query(viewer, true).and("a.status = 'open' AND s.level = ? AND s.\"ownerId\" = ? AND s.\"startDate\" <"
                + " ?", card.get("level"), card.get("ownerId"), card.get("startDate")).rows(100, 0), viewer);
    }

    /** What somebody has to do. */
    List<Map<String, Object>> mine(Viewer viewer) {
        return viewer.employeeId() == null ? List.of() : json(new Query(viewer, true).and(
                "a.status = 'open' AND a.\"ownerId\" = ?", viewer.employeeId()).rows(100, 0), viewer);
    }

    /** Open actions of the scorecards somebody may open that should have been finished. */
    long overdue(Viewer viewer) {
        return new Query(viewer, false).and("a.status = 'open' AND a.\"dueDate\" < ?", BusinessZone.today()).count();
    }

    private List<Map<String, Object>> json(List<Map<String, Object>> rows, Viewer viewer) {
        Set<String> open = access.opens(rows.stream().map(r -> r.get("scorecardId")).distinct().toList(), viewer);
        LocalDate today = BusinessZone.today();
        return rows.stream().map(r -> json(r, viewer, open.contains((String) r.get("scorecardId")), today)).toList();
    }

    private static Map<String, Object> json(Map<String, Object> r, Viewer viewer, boolean opens, LocalDate today) {
        boolean isOpen = "open".equals(r.get("status"));
        boolean manages = opens && viewer.manages((String) r.get("level"), (String) r.get("cardOwnerId"));
        boolean does = viewer.employeeId() != null && viewer.employeeId().equals(r.get("ownerId"))
                && viewer.has(Permissions.PERFORMANCE__SELF);
        Map<String, Object> out = Obj.of("id", r.get("id"), "title", r.get("title"), "owner", PerfScorecards.person(r.get(
                "ownerId"), r.get("actionOwner")), "dueDate", r.get("dueDate"), "status", r.get("status"), "overdue", isOpen
                        && ((LocalDate) r.get("dueDate")).isBefore(today), "note", r.get("note"), "finishedAt", r.get(
                                "finishedAt"), "finishedBy", r.get("finishedBy"), "createdAt", r.get("createdAt"), "createdBy",
                r.get("createdByName"), "canEdit", manages, "canFinish", isOpen && (manages || does));
        out.put("goal", opens ? Obj.of("id", r.get("goalId"), "name", r.get("goalName")) : null);
        out.put("scorecard", opens ? Obj.of("id", r.get("scorecardId"), "level", r.get("level"), "owner", r.get("ownerName"),
                "periodType", r.get("periodType"), "startDate", r.get("startDate"), "endDate", r.get("endDate"), "status",
                r.get("cardStatus")) : null);
        return out;
    }
}
