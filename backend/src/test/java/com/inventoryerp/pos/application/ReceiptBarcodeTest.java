package com.inventoryerp.pos.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.zxing.common.BitArray;
import com.google.zxing.oned.Code128Reader;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The barcode at the foot of a shop's receipt (docs/spec/pos-retail.md "Till rehearsal"). */
class ReceiptBarcodeTest {

    /** The bars as a scanner sees them, ten blank modules on each side as on the paper. */
    static BitArray bars(String svg) {
        Matcher box = Pattern.compile("viewBox=\"0 0 (\\d+) 1\"").matcher(svg);
        assertThat(box.find()).isTrue();
        BitArray row = new BitArray(Integer.parseInt(box.group(1)) + 20);
        Matcher bar = Pattern.compile("M(\\d+) 0h(\\d+)v1h-\\2z").matcher(svg);
        while (bar.find()) {
            for (int i = 0; i < Integer.parseInt(bar.group(2)); i++) {
                row.set(10 + Integer.parseInt(bar.group(1)) + i);
            }
        }
        return row;
    }

    @Test
    @DisplayName("a scanner reads the receipt number back from the printed bars")
    void readsBack() throws Exception {
        for (String number : new String[] {"INV-2026-000009", "INV-2026-000009-R1", "POS/26 1204.7", "7"}) {
            assertThat(new Code128Reader().decodeRow(0, bars(ReceiptBarcode.svg(number)), null).getText()).isEqualTo(number);
        }
    }

    @Test
    @DisplayName("it fits the paper, and a number it cannot carry prints no bars")
    void fitsOrStaysAway() {
        Matcher width = Pattern.compile("width:(\\d+)\\.(\\d\\d)mm").matcher(ReceiptBarcode.svg("INV-2026-000009"));
        assertThat(width.find()).isTrue();
        assertThat(Integer.parseInt(width.group(1))).isBetween(30, 70);
        assertThat(ReceiptBarcode.svg("A".repeat(40))).contains("width:70.00mm");
        assertThat(ReceiptBarcode.svg(null)).isEmpty();
        assertThat(ReceiptBarcode.svg("")).isEmpty();
        assertThat(ReceiptBarcode.svg("<script>\"&")).isEmpty();
    }
}
