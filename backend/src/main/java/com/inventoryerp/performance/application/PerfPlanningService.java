package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.dec;
import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.performance.application.PerfAccess.Viewer;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Planning beyond one scorecard (spec section 9): the same goals for the next period (LIF-7), targets handed down to the
 * level below (LIF-10), and targets the company already has (LIF-11).
 */
@Service
public class PerfPlanningService {

    /** The share of one owner below; without a weight the goal weighs what it weighs above. */
    public record Share(String level, String ownerId, BigDecimal target, BigDecimal weight) {}

    private static final Set<String> PLANNED = Set.of("draft", "submitted", "active");

    private final PerfDb db;
    private final PerfSetup setup;
    private final PerfAccess access;
    private final PerfScorecards scorecards;
    private final PerfScorecardService drafts;
    private final PerfGoals goals;
    private final PerfTargets targets;
    private final PerfKpiService kpis;
    private final PerfLifecycle life;
    private final TransactionTemplate tx;

    PerfPlanningService(PerfDb db, PerfSetup setup, PerfAccess access, PerfScorecards scorecards,
            PerfScorecardService drafts, PerfGoals goals, PerfTargets targets, PerfKpiService kpis, PerfLifecycle life,
            PlatformTransactionManager txm) {
        this.db = db;
        this.setup = setup;
        this.access = access;
        this.scorecards = scorecards;
        this.drafts = drafts;
        this.goals = goals;
        this.targets = targets;
        this.kpis = kpis;
        this.life = life;
        this.tx = new TransactionTemplate(txm);
    }

    // ---- next period (LIF-7) ---------------------------------------------------------------------------------------

    private record Next(String id, boolean created, List<Map<String, Object>> skipped) {}

    /**
     * A draft for the following period with the same goals and no targets. The scorecard that exists already is returned
     * instead when there is one, so pressing twice does no harm. {@code skipped} names the goals that could not be copied.
     */
    public Map<String, Object> nextPeriod(String id) {
        life.settle(id);
        Next next;
        try {
            next = tx.execute(s -> copy(id));
        } catch (DuplicateKeyException e) {
            next = tx.execute(s -> copy(id)); // somebody else made it in the same moment
        }
        life.compare(next.id());
        return Obj.of("id", next.id(), "created", next.created(), "skipped", next.skipped());
    }

    private Next copy(String id) {
        Viewer viewer = access.viewer();
        Map<String, Object> card = scorecards.require(id, viewer);
        PerfLifecycle.assertManages(viewer, card);
        if (card.get("approvedAt") == null || "cancelled".equals(card.get("status"))) {
            throw ApiException.badRequest("Only a scorecard whose targets were approved can be copied to the next period");
        }
        String level = (String) card.get("level");
        String owner = (String) card.get("ownerId");
        PerfPeriod period = drafts.period((String) card.get("periodType"), ((LocalDate) card.get("endDate")).plusDays(1));
        Map<String, Object> existing = at(level, owner, period);
        if (existing != null) {
            return new Next((String) existing.get("id"), false, List.of());
        }
        LocalDate left = (LocalDate) card.get("leftOn");
        if (left != null && left.isBefore(period.start())) {
            throw ApiException.badRequest("This person has left before the next period");
        }
        String draft = drafts.insertDraft(level, owner, period, (String) card.get("expectations"), List.of(PerfDb.user()));
        return new Next(draft, true, goals.copy(id, scorecards.find(draft), viewer));
    }

    private Map<String, Object> at(String level, String ownerId, PerfPeriod period) {
        return db.row("SELECT id, status FROM \"PerfScorecard\" WHERE \"organizationId\" = ? AND level = ? AND \"ownerId\" = ?"
                + " AND \"periodType\" = ? AND \"startDate\" = ? AND status <> 'cancelled' FOR UPDATE", org(), level, ownerId,
                period.type().value(), period.start());
    }

    // ---- handing down (LIF-10) -------------------------------------------------------------------------------------

    /** Everybody this goal can be split over, with what they already have of it. */
    public Map<String, Object> below(String goalId) {
        return tx.execute(s -> {
            Map<String, Object> goal = goal(goalId);
            Map<String, Object> card = scorecards.require((String) goal.get("scorecardId"), access.viewer());
            assertCanHandDown(goal, card, access.viewer());
            return Obj.of("goal", Obj.of("id", goalId, "name", goal.get("name"), "unit", goal.get("unit"), "unitLabel",
                    goal.get("unitLabel"), "method", goal.get("method"), "target", JsNumbers.js(dec(goal.get("target"))),
                    "weight", JsNumbers.js(dec(goal.get("weight"))), "rollUp", goal.get("rollUp")), "owners", owners(card,
                            goal).stream().map(PerfDb::json).toList());
        });
    }

    /**
     * Puts the goal with its share on the draft of each owner, and makes the draft where there is none. Who hands down does
     * not become one of the people who prepared that draft: its manager still completes and submits it.
     */
    public Map<String, Object> handDown(String goalId, List<Share> shares) {
        List<String> changed = new ArrayList<>();
        String id = tx.execute(s -> {
            Viewer viewer = access.viewer();
            Map<String, Object> goal = goal(goalId);
            Map<String, Object> card = life.lock((String) goal.get("scorecardId"), viewer);
            assertCanHandDown(goal, card, viewer);
            List<Map<String, Object>> owners = owners(card, goal);
            // always in the same order, so that two people never wait for each other
            shares.stream().sorted(Comparator.comparing(Share::level).thenComparing(Share::ownerId)).forEach(share -> {
                Map<String, Object> owner = owners.stream().filter(o -> share.level().equals(o.get("level"))
                        && share.ownerId().equals(o.get("id"))).findFirst().orElseThrow(() -> ApiException.badRequest(
                                "This goal can be handed down only to the people below " + card.get("ownerName")));
                changed.add(handDown(goal, card, share, (String) owner.get("name"), viewer));
            });
            return (String) card.get("id");
        });
        changed.forEach(life::compare);
        return scorecards.detail(id);
    }

    private String handDown(Map<String, Object> goal, Map<String, Object> card, Share share, String name, Viewer viewer) {
        PerfPeriod period = PerfFigures.period(card);
        Map<String, Object> there = at(share.level(), share.ownerId(), period);
        if (there != null && !"draft".equals(there.get("status"))) {
            throw ApiException.badRequest("The targets of " + name + " were already submitted. Ask for a target change there"
                    + " instead");
        }
        String id = there != null ? (String) there.get("id")
                : drafts.insertDraft(share.level(), share.ownerId(), period, null, List.of());
        Map<String, Object> draft = scorecards.find(id);
        goals.handDown(draft, goal, share.target(), share.weight(), viewer);
        life.save(draft, Map.of());
        life.audit(id, "update", null, Obj.of("handedDownFrom", card.get("ownerName"), "goal", goal.get("name"), "target",
                share.target().toPlainString()));
        return id;
    }

    private Map<String, Object> goal(String goalId) {
        Map<String, Object> goal = db.row("SELECT * FROM \"PerfGoal\" WHERE id = ? AND \"organizationId\" = ? AND state ="
                + " 'active'", goalId, org());
        if (goal == null) {
            throw ApiException.notFound("Goal not found");
        }
        return goal;
    }

    private void assertCanHandDown(Map<String, Object> goal, Map<String, Object> card, Viewer viewer) {
        PerfLifecycle.assertManages(viewer, card);
        if (!PLANNED.contains(card.get("status"))) {
            throw ApiException.badRequest("Targets can be handed down until the period has ended");
        }
        if (!goals.canHandDown(goal, card)) {
            throw ApiException.badRequest("employee".equals(card.get("level"))
                    ? "Nothing can be handed down from the scorecard of an employee"
                    : goal.get("name") + " cannot be measured for single people, so it cannot be handed down");
        }
    }

    /**
     * The level below: departments and teams for the company, teams and people of a department without its manager, members
     * of a team without its leader. {@code target} and {@code weight} are what the owner already has of this goal.
     */
    private List<Map<String, Object>> owners(Map<String, Object> card, Map<String, Object> goal) {
        String ownerId = (String) card.get("ownerId");
        LocalDate from = (LocalDate) card.get("startDate");
        LocalDate to = (LocalDate) card.get("endDate");
        String people = "SELECT 'employee' AS level, e.id, e.\"employeeCode\" AS code, " + PerfAccess.NAME + " AS name FROM"
                + " \"HrEmployee\" e";
        String employed = " e.\"organizationId\" = ? AND e.\"deletedAt\" IS NULL AND e.\"isActive\"";
        List<Object> params = new ArrayList<>();
        String sql = switch ((String) card.get("level")) {
            case "company" -> {
                params.addAll(List.of(org(), org()));
                yield "SELECT 'department' AS level, d.id, d.code, d.name FROM \"HrDepartment\" d WHERE d.\"organizationId\" = ?"
                        + " AND d.\"deletedAt\" IS NULL AND d.\"isActive\" UNION ALL SELECT 'team', t.id, t.code, t.name FROM"
                        + " \"HrTeam\" t WHERE t.\"organizationId\" = ? AND t.\"isActive\"";
            }
            case "department" -> {
                params.addAll(List.of(org(), ownerId, org(), ownerId));
                yield "SELECT 'team' AS level, t.id, t.code, t.name FROM \"HrTeam\" t LEFT JOIN \"HrEmployee\" l ON l.id ="
                        + " t.\"leaderId\" WHERE t.\"organizationId\" = ? AND t.\"isActive\" AND COALESCE(t.\"departmentId\","
                        + " l.\"departmentId\") = ? UNION ALL " + people + " JOIN \"HrDepartment\" d ON d.id ="
                        + " e.\"departmentId\" WHERE" + employed + " AND d.id = ? AND e.id IS DISTINCT FROM d.\"managerId\"";
            }
            default -> {
                params.addAll(List.of(org(), ownerId, to, from));
                yield people + " JOIN \"HrTeam\" t ON t.\"organizationId\" = e.\"organizationId\" WHERE" + employed
                        + " AND t.id = ? AND e.id IS DISTINCT FROM t.\"leaderId\" AND EXISTS (SELECT 1 FROM \"HrTeamMember\" m"
                        + " WHERE m.\"teamId\" = t.id AND m.\"employeeId\" = e.id AND COALESCE(m.\"startDate\", '-infinity') <="
                        + " ?::date AND COALESCE(m.\"endDate\", 'infinity') >= ?::date)";
            }
        };
        params.addAll(List.of(goal.get("id"), org(), card.get("periodType"), from));
        return db.rows("SELECT o.*, s.id AS \"scorecardId\", s.status, h.target, h.weight FROM (" + sql + ") o LEFT JOIN"
                + " LATERAL (SELECT g.target, g.weight, g.\"scorecardId\" FROM \"PerfGoal\" g JOIN \"PerfScorecard\" c ON c.id ="
                + " g.\"scorecardId\" WHERE g.\"parentGoalId\" = ? AND g.state = 'active' AND c.status <> 'cancelled' AND"
                + " c.level = o.level AND c.\"ownerId\" = o.id LIMIT 1) h ON true LEFT JOIN \"PerfScorecard\" s ON"
                + " s.\"organizationId\" = ? AND s.level = o.level AND s.\"ownerId\" = o.id AND s.\"periodType\" = ? AND"
                + " s.\"startDate\" = ? AND s.status <> 'cancelled' ORDER BY array_position(ARRAY['department', 'team',"
                + " 'employee'], o.level), o.name, o.id LIMIT 500", params.toArray());
    }

    // ---- targets that exist already (LIF-11) -----------------------------------------------------------------------

    /** The sales targets or approved budgets that fit a goal which may not be saved yet. */
    public List<Map<String, Object>> offers(String level, String ownerId, String periodType, LocalDate day, String kpiId,
            String scope, Map<String, String> filters) {
        setup.ensure();
        PerfPeriod period = drafts.period(periodType, day);
        return tx.execute(s -> {
            String owner = "company".equals(level) ? "company" : ownerId;
            if (!access.viewer().manages(level, owner)) {
                throw ApiException.forbidden(PerfLifecycle.noManager(level));
            }
            Map<String, Object> card = Obj.of("level", level, "ownerId", owner, "startDate", period.start(), "endDate",
                    period.end());
            return targets.offers(card, (String) kpis.require(kpiId).get("sourceKey"), scope, filters).stream().map(
                    PerfTargets::json).toList();
        });
    }
}
