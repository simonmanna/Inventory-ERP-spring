package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.files.FilesService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.performance.application.PerfAccess.Viewer;
import com.inventoryerp.performance.spi.KpiMethod;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Figures somebody types in (KPI-5): by the responsible person, the manager or the KPI's responsible owner, until the
 * evaluation is submitted. A correction keeps the earlier value in the audit log.
 */
@Service
public class PerfEntryService {

    /** {@code whole} is the second part of an average, ratio or difference. */
    public record EntryInput(LocalDate date, BigDecimal part, BigDecimal whole, String note) {}

    private static final String FILE_OWNER = "performance_entry";

    private final PerfDb db;
    private final PerfAccess access;
    private final PerfScorecards scorecards;
    private final PerfFigures figures;
    private final AuditService audit;
    private final FilesService files;
    private final TransactionTemplate tx;

    PerfEntryService(PerfDb db, PerfAccess access, PerfScorecards scorecards, PerfFigures figures, AuditService audit,
            FilesService files, PlatformTransactionManager txm) {
        this.db = db;
        this.access = access;
        this.scorecards = scorecards;
        this.figures = figures;
        this.audit = audit;
        this.files = files;
        this.tx = new TransactionTemplate(txm);
    }

    /** The goal, its entries, newest first, and whether the reader may type here. */
    public Map<String, Object> list(String goalId) {
        return tx.execute(s -> {
            Viewer viewer = access.viewer();
            Map<String, Object> goal = goal(goalId);
            Map<String, Object> card = card(goal, viewer);
            // the figure that counts is the one typed last
            List<Map<String, Object>> rows = db.rows("SELECT e.*, " + PerfScorecards.user("u") + " AS \"enteredBy\","
                    + " f.filename AS \"fileName\" FROM \"PerfEntry\" e LEFT JOIN \"User\" u ON u.id = e.\"updatedBy\" LEFT"
                    + " JOIN \"File\" f ON f.id = e.\"fileId\" WHERE e.\"goalId\" = ? AND e.\"organizationId\" = ? ORDER BY"
                    + " e.date DESC, e.\"createdAt\" DESC, e.id DESC", goalId, org());
            return Obj.of("goal", PerfScorecards.goal(goal, card), "scorecard", Obj.of("id", card.get("id"), "owner",
                    card.get("ownerName"), "periodType", card.get("periodType"), "startDate", card.get("startDate"),
                    "endDate", card.get("endDate"), "status", card.get("status")), "canEnter",
                    open(card) && !Boolean.TRUE.equals(goal.get("rollUp")) && mayEnter(viewer, card, goal), "entries", rows.stream().map(r -> {
                        Map<String, Object> out = PerfDb.json(r);
                        List.of("organizationId", "fileId", "createdBy", "updatedBy").forEach(out::remove);
                        return out;
                    }).toList());
        });
    }

    public Map<String, Object> add(String goalId, EntryInput in) {
        return write(goalId, (goal, card) -> {
            check(goal, card, in);
            String id = db.insert("PerfEntry", Obj.merge(values(in), Obj.of("goalId", goalId, "createdBy", PerfDb.user(),
                    "updatedBy", PerfDb.user())));
            audit.recordWithCommand(AuditInput.of("PerfEntry", id, "create", null, json(goalId, in)));
        });
    }

    public Map<String, Object> update(String goalId, String entryId, EntryInput in) {
        return write(goalId, (goal, card) -> {
            check(goal, card, in);
            Map<String, Object> before = entry(goalId, entryId);
            db.patch("PerfEntry", entryId, Obj.merge(values(in), Obj.of("updatedBy", PerfDb.user())));
            audit.recordWithCommand(AuditInput.of("PerfEntry", entryId, "update", json(goalId, input(before)),
                    json(goalId, in)));
        });
    }

    public Map<String, Object> delete(String goalId, String entryId) {
        return write(goalId, (goal, card) -> {
            Map<String, Object> before = entry(goalId, entryId);
            db.update("DELETE FROM \"PerfEntry\" WHERE id = ? AND \"organizationId\" = ?", entryId, org());
            audit.recordWithCommand(AuditInput.of("PerfEntry", entryId, "delete", json(goalId, input(before)), null));
            removeFile(before);
        });
    }

    // ---- the file beside an entry ----------------------------------------------------------------------------------

    /** Puts a file beside an entry, in place of the one that was there. */
    public Map<String, Object> attach(String goalId, String entryId, String name, String contentType, byte[] bytes) {
        locked(goalId, (goal, card) -> {
            Map<String, Object> before = entry(goalId, entryId);
            String fileId = (String) files.upload(name, contentType, bytes, FILE_OWNER, entryId).get("id");
            setFile(goalId, before, fileId);
        });
        return list(goalId);
    }

    public Map<String, Object> detach(String goalId, String entryId) {
        locked(goalId, (goal, card) -> {
            Map<String, Object> before = entry(goalId, entryId);
            if (before.get("fileId") == null) {
                throw ApiException.notFound("File not found");
            }
            setFile(goalId, before, null);
        });
        return list(goalId);
    }

    /** A link that opens the file for one hour, for everybody who may read the goal. */
    public Map<String, Object> file(String goalId, String entryId) {
        return tx.execute(s -> {
            card(goal(goalId), access.viewer());
            String fileId = (String) entry(goalId, entryId).get("fileId");
            if (fileId == null) {
                throw ApiException.notFound("File not found");
            }
            return files.signDownload(fileId);
        });
    }

    private void setFile(String goalId, Map<String, Object> entry, String fileId) {
        String id = (String) entry.get("id");
        db.patch("PerfEntry", id, Obj.of("fileId", fileId));
        audit.recordWithCommand(AuditInput.of("PerfEntry", id, "update", Obj.of("goalId", goalId, "file",
                fileName(entry.get("fileId"))), Obj.of("goalId", goalId, "file", fileName(fileId))));
        removeFile(entry);
    }

    private String fileName(Object fileId) {
        FilesService.FileMeta meta = fileId == null ? null : files.meta((String) fileId);
        return meta == null ? null : meta.filename();
    }

    private void removeFile(Map<String, Object> entry) {
        if (entry.get("fileId") != null) {
            files.remove((String) entry.get("fileId"));
        }
    }

    private interface Write {
        void apply(Map<String, Object> goal, Map<String, Object> card);
    }

    /** A change of what was typed in, with the new figure. */
    private Map<String, Object> write(String goalId, Write body) {
        figures.calculate(List.of(locked(goalId, body)), BusinessZone.today());
        return list(goalId);
    }

    /** Locks the scorecard, so that nothing is typed while its evaluation is being submitted. Returns its id. */
    private String locked(String goalId, Write body) {
        return tx.execute(s -> {
            Viewer viewer = access.viewer();
            Map<String, Object> goal = goal(goalId);
            db.rows("SELECT 1 FROM \"PerfScorecard\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE",
                    goal.get("scorecardId"), org());
            Map<String, Object> card = card(goal, viewer);
            if (goal.get("sourceKey") != null) {
                throw ApiException.badRequest("The figures of " + goal.get("name") + " come from the system");
            }
            if (Boolean.TRUE.equals(goal.get("rollUp"))) {
                throw ApiException.badRequest(goal.get("name") + " is added up from the goals handed down from it");
            }
            if (!mayEnter(viewer, card, goal)) {
                throw ApiException.forbidden("Only the responsible person, the manager or the owner of the KPI can type"
                        + " figures here");
            }
            if (!open(card)) {
                throw ApiException.badRequest("Figures can be typed while the scorecard is active or in review");
            }
            body.apply(goal, card);
            return (String) card.get("id");
        });
    }

    private static boolean open(Map<String, Object> card) {
        return PerfScorecards.LIVE.contains(card.get("status"));
    }

    private Map<String, Object> goal(String goalId) {
        Map<String, Object> goal = db.row("SELECT g.*, k.code FROM \"PerfGoal\" g JOIN \"PerfKpi\" k ON k.id = g.\"kpiId\""
                + " WHERE g.id = ? AND g.\"organizationId\" = ? AND g.state = 'active'", goalId, org());
        if (goal == null) {
            throw ApiException.notFound("Goal not found");
        }
        return goal;
    }

    /** The goal's scorecard, when the reader may open it or looks after the KPI; a goal nobody may see is not found. */
    private Map<String, Object> card(Map<String, Object> goal, Viewer viewer) {
        String id = (String) goal.get("scorecardId");
        if (ownsKpi(viewer, goal)) {
            return scorecards.find(id);
        }
        try {
            return scorecards.require(id, viewer);
        } catch (ApiException e) {
            throw ApiException.notFound("Goal not found");
        }
    }

    private static boolean ownsKpi(Viewer viewer, Map<String, Object> goal) {
        return viewer.employeeId() != null && viewer.employeeId().equals(goal.get("kpiOwnerId"));
    }

    static boolean mayEnter(Viewer viewer, Map<String, Object> card, Map<String, Object> goal) {
        boolean responsible = viewer.employeeId() != null && viewer.employeeId().equals(card.get("responsibleId"));
        return viewer.manages(card) || (responsible || ownsKpi(viewer, goal)) && viewer.has(Permissions.PERFORMANCE__SELF);
    }

    private static void check(Map<String, Object> goal, Map<String, Object> card, EntryInput in) {
        if (in.date().isBefore((LocalDate) card.get("startDate")) || in.date().isAfter((LocalDate) card.get("endDate"))) {
            throw ApiException.badRequest("The date must be inside the period of the scorecard");
        }
        if (in.date().isAfter(BusinessZone.today())) {
            throw ApiException.badRequest("The date cannot be in the future");
        }
        boolean two = KpiMethod.of((String) goal.get("method")).twoParts();
        if (two != (in.whole() != null)) {
            throw ApiException.badRequest(two ? "Type both parts of the figure" : "This figure has only one part");
        }
    }

    private Map<String, Object> entry(String goalId, String entryId) {
        Map<String, Object> row = db.row("SELECT * FROM \"PerfEntry\" WHERE id = ? AND \"goalId\" = ? AND"
                + " \"organizationId\" = ?", entryId, goalId, org());
        if (row == null) {
            throw ApiException.notFound("Entry not found");
        }
        return row;
    }

    private static EntryInput input(Map<String, Object> row) {
        return new EntryInput((LocalDate) row.get("date"), PerfDb.dec(row.get("part")), PerfDb.dec(row.get("whole")),
                Objects.toString(row.get("note"), null));
    }

    private static Map<String, Object> values(EntryInput in) {
        return Obj.of("date", in.date(), "part", in.part(), "whole", in.whole(), "note",
                PerfKpiService.blankToNull(in.note()));
    }

    private static Map<String, Object> json(String goalId, EntryInput in) {
        return PerfDb.json(Obj.merge(Obj.of("goalId", goalId), Obj.merge(values(in), Obj.of("date",
                in.date().toString()))));
    }
}
