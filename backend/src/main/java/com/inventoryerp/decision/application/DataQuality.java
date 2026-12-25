package com.inventoryerp.decision.application;

import java.util.List;

/**
 * The result of the data-quality checks (DC-DQ-1..9): a grade and the findings behind it. Grade (DC-DQ-9): D with any
 * critical finding, C with two or more warnings, B with one warning, else A. Every later phase reads it: a forecast on
 * grade D data is withheld, on grade C labelled low reliability.
 *
 * @param historyMonths months of the window that carry at least one posted entry
 */
public record DataQuality(String grade, int historyMonths, List<Finding> findings) {

    /**
     * One check that found something. {@code severity} is {@code info}, {@code warning} or {@code critical};
     * {@code count} is how many records or months are concerned; {@code detail} names them where that helps.
     */
    public record Finding(String code, String severity, String message, long count, List<String> detail) {}

    static String grade(List<Finding> findings) {
        if (findings.stream().anyMatch(f -> "critical".equals(f.severity()))) {
            return "D";
        }
        long warnings = findings.stream().filter(f -> "warning".equals(f.severity())).count();
        return warnings >= 2 ? "C" : warnings == 1 ? "B" : "A";
    }
}
