package com.inventoryerp.lossprevention.web;

import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.lossprevention.application.LpCommands.ReportQuery;
import com.inventoryerp.lossprevention.application.LpRiskService;
import com.inventoryerp.lossprevention.application.LpRulePerformanceService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * AI-1 (ADR-S102): the investigation priority of cashiers ({@code /loss-prevention/risk}, {@code lp:investigate})
 * and how each rule's cases turned out ({@code /loss-prevention/rules/performance}, {@code lp:view}).
 */
@RestController
@RequestMapping("/loss-prevention")
@RequiresModule("loss-prevention")
@ConditionalOnProperty(name = "app.modules.lossprevention", havingValue = "true")
public class LossPreventionIntelligenceController {

    /** Body of {@code POST /risk/compute}; every field optional (the last 30 days, every branch in scope). */
    public record ComputeRiskRequest(String from, String to, String branchId,
            @Min(value = 1, message = "minOpportunities must not be less than 1")
            @Max(value = 10000, message = "minOpportunities must not be greater than 10000") Integer minOpportunities) {}

    private final LpRiskService risk;
    private final LpRulePerformanceService performance;

    public LossPreventionIntelligenceController(LpRiskService risk, LpRulePerformanceService performance) {
        this.risk = risk;
        this.performance = performance;
    }

    @GetMapping("/risk")
    @RequirePermissions(Permissions.LOSS_PREVENTION__INVESTIGATE)
    public Map<String, Object> risk(@RequestParam(required = false) String from,
            @RequestParam(required = false) String to, @RequestParam(required = false) String branchId) {
        return risk.list(new ReportQuery(from, to, branchId));
    }

    @PostMapping("/risk/compute")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.LOSS_PREVENTION__INVESTIGATE)
    public Map<String, Object> computeRisk(@Valid @RequestBody(required = false) ComputeRiskRequest dto) {
        ComputeRiskRequest d = dto == null ? new ComputeRiskRequest(null, null, null, null) : dto;
        return risk.compute(new ReportQuery(d.from(), d.to(), d.branchId()), d.minOpportunities());
    }

    @GetMapping("/rules/performance")
    @RequirePermissions(Permissions.LOSS_PREVENTION__VIEW)
    public Map<String, Object> rulePerformance(@RequestParam(required = false) String from,
            @RequestParam(required = false) String to, @RequestParam(required = false) String branchId) {
        return performance.performance(new ReportQuery(from, to, branchId));
    }
}
