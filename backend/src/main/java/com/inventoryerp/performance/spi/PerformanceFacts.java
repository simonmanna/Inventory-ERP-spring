package com.inventoryerp.performance.spi;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Scorecards as rows for the report centre (spec section 17, REP-1 to REP-5). Every row is something the reader could also
 * open on a screen, and every figure is a stored one. Rows are read with the rights of whoever is signed in, so a report
 * sent by e-mail follows the present rights of the person who scheduled it.
 */
public interface PerformanceFacts {

    /** No report has more rows; a longer one says so. */
    int MAX_ROWS = 10_000;

    /**
     * What a report is about; null or blank leaves a point open.
     *
     * @param from first and {@code to} last day: a scorecard counts when its period begins between them, a corrective action
     *     when it is due between them
     * @param state of the scorecard ({@code approved} for every state with targets in force), or of the action
     */
    record Filter(LocalDate from, LocalDate to, String periodType, String level, String departmentId, String teamId,
            String employeeId, String kpiId, String state) {}

    record Choice(String id, String name) {}

    /** @param rows one per owner and KPI, with the achievement of period {@code i} under {@code p<i>} */
    record Trends(List<String> periods, List<Map<String, Object>> rows) {}

    /** The company uses the module and the reader holds at least one of its permissions. */
    boolean available();

    /** {@code departmentId}, {@code teamId}, {@code employeeId}, {@code kpiId}: what the scorecards of this reader offer. */
    Map<String, List<Choice>> choices();

    /** One row for each scorecard, the newest period first. */
    List<Map<String, Object>> scorecards(Filter filter);

    /** One row for each goal of these scorecards. */
    List<Map<String, Object>> goals(Filter filter);

    /** The goals that closed scorecards missed, with the reason and what is done about it. */
    List<Map<String, Object>> missed(Filter filter);

    /** Corrective actions, the ones due first on top. */
    List<Map<String, Object>> actions(Filter filter);

    /**
     * The closed results of {@code periods} periods in a row, the last one over on {@code day}. Of the filter only level,
     * department, team, employee and KPI count.
     */
    Trends trends(String periodType, LocalDate day, int periods, Filter filter);
}
