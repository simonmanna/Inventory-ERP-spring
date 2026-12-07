package com.inventoryerp.lossprevention.application.assistant;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AI-6 (ADR-S102, owner review 2026-12-01): checks that what a draft states is supported by the records it cites, not
 * merely that the citations exist. Deterministic and conservative: the draft is cut into statements; every figure,
 * date, time, alias ({@code staff-n}), rule code and record id a statement names must appear in the records that
 * statement cites (a figure may match after trailing zeros are dropped, a percentage as a share). A statement that
 * names any of these and cites nothing is unsupported. Words are not judged: tone is the job of the guilt check.
 */
public final class LpClaimCheck {

    /** One statement that failed, and what in it no cited record shows. */
    public record Unsupported(String statement, String token) {}

    static final Pattern CITATION = Pattern.compile("\\[ref:([A-Za-z0-9:_.\\-]{1,200})]");
    static final Pattern ALIAS = Pattern.compile("\\bstaff-\\d+\\b");
    static final Pattern DATE = Pattern.compile("\\b\\d{4}-\\d{2}-\\d{2}\\b");
    static final Pattern TIME = Pattern.compile("\\b([01]?\\d|2[0-3]):[0-5]\\d(?::[0-5]\\d)?\\b");
    /** Rule codes as the catalog writes them: C01, V-C1, B3, R12. */
    static final Pattern RULE = Pattern.compile("\\b[A-Z]{1,2}-?[A-Z]?\\d{1,3}\\b");
    static final Pattern NUMBER = Pattern.compile("(?<![\\w.])-?(?:\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.\\d+)?%?"
            + "(?![\\w%])(?!\\.\\d)");
    /** Identifiers (UUIDs, hex ids): their digits are not figures. */
    static final Pattern IDENTIFIER = Pattern.compile("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
            + "|[0-9a-f]{20,}");
    /** Dates and timestamps as records store them (2026-12-07, 2026-12-07T10:23:19.136Z): their digits are not figures. */
    static final Pattern DATETIME = Pattern.compile("\\d{4}-\\d{2}-\\d{2}(?:[T ]\\d{2}:\\d{2}(?::\\d{2}(?:\\.\\d+)?)?"
            + "(?:Z|[+-]\\d{2}(?::?\\d{2})?)?)?");
    /** Small counting words a narrative uses freely ("2 records", "1 case") are still checked; these are not. */
    static final Set<String> FREE = Set.of("0", "1");

    private LpClaimCheck() {}

    /** The records of a context by id: every map holding an {@code id}, with its own scalar values. */
    public static Map<String, Set<String>> index(Object context) {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        walk(context, out);
        return out;
    }

    private static void walk(Object v, Map<String, Set<String>> out) {
        if (v instanceof Map<?, ?> m) {
            Object id = m.get("id");
            if (id != null) {
                Set<String> values = out.computeIfAbsent(id.toString(), k -> new LinkedHashSet<>());
                scalars(m, values, true);
            }
            m.values().forEach(x -> walk(x, out));
        } else if (v instanceof Collection<?> c) {
            c.forEach(x -> walk(x, out));
        }
    }

    /** The scalars of a record, its nested maps without their own id included (a payload, a detail). */
    private static void scalars(Object v, Set<String> into, boolean top) {
        if (v instanceof Map<?, ?> m) {
            if (!top && m.get("id") != null) {
                return;
            }
            m.forEach((k, x) -> {
                if (x instanceof Map || x instanceof Collection) {
                    scalars(x, into, false);
                } else if (x != null) {
                    into.add(x.toString());
                }
            });
        } else if (v instanceof Collection<?> c) {
            c.forEach(x -> {
                if (x instanceof Map || x instanceof Collection) {
                    scalars(x, into, false);
                } else if (x != null) {
                    into.add(x.toString());
                }
            });
        }
    }

    /** The statements of a draft whose figures, dates, aliases or codes their cited records do not show. */
    public static List<Unsupported> check(String text, Map<String, Set<String>> records) {
        List<Unsupported> out = new ArrayList<>();
        for (String statement : statements(text)) {
            List<String> cited = new ArrayList<>();
            Matcher c = CITATION.matcher(statement);
            while (c.find()) {
                cited.add(c.group(1));
            }
            String bare = CITATION.matcher(statement).replaceAll(" ");
            List<String> tokens = tokens(bare);
            if (tokens.isEmpty()) {
                continue;
            }
            if (cited.isEmpty()) {
                out.add(new Unsupported(statement.strip(), tokens.get(0)));
                continue;
            }
            Set<String> values = new LinkedHashSet<>();
            Set<String> numbers = new LinkedHashSet<>();
            for (String id : cited) {
                values.add(id);
                for (String s : records.getOrDefault(id, Set.of())) {
                    values.add(s);
                    Matcher n = NUMBER.matcher(figureText(s));
                    while (n.find()) {
                        String norm = number(n.group());
                        if (norm != null) {
                            numbers.add(norm);
                        }
                    }
                }
            }
            String haystack = String.join("\n", values).toLowerCase(Locale.ROOT);
            for (String t : tokens) {
                if (!supported(t, haystack, numbers)) {
                    out.add(new Unsupported(statement.strip(), t));
                    break;
                }
            }
        }
        return out;
    }

    /**
     * A record value with what is never a figure blanked out, as {@link #tokens} does for a statement: identifiers,
     * dates and timestamps, times, aliases and rule codes. Without it the day of a date ("2026-12-07") supported a
     * made-up "7 voids".
     */
    static String figureText(String s) {
        String t = IDENTIFIER.matcher(s).replaceAll(" ");
        for (Pattern p : List.of(DATETIME, TIME, ALIAS, RULE)) {
            t = p.matcher(t).replaceAll(" ");
        }
        return t;
    }

    /** The checkable things a statement names, in order: dates, times, aliases, rule codes, then figures. */
    static List<String> tokens(String s) {
        List<String> out = new ArrayList<>();
        String rest = s;
        for (Pattern p : List.of(DATE, TIME, ALIAS, RULE)) {
            Matcher m = p.matcher(rest);
            StringBuilder kept = new StringBuilder();
            while (m.find()) {
                out.add(m.group());
                m.appendReplacement(kept, " ");
            }
            m.appendTail(kept);
            rest = kept.toString();
        }
        Matcher n = NUMBER.matcher(IDENTIFIER.matcher(rest).replaceAll(" "));
        while (n.find()) {
            if (!FREE.contains(n.group())) {
                out.add(n.group());
            }
        }
        return out;
    }

    private static boolean supported(String token, String haystack, Set<String> numbers) {
        if (DATE.matcher(token).matches() || ALIAS.matcher(token).matches() || RULE.matcher(token).matches()) {
            return haystack.contains(token.toLowerCase(Locale.ROOT));
        }
        if (TIME.matcher(token).matches()) {
            String t = token.indexOf(':') == 1 ? "0" + token : token;
            return haystack.contains(t);
        }
        boolean percent = token.endsWith("%");
        String norm = number(token);
        if (norm == null) {
            return true;
        }
        if (numbers.contains(norm)) {
            return true;
        }
        if (percent) {
            // 37.5% stands for a share of 0.375 in the records.
            String share = new BigDecimal(norm).movePointLeft(2).stripTrailingZeros().toPlainString();
            return numbers.contains(share);
        }
        return false;
    }

    /** A figure without grouping commas, percent sign or trailing zeros; null when it is not a number. */
    static String number(String raw) {
        String s = raw.replace(",", "").replace("%", "");
        try {
            BigDecimal d = new BigDecimal(s).stripTrailingZeros();
            return d.scale() < 0 ? d.setScale(0).toPlainString() : d.toPlainString();
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Statements: up to a . ! or ? followed by a space or the end (so 40.50 stays whole), with its citations. */
    static final Pattern STATEMENT = Pattern.compile("(?s)\\S.*?(?:[.!?](?:\\s*\\[ref:[^\\]]+])*(?=\\s|$)|$)");

    static List<String> statements(String text) {
        List<String> out = new ArrayList<>();
        for (String line : text.split("\\R+")) {
            Matcher m = STATEMENT.matcher(line);
            while (m.find()) {
                if (!m.group().isBlank()) {
                    out.add(m.group());
                }
            }
        }
        return out;
    }
}
