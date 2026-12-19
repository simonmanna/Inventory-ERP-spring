package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.pos.application.PosReceiptsService;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** POS readiness W5: a receipt header prints only the address and phone lines that hold something. */
class PosReceiptHeaderTest {

    @Test
    @DisplayName("a company without address or phone gets no empty line and no bare phone label")
    void emptyHeaderPrintsNothing() {
        assertThat(PosReceiptsService.contactLines(null, "Tel: ")).isEmpty();
        Map<String, Object> blank = new LinkedHashMap<>();
        blank.put("addressLine1", "");
        blank.put("addressLine2", "   ");
        blank.put("phone", null);
        assertThat(PosReceiptsService.contactLines(blank, "Tel: ")).isEmpty();
    }

    @Test
    @DisplayName("the lines that are filled in print in order, the phone with its label")
    void filledLinesPrintInOrder() {
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("addressLine1", " Plot 1 Kampala Road ");
        header.put("addressLine2", "Kampala");
        header.put("phone", "+256 700 000000");
        assertThat(PosReceiptsService.contactLines(header, "Tel: "))
                .containsExactly("Plot 1 Kampala Road", "Kampala", "Tel: +256 700 000000");
        header.put("addressLine2", "");
        assertThat(PosReceiptsService.contactLines(header, "Telephone: "))
                .containsExactly("Plot 1 Kampala Road", "Telephone: +256 700 000000");
        header.remove("addressLine1");
        header.put("phone", "");
        assertThat(PosReceiptsService.contactLines(header, "Tel: ")).isEmpty();
    }
}
