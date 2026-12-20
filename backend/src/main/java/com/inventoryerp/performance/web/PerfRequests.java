package com.inventoryerp.performance.web;

import com.inventoryerp.performance.application.PerfApprovalGrid.CellInput;
import com.inventoryerp.performance.application.PerfApprovalGrid.StepInput;
import com.inventoryerp.performance.application.PerfActionService.ActionInput;
import com.inventoryerp.performance.application.PerfEntryService.EntryInput;
import com.inventoryerp.performance.application.PerfEvaluationService.Judgement;
import com.inventoryerp.performance.application.PerfPlanningService.Share;
import com.inventoryerp.performance.application.PerfReasons.ReasonInput;
import com.inventoryerp.performance.application.PerfScorecardService.GoalInput;
import com.inventoryerp.performance.application.PerfScorecardService.SourceInput;
import com.inventoryerp.performance.application.PerfKpiService.KpiInput;
import com.inventoryerp.performance.application.PerfPermissions.RoleInput;
import com.inventoryerp.performance.application.PerfSetup.Band;
import com.inventoryerp.performance.application.PerfSetup.SettingsInput;
import com.inventoryerp.shared.validation.OneOf;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** Request bodies of the performance routes (docs/spec/performance.md section 17). */
final class PerfRequests {

    static final String LEVEL = "must be one of the following values: company, department, team, employee";
    static final String PERIOD = "must be one of the following values: week, month, quarter, year";
    private static final String EMPTY = "should not be empty";
    private static final String NUMBER = "must be a number with at most 14 digits and 6 decimals";

    private PerfRequests() {}

    /** One goal: a new one without {@code id}. Target and weight may be missing while the scorecard is a draft. */
    record GoalRequest(
            String id,
            @NotBlank(message = EMPTY) String kpiId,
            @OneOf(value = {"people", "company"}, message = "must be one of the following values: people, company") String scope,
            @Size(max = 6, message = "must contain no more than 6 elements") Map<String, String> filters,
            @Size(max = 2000, message = "must be shorter than or equal to 2000 characters") String expectation,
            @Digits(integer = 14, fraction = 6, message = NUMBER) BigDecimal target,
            BigDecimal weight,
            Boolean rollUp,
            @Valid SourceRequest source) {

        GoalInput toInput() {
            return new GoalInput(id, kpiId, scope, filters, expectation, target, weight, Boolean.TRUE.equals(rollUp),
                    source == null ? null : new SourceInput(source.kind(), source.id()));
        }

        static List<GoalInput> inputs(List<GoalRequest> goals) {
            return goals == null ? null : goals.stream().map(GoalRequest::toInput).toList();
        }
    }

    /** Where a target was copied from (LIF-11); left out when somebody typed it in. */
    record SourceRequest(
            @NotNull(message = EMPTY) @OneOf(value = {"sales_target", "budget"},
                    message = "must be one of the following values: sales_target, budget") String kind,
            @NotBlank(message = EMPTY) String id) {}

    /** {@code date} is any day of the period; {@code ownerId} is left out for the company. */
    record CreateRequest(
            @NotNull(message = LEVEL) @OneOf(value = {"company", "department", "team", "employee"}, message = LEVEL)
            String level,
            String ownerId,
            @NotNull(message = PERIOD) @OneOf(value = {"week", "month", "quarter", "year"}, message = PERIOD)
            String periodType,
            @NotNull(message = "must be a date") LocalDate date,
            @Size(max = 4000, message = "must be shorter than or equal to 4000 characters") String expectations,
            @Valid List<GoalRequest> goals) {}

    /** The whole draft; {@code goals} replaces the list. {@code version} is the one the form was opened with (LIF-9). */
    record UpdateRequest(
            @NotNull(message = EMPTY) Integer version,
            @Size(max = 4000, message = "must be shorter than or equal to 4000 characters") String expectations,
            @Valid List<GoalRequest> goals) {}

    record VersionRequest(@NotNull(message = EMPTY) Integer version) {}

    record WithdrawRequest(
            @NotNull(message = EMPTY) Integer version,
            @Size(max = 2000, message = "must be shorter than or equal to 2000 characters") String reason) {}

    record ReasonRequest(
            @NotNull(message = EMPTY) Integer version,
            @NotBlank(message = EMPTY) @Size(max = 2000, message = "must be shorter than or equal to 2000 characters")
            String reason) {}

    record TargetChangeRequest(
            @NotNull(message = EMPTY) Integer version,
            @NotBlank(message = EMPTY) @Size(max = 2000, message = "must be shorter than or equal to 2000 characters")
            String reason,
            @NotEmpty(message = EMPTY) @Valid List<GoalRequest> goals) {}

    /** What the manager wrote (EVA-2, EVA-4); it may be incomplete until it is submitted. */
    record EvaluationRequest(
            @NotNull(message = EMPTY) Integer version,
            @Size(max = 4000, message = "must be shorter than or equal to 4000 characters") String summary,
            @Size(max = 20, message = "must contain no more than 20 elements") @Valid List<JudgementRequest> goals) {

        List<Judgement> judgements() {
            return goals == null ? List.of() : goals.stream().map(g -> new Judgement(g.goalId(), blank(g.reasonId()),
                    g.explanation(), g.noActionNote())).toList();
        }

        private static String blank(String id) {
            return id == null || id.isBlank() ? null : id;
        }
    }

    record JudgementRequest(
            @NotBlank(message = EMPTY) String goalId,
            String reasonId,
            @Size(max = 2000, message = "must be shorter than or equal to 2000 characters") String explanation,
            @Size(max = 2000, message = "must be shorter than or equal to 2000 characters")
            String noActionNote) {}

    record CommentRequest(
            @Size(max = 4000, message = "must be shorter than or equal to 4000 characters") String comment) {}

    /** LIF-10: the shares of a goal that is handed down. */
    record HandDownRequest(@NotEmpty(message = EMPTY) @Size(max = 200, message = "must contain no more than 200 elements")
            @Valid List<ShareRequest> targets) {

        List<Share> shares() {
            return targets.stream().map(t -> new Share(t.level(), t.ownerId(), t.target(), t.weight())).toList();
        }
    }

    record ShareRequest(
            @NotNull(message = LEVEL) @OneOf(value = {"department", "team", "employee"},
                    message = "must be one of the following values: department, team, employee") String level,
            @NotBlank(message = EMPTY) String ownerId,
            @NotNull(message = EMPTY) @Digits(integer = 14, fraction = 6, message = NUMBER) BigDecimal target,
            BigDecimal weight) {}

    record ActionRequest(
            @NotBlank(message = EMPTY) String goalId,
            @NotBlank(message = EMPTY) @Size(max = 300, message = "must be shorter than or equal to 300 characters")
            String title,
            @NotBlank(message = EMPTY) String ownerId,
            @NotNull(message = "must be a date") LocalDate dueDate) {

        ActionInput toInput() {
            return new ActionInput(title, ownerId, dueDate, null, null);
        }
    }

    /** Only what changes; {@code note} says what came out of it, or why it was cancelled. */
    record ActionChangeRequest(
            @Pattern(regexp = "(?s).*\\S.*", message = EMPTY)
            @Size(max = 300, message = "must be shorter than or equal to 300 characters") String title,
            String ownerId,
            LocalDate dueDate,
            @OneOf(value = {"open", "done", "cancelled"}, message = "must be one of the following values: open, done,"
                    + " cancelled") String status,
            @Size(max = 2000, message = "must be shorter than or equal to 2000 characters") String note) {

        ActionInput toInput() {
            return new ActionInput(title, ownerId, dueDate, status, note);
        }
    }

    /** The whole list of EVA-3, in its order. */
    record ReasonsRequest(@NotEmpty(message = EMPTY) @Size(max = 50, message = "must contain no more than 50 elements")
            @Valid List<ReasonItem> reasons) {

        List<ReasonInput> toInput() {
            return reasons.stream().map(r -> new ReasonInput(r.id(), r.name(), r.isActive() == null || r.isActive()))
                    .toList();
        }
    }

    record ReasonItem(
            String id,
            @NotBlank(message = EMPTY) @Size(max = 80, message = "must be shorter than or equal to 80 characters")
            String name,
            Boolean isActive) {}

    /** A typed-in figure; {@code whole} is the second part of an average, ratio or difference. */
    record EntryRequest(
            @NotNull(message = "must be a date") LocalDate date,
            @NotNull(message = EMPTY) @Digits(integer = 14, fraction = 6, message = NUMBER) BigDecimal part,
            @Digits(integer = 14, fraction = 6, message = NUMBER) BigDecimal whole,
            @Size(max = 1000, message = "must be shorter than or equal to 1000 characters") String note) {

        EntryInput toInput() {
            return new EntryInput(date, part, whole, note);
        }
    }

    /** The whole KPI form; a limit left out takes the default of CAL-9. */
    record KpiRequest(
            @Size(max = 40, message = "must be shorter than or equal to 40 characters") String code,
            @NotBlank(message = EMPTY) @Size(max = 120, message = "must be shorter than or equal to 120 characters")
            String name,
            @Size(max = 1000, message = "must be shorter than or equal to 1000 characters") String description,
            @NotBlank(message = EMPTY) @Size(max = 60, message = "must be shorter than or equal to 60 characters")
            String area,
            @NotNull(message = EMPTY) @OneOf(value = {"sum", "count", "average", "ratio", "difference", "closing"},
                    message = "must be one of the following values: sum, count, average, ratio, difference, closing")
            String method,
            @NotNull(message = EMPTY) @OneOf(value = {"money", "number", "percent", "days", "times", "other"},
                    message = "must be one of the following values: money, number, percent, days, times, other")
            String unit,
            @Size(max = 30, message = "must be shorter than or equal to 30 characters") String unitLabel,
            Boolean lowerIsBetter,
            @OneOf(value = {"week", "month", "quarter", "year"}, message = PERIOD) String minPeriod,
            @Digits(integer = 14, fraction = 6, message = NUMBER) BigDecimal defaultTarget,
            @DecimalMin(value = "0", inclusive = false, message = "must be above 0")
            @DecimalMax(value = "100", message = "must be at most 100")
            @Digits(integer = 3, fraction = 2, message = "must have at most 2 decimals") BigDecimal defaultWeight,
            String ownerId,
            @Digits(integer = 4, fraction = 2, message = "must have at most 2 decimals") BigDecimal aheadLimit,
            @Digits(integer = 4, fraction = 2, message = "must have at most 2 decimals") BigDecimal onTrackLimit,
            @Digits(integer = 4, fraction = 2, message = "must have at most 2 decimals") BigDecimal atRiskLimit,
            Boolean isActive) {

        KpiInput toInput() {
            return new KpiInput(code, name, description, area, method, unit, unitLabel, Boolean.TRUE.equals(lowerIsBetter),
                    minPeriod == null ? "week" : minPeriod, defaultTarget, defaultWeight, ownerId, or(aheadLimit, 110),
                    or(onTrackLimit, 90), or(atRiskLimit, 70), isActive == null || isActive);
        }

        private static BigDecimal or(BigDecimal v, int fallback) {
            return v == null ? BigDecimal.valueOf(fallback) : v;
        }
    }

    /** {@code firstWeekday}: 1 is Monday, 7 is Sunday. */
    record SettingsRequest(
            @NotNull(message = EMPTY) @Min(value = 1, message = "must be between 1 and 7")
            @Max(value = 7, message = "must be between 1 and 7") Integer firstWeekday,
            @NotNull(message = EMPTY) @DecimalMin(value = "100", message = "must be at least 100")
            @DecimalMax(value = "1000", message = "must be at most 1000") BigDecimal achievementCap,
            @NotNull(message = EMPTY) @DecimalMin(value = "0", message = "must be at least 0")
            @DecimalMax(value = "100", message = "must be at most 100") BigDecimal actionBelow,
            @NotNull(message = EMPTY) @Min(value = 1, message = "must be between 1 and 90")
            @Max(value = 90, message = "must be between 1 and 90") Integer entryReminderDays,
            @NotNull(message = EMPTY) @Min(value = 1, message = "must be between 1 and 90")
            @Max(value = 90, message = "must be between 1 and 90") Integer evaluationReminderDays,
            @NotNull(message = EMPTY) @Min(value = 2, message = "must be between 2 and 12")
            @Max(value = 12, message = "must be between 2 and 12") Integer trendPeriods,
            @NotNull(message = EMPTY) @DecimalMin(value = "0.1", message = "must be between 0.1 and 100")
            @DecimalMax(value = "100", message = "must be between 0.1 and 100") BigDecimal trendPoints,
            String generalManagerId) {

        SettingsInput toInput() {
            return new SettingsInput(firstWeekday, achievementCap, actionBelow, entryReminderDays, evaluationReminderDays,
                    trendPeriods, trendPoints, generalManagerId);
        }
    }

    record BandsRequest(@NotEmpty(message = EMPTY) @Size(max = 10, message = "must contain no more than 10 elements")
            @Valid List<BandRequest> bands) {

        List<Band> toInput() {
            return bands.stream().map(b -> new Band(b.name(), b.lowerLimit(), b.score())).toList();
        }
    }

    record BandRequest(
            @NotBlank(message = EMPTY) @Size(max = 60, message = "must be shorter than or equal to 60 characters")
            String name,
            @NotNull(message = EMPTY) @DecimalMin(value = "0", message = "must be at least 0")
            @Digits(integer = 4, fraction = 1, message = "must have at most 1 decimal") BigDecimal lowerLimit,
            @NotNull(message = EMPTY) @Min(value = 1, message = "must be between 1 and 5")
            @Max(value = 5, message = "must be between 1 and 5") Integer score) {}

    record GridRequest(@NotEmpty(message = EMPTY) @Size(max = 12, message = "must contain no more than 12 elements")
            @Valid List<CellRequest> cells) {

        List<CellInput> toInput() {
            return cells.stream().map(c -> new CellInput(c.level(), c.entityType(), c.steps().stream()
                    .map(s -> new StepInput(s.approver(), s.roleIds() == null ? List.of() : s.roleIds(),
                            s.userIds() == null ? List.of() : s.userIds(), s.requiredCount() == null ? 1
                            : s.requiredCount())).toList())).toList();
        }
    }

    record PermissionsRequest(@NotEmpty(message = EMPTY) @Size(max = 200, message = "must contain no more than 200 elements")
            @Valid List<RolePermissionsRequest> roles) {

        List<RoleInput> toInput() {
            return roles.stream().map(r -> new RoleInput(r.id(), r.add() == null ? List.of() : r.add(),
                    r.remove() == null ? List.of() : r.remove())).toList();
        }
    }

    /** The permissions of this module the role gets and loses; the ones not named stay as they are. */
    record RolePermissionsRequest(@NotBlank(message = EMPTY) String id,
            @Size(max = 20, message = "must contain no more than 20 elements") List<@NotNull(message = EMPTY) String> add,
            @Size(max = 20, message = "must contain no more than 20 elements") List<@NotNull(message = EMPTY) String> remove) {}

    /** One cell of the approval grid; no steps means "To be chosen" (APR-13). */
    record CellRequest(
            @NotNull(message = LEVEL) @OneOf(value = {"company", "department", "team", "employee"}, message = LEVEL)
            String level,
            @NotBlank(message = EMPTY) String entityType,
            @NotNull(message = EMPTY) @Size(max = 10, message = "must contain no more than 10 elements")
            @Valid List<StepRequest> steps) {}

    record StepRequest(
            @NotNull(message = EMPTY) @OneOf(value = {"department_manager", "line_manager", "role", "user", "permission"},
                    message = "must be one of the following values: department_manager, line_manager, role, user, permission")
            String approver,
            List<String> roleIds,
            List<String> userIds,
            @Min(value = 1, message = "must be between 1 and 10") @Max(value = 10, message = "must be between 1 and 10")
            Integer requiredCount) {}
}
