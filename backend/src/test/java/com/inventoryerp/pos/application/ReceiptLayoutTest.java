package com.inventoryerp.pos.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The item rows of a printed receipt (docs/spec/pos-retail.md "Receipt"). */
class ReceiptLayoutTest {

    static final ReceiptLayout.Columns TICKET = new ReceiptLayout.Columns(1, 3, 22, 8, 10);

    static Map<String, Object> line(String description, String quantity, String unitPrice, String discountPercent) {
        Map<String, Object> l = new LinkedHashMap<>();
        l.put("description", description);
        l.put("quantity", new BigDecimal(quantity));
        l.put("unitPrice", new BigDecimal(unitPrice));
        l.put("discountPercent", new BigDecimal(discountPercent));
        l.put("taxInclusive", true);
        return l;
    }

    @Test
    @DisplayName("a short name prints on one row with its numbers in line under the header")
    void oneRow() {
        String header = TICKET.header();
        List<String> rows = ReceiptLayout.itemRows(line("Cola", "2", "4400", "0"), TICKET);
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst()).hasSameSizeAs(header).endsWith("8,800").contains("2 Cola (incl)").contains("4,400");
    }

    @Test
    @DisplayName("a long name continues on the next row: four sizes of one drink no longer print the same text")
    void longNamesWrap() {
        List<String> small = ReceiptLayout.itemRows(line("Premium Vodka Original 350 ml", "1", "45000", "0"), TICKET);
        List<String> large = ReceiptLayout.itemRows(line("Premium Vodka Original 1 litre", "1", "110000", "0"), TICKET);
        assertThat(small).hasSizeGreaterThan(1).allSatisfy(r -> assertThat(r).hasSizeLessThanOrEqualTo(48));
        assertThat(String.join(" ", small).replaceAll("\\s+", " ")).contains("350 ml");
        assertThat(String.join(" ", large).replaceAll("\\s+", " ")).contains("1 litre");
        assertThat(ReceiptLayout.wrap("Supercalifragilisticexpialidocious", 10)).allSatisfy(
                r -> assertThat(r).hasSizeLessThanOrEqualTo(10)).hasSize(4);
        assertThat(ReceiptLayout.wrap("", 10)).containsExactly("");
    }

    @Test
    @DisplayName("amounts of a million push the item column in, never their row out of line")
    void wideAmounts() {
        List<Map<String, Object>> lines = List.of(line("Whisky", "120", "1250000", "0"), line("Cola", "1", "5000", "0"));
        ReceiptLayout.Columns narrow = new ReceiptLayout.Columns(0, 3, 26, 8, 6);
        ReceiptLayout.Columns fit = narrow.fitting(lines);
        assertThat(fit.header()).hasSameSizeAs(narrow.header());
        for (Map<String, Object> l : lines) {
            assertThat(ReceiptLayout.itemRows(l, fit).getFirst()).hasSameSizeAs(fit.header());
        }
        assertThat(ReceiptLayout.itemRows(lines.getFirst(), fit).getFirst()).endsWith("150,000,000");
    }

    @Test
    @DisplayName("the size is named once; a price without tax is not marked")
    void names() {
        Map<String, Object> l = line("Premium Vodka (700 ml)", "1", "85000", "0");
        l.put("variantName", "700 ml");
        assertThat(ReceiptLayout.itemName(l)).isEqualTo("Premium Vodka (700 ml) (incl)");
        l.put("description", "Premium Vodka");
        l.put("taxInclusive", false);
        assertThat(ReceiptLayout.itemName(l)).isEqualTo("700 ml Premium Vodka");
    }

    @Test
    @DisplayName("the discount of a line names its rate and what came off")
    void discountNote() {
        assertThat(ReceiptLayout.discountNote(line("Cola", "2", "4400", "15"), 0)).isEqualTo("(discount 15%: -1,320)");
        assertThat(ReceiptLayout.discountNote(line("Gin", "1", "39500", "19.25"), 0)).isEqualTo("(discount 19.25%: -7,604)");
        assertThat(ReceiptLayout.discountNote(line("Gin", "1", "39500", "0"), 0)).isNull();
    }

    @Test
    @DisplayName("a discounted bill of prices with tax starts from what its rows add up to")
    void discountedGross() {
        List<Map<String, Object>> lines = new ArrayList<>(List.of(line("Cola", "2", "4400", "15"),
                line("Vodka", "1", "38000", "15"), line("Gin", "1", "39500", "19.25")));
        Map<String, Object> inv = new LinkedHashMap<>();
        inv.put("discountTotal", new BigDecimal("14623.75"));
        inv.put("rounding", new BigDecimal("-0.25"));
        inv.put("totalAmount", new BigDecimal("71676"));
        assertThat(ReceiptLayout.discountedGross(inv, lines)).isEqualByComparingTo("86300");

        inv.put("totalAmount", new BigDecimal("70000"));
        assertThat(ReceiptLayout.discountedGross(inv, lines)).as("rows that do not lead to the total").isNull();
        inv.put("totalAmount", new BigDecimal("71676"));
        inv.put("serviceCharge", Map.of("label", "Service", "amount", 1));
        assertThat(ReceiptLayout.discountedGross(inv, lines)).as("a bill with a service charge").isNull();
        inv.remove("serviceCharge");
        lines.get(1).put("taxInclusive", false);
        assertThat(ReceiptLayout.discountedGross(inv, lines)).as("a price without tax").isNull();
        lines.get(1).put("taxInclusive", true);
        inv.put("discountTotal", BigDecimal.ZERO);
        assertThat(ReceiptLayout.discountedGross(inv, lines)).as("no discount").isNull();
    }

    @Test
    @DisplayName("lines that are no goods leave the item rows")
    void takeOut() {
        Map<String, Object> rounding = line("Rounding", "1", "-0.25", "0");
        rounding.put("lineKind", "rounding");
        rounding.put("subtotal", new BigDecimal("-0.25"));
        List<Map<String, Object>> lines = new ArrayList<>(List.of(line("Cola", "2", "4400", "0"), rounding));
        Map<String, Object> out = ReceiptLayout.takeOut(lines, "rounding");
        assertThat(out).containsEntry("label", "Rounding");
        assertThat(new BigDecimal(out.get("amount").toString())).isEqualByComparingTo("-0.25");
        assertThat(lines).hasSize(1);
        assertThat(ReceiptLayout.takeOut(lines, "rounding")).isNull();
    }
}
