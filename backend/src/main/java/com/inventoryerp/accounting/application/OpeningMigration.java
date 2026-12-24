package com.inventoryerp.accounting.application;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

/**
 * ADR-S108: a company's move from its old books, as stored ({@code OpeningBalanceMigration}, one per company).
 *
 * @param cutOffDate the first day in the ERP: everything before 00:00 on it belongs to the old system
 * @param status {@code open} or {@code finished}
 * @param round 1, and one more each time a finished migration is opened again
 * @param equityAccountId Opening Balance Equity, the other side of every opening entry
 * @param journalCode the journal of the opening entries
 */
public record OpeningMigration(String id, LocalDate cutOffDate, String status, int round, String equityAccountId,
        String journalCode) {

    public static final String OPEN = "open";

    public boolean isOpen() {
        return OPEN.equals(status);
    }

    /** The position its opening entries describe: 00:00 on the cut-off date in the company's zone. */
    public Instant balanceDate(ZoneId zone) {
        return AccountingDay.start(cutOffDate, zone);
    }
}
