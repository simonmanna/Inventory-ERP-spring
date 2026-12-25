package com.inventoryerp.decision.web;

import com.inventoryerp.decision.application.DcInsightService;
import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Insights and the Business Health Scorecard (ADR-S107 DC-5). */
@RestController
@RequestMapping("/decision")
@RequiresModule("decision")
public class DecisionInsightController {

    /** Body of {@code PUT /decision/health/weights}: area → weight 0–100. */
    public record SetWeights(@NotEmpty Map<String, @NotNull @Min(0) @Max(100) Integer> weights) {}

    private final DcInsightService insights;

    public DecisionInsightController(DcInsightService insights) {
        this.insights = insights;
    }

    @GetMapping("/insights")
    @RequirePermissions(Permissions.DECISION__VIEW)
    public DcInsightService.Insights insights(@RequestParam(required = false) String kind,
            @RequestParam(required = false) String severity) {
        return insights.insights(kind, severity);
    }

    @GetMapping("/health")
    @RequirePermissions(Permissions.DECISION__VIEW)
    public DcInsightService.Health health() {
        return insights.health();
    }

    @GetMapping("/health/weights")
    @RequirePermissions(Permissions.DECISION__VIEW)
    public Map<String, Integer> weights() {
        return insights.weights();
    }

    @PutMapping("/health/weights")
    @RequirePermissions(Permissions.DECISION__CONFIGURE)
    public Map<String, Integer> setWeights(@Valid @RequestBody SetWeights body) {
        return insights.setWeights(body.weights());
    }
}
