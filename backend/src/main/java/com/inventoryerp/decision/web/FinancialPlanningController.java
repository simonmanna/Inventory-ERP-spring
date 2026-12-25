package com.inventoryerp.decision.web;

import com.inventoryerp.decision.application.PlanningService;
import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Today's position for the planning screens (ADR-S107 DC-2). */
@RestController
@RequestMapping("/decision/planning")
@RequiresModule("decision")
public class FinancialPlanningController {

    private final PlanningService planning;

    public FinancialPlanningController(PlanningService planning) {
        this.planning = planning;
    }

    @GetMapping("/position")
    @RequirePermissions(Permissions.DECISION__FINANCE)
    public PlanningService.Position position(@RequestParam String baselineId,
            @RequestParam(required = false) Integer lookbackMonths) {
        return planning.position(baselineId, lookbackMonths);
    }
}
