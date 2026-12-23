package com.inventoryerp.accounting.application;

import com.inventoryerp.shared.web.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * ADR-S108, release switches of the financial migration, all off by default.
 *
 * <ul>
 * <li>{@code migration} ({@code OPENING_BALANCE_MIGRATION_ENABLED}): a company may set a cut-off date and enter its old
 * balances. While it is off, everything works as before. A migration that is already set up stays in force: its opening
 * entries keep their account and their balance date, they can still be read and reversed, and nothing new is entered.
 * <li>{@code declaredVat} ({@code OPENING_BALANCE_DECLARED_VAT_ENABLED}): an old advance may say that its VAT was
 * already declared. Needs the written approval of a tax accountant.
 * <li>{@code efrisTested} ({@code OPENING_BALANCE_EFRIS_TESTED}): a company that sends its invoices to EFRIS may start.
 * Needs the passed sandbox test.
 * </ul>
 */
@Component
public class OpeningMigrationSwitches {

    private volatile boolean migration;
    private volatile boolean declaredVat;
    private volatile boolean efrisTested;

    public OpeningMigrationSwitches(@Value("${app.opening-balances.migration-enabled:false}") boolean migration,
            @Value("${app.opening-balances.declared-vat-enabled:false}") boolean declaredVat,
            @Value("${app.opening-balances.efris-tested:false}") boolean efrisTested) {
        this.migration = migration;
        this.declaredVat = declaredVat;
        this.efrisTested = efrisTested;
    }

    public boolean migration() {
        return migration;
    }

    public boolean declaredVat() {
        return declaredVat;
    }

    public boolean efrisTested() {
        return efrisTested;
    }

    /** Refuse to set up a migration or to enter an old balance while the installation has the feature off. */
    public void requireMigration() {
        if (!migration) {
            throw ApiException.conflict("Moving old balances with a cut-off date is not switched on for this"
                    + " installation");
        }
    }

    /** For tests; production code never calls this. */
    public void set(boolean migration, boolean declaredVat, boolean efrisTested) {
        this.migration = migration;
        this.declaredVat = declaredVat;
        this.efrisTested = efrisTested;
    }
}
