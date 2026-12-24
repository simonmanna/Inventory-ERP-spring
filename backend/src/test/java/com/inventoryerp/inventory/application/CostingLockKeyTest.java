package com.inventoryerp.inventory.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.InventoryValuationService;
import org.junit.jupiter.api.Test;

/** INV-prod A9 (review): accounting's transit-account check waits on the very key every stock move holds. */
class CostingLockKeyTest {

    @Test
    void accountingTakesTheOrganisationKeyOfTheStockMoves() {
        assertThat(InventoryValuationService.organisationCostingLockKey("org-1"))
                .isEqualTo(StockService.costingLockKey("org-1", null));
    }
}
