package com.inventoryerp.crm.application;

import com.inventoryerp.crm.application.MarketingHttp.NoAnswer;
import com.inventoryerp.crm.application.MarketingHttp.NotSent;
import com.inventoryerp.crm.application.MarketingHttp.Reply;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * SMS over Africa's Talking ({@code /version1/messaging}, one recipient per request, so each has an outcome of its own) or
 * Twilio ({@code Messages.json}).
 */
@Component
class MarketingSmsSender implements MarketingSender {

    static final String AFRICAS_TALKING = "africastalking";
    static final String TWILIO = "twilio";

    private final MarketingHttp http;
    private String africasTalkingBase;
    private String africasTalkingSandbox;
    private String twilioBase;

    MarketingSmsSender(MarketingHttp http,
            @Value("${app.crm.marketing.africastalking-base:https://api.africastalking.com}") String africasTalkingBase,
            @Value("${app.crm.marketing.africastalking-sandbox:https://api.sandbox.africastalking.com}") String sandbox,
            @Value("${app.crm.marketing.twilio-base:https://api.twilio.com}") String twilioBase) {
        this.http = http;
        this.africasTalkingBase = africasTalkingBase;
        this.africasTalkingSandbox = sandbox;
        this.twilioBase = twilioBase;
    }

    /** For tests: another server in place of the providers. */
    void redirectTo(String base) {
        this.africasTalkingBase = base;
        this.africasTalkingSandbox = base;
        this.twilioBase = base;
    }

    @Override
    public Set<String> providers() {
        return Set.of(AFRICAS_TALKING, TWILIO);
    }

    @Override
    public Line open(Account a) {
        return TWILIO.equals(a.provider()) ? m -> twilio(a, m) : m -> africasTalking(a, m);
    }

    @Override
    public Check check(Account a) {
        try {
            if (TWILIO.equals(a.provider())) {
                Reply r = http.get(twilioBase + "/2010-04-01/Accounts/" + a.setting("accountSid") + ".json", basic(a));
                return r.ok() ? new Check(true, r.json().path("friendly_name").asString("")) : new Check(false,
                        r.status() == 401 ? "Twilio does not accept the account SID and the token" : twilioError(r));
            }
            Reply r = http.get(africasTalkingUrl(a) + "/version1/user?username=" + MarketingHttp.encode(
                    a.setting("username")), Map.of("apiKey", a.secret("apiKey")));
            return r.ok() ? new Check(true, r.json().path("UserData").path("balance").asString(""))
                    : new Check(false, r.status() == 401 ? "Africa's Talking does not accept the user name and the API key"
                            : "Africa's Talking answered: " + r.text());
        } catch (NotSent | NoAnswer e) {
            return new Check(false, e.getMessage());
        }
    }

    // ------------------------------------------------------------------ Africa's Talking

    private String africasTalkingUrl(Account a) {
        return "sandbox".equals(a.setting("username")) ? africasTalkingSandbox : africasTalkingBase;
    }

    private Result africasTalking(Account a, Outgoing m) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("username", a.setting("username"));
        form.put("to", m.to());
        form.put("message", m.text());
        form.put("bulkSMSMode", "1");
        if (a.setting("senderId") != null) {
            form.put("from", a.setting("senderId"));
        }
        Reply r;
        try {
            r = http.postForm(africasTalkingUrl(a) + "/version1/messaging", Map.of("apiKey", a.secret("apiKey")), form);
        } catch (NotSent e) {
            return Result.offline(e.getMessage(), null);
        } catch (NoAnswer e) {
            return Result.of(Outcome.UNKNOWN, e.getMessage());
        }
        Result general = MarketingHttp.byStatus(r, "Africa's Talking");
        if (general != null) {
            return general;
        }
        if (!r.ok()) {
            return Result.of(Outcome.BLOCKED, r.status() == 401 ? "Africa's Talking does not accept the user name and the"
                    + " API key" : "Africa's Talking answered: " + r.text());
        }
        JsonNode data = r.json().path("SMSMessageData");
        JsonNode to = data.path("Recipients").path(0);
        if (to.isMissingNode()) {
            // no recipient at all: the request as a whole was refused, with the reason in the message
            String why = data.path("Message").asString("");
            return Result.of(why.isEmpty() ? Outcome.UNKNOWN : Outcome.BLOCKED, "Africa's Talking answered: "
                    + (why.isEmpty() ? "nothing about this message" : why));
        }
        String status = to.path("status").asString("");
        return switch (to.path("statusCode").asInt(0)) {
            case 100, 101, 102 -> accepted(to);
            case 402 -> Result.of(Outcome.BLOCKED, "Africa's Talking does not know the sender ID ("
                    + a.setting("senderId") + ")");
            case 405 -> Result.of(Outcome.BLOCKED, "The Africa's Talking account has no credit left");
            case 406 -> Result.of(Outcome.OPTED_OUT, "Asked the network to stop these messages");
            case 409 -> Result.of(Outcome.REFUSED, "Is on the network's do-not-disturb list");
            case 403, 404 -> Result.of(Outcome.REFUSED, "Not a number that takes SMS");
            case 401, 407, 502 -> Result.of(Outcome.REFUSED, "The network did not take it (" + status + ")");
            case 500, 501 -> Result.of(Outcome.RETRY, "Africa's Talking has a problem (" + status + ")");
            default -> Result.of(Outcome.UNKNOWN, "Africa's Talking answered: " + (status.isEmpty() ? r.text() : status));
        };
    }

    private static Result accepted(JsonNode to) {
        String id = to.path("messageId").asString("");
        String[] cost = to.path("cost").asString("").trim().split("\\s+");
        BigDecimal amount = null;
        if (cost.length == 2) {
            try {
                amount = new BigDecimal(cost[1]);
            } catch (NumberFormatException e) {
                amount = null; // the price is a courtesy; the message was taken
            }
        }
        return new Result(Outcome.SENT, id.isEmpty() || "None".equals(id) ? null : id, null, null, amount,
                amount == null ? null : cost[0]);
    }

    // ------------------------------------------------------------------ Twilio

    private static Map<String, String> basic(Account a) {
        return Map.of("Authorization", "Basic " + Base64.getEncoder().encodeToString((a.setting("accountSid") + ":"
                + a.secret("authToken")).getBytes(StandardCharsets.UTF_8)));
    }

    private static String twilioError(Reply r) {
        return "Twilio answered: " + r.json().path("message").asString(r.text());
    }

    private Result twilio(Account a, Outgoing m) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("To", m.to());
        form.put("Body", m.text());
        if (a.setting("messagingServiceSid") != null) {
            form.put("MessagingServiceSid", a.setting("messagingServiceSid"));
        } else {
            form.put("From", a.setting("from"));
        }
        if (a.setting("callbackUrl") != null) {
            form.put("StatusCallback", a.setting("callbackUrl")); // Twilio reports the delivery here
        }
        Reply r;
        try {
            r = http.postForm(twilioBase + "/2010-04-01/Accounts/" + a.setting("accountSid") + "/Messages.json", basic(a),
                    form);
        } catch (NotSent e) {
            return Result.offline(e.getMessage(), null);
        } catch (NoAnswer e) {
            return Result.of(Outcome.UNKNOWN, e.getMessage());
        }
        Result general = MarketingHttp.byStatus(r, "Twilio");
        if (general != null) {
            return general;
        }
        if (r.ok()) {
            String sid = r.json().path("sid").asString("");
            return sid.isEmpty() ? Result.of(Outcome.UNKNOWN, "Twilio gave no message id") : Result.sent(sid);
        }
        return switch (r.json().path("code").asInt(0)) {
            case 21610 -> Result.of(Outcome.OPTED_OUT, "Replied STOP to an earlier message");
            case 21211, 21214, 21217, 21612, 21614, 21635 -> Result.of(Outcome.REFUSED, "Not a number that takes SMS");
            case 20003 -> Result.of(Outcome.BLOCKED, "Twilio does not accept the account SID and the token");
            default -> Result.of(Outcome.BLOCKED, twilioError(r));
        };
    }
}
