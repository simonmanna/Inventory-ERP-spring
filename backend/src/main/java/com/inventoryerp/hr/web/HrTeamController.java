package com.inventoryerp.hr.web;

import com.inventoryerp.hr.application.HrAttendanceCheckService;
import com.inventoryerp.hr.application.HrTeamService;
import com.inventoryerp.hr.application.HrTeamService.DaysInput;
import com.inventoryerp.hr.application.HrTeamService.MembersInput;
import com.inventoryerp.hr.application.HrTeamService.TeamInput;
import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.shared.web.PageResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Organisation teams and the attendance check list (ADR-S104, docs/spec/performance.md sections 3 and 7). Not part of
 * the Nest contract.
 */
@RestController
@RequestMapping("/hr")
@RequiresModule("hr")
@ConditionalOnProperty(name = "app.modules.hr", havingValue = "true")
@Validated
public class HrTeamController {

    private final HrTeamService teams;
    private final HrAttendanceCheckService attendance;

    public HrTeamController(HrTeamService teams, HrAttendanceCheckService attendance) {
        this.teams = teams;
        this.attendance = attendance;
    }

    /** Body of {@code POST /hr/teams} and {@code PUT /hr/teams/:id}: every field of the form. */
    public record TeamRequest(
            @Size(max = 30, message = "must be shorter than or equal to 30 characters") String code,
            @NotBlank(message = "should not be empty") @Size(max = 120, message = "must be shorter than or equal to 120"
                    + " characters") String name,
            @Size(max = 500, message = "must be shorter than or equal to 500 characters") String description,
            String departmentId,
            String leaderId,
            Boolean isActive) {

        TeamInput toInput() {
            return new TeamInput(code, name, description, departmentId, leaderId, isActive);
        }
    }

    /** Body of {@code POST /hr/teams/:id/members}. */
    public record MembersRequest(
            @NotEmpty(message = "should not be empty") @Size(max = 200, message = "must contain no more than 200 elements")
            List<@NotBlank(message = "should not be empty") String> employeeIds,
            LocalDate startDate) {}

    /** Body of {@code PUT /hr/teams/:id/members/:memberId}; both days are replaced. */
    public record DaysRequest(LocalDate startDate, LocalDate endDate) {}

    /** Body of {@code PUT /hr/attendance/performance-rules}. */
    public record RulesRequest(
            @NotNull(message = "must be a boolean value") Boolean noRecordIsAbsence,
            @NotNull(message = "must be a boolean value") Boolean shiftsUsed) {}

    // ---- teams ---------------------------------------------------------------------------------------------------

    @GetMapping("/teams")
    @RequirePermissions(Permissions.HR__READ)
    public PageResult<Map<String, Object>> list(@RequestParam(required = false) String search,
            @RequestParam(required = false) String departmentId, @RequestParam(required = false) Boolean isActive,
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "50") @Min(1) @Max(200) int pageSize) {
        return teams.list(search, departmentId, isActive, page, pageSize);
    }

    @GetMapping("/teams/{id}")
    @RequirePermissions(Permissions.HR__READ)
    public Map<String, Object> get(@PathVariable String id) {
        return teams.get(id);
    }

    @PostMapping("/teams")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.HR__EMPLOYEE)
    public Map<String, Object> create(@Valid @RequestBody TeamRequest dto) {
        return teams.create(dto.toInput());
    }

    @PutMapping("/teams/{id}")
    @RequirePermissions(Permissions.HR__EMPLOYEE)
    public Map<String, Object> update(@PathVariable String id, @Valid @RequestBody TeamRequest dto) {
        return teams.update(id, dto.toInput());
    }

    @DeleteMapping("/teams/{id}")
    @RequirePermissions(Permissions.HR__EMPLOYEE)
    public Map<String, Object> delete(@PathVariable String id) {
        return teams.delete(id);
    }

    @PostMapping("/teams/{id}/members")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.HR__EMPLOYEE)
    public Map<String, Object> addMembers(@PathVariable String id, @Valid @RequestBody MembersRequest dto) {
        return teams.addMembers(id, new MembersInput(dto.employeeIds(), dto.startDate()));
    }

    @PutMapping("/teams/{id}/members/{memberId}")
    @RequirePermissions(Permissions.HR__EMPLOYEE)
    public Map<String, Object> changeDays(@PathVariable String id, @PathVariable String memberId,
            @RequestBody DaysRequest dto) {
        return teams.changeDays(id, memberId, new DaysInput(dto.startDate(), dto.endDate()));
    }

    @DeleteMapping("/teams/{id}/members/{memberId}")
    @RequirePermissions(Permissions.HR__EMPLOYEE)
    public Map<String, Object> removeMember(@PathVariable String id, @PathVariable String memberId) {
        return teams.removeMember(id, memberId);
    }

    // ---- attendance as a performance figure ----------------------------------------------------------------------

    /** The check list of ATT-12; {@code noRecordIsAbsence} previews the other answer of ATT-5. */
    @GetMapping("/attendance/performance-summary")
    @RequirePermissions(Permissions.HR__ATTENDANCE)
    public Map<String, Object> attendanceList(@RequestParam LocalDate from, @RequestParam LocalDate to,
            @RequestParam(required = false) String departmentId, @RequestParam(required = false) String teamId,
            @RequestParam(required = false) String search, @RequestParam(required = false) Boolean noRecordIsAbsence) {
        return attendance.list(new HrAttendanceCheckService.Query(from, to, departmentId, teamId, search,
                noRecordIsAbsence));
    }

    /** One person day by day. */
    @GetMapping("/attendance/performance-summary/{employeeId}")
    @RequirePermissions(Permissions.HR__ATTENDANCE)
    public Map<String, Object> attendanceDays(@PathVariable String employeeId, @RequestParam LocalDate from,
            @RequestParam LocalDate to, @RequestParam(required = false) Boolean noRecordIsAbsence) {
        return attendance.days(employeeId, from, to, noRecordIsAbsence);
    }

    @GetMapping("/attendance/performance-rules")
    @RequirePermissions(Permissions.HR__ATTENDANCE)
    public Map<String, Object> attendanceRules() {
        return attendance.rules();
    }

    /** Confirms both answers (ATT-13). */
    @PutMapping("/attendance/performance-rules")
    @RequirePermissions(Permissions.HR__ATTENDANCE)
    public Map<String, Object> confirmAttendanceRules(@Valid @RequestBody RulesRequest dto) {
        return attendance.confirm(dto.noRecordIsAbsence(), dto.shiftsUsed());
    }
}
