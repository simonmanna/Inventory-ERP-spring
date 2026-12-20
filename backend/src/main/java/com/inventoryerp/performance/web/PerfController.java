package com.inventoryerp.performance.web;

import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.performance.application.PerfLookups;
import com.inventoryerp.performance.application.PerfScorecardService;
import com.inventoryerp.performance.application.PerfTrendService;
import com.inventoryerp.shared.validation.OneOf;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** {@code /performance}: the company view, one person's page, trends, and the choices of the goal editor. */
@RestController
@RequestMapping("/performance")
@RequiresModule("performance")
@ConditionalOnProperty(name = "app.modules.performance", havingValue = "true")
@Validated
public class PerfController {

    private final PerfScorecardService scorecards;
    private final PerfLookups lookups;
    private final PerfTrendService trends;

    public PerfController(PerfScorecardService scorecards, PerfLookups lookups, PerfTrendService trends) {
        this.scorecards = scorecards;
        this.lookups = lookups;
        this.trends = trends;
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

    /**
     * The results of everybody whose closed scorecards the reader may open, and the reasons of the missed goals (spec
     * section 12). {@code date} is any day of the newest period, the last complete one without it; {@code kpiId} narrows
     * the reasons.
     */
    @GetMapping("/trends")
    @RequirePermissions(value = {Permissions.PERFORMANCE__SELF, Permissions.PERFORMANCE__READ,
        Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL, Permissions.PERFORMANCE__APPROVE}, anyOf = true)
    public Map<String, Object> trends(
            @RequestParam(defaultValue = "month") @OneOf(value = {"week", "month", "quarter", "year"},
                    message = PerfRequests.PERIOD) String periodType,
            @RequestParam(required = false) LocalDate date,
            @RequestParam(required = false) @Min(value = 4, message = "must not be less than 4")
            @Max(value = 26, message = "must not be greater than 26") Integer periods,
            @RequestParam(required = false) @OneOf(value = {"company", "department", "team", "employee"},
                    message = PerfRequests.LEVEL) String level,
            @RequestParam(required = false) String departmentId,
            @RequestParam(required = false) String teamId,
            @RequestParam(required = false) String kpiId) {
        return trends.overview(new PerfTrendService.Filter(periodType, date, periods, level, null, departmentId, teamId,
                kpiId));
    }

    /** One owner: the overall result and every KPI from period to period. The company needs no {@code ownerId}. */
    @GetMapping("/trends/owner")
    @RequirePermissions(value = {Permissions.PERFORMANCE__SELF, Permissions.PERFORMANCE__READ,
        Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL, Permissions.PERFORMANCE__APPROVE}, anyOf = true)
    public Map<String, Object> trendOfOwner(
            @RequestParam @OneOf(value = {"company", "department", "team", "employee"}, message = PerfRequests.LEVEL)
            String level,
            @RequestParam(required = false) String ownerId,
            @RequestParam(defaultValue = "month") @OneOf(value = {"week", "month", "quarter", "year"},
                    message = PerfRequests.PERIOD) String periodType,
            @RequestParam(required = false) LocalDate date,
            @RequestParam(required = false) @Min(value = 4, message = "must not be less than 4")
            @Max(value = 26, message = "must not be greater than 26") Integer periods) {
        return trends.ofOwner(new PerfTrendService.Filter(periodType, date, periods, level, ownerId, null, null, null));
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
