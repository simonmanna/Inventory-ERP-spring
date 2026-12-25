package com.inventoryerp.decision.web;

import com.inventoryerp.decision.application.ScenarioService;
import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Stored scenario runs: read and verify (DC-RULE-3). */
@RestController
@RequestMapping("/decision/runs")
@RequiresModule("decision")
public class RunController {

    private final ScenarioService scenarios;

    public RunController(ScenarioService scenarios) {
        this.scenarios = scenarios;
    }

    @GetMapping("/{id}")
    @RequirePermissions(Permissions.DECISION__FINANCE)
    public ScenarioService.Run get(@PathVariable String id) {
        return scenarios.run(id);
    }

    @PostMapping("/{id}/verify")
    @RequirePermissions(Permissions.DECISION__FINANCE)
    public ScenarioService.RunVerification verify(@PathVariable String id) {
        return scenarios.verify(id);
    }
}
