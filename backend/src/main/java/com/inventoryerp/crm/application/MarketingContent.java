package com.inventoryerp.crm.application;

import static com.inventoryerp.crm.application.CrmDb.blank;
import static com.inventoryerp.crm.application.CrmDb.str;
import static com.inventoryerp.crm.application.CrmMarketingSettingsService.EMAIL;
import static com.inventoryerp.crm.application.CrmMarketingSettingsService.WHATSAPP;
import static com.inventoryerp.crm.application.CrmMarketingSettingsService.trimmed;

import com.inventoryerp.crm.application.CrmMarketingSettingsService.Rules;
import com.inventoryerp.crm.application.MarketingSender.Outgoing;
import com.inventoryerp.crm.application.MarketingSender.Template;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.EntityJson;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a message or a follow-up says (ADR-S109) and how it reads for one person. E-mail and SMS always end with a way to
 * opt out: the footer of the settings, unless the text has the link itself.
 *
 * @param params WhatsApp: {@code [{name, value}]}, the variables of the template in order
 */
record MarketingContent(String channel, String subject, String body, String linkUrl, String linkLabel, String templateName,
        String templateLanguage, List<Map<String, Object>> params) {

    /** Token of a test message: its links open, and change nothing. */
    static final String TEST_TOKEN = "test";

    private static final int MAX_EMAIL = 20_000;
    private static final int MAX_SMS = 1_000;

    /** The content columns of a {@code CrmMarketingMessage} or {@code CrmFollowUp} row. */
    @SuppressWarnings("unchecked")
    static MarketingContent of(Map<String, Object> row) {
        return new MarketingContent(str(row.get("channel")), str(row.get("subject")), str(row.get("body")),
                str(row.get("linkUrl")), str(row.get("linkLabel")), str(row.get("templateName")),
                str(row.get("templateLanguage")), EntityJson.plain(row.get("templateParams")) instanceof List<?> l
                        ? (List<Map<String, Object>>) l : List.of());
    }

    /** The content columns given in a request, checked, over those of {@code old}. */
    static Map<String, Object> read(Map<String, Object> in, Map<String, Object> old, List<String> placeholders) {
        Map<String, Object> d = new LinkedHashMap<>();
        String channel = in.containsKey("channel") || old == null ? CrmMarketingSettingsService.channel(in.get("channel"))
                : str(old.get("channel"));
        d.put("channel", channel);
        boolean whatsApp = WHATSAPP.equals(channel);
        if (in.containsKey("subject")) {
            d.put("subject", trimmed(in.get("subject"), "subject", 200));
            MarketingText.checkPlaceholders(str(d.get("subject")), placeholders);
        }
        if (in.containsKey("body")) {
            String body = trimmed(in.get("body"), "body", EMAIL.equals(channel) ? MAX_EMAIL : MAX_SMS + (whatsApp ? 200 : 0));
            if (!whatsApp) { // the text of a WhatsApp template belongs to Meta and only tells what the variables are for
                MarketingText.checkPlaceholders(body, placeholders);
            }
            d.put("body", body);
        }
        if (in.containsKey("linkUrl")) {
            d.put("linkUrl", url(trimmed(in.get("linkUrl"), "linkUrl", 500)));
        }
        if (in.containsKey("linkLabel")) {
            d.put("linkLabel", trimmed(in.get("linkLabel"), "linkLabel", 60));
        }
        if (in.containsKey("templateName")) {
            String t = trimmed(in.get("templateName"), "templateName", 512);
            if (t != null && !t.matches("[a-z0-9_]+")) {
                throw ApiException.badRequest("templateName is not valid");
            }
            d.put("templateName", t);
        }
        if (in.containsKey("templateLanguage")) {
            String t = trimmed(in.get("templateLanguage"), "templateLanguage", 10);
            if (t != null && !t.matches("[A-Za-z_]{2,10}")) {
                throw ApiException.badRequest("templateLanguage is not valid");
            }
            d.put("templateLanguage", t);
        }
        if (in.containsKey("templateParams")) {
            d.put("templateParams", params(in.get("templateParams"), placeholders));
        }
        return d;
    }

    private static List<Map<String, Object>> params(Object raw, List<String> placeholders) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> l) || l.size() > 20) {
            throw ApiException.badRequest("templateParams must be a list of at most 20 variables");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : l) {
            String name = o instanceof Map<?, ?> m ? trimmed(m.get("name"), "templateParams.name", 60) : null;
            if (name == null || !name.matches("[A-Za-z0-9_]+")) {
                throw ApiException.badRequest("templateParams must name each variable");
            }
            String value = trimmed(((Map<?, ?>) o).get("value"), "templateParams.value", 300);
            MarketingText.checkPlaceholders(value, placeholders);
            out.add(Obj.of("name", name, "value", value));
        }
        return out;
    }

    private static String url(String v) {
        if (v == null) {
            return null;
        }
        try {
            URI u = URI.create(v);
            if (("https".equals(u.getScheme()) || "http".equals(u.getScheme())) && u.getHost() != null
                    && u.getUserInfo() == null) {
                return v;
            }
        } catch (IllegalArgumentException e) {
            // refused below
        }
        throw ApiException.badRequest("The link must look like https://www.example.com/offer");
    }

    /** What is missing before it can go out: codes for the web, texts from {@link #text}. */
    List<String> missing(Rules rules) {
        List<String> out = new ArrayList<>();
        if (WHATSAPP.equals(channel)) {
            if (blank(templateName) || blank(templateLanguage)) {
                out.add("no_template");
            } else if (params.stream().anyMatch(p -> blank(str(p.get("value"))))) {
                out.add("no_values");
            }
        } else {
            if (EMAIL.equals(channel) && blank(subject)) {
                out.add("no_subject");
            }
            if (blank(body)) {
                out.add("no_text");
            }
        }
        boolean link = usesLink();
        if (link && linkUrl == null) {
            out.add("no_link");
        }
        if (rules.publicUrl() == null && (!WHATSAPP.equals(channel) || link)) {
            out.add("no_public_url");
        }
        return out;
    }

    /** What a problem code means, for an answer without a page around it. */
    static String text(String problem) {
        return switch (problem) {
            case "no_audience" -> "Choose an audience";
            case "no_template" -> "Choose an approved WhatsApp template";
            case "no_values" -> "Fill in every variable of the WhatsApp template";
            case "no_subject" -> "Enter a subject";
            case "no_text" -> "Enter a text";
            case "no_link" -> "The text has {{link}}, but there is no link";
            case "no_public_url" -> "Enter the public address of this system in the marketing settings; the links need it";
            case "no_account" -> "There is no account for this channel; set one up in the marketing settings";
            case "campaign_closed" -> "The campaign is not active";
            case "nobody" -> "Nobody in this audience can be reached on this channel";
            case "too_many" -> "One message goes to at most " + CrmMarketingMessageService.MAX_RECIPIENTS + " people";
            default -> problem;
        };
    }

    private boolean usesLink() {
        return MarketingText.used(subject).contains(MarketingText.LINK) || !WHATSAPP.equals(channel) && MarketingText.used(
                body).contains(MarketingText.LINK) || params.stream().anyMatch(p -> MarketingText.used(str(p.get("value")))
                        .contains(MarketingText.LINK));
    }

    /** The message for one person: {@code data} are the values of the placeholders, {@code token} opens their links. */
    Outgoing render(String id, String to, String token, Map<String, Object> data, Rules rules) {
        Map<String, String> v = new LinkedHashMap<>();
        data.forEach((k, x) -> v.put(k, str(x)));
        String api = rules.publicUrl() == null ? "" : rules.publicUrl() + "/api/v1/public/";
        String link = linkUrl == null ? "" : TEST_TOKEN.equals(token) ? linkUrl : api + "go/" + token;
        String optOut = rules.publicUrl() == null ? "" : rules.publicUrl() + "/u/" + token;
        v.put("organization", rules.senderName());
        v.put(MarketingText.LINK, link);
        v.put(MarketingText.OPT_OUT, optOut);
        if (WHATSAPP.equals(channel)) {
            return whatsApp(id, to, v, rules);
        }
        boolean email = EMAIL.equals(channel);
        String text = MarketingText.fill(body, v).strip();
        boolean button = linkUrl != null && !MarketingText.used(body).contains(MarketingText.LINK);
        String footer = MarketingText.used(body).contains(MarketingText.OPT_OUT) ? "" : MarketingText.fill(rules.footer(
                channel), v);
        String plain = text + (button ? email ? "\n\n" + (blank(linkLabel) ? "" : linkLabel + ": ") + link : " " + link : "")
                + (footer.isEmpty() ? "" : (email ? "\n\n--\n" : "\n") + footer);
        return new Outgoing(id, to, email ? MarketingText.fill(subject, v).strip() : null, plain, email ? MarketingText.html(
                text, button ? link : null, linkLabel, footer) : null, email && !optOut.isEmpty() ? api
                        + "crm/marketing/unsubscribe/" + token : null, null);
    }

    private Outgoing whatsApp(String id, String to, Map<String, String> v, Rules rules) {
        List<String> values = new ArrayList<>();
        List<String> names = new ArrayList<>();
        String text = body == null ? "" : body;
        for (Map<String, Object> p : params) {
            // Meta takes neither an empty value nor line breaks in one
            String value = MarketingText.fill(str(p.get("value")), v).replaceAll("\\s+", " ").trim();
            value = value.isEmpty() ? rules.senderName() : value;
            String name = str(p.get("name"));
            values.add(value);
            if (!name.matches("[0-9]+")) {
                names.add(name);
            }
            text = text.replaceAll("\\{\\{\\s*" + name + "\\s*}}", java.util.regex.Matcher.quoteReplacement(value));
        }
        return new Outgoing(id, to, null, text, null, null, new Template(templateName, templateLanguage, names, values));
    }
}
