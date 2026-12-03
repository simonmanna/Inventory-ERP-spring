package com.inventoryerp.lossprevention.web;

import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.lossprevention.application.LpCommands.ReportQuery;
import com.inventoryerp.lossprevention.application.LpCorrelationReplayService;
import com.inventoryerp.lossprevention.application.LpCorrelationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * AI-4 (ADR-S102): {@code /loss-prevention/correlation} in shadow mode — correlations, the comparison with the
 * engine's findings, POS-to-Service compliance with its coverage, and the replay regression a switch-over needs.
 */
@RestController
@RequestMapping("/loss-prevention/correlation")
@RequiresModule("loss-prevention")
@ConditionalOnProperty(name = "app.modules.lossprevention", havingValue = "true")
public class LossPreventionCorrelationController {

    public record RunRequest(@NotNull(message = "branchId is required") @Size(max = 100) String branchId,
            @NotNull(message = "businessDate is required") String businessDate) {}

    /** A replay period; both dates default as in the reports (the last 30 days). */
    public record ReplayRequest(@Size(max = 10) String from, @Size(max = 10) String to,
            @Size(max = 100) String branchId) {}

    private final LpCorrelationService correlation;
    private final LpCorrelationReplayService replay;

    public LossPreventionCorrelationController(LpCorrelationService correlation, LpCorrelationReplayService replay) {
        this.correlation = correlation;
        this.replay = replay;
    }

    @GetMapping
    @RequirePermissions(Permissions.LOSS_PREVENTION__INVESTIGATE)
    public Map<String, Object> list(@RequestParam(required = false) String from,
            @RequestParam(required = false) String to, @RequestParam(required = false) String branchId,
            @RequestParam(required = false) String status, @RequestParam(required = false) String type) {
        return correlation.list(new ReportQuery(from, to, branchId), status, type);
    }

    @PostMapping("/run")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.LOSS_PREVENTION__CONFIGURE)
    public Map<String, Object> run(@Valid @RequestBody RunRequest dto) {
        return correlation.run(dto.branchId(), dto.businessDate());
    }

    @GetMapping("/compare")
    @RequirePermissions(Permissions.LOSS_PREVENTION__VIEW)
    public Map<String, Object> compare(@RequestParam(required = false) String from,
            @RequestParam(required = false) String to, @RequestParam(required = false) String branchId) {
        return correlation.compare(new ReportQuery(from, to, branchId));
    }

    @GetMapping("/compliance")
    @RequirePermissions(Permissions.LOSS_PREVENTION__VIEW)
    public Map<String, Object> compliance(@RequestParam(required = false) String from,
            @RequestParam(required = false) String to, @RequestParam(required = false) String branchId) {
        return correlation.compliance(new ReportQuery(from, to, branchId));
    }

    @PostMapping("/replay")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.LOSS_PREVENTION__CONFIGURE)
    public Map<String, Object> replay(@Valid @RequestBody ReplayRequest dto) {
        return replay.replay(new ReportQuery(dto.from(), dto.to(), dto.branchId()));
    }

    @GetMapping("/replay")
    @RequirePermissions(Permissions.LOSS_PREVENTION__VIEW)
    public Map<String, Object> replays() {
        return replay.list();
    }

    @GetMapping("/replay/{id}")
    @RequirePermissions(Permissions.LOSS_PREVENTION__VIEW)
    public Map<String, Object> replayRun(@PathVariable String id) {
        return replay.get(id);
    }
}
