package com.inventoryerp.performance.application;

import com.inventoryerp.performance.application.PerfAccess.Condition;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Which scorecards a page or a report is about; null or blank leaves a point open. A scorecard belongs to the days in which
 * its period begins.
 *
 * @param departmentId the department itself, its teams and its employees
 * @param teamId the team itself and everybody who was in it during the period
 */
record PerfSelection(LocalDate from, LocalDate to, String periodType, String level, String ownerId, String departmentId,
        String teamId, String employeeId) {

    /** As a condition on rows of {@link PerfScorecards#NAMES} called {@code s}. */
    Condition condition() {
        StringBuilder sql = new StringBuilder("TRUE");
        List<Object> params = new ArrayList<>();
        and(sql, params, "s.\"startDate\" >= ?", from);
        and(sql, params, "s.\"startDate\" <= ?", to);
        and(sql, params, "s.\"periodType\" = ?", periodType);
        and(sql, params, "s.level = ?", level);
        and(sql, params, "s.\"ownerId\" = ?", ownerId);
        and(sql, params, "s.\"ownerDepartmentId\" = ?", departmentId);
        and(sql, params, "(s.\"teamId\" = ? OR EXISTS (SELECT 1 FROM \"HrTeamMember\" m WHERE m.\"teamId\" = ? AND"
                + " m.\"employeeId\" = s.\"employeeId\" AND COALESCE(m.\"startDate\", s.\"startDate\") <= s.\"endDate\" AND"
                + " COALESCE(m.\"endDate\", s.\"endDate\") >= s.\"startDate\"))", teamId);
        and(sql, params, "s.\"employeeId\" = ?", employeeId);
        return new Condition(sql.toString(), params);
    }

    private static void and(StringBuilder sql, List<Object> params, String condition, Object value) {
        if (value != null && !value.toString().isBlank()) {
            sql.append(" AND ").append(condition);
            condition.chars().filter(c -> c == '?').forEach(c -> params.add(value instanceof String s ? s.trim() : value));
        }
    }
}
