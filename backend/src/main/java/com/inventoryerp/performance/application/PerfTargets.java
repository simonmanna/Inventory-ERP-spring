package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.dec;
import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.security.PermissionService;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.performance.application.PerfScorecardService.GoalInput;
import com.inventoryerp.performance.application.PerfScorecardService.SourceInput;
import com.inventoryerp.performance.spi.KpiFilter;
import com.inventoryerp.performance.spi.KpiTarget;
import com.inventoryerp.performance.spi.KpiTargetQuery;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Targets the company already has: sales targets and approved budgets (LIF-11). The number is copied onto the goal with
 * its source; when the source changes later the goal keeps its target and says so.
 */
@Component
class PerfTargets {

    private final PerfDb db;
    private final PerfKpiSources sources;
    private final PermissionService permissions;

    PerfTargets(PerfDb db, PerfKpiSources sources, PermissionService permissions) {
        this.db = db;
        this.sources = sources;
        this.permissions = permissions;
    }

    /** The existing targets that fit a goal exactly, as far as the reader may open them where they come from. */
    List<KpiTarget> offers(Map<String, Object> card, String sourceKey, String scope, Map<String, String> filters) {
        List<String> held = permissions.current();
        return find(card, sourceKey, scope, filters).stream().filter(t -> held.contains(t.permission())).toList();
    }

    private List<KpiTarget> find(Map<String, Object> card, String sourceKey, String scope, Map<String, String> filters) {
        if (sourceKey == null || sources.find(sourceKey) == null) {
            return List.of();
        }
        // what measures the whole company is compared with a target of the whole company
        String level = "company".equals(scope) ? "company" : (String) card.get("level");
        String ownerId = (String) card.get("ownerId");
        Map<KpiFilter, String> by = new EnumMap<>(KpiFilter.class);
        filters.forEach((k, v) -> by.put(KpiFilter.of(k), v));
        return sources.targets(new KpiTargetQuery(sourceKey, (LocalDate) card.get("startDate"), (LocalDate) card.get(
                "endDate"), by, level, "employee".equals(level) ? one("SELECT \"userId\" FROM \"HrEmployee\" WHERE id = ? AND"
                        + " \"organizationId\" = ? AND \"userId\" IS NOT NULL", ownerId) : null, "team".equals(level) ? one(
                                "SELECT \"crmTeamId\" FROM \"HrTeam\" WHERE id = ? AND \"organizationId\" = ? AND"
                                        + " \"crmTeamId\" IS NOT NULL", ownerId) : null));
    }

    private String one(String sql, String id) {
        return db.strings(sql, id, org()).stream().findFirst().orElse(null);
    }

    /**
     * What to remember about the source of a goal's target: nothing once somebody types another number. A source that was
     * stored before stays as it was copied, also when it has changed since.
     *
     * @param was the goal as it is stored, null for a new one
     */
    Map<String, Object> source(Map<String, Object> card, GoalInput in, String sourceKey, String scope,
            Map<String, String> filters, Map<String, Object> was) {
        SourceInput wanted = in.source();
        if (wanted == null || in.target() == null) {
            return null;
        }
        Map<String, String> stored = was == null ? Map.of() : PerfGoals.strings(was.get("targetSource"));
        if (wanted.kind().equals(stored.get("kind")) && wanted.id().equals(stored.get("id")) && same(in.target(), dec(stored
                .get("amount")))) {
            return new LinkedHashMap<>(stored);
        }
        return offers(card, sourceKey, scope, filters).stream().filter(t -> t.kind().equals(wanted.kind()) && t.id().equals(
                wanted.id()) && same(in.target(), t.amount())).findFirst().map(PerfTargets::stored).orElse(null);
    }

    private static Map<String, Object> stored(KpiTarget t) {
        return Obj.of("kind", t.kind(), "id", t.id(), "name", t.name() == null ? "" : t.name(), "amount",
                t.amount().toPlainString());
    }

    /** A target is stored with six decimals, so the source is compared in the same way. */
    private static boolean same(BigDecimal target, BigDecimal amount) {
        return amount != null && target.setScale(6, RoundingMode.HALF_UP).compareTo(amount.setScale(6,
                RoundingMode.HALF_UP)) == 0;
    }

    static Map<String, Object> json(KpiTarget t) {
        return Obj.of("kind", t.kind(), "id", t.id(), "name", t.name(), "amount", JsNumbers.js(t.amount().setScale(6,
                RoundingMode.HALF_UP)));
    }

    /**
     * The source of a goal's target for somebody who prepares the scorecard. {@code now} is what the source says today, only
     * when that is another number; {@code gone} when it no longer exists or fits.
     */
    Map<String, Object> json(Map<String, Object> goal, Map<String, Object> card) {
        Map<String, String> stored = PerfGoals.strings(goal.get("targetSource"));
        if (stored.isEmpty()) {
            return null;
        }
        BigDecimal amount = dec(stored.get("amount"));
        KpiTarget today = find(card, (String) goal.get("sourceKey"), (String) goal.get("scope"), PerfGoals.strings(goal.get(
                "filters"))).stream().filter(t -> t.kind().equals(stored.get("kind")) && t.id().equals(stored.get("id")))
                .findFirst().orElse(null);
        String name = stored.get("name");
        return Obj.of("kind", stored.get("kind"), "id", stored.get("id"), "name", name.isEmpty() ? null : name, "amount",
                JsNumbers.js(amount), "now", today == null || same(today.amount(), amount) ? null : JsNumbers.js(today
                        .amount()), "gone", today == null);
    }
}
