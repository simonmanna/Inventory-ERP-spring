package com.inventoryerp.kernel.ai;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A general claim check for model-written text (ADR-S107 DC-ADV-4): every number in the text must be a number of the
 * data the model was given, as given or rounded to fewer decimals. Thousands separators (comma, no-break space), a leading sign and a trailing
 * percent sign are ignored; nothing else is forgiven, so an invented figure, a recomputed total or a changed date is
 * refused. Pure, no Spring.
 */
public final class FigureCheck {

    static final Pattern NUMBER = Pattern.compile("(?<![\\p{L}\\d.])-?\\d{1,3}(?:[,\\u00A0]\\d{3})+(?:\\.\\d+)?"
            + "|(?<![\\p{L}\\d.])-?\\d+(?:\\.\\d+)?");

    private FigureCheck() {}

    /** The numbers written in {@code text}, normalised (no separators, no trailing zeros). */
    public static List<String> numbers(String text) {
        List<String> out = new ArrayList<>();
        Matcher m = NUMBER.matcher(text == null ? "" : text);
        while (m.find()) {
            out.add(normalise(m.group()));
        }
        return out;
    }

    /** Every form a number of the data may take in the text: as given and rounded to 0, 1 and 2 decimals. */
    public static Set<String> allowed(String data) {
        Set<String> out = new HashSet<>();
        for (String n : numbers(data)) {
            BigDecimal v = new BigDecimal(n);
            out.add(n);
            out.add(normalise(v.abs().toPlainString()));
            for (int d = 0; d <= 2; d++) {
                out.add(normalise(v.setScale(d, RoundingMode.HALF_UP).toPlainString()));
                out.add(normalise(v.abs().setScale(d, RoundingMode.HALF_UP).toPlainString()));
            }
        }
        return out;
    }

    /** The numbers of {@code text} that are not in {@code allowed}, in order. */
    public static List<String> unsupported(String text, Set<String> allowed) {
        List<String> bad = new ArrayList<>();
        for (String n : numbers(text)) {
            String abs = n.startsWith("-") ? n.substring(1) : n;
            if (!allowed.contains(n) && !allowed.contains(abs)) {
                bad.add(n);
            }
        }
        return bad;
    }

    static String normalise(String raw) {
        String s = raw.replaceAll("[,\\u00A0]", "");
        BigDecimal v = new BigDecimal(s).stripTrailingZeros();
        return v.scale() < 0 ? v.setScale(0).toPlainString() : v.toPlainString();
    }
}
