package com.inventoryerp.crm.application;

import com.inventoryerp.crm.application.MarketingHttp.NoAnswer;
import com.inventoryerp.crm.application.MarketingHttp.NotSent;
import com.inventoryerp.crm.application.MarketingHttp.Reply;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.shared.web.ApiException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * WhatsApp over Meta's Cloud API. A business may only start a conversation with a template that Meta approved, so a
 * marketing message is always a template with values for its variables.
 */
@Component
class MarketingWhatsAppSender implements MarketingSender {

    static final String PROVIDER = "whatsapp_cloud";
    /** The recipient told WhatsApp that they want no marketing from this business. */
    static final int STOPPED = 131050;

    private static final Pattern VARIABLE = Pattern.compile("\\{\\{\\s*([A-Za-z0-9_]+)\\s*}}");
    /** The account as a whole has to wait: a limit is reached or the service is down. */
    private static final Set<Integer> BUSY = Set.of(1, 2, 4, 80007, 130429, 131016);
    /** This message may work later: something went wrong, or too many to the same person. */
    private static final Set<Integer> LATER = Set.of(131000, 131056);
    /** This person only: not on WhatsApp, limited or blocked by WhatsApp, the sender's own number. */
    private static final Set<Integer> THIS_PERSON = Set.of(130403, 130472, 131021, 131026, 131047, 131049, 131066);
    /** Marketing templates are switched off for {@code /messages}; the other endpoint takes them. */
    private static final int OTHER_ENDPOINT = 131063;
    private static final int MAX_TEMPLATE_PAGES = 5;

    private final MarketingHttp http;
    private String base;

    MarketingWhatsAppSender(MarketingHttp http,
            @Value("${app.crm.marketing.whatsapp-base:https://graph.facebook.com/v27.0}") String base) {
        this.http = http;
        this.base = base;
    }

    /** For tests: another server in place of Meta. */
    void redirectTo(String url) {
        this.base = url;
    }

    @Override
    public Set<String> providers() {
        return Set.of(PROVIDER);
    }

    private static Map<String, String> auth(Account a) {
        return Map.of("Authorization", "Bearer " + a.secret("accessToken"));
    }

    @Override
    public Check check(Account a) {
        try {
            Reply r = http.get(base + "/" + a.setting("phoneNumberId") + "?fields=display_phone_number,verified_name",
                    auth(a));
            return r.ok() ? new Check(true, (r.json().path("verified_name").asString("") + " "
                    + r.json().path("display_phone_number").asString("")).trim()) : new Check(false, error(r));
        } catch (NotSent | NoAnswer e) {
            return new Check(false, e.getMessage());
        }
    }

    /** What Meta says is wrong, in its own words. */
    private static String error(Reply r) {
        JsonNode e = r.json().path("error");
        String details = e.path("error_data").path("details").asString("");
        String text = details.isEmpty() ? e.path("message").asString("") : details;
        return "WhatsApp answered: " + (text.isEmpty() ? "error " + r.status() : text);
    }

    @Override
    public Line open(Account a) {
        return m -> send(a, m, "messages");
    }

    private Result send(Account a, Outgoing m, String endpoint) {
        Template t = m.template();
        List<Map<String, Object>> values = new ArrayList<>();
        for (int i = 0; i < t.values().size(); i++) {
            Map<String, Object> p = Obj.of("type", "text", "text", t.values().get(i));
            if (i < t.names().size()) {
                p.put("parameter_name", t.names().get(i));
            }
            values.add(p);
        }
        Map<String, Object> template = Obj.of("name", t.name(), "language", Obj.of("code", t.language()));
        if (!values.isEmpty()) {
            template.put("components", List.of(Obj.of("type", "body", "parameters", values)));
        }
        Reply r;
        try {
            r = http.postJson(base + "/" + a.setting("phoneNumberId") + "/" + endpoint, auth(a), Obj.of(
                    "messaging_product", "whatsapp", "recipient_type", "individual", "to", m.to(), "type", "template",
                    "template", template));
        } catch (NotSent e) {
            return Result.offline(e.getMessage(), null);
        } catch (NoAnswer e) {
            return Result.of(Outcome.UNKNOWN, e.getMessage());
        }
        if (r.ok()) {
            String id = r.json().path("messages").path(0).path("id").asString("");
            return id.isEmpty() ? Result.of(Outcome.UNKNOWN, "WhatsApp gave no message id") : Result.sent(id);
        }
        int code = r.json().path("error").path("code").asInt(0);
        if (code == OTHER_ENDPOINT && "messages".equals(endpoint)) {
            return send(a, m, "marketing_messages");
        }
        if (code == STOPPED) {
            return Result.of(Outcome.OPTED_OUT, "Stopped marketing messages in WhatsApp");
        }
        if (THIS_PERSON.contains(code)) {
            return Result.of(Outcome.REFUSED, error(r));
        }
        if (LATER.contains(code)) {
            return Result.of(Outcome.RETRY, error(r));
        }
        if (BUSY.contains(code)) {
            return Result.offline(error(r), r.retryAfterSeconds());
        }
        Result general = code == 0 ? MarketingHttp.byStatus(r, "WhatsApp") : null;
        return general != null ? general : Result.of(Outcome.BLOCKED, error(r));
    }

    // ------------------------------------------------------------------ templates

    /**
     * The approved templates of the account: name, language, category, the text of the body and the names of its variables
     * in order ({@code "1"}, {@code "2"} or {@code "first_name"}). A template whose header or button has a variable is left
     * out: such a value cannot be filled in here.
     */
    List<Map<String, Object>> templates(Account a) {
        if (a.setting("businessAccountId") == null) {
            throw ApiException.badRequest("Enter the WhatsApp Business Account ID to choose from the approved templates");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        String after = null;
        for (int page = 0; page < MAX_TEMPLATE_PAGES; page++) {
            Reply r;
            try {
                r = http.get(base + "/" + a.setting("businessAccountId") + "/message_templates?limit=100"
                        + (after == null ? "" : "&after=" + MarketingHttp.encode(after)), auth(a));
            } catch (NotSent | NoAnswer e) {
                throw ApiException.badRequest(e.getMessage());
            }
            if (!r.ok()) {
                throw ApiException.badRequest(error(r));
            }
            r.json().path("data").forEach(t -> template(t, out));
            after = r.json().path("paging").path("cursors").path("after").asString("");
            if (after.isEmpty() || r.json().path("paging").path("next").isMissingNode()) {
                break;
            }
        }
        return out;
    }

    private static void template(JsonNode t, List<Map<String, Object>> out) {
        if (!"APPROVED".equals(t.path("status").asString(""))) {
            return;
        }
        String body = "";
        String around = "";
        for (JsonNode c : t.path("components")) {
            if ("BODY".equals(c.path("type").asString(""))) {
                body = c.path("text").asString("");
            } else {
                around += c.path("text").asString("");
                for (JsonNode b : c.path("buttons")) {
                    around += b.path("url").asString("");
                }
                if (!Set.of("", "TEXT").contains(c.path("format").asString(""))) {
                    around += "{{media}}"; // a picture or file has to be sent along
                }
            }
        }
        if (VARIABLE.matcher(around).find()) {
            return;
        }
        List<String> names = new ArrayList<>();
        Matcher m = VARIABLE.matcher(body);
        while (m.find()) {
            if (!names.contains(m.group(1))) {
                names.add(m.group(1));
            }
        }
        out.add(Obj.of("name", t.path("name").asString(""), "language", t.path("language").asString(""), "category",
                t.path("category").asString(""), "body", body, "variables", names));
    }
}
