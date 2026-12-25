package com.inventoryerp.sales.application;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads measurements out of a chat message (ADR-S111), e.g. {@code 1.87 * 0.44 5pcs} or {@code 2.50 * 1.70 landing}. Pure.
 *
 * <p>It never corrects and never drops: the two sides stay in the order they were written, a missing number of pieces is
 * 1 and marked as assumed, and a line it cannot read with certainty is handed back with the reason.
 */
public final class MeasurementTextParser {

    /** Longest message accepted. */
    public static final int MAX_TEXT = 40_000;

    /** One row. {@code piecesStated}: the message said how many; otherwise {@code pieces} is an assumed 1. */
    public record Row(BigDecimal a, BigDecimal b, int pieces, boolean piecesStated, String label, String text, int line) {}

    public record Group(String name, List<Row> rows) {}

    /** A line that was not understood, with its number in the message. */
    public record Unread(int line, String text, String reason) {}

    /**
     * @param unitGuessed nobody wrote the unit: it was taken from the size of the numbers
     */
    public record Parsed(String unit, boolean unitGuessed, String customerName, String customerPhone, List<Group> groups,
            List<Unread> unread) {}

    private static final String NUM = "(\\d{1,6}(?:[.,]\\d{1,6})?|[.,]\\d{1,6})";
    private static final String UNIT = "(?:\\s*(mm|cm|m|mtrs?|meters?|metres?)\\b)?";
    private static final Pattern SIZE = Pattern.compile("(?iu)^[-•\\s]*([\\p{L}][\\p{L}\\s/&'-]{0,40}?[:\\s-]\\s*)?" + NUM + UNIT
            + "\\s*(?:[*x×✕]|by\\b)\\s*" + NUM + UNIT + "\\s*(.*)$");
    private static final Pattern PIECES = Pattern.compile("(?iu)(\\d+)\\s*(?:pcs?|pces?|pieces?|pic|nos?|slabs?)\\b\\.?");
    /** {@code [12:24 PM, 12/25/2026] Name: }, {@code [25/12/2026, 12:24:11] Name: } and {@code 25/12/2026, 12:24 - Name: }. */
    private static final Pattern SENDER = Pattern.compile("(?iu)^(?:\\[[^\\]]*\\d{1,2}[:.]\\d{2}[^\\]]*\\]\\s*"
            + "|\\d{1,2}[/.]\\d{1,2}[/.]\\d{2,4},?\\s+\\d{1,2}[:.]\\d{2}(?:[:.]\\d{2})?\\s*(?:[ap]\\.?m\\.?)?\\s*[-–]\\s*)[^:]{1,80}:\\s*(.*)$");
    private static final Pattern PHONE = Pattern.compile("^(?:tel|phone|call)?[:\\s]*(\\+?\\d[\\d\\s()-]{7,18}\\d)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PLACE = Pattern.compile("(?iu)\\b(steps?|stairs?|stair\\s*case|treads?|risers?|landings?|"
            + "skirtings?|semi|circles?|circular|curved?|counters?|worktops?|tops?|islands?|kitchen|bath\\w*|toilets?|"
            + "windows?|sills?|floor\\w*|walls?|doors?|thresholds?|veranda\\w*|balcon\\w*|columns?|pillars?|entrance|"
            + "corridor|lift|edges?|splash\\w*|vanity|bar|cladding|ground|first|second|third|slabs?)\\b");
    private static final Pattern PERSON = Pattern.compile("(?iu)^(?:mr|mrs|ms|miss|dr|eng|engineer|hajji|hajjat|haji|madam|"
            + "prof|rev|hon|client|customer)\\b[.:]?\\s*\\S.*$");
    static final String FIRST_GROUP = "Measurements";

    private MeasurementTextParser() {}

    /**
     * @param unit the unit the user chose ({@code m}, {@code cm}, {@code mm}), or null to take it from the message
     */
    public static Parsed parse(String text, String unit) {
        List<Group> groups = new ArrayList<>();
        List<Unread> unread = new ArrayList<>();
        String customer = null;
        String phone = null;
        String heading = null;
        String written = null;
        boolean open = false; // the current group already has rows, so a heading starts another one
        String[] lines = (text == null ? "" : text).split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = clean(lines[i]);
            Matcher sender = SENDER.matcher(line);
            if (sender.matches()) {
                line = sender.group(1).trim();
            }
            if (line.isEmpty()) {
                continue;
            }
            Matcher size = SIZE.matcher(line);
            if (size.matches()) {
                Object read = row(size, line, i + 1);
                if (read instanceof String reason) {
                    unread.add(new Unread(i + 1, line, reason));
                    continue;
                }
                String said = saidUnit(size);
                if (said != null && written != null && !said.equals(written) || "?".equals(said)) {
                    unread.add(new Unread(i + 1, line, "Another unit than the rows above"));
                    continue;
                }
                written = said == null ? written : said;
                if (!open) {
                    groups.add(new Group(heading == null ? FIRST_GROUP : heading, new ArrayList<>()));
                    heading = null;
                    open = true;
                }
                groups.getLast().rows().add((Row) read);
                continue;
            }
            Matcher tel = PHONE.matcher(line);
            if (tel.matches()) {
                phone = phone == null ? tel.group(1).trim() : phone;
                continue;
            }
            if (line.chars().anyMatch(Character::isDigit) && !PLACE.matcher(line).find() || line.matches(".*\\d\\s*[*x×].*")) {
                unread.add(new Unread(i + 1, line, "Not a size like 1.87 * 0.44 5pcs"));
                continue;
            }
            if (line.length() > 80 || line.startsWith("<")) {
                unread.add(new Unread(i + 1, line, "Text without a size"));
                continue;
            }
            String name = line.replaceAll("[:\\s-]+$", "");
            if (customer != null && customer.equalsIgnoreCase(name)) {
                continue; // the customer's name again above the next list
            }
            if (customer == null && !PLACE.matcher(name).find() && (PERSON.matcher(name).matches() || groups.isEmpty()
                    && heading == null)) {
                customer = name;
                continue;
            }
            heading = open || heading == null ? name : heading + " – " + name;
            open = false;
        }
        if (heading != null) {
            unread.add(new Unread(lines.length, heading, "A heading without sizes below it"));
        }
        String used = unit != null ? unit : written;
        if (used != null) {
            // a line that says cm in a message read as metres must not become 100 times too big
            if (written != null && !written.equals(used)) {
                List<Row> all = groups.stream().flatMap(g -> g.rows().stream()).toList();
                for (Row r : all) {
                    if (r.text().toLowerCase(Locale.ROOT).matches(".*\\d\\s*(mm|cm|m)\\b.*")) {
                        unread.add(new Unread(r.line(), r.text(), "Written in " + written + ", read in " + used));
                        groups.forEach(g -> g.rows().remove(r));
                    }
                }
                groups.removeIf(g -> g.rows().isEmpty());
            }
            return new Parsed(used, false, customer, phone, groups, unread);
        }
        return new Parsed(guess(groups), true, customer, phone, groups, unread);
    }

    /** Whether the text of a row says how many pieces there are. */
    public static boolean statesPieces(String text) {
        Matcher m = text == null ? null : SIZE.matcher(clean(text));
        return m != null && m.matches() && row(m, text, 0) instanceof Row r && r.piecesStated();
    }

    /** The row, or why it cannot be read. */
    private static Object row(Matcher m, String line, int no) {
        String rest = m.group(6).trim();
        if (rest.matches("^[*x×✕].*") || rest.matches("(?i)^by\\b.*")) {
            return "Three numbers: write the pieces as 5pcs";
        }
        BigDecimal a = number(m.group(2));
        BigDecimal b = number(m.group(4));
        if (a == null || b == null) {
            return "Not clear whether the comma is a decimal point";
        }
        if (a.signum() <= 0 || b.signum() <= 0) {
            return "A side is zero";
        }
        if (a.scale() > 4 || b.scale() > 4 || a.precision() - a.scale() > 6 || b.precision() - b.scale() > 6) {
            return "Too many digits";
        }
        int pieces = 1;
        boolean stated = false;
        Matcher p = PIECES.matcher(rest);
        if (p.find()) {
            if (p.group(1).length() > 5 || Integer.parseInt(p.group(1)) == 0) {
                return "Number of pieces not possible";
            }
            pieces = Integer.parseInt(p.group(1));
            stated = true;
            rest = (rest.substring(0, p.start()) + " " + rest.substring(p.end())).trim();
        }
        if (rest.chars().anyMatch(Character::isDigit)) {
            return stated ? "More numbers than a size and the pieces" : "A number without pcs: is it the pieces?";
        }
        String before = m.group(1) == null ? "" : m.group(1);
        String label = (before + " " + rest).replaceAll("^[\\s,;:=()\\[\\].–-]+|[\\s,;:=()\\[\\].–-]+$", "").replaceAll("\\s+", " ");
        if (label.length() > 60) {
            return "Too much text beside the size";
        }
        return new Row(a, b, pieces, stated, label.isEmpty() ? null : label, line, no);
    }

    /** m, cm or mm when the line says it, null when it does not, {@code ?} when its two sides disagree. */
    private static String saidUnit(Matcher m) {
        String x = unit(m.group(3));
        String y = unit(m.group(5));
        return x != null && y != null && !x.equals(y) ? "?" : x != null ? x : y;
    }

    private static String unit(String s) {
        return s == null ? null : s.equalsIgnoreCase("mm") || s.equalsIgnoreCase("cm") ? s.toLowerCase(Locale.ROOT) : "m";
    }

    private static BigDecimal number(String s) {
        if (s.matches("\\d+,\\d{3}")) {
            return null; // 1,870: one metre eighty-seven or one thousand eight hundred and seventy
        }
        String n = s.replace(',', '.');
        return new BigDecimal(n.startsWith(".") ? "0" + n : n);
    }

    private static String guess(List<Group> groups) {
        List<BigDecimal> longest = groups.stream().flatMap(g -> g.rows().stream()).map(r -> r.a().max(r.b())).sorted().toList();
        if (longest.isEmpty()) {
            return "m";
        }
        BigDecimal mid = longest.get(longest.size() / 2);
        return mid.compareTo(BigDecimal.valueOf(700)) >= 0 ? "mm" : mid.compareTo(BigDecimal.valueOf(15)) >= 0 ? "cm" : "m";
    }

    private static String clean(String s) {
        return s.replaceAll("[\\u200B-\\u200F\\u202A-\\u202E\\u2060\\uFEFF]", "").replaceAll("[\\u00A0\\u202F\\t]", " ").trim();
    }
}
