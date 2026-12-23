package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.JsFormat.padEnd;
import static com.inventoryerp.pos.application.JsFormat.padStart;
import static com.inventoryerp.pos.application.PosSql.num;

import com.inventoryerp.kernel.common.Obj;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The item rows of a printed receipt or bill (deviation, docs/spec/pos-retail.md "Receipt").
 *
 * <p>Nest cut every item name at a fixed column and let amounts of 100,000 and more push their row out of line, so four
 * sizes of one drink printed the same text and the total column broke. Here a name continues on the next row and the
 * amount columns are as wide as the largest amount needs; a receipt whose names and amounts fit prints as before.
 */
final class ReceiptLayout {

    /** The narrowest item column: below it a name no longer reads. */
    private static final int MIN_ITEM = 12;

    /** Column widths of one receipt, {@code indent} blanks first and one blank between the columns. */
    record Columns(int indent, int qty, int item, int price, int total) {

        String header() {
            return " ".repeat(indent) + padStart("Qty", qty) + " " + padEnd("Item", item) + " " + padStart("Price", price)
                    + " " + padStart("Total", total);
        }

        /** Widens the amount columns to the largest amount of {@code lines}; the item column gives the room. */
        Columns fitting(List<Map<String, Object>> lines) {
            int q = qty;
            int p = price;
            int t = total;
            for (Map<String, Object> ln : lines) {
                q = Math.max(q, JsFormat.str(num(ln.get("quantity"))).length());
                p = Math.max(p, JsFormat.locale(num(ln.get("unitPrice"))).length());
                t = Math.max(t, JsFormat.locale(gross(ln).doubleValue()).length());
            }
            int grown = q - qty + p - price + t - total;
            return new Columns(indent, q, Math.max(MIN_ITEM, item - grown), p, t);
        }
    }

    private ReceiptLayout() {}

    /** What a line costs before its discount. */
    static BigDecimal gross(Map<String, Object> ln) {
        return PosSql.dec(ln.get("quantity")).multiply(PosSql.dec(ln.get("unitPrice")));
    }

    /** The discount of a line, its share of the bill's discount included. */
    static BigDecimal discount(Map<String, Object> ln) {
        return gross(ln).multiply(PosSql.dec(ln.get("discountPercent"))).movePointLeft(2);
    }

    /** The item's name: the variant is named once, "(incl)" marks a price that already holds the tax. */
    static String itemName(Map<String, Object> ln) {
        String description = ln.get("description") == null ? "" : ln.get("description").toString();
        String variant = PosSql.truthy(ln.get("variantName")) ? ln.get("variantName").toString() : "";
        boolean named = variant.isEmpty() || description.toLowerCase().contains(variant.toLowerCase());
        return (named ? "" : variant + " ") + description + (PosSql.truthy(ln.get("taxInclusive")) ? " (incl)" : "");
    }

    /** One item: its numbers beside the first row of its name. */
    static List<String> itemRows(Map<String, Object> ln, Columns c) {
        List<String> name = wrap(itemName(ln), c.item());
        List<String> out = new ArrayList<>();
        out.add(" ".repeat(c.indent()) + padStart(JsFormat.str(num(ln.get("quantity"))), c.qty()) + " "
                + padEnd(name.getFirst(), c.item()) + " " + padStart(JsFormat.locale(num(ln.get("unitPrice"))), c.price())
                + " " + padStart(JsFormat.locale(gross(ln).doubleValue()), c.total()));
        for (String more : name.subList(1, name.size())) {
            out.add(" ".repeat(c.indent() + c.qty() + 1) + more);
        }
        return out;
    }

    /** What came off a discounted line, e.g. {@code (discount 15%: -1,320)}; null for a line at its full price. */
    static String discountNote(Map<String, Object> ln, int scale) {
        double pct = num(ln.get("discountPercent"));
        if (!(pct > 0)) {
            return null;
        }
        BigDecimal off = discount(ln).setScale(scale, RoundingMode.HALF_UP);
        return "(discount " + JsFormat.locale(pct) + "%: -" + JsFormat.locale(off.doubleValue()) + ")";
    }

    /** Breaks at blanks; a word longer than the column is cut into pieces. Never empty. */
    static List<String> wrap(String text, int width) {
        List<String> out = new ArrayList<>();
        StringBuilder row = new StringBuilder();
        for (String word : text.trim().split("\\s+")) {
            String rest = word;
            if (!row.isEmpty() && row.length() + 1 + rest.length() > width) {
                out.add(row.toString());
                row.setLength(0);
            }
            while (rest.length() > width) {
                out.add(rest.substring(0, width));
                rest = rest.substring(width);
            }
            row.append(row.isEmpty() ? "" : " ").append(rest);
        }
        if (!row.isEmpty() || out.isEmpty()) {
            out.add(row.toString());
        }
        return out;
    }

    /**
     * The total of the goods before the discount, when the bill is discounted and all its prices hold the tax: the rows
     * add up to it, and less the discount it is the total. The net subtotal the receipt otherwise starts with matches
     * neither the rows nor the discount given. Null for any other bill, which keeps that block.
     */
    static BigDecimal discountedGross(Map<String, Object> inv, List<Map<String, Object>> lines) {
        BigDecimal discount = PosSql.dec(inv.get("discountTotal"));
        if (discount.signum() <= 0 || inv.get("serviceCharge") != null || lines.isEmpty()
                || !lines.stream().allMatch(l -> PosSql.truthy(l.get("taxInclusive")))) {
            return null;
        }
        BigDecimal gross = lines.stream().map(ReceiptLayout::gross).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal rest = gross.subtract(discount).add(PosSql.dec(inv.get("rounding")))
                .subtract(PosSql.dec(inv.get("totalAmount")));
        return rest.abs().compareTo(new BigDecimal("0.01")) <= 0 ? gross : null;
    }

    /** Takes the lines of {@code kind} out of the item rows; their sum and label, or null when there is none. */
    static Map<String, Object> takeOut(List<Map<String, Object>> lines, String kind) {
        BigDecimal amount = BigDecimal.ZERO;
        String label = null;
        for (java.util.Iterator<Map<String, Object>> it = lines.iterator(); it.hasNext();) {
            Map<String, Object> l = it.next();
            if (kind.equals(l.get("lineKind"))) {
                amount = amount.add(PosSql.dec(l.get("subtotal")));
                label = l.get("description") == null ? kind : l.get("description").toString();
                it.remove();
            }
        }
        return label == null ? null : Obj.of("label", label, "amount", PosSql.js(amount));
    }
}
