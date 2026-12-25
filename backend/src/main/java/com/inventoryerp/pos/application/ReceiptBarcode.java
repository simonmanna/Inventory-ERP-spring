package com.inventoryerp.pos.application;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.oned.Code128Writer;

/**
 * The number of a receipt as a Code 128 barcode (SVG): goods that come back start with one scan of the receipt in the
 * customer's hand. A bar is a quarter of a millimetre wide, two dots of a 203 dpi printer.
 */
final class ReceiptBarcode {

    private static final int PAPER_HUNDREDTHS_MM = 7000;

    private ReceiptBarcode() {}

    /** The picture, or an empty text when there is no number or Code 128 cannot carry it. */
    static String svg(String number) {
        if (number == null || !number.matches("[A-Za-z0-9 ./_-]{1,40}")) {
            return "";
        }
        BitMatrix bars = new Code128Writer().encode(number, BarcodeFormat.CODE_128, 0, 1);
        int width = bars.getWidth();
        StringBuilder path = new StringBuilder();
        for (int x = 0; x < width; x++) {
            int from = x;
            while (x < width && bars.get(x, 0)) {
                x++;
            }
            if (x > from) {
                path.append('M').append(from).append(" 0h").append(x - from).append("v1h-").append(x - from).append('z');
            }
        }
        int hundredths = Math.min(PAPER_HUNDREDTHS_MM, width * 25);
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" role=\"img\" aria-label=\"" + number + "\" viewBox=\"0 0 " + width
                + " 1\" preserveAspectRatio=\"none\" shape-rendering=\"crispEdges\" style=\"display:block;width:"
                + hundredths / 100 + "." + (hundredths % 100 < 10 ? "0" : "") + hundredths % 100
                + "mm;height:9mm;margin:2mm auto 0\"><path fill=\"#000\" d=\"" + path + "\"/></svg>";
    }
}
