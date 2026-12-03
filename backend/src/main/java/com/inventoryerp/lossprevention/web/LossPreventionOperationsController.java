package com.inventoryerp.lossprevention.web;

import com.inventoryerp.kernel.licensing.LicenseFeatures;
import com.inventoryerp.kernel.licensing.RequiresFeature;
import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.lossprevention.application.LpCommands.ReportQuery;
import com.inventoryerp.lossprevention.application.LpOperationsService;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * AI-5 (ADR-S102): {@code /loss-prevention/operations} — service times, queue abandonment, staffing against
 * footfall, the branch comparison and the daily manager briefing. Read only, figures per station, zone, hour or
 * branch; never per person.
 */
@RestController
@RequestMapping("/loss-prevention/operations")
@RequiresModule("loss-prevention")
@RequiresFeature(LicenseFeatures.LP_INSIGHTS)
@ConditionalOnProperty(name = "app.modules.lossprevention", havingValue = "true")
public class LossPreventionOperationsController {

    private final LpOperationsService operations;

    public LossPreventionOperationsController(LpOperationsService operations) {
        this.operations = operations;
    }

    @GetMapping("/service-times")
    @RequirePermissions(Permissions.LOSS_PREVENTION__VIEW)
    public Map<String, Object> serviceTimes(@RequestParam(required = false) String from,
            @RequestParam(required = false) String to, @RequestParam(required = false) String branchId) {
        return operations.serviceTimes(new ReportQuery(from, to, branchId));
    }

    @GetMapping("/abandonment")
    @RequirePermissions(Permissions.LOSS_PREVENTION__VIEW)
    public Map<String, Object> abandonment(@RequestParam(required = false) String from,
            @RequestParam(required = false) String to, @RequestParam(required = false) String branchId) {
        return operations.abandonment(new ReportQuery(from, to, branchId));
    }

    @GetMapping("/staffing")
    @RequirePermissions(Permissions.LOSS_PREVENTION__VIEW)
    public Map<String, Object> staffing(@RequestParam(required = false) String from,
            @RequestParam(required = false) String to, @RequestParam(required = false) String branchId) {
        return operations.staffing(new ReportQuery(from, to, branchId));
    }

    @GetMapping("/branches")
    @RequirePermissions(Permissions.LOSS_PREVENTION__VIEW)
    public Map<String, Object> branches(@RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        return operations.branches(new ReportQuery(from, to, null));
    }

    @GetMapping("/briefing")
    @RequirePermissions(Permissions.LOSS_PREVENTION__VIEW)
    public Map<String, Object> briefing(@RequestParam(required = false) String date,
            @RequestParam(required = false) String branchId) {
        return operations.briefing(date, branchId);
    }
}
