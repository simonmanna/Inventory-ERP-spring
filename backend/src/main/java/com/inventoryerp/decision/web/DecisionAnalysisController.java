package com.inventoryerp.decision.web;

import com.inventoryerp.decision.application.DcAnalysisService;
import com.inventoryerp.decision.application.DcJobs;
import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Goal seek, sensitivity, Monte Carlo and capital allocation (ADR-S107 DC-6). Nothing here posts or stores a plan. */
@RestController
@RequestMapping("/decision/analysis")
@RequiresModule("decision")
public class DecisionAnalysisController {

    public record Lever(@NotBlank String type, Double min, Double max, Double delta, Double elasticity) {}

    /** Body of {@code POST /decision/analysis/goal-seek}. */
    public record GoalSeek(@Size(max = 20) String metric, @NotNull BigDecimal target, @Min(1) @Max(60) Integer
            horizonMonths, @NotEmpty @Size(max = 5) List<@Valid Lever> levers) {}

    /** Body of {@code POST /decision/analysis/sensitivity}. */
    public record Sensitivity(@Size(max = 20) String metric, @Min(1) @Max(60) Integer horizonMonths,
            @NotEmpty @Size(max = 5) List<@Valid Lever> levers) {}

    public record Variable(@NotBlank String key, @NotBlank String dist, Double min, Double mode, Double max,
            Double mean, Double sd, @Size(max = 50) double[] values, @Size(max = 50) double[] probs,
            Double elasticity) {}

    /** Body of {@code POST /decision/analysis/monte-carlo}. */
    public record MonteCarlo(@Size(max = 20) String metric, @Min(1) @Max(60) Integer horizonMonths, @Min(100)
            @Max(10000) Integer iterations, Long seed, @NotEmpty @Size(max = 10) List<@Valid Variable> variables,
            @Size(max = 10) double[][] correlations) {}

    public record Option(@NotBlank @Size(max = 40) String key, @Size(max = 120) String label,
            @NotEmpty @Size(max = 20) List<double[]> curve, Double min, Double max, @DecimalMin("0") @DecimalMax("1")
            Double downside) {}

    /** Body of {@code POST /decision/analysis/allocation}. */
    public record Allocate(@NotNull BigDecimal capital, BigDecimal step, Boolean useCash, BigDecimal p10Floor,
            @NotEmpty @Size(max = 12) List<@Valid Option> options) {}

    private final DcAnalysisService analysis;
    private final DcJobs jobs;

    public DecisionAnalysisController(DcAnalysisService analysis, DcJobs jobs) {
        this.analysis = analysis;
        this.jobs = jobs;
    }

    @PostMapping("/goal-seek")
    @RequirePermissions({Permissions.DECISION__FINANCE, Permissions.DECISION__SIMULATE})
    public DcAnalysisService.GoalSeekResult goalSeek(@Valid @RequestBody GoalSeek b) {
        return analysis.goalSeek(b.metric(), b.target(), b.horizonMonths(), levers(b.levers()));
    }

    @PostMapping("/sensitivity")
    @RequirePermissions({Permissions.DECISION__FINANCE, Permissions.DECISION__SIMULATE})
    public DcAnalysisService.Sensitivity sensitivity(@Valid @RequestBody Sensitivity b) {
        return analysis.sensitivity(b.metric(), b.horizonMonths(), levers(b.levers()));
    }

    @PostMapping("/monte-carlo")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @RequirePermissions({Permissions.DECISION__FINANCE, Permissions.DECISION__SIMULATE})
    public DcJobs.Job monteCarlo(@Valid @RequestBody MonteCarlo b) {
        return analysis.requestMonteCarlo(b.metric(), b.horizonMonths(), b.iterations(), b.seed(), b.variables()
                .stream().map(v -> new DcAnalysisService.Variable(v.key(), v.dist(), v.min(), v.mode(), v.max(), v
                        .mean(), v.sd(), v.values(), v.probs(), v.elasticity())).toList(), b.correlations());
    }

    /** The latest Monte Carlo job (queued, running, done with its result, or failed); null when none ran. */
    @GetMapping("/monte-carlo")
    @RequirePermissions(Permissions.DECISION__FINANCE)
    public DcJobs.Job lastMonteCarlo() {
        return jobs.latest(DcAnalysisService.KIND);
    }

    @PostMapping("/allocation")
    @RequirePermissions({Permissions.DECISION__FINANCE, Permissions.DECISION__SIMULATE})
    public DcAnalysisService.Allocation allocate(@Valid @RequestBody Allocate b) {
        return analysis.allocate(b.capital(), b.step(), Boolean.TRUE.equals(b.useCash()), b.p10Floor(), b.options()
                .stream().map(o -> new DcAnalysisService.AllocationOption(o.key(), o.label(), o.curve(), o.min(), o
                        .max(), o.downside())).toList());
    }

    private static List<DcAnalysisService.LeverInput> levers(List<Lever> in) {
        return in.stream().map(l -> new DcAnalysisService.LeverInput(l.type(), l.min(), l.max(), l.delta(), l
                .elasticity())).toList();
    }
}
