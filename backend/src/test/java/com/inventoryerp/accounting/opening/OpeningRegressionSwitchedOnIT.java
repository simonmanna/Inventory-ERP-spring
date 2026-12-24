package com.inventoryerp.accounting.opening;

import com.inventoryerp.accounting.application.OpeningMigrationSwitches;
import org.junit.jupiter.api.AfterAll;
import org.springframework.beans.factory.annotation.Autowired;

/** ADR-S108: the cases while the installation allows migrations, in companies that have not set a cut-off date. */
class OpeningRegressionSwitchedOnIT extends OpeningRegressionCases {

    @Autowired
    OpeningMigrationSwitches switches;

    @Override
    protected void situation() {
        switches.set(true, true, true);
    }

    @AfterAll
    void switchOff() {
        switches.set(false, false, false);
    }
}
