package com.inventoryerp.performance.web;

import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.performance.application.PerfLookups;
import com.inventoryerp.performance.application.PerfScorecardService;
import com.inventoryerp.shared.validation.OneOf;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** {@code /performance}: the company view, one person's page, and the choices of the goal editor. */
@RestController
@RequestMapping("/performance")
@RequiresModule("performance")
@ConditionalOnProperty(name = "app.modules.performance", havingValue = "true")
@Validated
public class PerfController {

    private final PerfScorecardService scorecards;
    private final PerfLookups lookups;

    public PerfController(PerfScorecardService scorecards, PerfLookups lookups) {
        this.scorecards = scorecards;
        this.lookups = lookups;
    }

    @GetMapping("/me")
    @RequirePermissions(value = {Permissions.PERFORMANCE__SELF, Permissions.PERFORMANCE__READ,
        Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL, Permissions.PERFORMANCE__APPROVE}, anyOf = true)
    public Map<String, Object> mine() {
        return scorecards.mine();
    }

    /** {@code date} is any day of the period, today without it. */
    @GetMapping("/company")
    @RequirePermissions(value = {Permissions.PERFORMANCE__READ, Permissions.PERFORMANCE__MANAGE,
        Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public Map<String, Object> company(
            @RequestParam(defaultValue = "month") @OneOf(value = {"week", "month", "quarter", "year"},
                    message = PerfRequests.PERIOD) String periodType,
            @RequestParam(required = false) LocalDate date) {
        return scorecards.company(periodType, date);
    }

    /** First and last day of the period a date lies in, with the company's week start and fiscal year. */
    @GetMapping("/period")
    @RequirePermissions(value = {Permissions.PERFORMANCE__SELF, Permissions.PERFORMANCE__READ,
        Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL, Permissions.PERFORMANCE__APPROVE}, anyOf = true)
    public Map<String, Object> period(
            @RequestParam(defaultValue = "month") @OneOf(value = {"week", "month", "quarter", "year"},
                    message = PerfRequests.PERIOD) String periodType,
            @RequestParam(required = false) LocalDate date) {
        return scorecards.periodOf(periodType, date);
    }

    @GetMapping("/owners")
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public List<Map<String, Object>> owners(@RequestParam String level, @RequestParam(required = false) String search) {
        return lookups.owners(level, search);
    }

    /** Who can be given a corrective action: anybody in the company, by name. */
    @GetMapping("/employees")
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public List<Map<String, Object>> employees(@RequestParam(required = false) String search) {
        return lookups.employees(search);
    }

    @GetMapping("/filter-options")
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public List<Map<String, Object>> filterOptions(@RequestParam String filter,
            @RequestParam(required = false) String search) {
        return lookups.filterOptions(filter, search);
    }
}
