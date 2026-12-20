package com.inventoryerp.performance.web;

import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.performance.application.PerfApprovalGrid;
import com.inventoryerp.performance.application.PerfPermissions;
import com.inventoryerp.performance.application.PerfReasons;
import com.inventoryerp.performance.application.PerfSetup;
import com.inventoryerp.performance.web.PerfRequests.BandsRequest;
import com.inventoryerp.performance.web.PerfRequests.GridRequest;
import com.inventoryerp.performance.web.PerfRequests.PermissionsRequest;
import com.inventoryerp.performance.web.PerfRequests.ReasonsRequest;
import com.inventoryerp.performance.web.PerfRequests.SettingsRequest;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** {@code /performance/settings|rating-bands|reasons|approval-setup|permissions}: the setup screen. */
@RestController
@RequestMapping("/performance")
@RequiresModule("performance")
@ConditionalOnProperty(name = "app.modules.performance", havingValue = "true")
public class PerfSetupController {

    private final PerfSetup setup;
    private final PerfReasons reasons;
    private final PerfApprovalGrid grid;
    private final PerfPermissions permissions;

    public PerfSetupController(PerfSetup setup, PerfReasons reasons, PerfApprovalGrid grid, PerfPermissions permissions) {
        this.setup = setup;
        this.reasons = reasons;
        this.grid = grid;
        this.permissions = permissions;
    }

    @GetMapping("/settings")
    @RequirePermissions(Permissions.PERFORMANCE__CONFIGURE)
    public Map<String, Object> settings() {
        setup.ensure();
        return setup.getSettings();
    }

    @PutMapping("/settings")
    @RequirePermissions(Permissions.PERFORMANCE__CONFIGURE)
    public Map<String, Object> saveSettings(@Valid @RequestBody SettingsRequest b) {
        setup.ensure();
        return setup.saveSettings(b.toInput());
    }

    @GetMapping("/rating-bands")
    @RequirePermissions(value = {Permissions.PERFORMANCE__SELF, Permissions.PERFORMANCE__READ,
        Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL, Permissions.PERFORMANCE__CONFIGURE},
            anyOf = true)
    public List<Map<String, Object>> bands() {
        setup.ensure();
        return setup.listBands();
    }

    @PutMapping("/rating-bands")
    @RequirePermissions(Permissions.PERFORMANCE__CONFIGURE)
    public List<Map<String, Object>> saveBands(@Valid @RequestBody BandsRequest b) {
        setup.ensure();
        return setup.saveBands(b.toInput());
    }

    @GetMapping("/reasons")
    @RequirePermissions(value = {Permissions.PERFORMANCE__SELF, Permissions.PERFORMANCE__READ,
        Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL, Permissions.PERFORMANCE__APPROVE,
        Permissions.PERFORMANCE__CONFIGURE}, anyOf = true)
    public List<Map<String, Object>> reasons() {
        setup.ensure();
        return reasons.list();
    }

    /** The whole list; a reason that an evaluation uses is switched off instead of deleted. */
    @PutMapping("/reasons")
    @RequirePermissions(Permissions.PERFORMANCE__CONFIGURE)
    public List<Map<String, Object>> saveReasons(@Valid @RequestBody ReasonsRequest b) {
        setup.ensure();
        return reasons.save(b.toInput());
    }

    @GetMapping("/approval-setup")
    @RequirePermissions(Permissions.PERFORMANCE__CONFIGURE)
    public Map<String, Object> approvals() {
        setup.ensure();
        return grid.get();
    }

    /** Writes the same rules as the Approval Workflows screen, so it needs that permission too (APR-12). */
    @PutMapping("/approval-setup")
    @RequirePermissions({Permissions.PERFORMANCE__CONFIGURE, Permissions.APPROVALS__MANAGE})
    public Map<String, Object> saveApprovals(@Valid @RequestBody GridRequest b) {
        setup.ensure();
        return grid.save(b.toInput());
    }

    @GetMapping("/permissions")
    @RequirePermissions(Permissions.PERFORMANCE__CONFIGURE)
    public List<Map<String, Object>> permissions() {
        return permissions.list();
    }

    /** Changes the roles of Staff > Roles, so it needs that permission too (SEC-9). */
    @PatchMapping("/permissions")
    @RequirePermissions({Permissions.PERFORMANCE__CONFIGURE, Permissions.ROLE__UPDATE})
    public List<Map<String, Object>> changePermissions(@Valid @RequestBody PermissionsRequest b) {
        return permissions.save(b.toInput());
    }
}
