package com.inventoryerp.crm.application;

import static com.inventoryerp.crm.application.CrmDb.blank;

import com.inventoryerp.shared.web.ApiException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The text rules of marketing messages (ADR-S109): placeholders, addresses in the one form they are compared and stored
 * in, how many parts an SMS takes, and the HTML of an e-mail. No state and no database.
 */
final class MarketingText {

    /** Placeholders of every message. */
    static final List<String> PLACEHOLDERS = List.of("first_name", "name", "company", "organization", "salesperson",
            "link", "opt_out_link");

    /** Further ones of a follow-up about a quotation. */
    static final List<String> QUOTATION_PLACEHOLDERS = List.of("quotation_number", "quotation_total",
            "quotation_valid_until");

    static final String OPT_OUT = "opt_out_link";
    static final String LINK = "link";

    private static final Pattern TOKEN = Pattern.compile("\\{\\{\\s*([A-Za-z0-9_]+)\\s*}}");
    private static final Pattern EMAIL = Pattern.compile("^[^\\s@,;<>()\"]+@[^\\s@,;<>()\"]+\\.[^\\s@,;<>()\"]{2,}$");
    private static final Pattern URL = Pattern.compile("https?://[^\\s<>\"']+");

    /** The letters of the GSM alphabet; a text with any other one takes twice the room. */
    private static final String GSM = "@£$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ !\"#¤%&'()*+,-./0123456789:;<=>?"
            + "¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà";
    /** These take two places. */
    private static final String GSM_DOUBLE = "^{}\\[~]|€\f";

    private MarketingText() {}

    // ------------------------------------------------------------------ placeholders

    /** Refuses a text with a placeholder that is not in {@code allowed}. */
    static void checkPlaceholders(String text, List<String> allowed) {
        for (String p : used(text)) {
            if (!allowed.contains(p)) {
                throw ApiException.badRequest("Unknown placeholder {{" + p + "}}; use one of: "
                        + String.join(", ", allowed));
            }
        }
    }

    /** The placeholders of {@code text}, each once. */
    static Set<String> used(String text) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = TOKEN.matcher(text == null ? "" : text);
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    /** {@code text} with its placeholders filled; one without a value disappears. */
    static String fill(String text, Map<String, String> values) {
        if (text == null) {
            return "";
        }
        return TOKEN.matcher(text).replaceAll(m -> {
            String v = values.get(m.group(1));
            return Matcher.quoteReplacement(v == null ? "" : v);
        });
    }

    /** The first word of a person's name. */
    static String firstName(String name) {
        return blank(name) ? "" : name.trim().split("\\s+")[0];
    }

    // ------------------------------------------------------------------ addresses

    /** An e-mail address in the form it is stored and compared in, or null when it is none. */
    static String email(String raw) {
        if (blank(raw)) {
            return null;
        }
        String e = raw.trim().toLowerCase(Locale.ROOT);
        return e.length() <= 254 && EMAIL.matcher(e).matches() ? e : null;
    }

    /**
     * A phone number as {@code +256772123456}, or null when it cannot be one. A number without a country gets
     * {@code country} (its calling code, "256"); of several numbers in one field the first one counts.
     */
    static String phone(String raw, String country) {
        if (blank(raw)) {
            return null;
        }
        String first = raw.trim().split("[/,;|]|\\s(?:or|and)\\s")[0].trim();
        boolean international = first.startsWith("+");
        String digits = first.replaceAll("[^0-9]", "");
        if (!international && digits.startsWith("00")) {
            digits = digits.substring(2);
            international = true;
        }
        if (!blank(country)) {
            if (digits.startsWith(country + "0") && digits.length() > country.length() + 8) {
                digits = country + digits.substring(country.length() + 1); // +256 0772 123456
            } else if (!international && digits.startsWith("0")) {
                digits = country + digits.substring(1);
            } else if (!international && !(digits.startsWith(country) && digits.length() >= country.length() + 7)
                    && digits.length() <= 10) {
                digits = country + digits;
            }
        } else if (!international && digits.startsWith("0")) {
            return null; // a national number, and no country to put in front
        }
        return digits.length() >= 9 && digits.length() <= 15 ? "+" + digits : null;
    }

    /** The address of {@code channel} in stored form, or null. */
    static String address(String channel, String raw, String country) {
        return "email".equals(channel) ? email(raw) : phone(raw, country);
    }

    /** {@code an***@example.com}, {@code +25677***56}: enough to recognise one's own address and no more. */
    static String masked(String address) {
        if (address == null) {
            return "";
        }
        int at = address.indexOf('@');
        if (at > 0) {
            return address.substring(0, Math.min(2, at)) + "***" + address.substring(at);
        }
        return address.length() < 8 ? "***"
                : address.substring(0, 6) + "***" + address.substring(address.length() - 2);
    }

    /** The calling code of a company by its currency, the best guess there is before anybody enters one. */
    static String callingCode(String currency) {
        return switch (currency == null ? "" : currency) {
            case "UGX" -> "256";
            case "KES" -> "254";
            case "TZS" -> "255";
            case "RWF" -> "250";
            case "BIF" -> "257";
            case "SSP" -> "211";
            case "SDG" -> "249";
            case "ETB" -> "251";
            case "ERN" -> "291";
            case "DJF" -> "253";
            case "SOS" -> "252";
            case "CDF" -> "243";
            case "ZMW" -> "260";
            case "MWK" -> "265";
            case "MZN" -> "258";
            case "ZAR" -> "27";
            case "NGN" -> "234";
            case "GHS" -> "233";
            case "EGP" -> "20";
            case "SAR" -> "966";
            case "AED" -> "971";
            case "QAR" -> "974";
            case "KWD" -> "965";
            case "BHD" -> "973";
            case "OMR" -> "968";
            case "YER" -> "967";
            case "JOD" -> "962";
            case "GBP" -> "44";
            case "INR" -> "91";
            default -> null;
        };
    }

    // ------------------------------------------------------------------ SMS

    /** How many messages {@code text} is billed as: 160 letters (153 each in several), 70 (67) with other alphabets. */
    static int smsParts(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int length = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (GSM_DOUBLE.indexOf(c) >= 0) {
                length += 2;
            } else if (GSM.indexOf(c) >= 0) {
                length++;
            } else {
                int n = text.length();
                return n <= 70 ? 1 : (n + 66) / 67;
            }
        }
        return length <= 160 ? 1 : (length + 152) / 153;
    }

    // ------------------------------------------------------------------ e-mail

    /**
     * The HTML of an e-mail made from its plain text: paragraphs, working links and, with {@code linkUrl}, a button. All
     * text is escaped, so nothing a customer or a colleague typed becomes markup.
     */
    static String html(String text, String linkUrl, String linkLabel, String footer) {
        StringBuilder b = new StringBuilder("<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\""
                + " content=\"width=device-width,initial-scale=1\"></head><body style=\"margin:0;padding:0;background:#f4f5f7\">"
                + "<div style=\"max-width:600px;margin:0 auto;padding:24px 16px;font-family:Arial,Helvetica,sans-serif;"
                + "font-size:16px;line-height:1.5;color:#1f2937\"><div style=\"background:#ffffff;border-radius:8px;"
                + "padding:24px\">");
        for (String p : paragraphs(text)) {
            b.append("<p dir=\"auto\" style=\"margin:0 0 16px\">").append(links(p)).append("</p>");
        }
        if (!blank(linkUrl)) {
            b.append("<p style=\"margin:8px 0 16px;text-align:center\"><a href=\"").append(escape(linkUrl))
                    .append("\" style=\"display:inline-block;padding:12px 24px;border-radius:6px;background:#1d4ed8;"
                            + "color:#ffffff;text-decoration:none;font-weight:bold\" dir=\"auto\">")
                    .append(escape(blank(linkLabel) ? linkUrl : linkLabel)).append("</a></p>");
        }
        b.append("</div>");
        for (String p : paragraphs(footer)) {
            b.append("<p dir=\"auto\" style=\"margin:16px 8px 0;font-size:12px;color:#6b7280;text-align:center\">")
                    .append(links(p)).append("</p>");
        }
        return b.append("</div></body></html>").toString();
    }

    private static List<String> paragraphs(String text) {
        List<String> out = new ArrayList<>();
        for (String p : (text == null ? "" : text).replace("\r\n", "\n").split("\n\\s*\n")) {
            if (!p.isBlank()) {
                out.add(p.strip());
            }
        }
        return out;
    }

    /** Escaped text whose addresses are links and whose line breaks stay. */
    private static String links(String text) {
        StringBuilder b = new StringBuilder();
        Matcher m = URL.matcher(text);
        int at = 0;
        while (m.find()) {
            String url = m.group().replaceAll("[.,;:!?)]+$", "");
            b.append(escape(text.substring(at, m.start()))).append("<a href=\"").append(escape(url)).append("\">")
                    .append(escape(url)).append("</a>");
            at = m.start() + url.length();
        }
        return b.append(escape(text.substring(at))).toString().replace("\n", "<br>");
    }

    static String escape(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    // ------------------------------------------------------------------ replies

    /** What people write to be left alone, in the languages of the system; compared as a whole reply. */
    private static final Set<String> STOP = Set.of("stop", "stop all", "stopall", "unsubscribe", "opt out", "optout",
            "opt-out", "cancel", "end", "quit", "remove me", "no more", "stop promotions", "acha", "simama", "sitisha",
            "ondoa", "leka", "yimiriza", "አቁም", "ይቁም", "ደው", "توقف", "إيقاف", "ايقاف", "إلغاء", "الغاء", "الغاء الاشتراك",
            "إلغاء الاشتراك");
    private static final Set<String> START = Set.of("start", "unstop", "subscribe", "opt in", "optin", "opt-in", "anza",
            "ጀምር", "ابدأ", "اشتراك");

    /** {@code "stop"}, {@code "start"} or null for an ordinary reply. */
    static String wish(String reply) {
        if (blank(reply) || reply.length() > 40) {
            return null;
        }
        String r = reply.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s.!?\"']+$|^[\"'\\s]+", "").replaceAll("\\s+", " ");
        return STOP.contains(r) ? "stop" : START.contains(r) ? "start" : null;
    }
}
