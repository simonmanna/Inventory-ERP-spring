package com.inventoryerp.performance.web;

import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.performance.application.PerfPlanningService;
import com.inventoryerp.performance.spi.KpiFilter;
import com.inventoryerp.performance.web.PerfRequests.HandDownRequest;
import com.inventoryerp.shared.validation.OneOf;
import jakarta.validation.Valid;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Targets that come from somewhere else: the level above (LIF-10), a sales target or a budget (LIF-11). */
@RestController
@RequestMapping("/performance")
@RequiresModule("performance")
@ConditionalOnProperty(name = "app.modules.performance", havingValue = "true")
@Validated
public class PerfPlanningController {

    private final PerfPlanningService planning;

    public PerfPlanningController(PerfPlanningService planning) {
        this.planning = planning;
    }

    /** Everybody a goal can be split over, with what they already have of it. */
    @GetMapping("/goals/{goalId}/hand-down")
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public Map<String, Object> below(@PathVariable String goalId) {
        return planning.below(goalId);
    }

    /** Answers with the scorecard the goal is on. */
    @PostMapping("/goals/{goalId}/hand-down")
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public Map<String, Object> handDown(@PathVariable String goalId, @Valid @RequestBody HandDownRequest b) {
        return planning.handDown(goalId, b.shares());
    }

    /** {@code date} is any day of the period; a filter goes by its key, for example {@code branchId=...}. */
    @GetMapping("/existing-targets")
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public List<Map<String, Object>> existingTargets(
            @RequestParam @OneOf(value = {"company", "department", "team", "employee"}, message = PerfRequests.LEVEL)
            String level,
            @RequestParam(required = false) String ownerId,
            @RequestParam @OneOf(value = {"week", "month", "quarter", "year"}, message = PerfRequests.PERIOD)
            String periodType,
            @RequestParam LocalDate date,
            @RequestParam String kpiId,
            @RequestParam(defaultValue = "people") @OneOf(value = {"people", "company"},
                    message = "must be one of the following values: people, company") String scope,
            @RequestParam Map<String, String> all) {
        Map<String, String> filters = new LinkedHashMap<>();
        for (KpiFilter f : KpiFilter.values()) {
            String value = all.get(f.key());
            if (value != null && !value.isBlank()) {
                filters.put(f.key(), value);
            }
        }
        return planning.offers(level, ownerId, periodType, date, kpiId, scope, filters);
    }
}
