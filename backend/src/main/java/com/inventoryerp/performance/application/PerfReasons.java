package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.shared.web.ApiException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The reasons a manager can choose for a missed goal (EVA-3). One that was used stays readable when it is taken off. */
@Service
public class PerfReasons {

    /** One line of the list; an existing one has its id. */
    public record ReasonInput(String id, String name, boolean isActive) {}

    private static final List<String> DEFAULTS = List.of("Stock shortage", "Staffing", "Price or competition",
            "Customer delay or cancellation", "Supplier delay", "Equipment or system failure", "Unrealistic target",
            "Budget limit", "Execution", "Other");

    private final PerfDb db;
    private final AuditService audit;

    PerfReasons(PerfDb db, AuditService audit) {
        this.db = db;
        this.audit = audit;
    }

    boolean exist() {
        return db.exists("SELECT 1 FROM \"PerfReason\" WHERE \"organizationId\" = ?", org());
    }

    /** The list a company starts with. The caller holds the lock on the company's settings. */
    void createDefaults() {
        for (int i = 0; i < DEFAULTS.size(); i++) {
            db.insert("PerfReason", Obj.of("name", DEFAULTS.get(i), "sortOrder", i));
        }
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        return db.rows("SELECT r.id, r.name, r.\"isActive\", EXISTS (SELECT 1 FROM \"PerfGoalResult\" g WHERE g.\"reasonId\" ="
                + " r.id) AS used FROM \"PerfReason\" r WHERE r.\"organizationId\" = ? ORDER BY r.\"sortOrder\", r.name", org());
    }

    /** Writes the whole list. A reason that is missing is deleted, or switched off when an evaluation uses it. */
    @Transactional
    public List<Map<String, Object>> save(List<ReasonInput> reasons) {
        List<Map<String, Object>> before = list();
        Set<String> names = new HashSet<>();
        for (ReasonInput r : reasons) {
            if (!names.add(r.name().trim().toLowerCase(Locale.ROOT))) {
                throw ApiException.badRequest(r.name().trim() + " is on the list twice");
            }
            if (r.id() != null && before.stream().noneMatch(b -> r.id().equals(b.get("id")))) {
                throw ApiException.badRequest("The list was changed by someone else. Reload it and try again.");
            }
        }
        if (reasons.stream().noneMatch(ReasonInput::isActive)) {
            throw ApiException.badRequest("Keep at least one reason");
        }
        List<String> kept = new ArrayList<>();
        reasons.stream().map(ReasonInput::id).filter(java.util.Objects::nonNull).forEach(kept::add);
        db.update("DELETE FROM \"PerfReason\" r WHERE r.\"organizationId\" = ? AND NOT (r.id = ANY(?)) AND NOT EXISTS (SELECT 1"
                + " FROM \"PerfGoalResult\" g WHERE g.\"reasonId\" = r.id)", org(), kept);
        // the used ones go to the end, out of the way of a new reason with the same name
        db.update("UPDATE \"PerfReason\" SET \"isActive\" = false, \"sortOrder\" = 1000, name = name || ' (' || left(id, 4) ||"
                + " ')' WHERE \"organizationId\" = ? AND NOT (id = ANY(?)) AND lower(name) = ANY(?)", org(), kept, names);
        db.update("UPDATE \"PerfReason\" SET \"isActive\" = false, \"sortOrder\" = 1000 WHERE \"organizationId\" = ? AND NOT"
                + " (id = ANY(?))", org(), kept);
        // two reasons can swap their names
        db.update("UPDATE \"PerfReason\" SET name = id WHERE \"organizationId\" = ? AND id = ANY(?)", org(), kept);
        for (int i = 0; i < reasons.size(); i++) {
            ReasonInput r = reasons.get(i);
            Map<String, Object> data = Obj.of("name", r.name().trim(), "sortOrder", i, "isActive", r.isActive());
            if (r.id() == null) {
                db.insert("PerfReason", data);
            } else {
                db.patch("PerfReason", r.id(), data);
            }
        }
        List<Map<String, Object>> after = list();
        audit.recordWithCommand(AuditInput.of("PerfReason", org(), "update", Obj.of("reasons", before), Obj.of("reasons",
                after)));
        return after;
    }
}
