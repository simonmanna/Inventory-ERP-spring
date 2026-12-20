package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.performance.application.PerfAccess.Viewer;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.PageResult;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Corrective actions (EVA-5): what somebody will do about a goal, and until when. The manager of the scorecard writes
 * them; their owner reports them done. They stay open after the scorecard closes.
 */
@Service
public class PerfActionService {

    /** The filters of the list; every one may be null. {@code status} is open, overdue, done or cancelled. */
    public record Filter(String status, String ownerId, boolean mine, String search) {}

    /** A new action, or the fields that change; null leaves one as it is. {@code note} goes with done and cancelled. */
    public record ActionInput(String title, String ownerId, LocalDate dueDate, String status, String note) {}

    private static final Set<String> RUNNING = Set.of("active", "review", "evaluated", "closed");

    private final PerfDb db;
    private final PerfAccess access;
    private final PerfScorecards scorecards;
    private final PerfActions actions;
    private final AuditService audit;

    PerfActionService(PerfDb db, PerfAccess access, PerfScorecards scorecards, PerfActions actions, AuditService audit) {
        this.db = db;
        this.access = access;
        this.scorecards = scorecards;
        this.actions = actions;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public PageResult<Map<String, Object>> list(Filter filter, int page, int pageSize) {
        return actions.list(filter, access.viewer(), page, pageSize);
    }

    @Transactional
    public Map<String, Object> create(String goalId, ActionInput in) {
        Viewer viewer = access.viewer();
        Map<String, Object> goal = db.row("SELECT id, \"scorecardId\" FROM \"PerfGoal\" WHERE id = ? AND \"organizationId\" = ?"
                + " AND state = 'active'", goalId, org());
        if (goal == null) {
            throw ApiException.notFound("Goal not found");
        }
        Map<String, Object> card = scorecards.require((String) goal.get("scorecardId"), viewer);
        PerfLifecycle.assertManages(viewer, card);
        if (!RUNNING.contains(card.get("status"))) {
            throw ApiException.badRequest("Actions can be added once the targets are approved");
        }
        assertEmployee(in.ownerId());
        String id = db.insert("PerfAction", Obj.of("scorecardId", card.get("id"), "goalId", goalId, "title", in.title().trim(),
                "ownerId", in.ownerId(), "dueDate", in.dueDate(), "createdBy", PerfDb.user(), "updatedBy", PerfDb.user()));
        Map<String, Object> after = actions.one(id, viewer);
        audit.recordWithCommand(AuditInput.of("PerfAction", id, "create", null, logged(after)));
        return after;
    }

    private void assertEmployee(String employeeId) {
        if (!db.exists("SELECT 1 FROM \"HrEmployee\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL",
                employeeId, org())) {
            throw ApiException.badRequest("Employee not found");
        }
    }

    /**
     * The manager changes an open action, reports it done, cancels it with a reason, or opens it again. Its owner only
     * reports it done.
     */
    @Transactional
    public Map<String, Object> update(String id, ActionInput in) {
        db.rows("SELECT 1 FROM \"PerfAction\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE", id, org());
        Viewer viewer = access.viewer();
        Map<String, Object> before = actions.one(id, viewer);
        if (before == null) {
            throw ApiException.notFound("Action not found");
        }
        String was = (String) before.get("status");
        String status = in.status() == null ? was : in.status();
        boolean edits = in.title() != null || in.ownerId() != null || in.dueDate() != null;
        if (!Boolean.TRUE.equals(before.get("canEdit")) && (edits || !"done".equals(status) || !Boolean.TRUE.equals(before.get(
                "canFinish")))) {
            throw ApiException.forbidden("Only the manager of the scorecard can change this action. Its owner can report it"
                    + " as done");
        }
        if (edits && !"open".equals(was) && !"open".equals(status)) {
            throw ApiException.badRequest("This action is finished. Open it again to change it");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        if (in.title() != null) {
            data.put("title", in.title().trim());
        }
        if (in.ownerId() != null) {
            assertEmployee(in.ownerId());
            data.put("ownerId", in.ownerId());
        }
        if (in.dueDate() != null) {
            data.put("dueDate", in.dueDate());
        }
        data.putAll(result(status, was, PerfKpiService.blankToNull(in.note())));
        data.put("updatedBy", PerfDb.user());
        db.patch("PerfAction", id, data);
        Map<String, Object> after = actions.one(id, viewer);
        // an owner who may not open the scorecard loses sight of an action that goes to somebody else
        audit.recordWithCommand(AuditInput.of("PerfAction", id, "update", logged(before), after == null ? null : logged(after)));
        return after == null ? Map.of("id", id) : after;
    }

    /** The state and what goes with it: a finished action says what came out of it or why it was dropped. */
    private static Map<String, Object> result(String status, String was, String note) {
        Map<String, Object> data = new LinkedHashMap<>();
        boolean open = "open".equals(status);
        if (!Objects.equals(status, was)) {
            if (!open && note == null) {
                throw ApiException.badRequest("done".equals(status) ? "Say what came out of it" : "Give the reason");
            }
            data.put("status", status);
            data.put("finishedAt", open ? null : PerfDb.now());
            data.put("finishedById", open ? null : PerfDb.user());
        }
        if (open) {
            data.put("note", null);
        } else if (note != null) {
            data.put("note", note);
        }
        return data;
    }

    private static Map<String, Object> logged(Map<String, Object> action) {
        return Obj.of("title", action.get("title"), "owner", action.get("owner"), "dueDate", String.valueOf(action.get(
                "dueDate")), "status", action.get("status"), "note", action.get("note"));
    }
}
