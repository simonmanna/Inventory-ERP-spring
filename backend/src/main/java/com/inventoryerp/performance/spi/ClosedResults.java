package com.inventoryerp.performance.spi;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * The closed scorecards of an employee, for the goal score of an appraisal (HRA-2 to HRA-5). Called in the company's
 * tenant scope; who may see the appraisal is the caller's business.
 */
public interface ClosedResults {

    /** One closed scorecard; another {@code revision} later means that it was reopened in between. */
    record Card(String scorecardId, int revision, LocalDate startDate, LocalDate endDate, BigDecimal overall) {}

    /**
     * @param periods how many periods of the type lie inside the days asked for
     * @param average the plain average of the overall results with one decimal; null without any
     * @param rating the band of the average and its {@code score}; null without an average
     */
    record Summary(int periods, List<Card> cards, BigDecimal average, String rating, Integer score) {}

    /** Whether the company uses the module. */
    boolean available();

    /** The scorecards of {@code periodType} whose whole period lies between the two days. */
    Summary of(String employeeId, String periodType, LocalDate from, LocalDate to);
}
