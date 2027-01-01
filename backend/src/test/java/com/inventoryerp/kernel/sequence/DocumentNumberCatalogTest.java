package com.inventoryerp.kernel.sequence;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DocumentNumberCatalogTest {

    @Test
    @DisplayName("a counter that restarts every year has the year in its number, or the numbers would repeat")
    void yearlyNumbersCarryTheYear() {
        assertThat(DocumentNumberCatalog.entries()).filteredOn(DocumentNumberCatalog.Entry::yearly).isNotEmpty()
                .allSatisfy(e -> assertThat(e.defaultPrefix()).as(e.key()).contains("{YYYY}"));
    }
}
