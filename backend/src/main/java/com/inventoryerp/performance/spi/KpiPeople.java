package com.inventoryerp.performance.spi;

import java.time.LocalDate;
import java.util.List;

/**
 * Who counts for which department and team in a period (ORG-5). The hr module implements it; everything else about the
 * organisation is read from its tables.
 */
public interface KpiPeople {

    /**
     * Somebody employed on at least one day of the period.
     *
     * @param userId their login, null without one
     * @param departmentId the department they were in last during the period, may be null
     * @param teamIds the teams they were in last during the period
     */
    record Member(String employeeId, String userId, String departmentId, List<String> teamIds) {}

    List<Member> members(LocalDate from, LocalDate to);
}
