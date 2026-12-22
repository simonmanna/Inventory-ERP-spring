package com.inventoryerp.performance.application;

import com.inventoryerp.performance.spi.KpiUnit;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The words for stored values in reports and printed scorecards, as the screens say them in English. */
final class PerfWords {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    static final Map<String, String> LEVELS = Map.of("company", "Company", "department", "Department", "team", "Team",
            "employee", "Employee");

    static final Map<String, String> STATES = Map.of("draft", "Draft", "submitted", "Waiting for approval", "active",
            "Active", "review", "To be evaluated", "evaluated", "Evaluation waits for approval", "closed", "Closed",
            "cancelled", "Cancelled");

    static final Map<String, String> PROGRESS = Map.of("ahead", "Ahead", "on_track", "On track", "at_risk", "At risk",
            "behind", "Behind", "no_data", "No data", "too_early", "Too early");

    /** The period is over: a goal was met or missed. Before that it is ahead, on track, at risk or behind. */
    static final Set<String> OVER = Set.of("review", "evaluated", "closed");

    private PerfWords() {}

    /** Where a goal stands: its progress while the period runs, its result afterwards. */
    static String status(Object cardStatus, Object progress, BigDecimal achievement) {
        if (!OVER.contains(String.valueOf(cardStatus))) {
            return progress == null ? "" : PROGRESS.get((String) progress);
        }
        return achievement == null ? "No data" : achievement.compareTo(HUNDRED) >= 0 ? "Met" : "Missed";
    }

    /** A KPI with what it is limited to, so that two goals with the same KPI can be told apart. */
    static String kpi(Object name, Collection<String> filters, Object scope, Object level) {
        List<String> limits = new ArrayList<>(filters);
        if ("company".equals(scope) && !"company".equals(level)) {
            limits.add("whole company");
        }
        return limits.isEmpty() ? (String) name : name + " (" + String.join(", ", limits) + ")";
    }

    /** What stands behind a figure; nothing for a plain number. */
    static String unit(Object unit, Object label, String currency) {
        return switch (KpiUnit.of((String) unit)) {
            case MONEY -> currency;
            case NUMBER -> "";
            case PERCENT -> "%";
            case DAYS -> "days";
            case TIMES -> "×";
            case OTHER -> label == null ? "" : (String) label;
        };
    }
}
