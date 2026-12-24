package com.inventoryerp.crm.application;

import static com.inventoryerp.crm.application.CrmDb.NOW;
import static com.inventoryerp.crm.application.CrmDb.blank;
import static com.inventoryerp.crm.application.CrmDb.org;
import static com.inventoryerp.crm.application.CrmDb.str;
import static com.inventoryerp.crm.application.CrmMarketingSettingsService.EMAIL;
import static com.inventoryerp.crm.application.CrmMarketingSettingsService.SMS;
import static com.inventoryerp.crm.application.CrmMarketingSettingsService.WHATSAPP;

import com.inventoryerp.crm.application.CrmMarketingSettingsService.Rules;
import com.inventoryerp.crm.application.MarketingSender.Account;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What happens to a marketing message after it has left (ADR-S109), without anybody signed in: the opt-out page and the
 * unsubscribe button of mail programs, clicks on its link, and what the providers report: deliveries, refusals and replies.
 *
 * <p>The random token of a delivery opens nothing but that person's own choice and the link of that message. A provider is
 * known by the random part of its callback address, WhatsApp by its signature as well.
 */
@Service
public class CrmMarketingPublicService {

    static final String NOT_FOUND = "This link is not valid";
    private static final int REPLY_DAYS = 30;
    private static final int MAX_REPLY = 1_000;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.ENGLISH);

    private final CrmDb db;
    private final CrmMarketingSettingsService settings;
    private final CrmMarketingPreferenceService preferences;
    private final CrmMarketingMessageService messages;
    private final CrmMarketingDispatcher dispatcher;
    private final JsonMapper mapper;
    private final TransactionTemplate tx;

    CrmMarketingPublicService(CrmDb db, CrmMarketingSettingsService settings, CrmMarketingPreferenceService preferences,
            CrmMarketingMessageService messages, CrmMarketingDispatcher dispatcher, JsonMapper mapper,
            PlatformTransactionManager transactions) {
        this.db = db;
        this.settings = settings;
        this.preferences = preferences;
        this.messages = messages;
        this.dispatcher = dispatcher;
        this.mapper = mapper;
        this.tx = new TransactionTemplate(transactions);
    }

    // ------------------------------------------------------------------ opt out

    /** Runs {@code work} as the organization of the delivery behind {@code token}. */
    private <T> T of(String token, java.util.function.Function<Map<String, Object>, T> work) {
        Map<String, Object> d = blank(token) || token.length() > 40 ? null : TenantContext.unscoped(() -> db.row("SELECT * FROM"
                + " \"CrmMarketingDelivery\" WHERE token = ? AND address IS NOT NULL", token));
        if (d == null) {
            throw ApiException.notFound(NOT_FOUND);
        }
        return as(str(d.get("organizationId")), () -> work.apply(d));
    }

    private <T> T as(String organizationId, Supplier<T> work) {
        return TenantContext.run(TenantContext.TenantStore.organization(organizationId), () -> tx.execute(s -> work.get()));
    }

    /** What the opt-out page shows: who writes, to which address (not in full), and whether they still may. */
    public Map<String, Object> page(String token) {
        if (MarketingContent.TEST_TOKEN.equals(token)) {
            return Obj.of("test", true);
        }
        return of(token, this::view);
    }

    private Map<String, Object> view(Map<String, Object> d) {
        String channel = str(d.get("channel"));
        String address = str(d.get("address"));
        return Obj.of("test", false, "organization", settings.rules().senderName(), "channel", channel, "address",
                MarketingText.masked(address), "optedOut", "opted_out".equals(preferences.of(channel, address)));
    }

    /** No more messages on the channel this one came by or, with {@code everything}, on any of them. */
    public Map<String, Object> optOut(String token, boolean everything) {
        if (MarketingContent.TEST_TOKEN.equals(token)) {
            return Obj.of("test", true);
        }
        return of(token, d -> {
            for (Address a : everything ? addresses(d) : List.of(new Address(str(d.get("channel")), str(d.get("address"))))) {
                preferences.set(a.channel(), a.address(), "opted_out", "link", null, str(d.get("partnerId")), null);
            }
            db.update("UPDATE \"CrmMarketingDelivery\" SET \"optedOutAt\" = COALESCE(\"optedOutAt\", " + NOW + ") WHERE id = ?",
                    d.get("id"));
            return view(d);
        });
    }

    /** Takes it back for the channel of this message. */
    public Map<String, Object> optIn(String token) {
        return of(token, d -> {
            preferences.set(str(d.get("channel")), str(d.get("address")), "opted_in", "link", null, str(d.get("partnerId")),
                    null);
            db.update("UPDATE \"CrmMarketingDelivery\" SET \"optedOutAt\" = NULL WHERE id = ?", d.get("id"));
            return view(d);
        });
    }

    private record Address(String channel, String address) {}

    /** Every address on file of the person a message went to. */
    private List<Address> addresses(Map<String, Object> d) {
        String country = settings.rules().country();
        Set<String> mails = new LinkedHashSet<>();
        Set<String> phones = new LinkedHashSet<>();
        (EMAIL.equals(d.get("channel")) ? mails : phones).add(str(d.get("address")));
        List<Map<String, Object>> known = new ArrayList<>(db.rows("SELECT email, phone FROM \"Partner\" WHERE id = ? AND"
                + " \"organizationId\" = ? UNION ALL SELECT NULL, \"altPhone\" FROM \"Partner\" WHERE id = ? AND"
                + " \"organizationId\" = ? UNION ALL SELECT email, phone FROM \"Deal\" WHERE id = ? AND \"organizationId\" = ?",
                d.get("partnerId"), org(), d.get("partnerId"), org(), d.get("dealId"), org()));
        for (Map<String, Object> k : known) {
            mails.add(MarketingText.email(str(k.get("email"))));
            phones.add(MarketingText.phone(str(k.get("phone")), country));
        }
        List<Address> out = new ArrayList<>();
        mails.stream().filter(a -> a != null).forEach(a -> out.add(new Address(EMAIL, a)));
        phones.stream().filter(a -> a != null).forEach(a -> {
            out.add(new Address(SMS, a));
            out.add(new Address(WHATSAPP, a));
        });
        return out;
    }

    /** Counts a click and returns the link of the message; never an address from the request. */
    public String click(String token) {
        return of(token, d -> {
            boolean followUp = d.get("followUpId") != null;
            Map<String, Object> m = db.row("SELECT \"linkUrl\" FROM \"" + (followUp ? "CrmFollowUp" : "CrmMarketingMessage")
                    + "\" WHERE id = ? AND \"organizationId\" = ?", d.get(followUp ? "followUpId" : "messageId"), org());
            String url = m == null ? null : str(m.get("linkUrl"));
            if (url == null) {
                throw ApiException.notFound(NOT_FOUND);
            }
            db.update("UPDATE \"CrmMarketingDelivery\" SET clicks = clicks + 1, \"clickedAt\" = COALESCE(\"clickedAt\", " + NOW
                    + ") WHERE id = ?", d.get("id"));
            return url;
        });
    }

    // ------------------------------------------------------------------ providers

    private Map<String, Object> account(String channel, String key) {
        Map<String, Object> a = TenantContext.unscoped(() -> settings.byCallbackKey(channel, key));
        if (a == null) {
            throw ApiException.notFound(NOT_FOUND);
        }
        return a;
    }

    /** Meta asks once whether this address is meant for it; the answer is the challenge it sent. */
    public String verifyWhatsApp(String key, String mode, String token, String challenge) {
        account(WHATSAPP, key);
        if (!"subscribe".equals(mode) || !key.equals(token) || challenge == null || !challenge.matches("[A-Za-z0-9_-]{1,200}")) {
            throw ApiException.forbidden("The verify token is not right");
        }
        return challenge;
    }

    /** Deliveries, refusals, replies and stop requests from WhatsApp. {@code body} is what the signature was made of. */
    public void whatsApp(String key, byte[] body, String signature) {
        Map<String, Object> found = account(WHATSAPP, key);
        as(str(found.get("organizationId")), () -> {
            Account a = settings.account(WHATSAPP);
            String secret = a == null ? null : a.secret("appSecret");
            if (secret == null || signature == null || !MessageDigest.isEqual(("sha256=" + hmac(secret, body)).getBytes(
                    StandardCharsets.UTF_8), signature.getBytes(StandardCharsets.UTF_8))) {
                throw ApiException.forbidden("The signature is not right");
            }
            JsonNode root;
            try {
                root = mapper.readTree(body);
            } catch (RuntimeException e) {
                throw ApiException.badRequest("Not JSON");
            }
            for (JsonNode entry : root.path("entry")) {
                for (JsonNode change : entry.path("changes")) {
                    whatsApp(change.path("value"), found);
                }
            }
            return null;
        });
    }

    private void whatsApp(JsonNode v, Map<String, Object> account) {
        for (JsonNode s : v.path("statuses")) {
            JsonNode error = s.path("errors").path(0);
            boolean stopped = error.path("code").asInt(0) == MarketingWhatsAppSender.STOPPED;
            String details = error.path("error_data").path("details").asString("");
            status(WHATSAPP, s.path("id").asString(""), switch (s.path("status").asString("")) {
                case "delivered", "read" -> "delivered";
                case "failed" -> stopped ? "opted_out" : "failed";
                default -> null;
            }, details.isEmpty() ? error.path("title").asString("Not delivered") : details);
        }
        for (JsonNode p : v.path("user_preferences")) {
            wish(WHATSAPP, p.path("wa_id").asString(""), "stop".equals(p.path("value").asString("")) ? "stop" : "start",
                    "provider");
        }
        for (JsonNode m : v.path("messages")) {
            String type = m.path("type").asString("");
            String text = switch (type) {
                case "text" -> m.path("text").path("body").asString("");
                case "button" -> m.path("button").path("text").asString("");
                case "interactive" -> m.path("interactive").path("button_reply").path("title").asString("");
                default -> "(" + type + ")";
            };
            long at = m.path("timestamp").asLong(0);
            reply(WHATSAPP, m.path("from").asString(""), text, at == 0 ? Instant.now() : Instant.ofEpochSecond(at), account);
        }
    }

    private static String hmac(String secret, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Deliveries, replies and stop requests from an SMS provider. Africa's Talking has one form for each and all of them
     * may come to this one address: what is in the form tells them apart.
     */
    public void sms(String key, Map<String, String> f) {
        Map<String, Object> found = account(SMS, key);
        as(str(found.get("organizationId")), () -> {
            if (MarketingSmsSender.TWILIO.equals(found.get("provider"))) {
                twilio(f, found);
            } else {
                africasTalking(f, found);
            }
            return null;
        });
    }

    private void africasTalking(Map<String, String> f, Map<String, Object> account) {
        if (f.get("text") != null && f.get("from") != null) {
            reply(SMS, f.get("from"), f.get("text"), Instant.now(), account);
        } else if (f.get("status") != null && f.get("id") != null) {
            String why = blank(f.get("failureReason")) ? f.get("status") : f.get("failureReason");
            status(SMS, f.get("id"), switch (f.get("status")) {
                case "Success" -> "delivered";
                case "Failed", "Rejected", "AbsentSubscriber", "Expired" -> "UserInBlacklist".equalsIgnoreCase(why)
                        ? "opted_out" : "failed";
                default -> null;
            }, inWords(why));
        } else if (f.get("phoneNumber") != null) {
            wish(SMS, f.get("phoneNumber"), "stop", "provider");
        }
    }

    private void twilio(Map<String, String> f, Map<String, Object> account) {
        if (f.get("Body") != null && f.get("From") != null) {
            reply(SMS, f.get("From"), f.get("Body"), Instant.now(), account);
        } else if (f.get("MessageStatus") != null && f.get("MessageSid") != null) {
            status(SMS, f.get("MessageSid"), switch (f.get("MessageStatus")) {
                case "delivered" -> "delivered";
                case "failed", "undelivered" -> "21610".equals(f.get("ErrorCode")) ? "opted_out" : "failed";
                default -> null;
            }, inWords(f.get("ErrorCode")));
        }
    }

    /** What an SMS provider reports in place of a delivery, in words; a code that is not known here is shown as it came. */
    private static String inWords(String code) {
        return switch (blank(code) ? "" : code.trim().toLowerCase(Locale.ROOT)) {
            case "" -> "The network did not deliver it";
            case "absentsubscriber", "expired", "30003" -> "The phone was off or out of reach";
            case "userdoesnotexist", "notnetworksubcriber", "notnetworksubscriber", "30005" -> "This number does not exist";
            case "userisinactive", "useraccountsuspended" -> "This number is not in use";
            case "donotdisturbrejection" -> "Is on the network's do-not-disturb list";
            case "30006" -> "Not a number that takes SMS";
            default -> "The network did not deliver it (" + code.trim() + ")";
        };
    }

    /** Records how a message fared. A report only ever moves it on: "sent" after "delivered" changes nothing. */
    private void status(String channel, String providerId, String status, String reason) {
        if (blank(providerId) || status == null) {
            return;
        }
        String why = reason.length() > 400 ? reason.substring(0, 400) : reason;
        List<Map<String, Object>> changed = switch (status) {
            case "delivered" -> db.rows("UPDATE \"CrmMarketingDelivery\" SET status = 'delivered', reason = NULL, \"updatedAt\" = "
                    + NOW + " WHERE \"providerId\" = ? AND \"organizationId\" = ? AND channel = ? AND status IN ('sent',"
                    + " 'unknown') RETURNING *", providerId, org(), channel);
            case "opted_out" -> db.rows("UPDATE \"CrmMarketingDelivery\" SET status = 'skipped', reason = 'opted_out',"
                    + " \"optedOutAt\" = " + NOW + ", \"updatedAt\" = " + NOW + " WHERE \"providerId\" = ? AND \"organizationId\" ="
                    + " ? AND channel = ? AND status IN ('sent', 'unknown') RETURNING *", providerId, org(), channel);
            default -> db.rows("UPDATE \"CrmMarketingDelivery\" SET status = 'failed', reason = ?, \"updatedAt\" = " + NOW
                    + " WHERE \"providerId\" = ? AND \"organizationId\" = ? AND channel = ? AND status IN ('sent', 'unknown')"
                    + " RETURNING *", why, providerId, org(), channel);
        };
        for (Map<String, Object> d : changed) {
            if ("opted_out".equals(status)) {
                preferences.set(channel, str(d.get("address")), "opted_out", "provider", null, str(d.get("partnerId")), null);
            } else if ("failed".equals(status)) {
                dispatcher.lookAt(d, why);
            }
        }
    }

    /** Somebody wants no more messages ({@code "stop"}) or wants them again. */
    private void wish(String channel, String from, String wish, String source) {
        Rules rules = settings.rules();
        String address = number(from, rules);
        if (address == null) {
            return;
        }
        Map<String, Object> d = last(channel, address);
        preferences.set(channel, address, "stop".equals(wish) ? "opted_out" : "opted_in", source, null, d == null ? null
                : str(d.get("partnerId")), null);
        if (d != null && "stop".equals(wish)) {
            db.update("UPDATE \"CrmMarketingDelivery\" SET \"optedOutAt\" = COALESCE(\"optedOutAt\", " + NOW + ") WHERE id = ?",
                    d.get("id"));
        }
    }

    /** WhatsApp gives numbers with the country and without the plus. */
    private static String number(String from, Rules rules) {
        return blank(from) ? null : MarketingText.phone(from.matches("[1-9][0-9]{8,14}") ? "+" + from : from, rules.country());
    }

    private Map<String, Object> last(String channel, String address) {
        return db.row("SELECT * FROM \"CrmMarketingDelivery\" WHERE \"organizationId\" = ? AND channel = ? AND address = ? AND"
                + " \"sentAt\" >= " + NOW + " - interval '" + REPLY_DAYS + " days' ORDER BY \"sentAt\" DESC LIMIT 1", org(), channel,
                address);
    }

    /**
     * Somebody answered. "Stop" and the like are done; anything else becomes a task for whoever looks after the person, so
     * a question to a marketing message does not go unread. Further answers join the task while it is open.
     */
    private void reply(String channel, String from, String text, Instant at, Map<String, Object> account) {
        String wish = MarketingText.wish(text);
        if (wish != null) {
            wish(channel, from, wish, "reply");
            return;
        }
        Rules rules = settings.rules();
        String address = number(from, rules);
        if (address == null || blank(text)) {
            return;
        }
        Map<String, Object> d = last(channel, address);
        Map<String, Object> parent = d == null ? null : db.row("SELECT name, COALESCE(\"startedById\", \"createdById\") AS \"by\""
                + " FROM \"CrmMarketingMessage\" WHERE id = ? UNION ALL SELECT name, COALESCE(\"activatedById\", \"createdById\")"
                + " FROM \"CrmFollowUp\" WHERE id = ?", d.get("messageId"), d.get("followUpId"));
        String line = at.atZone(BusinessZone.get()).format(TIME) + ": " + (text.length() > MAX_REPLY ? text.substring(0,
                MAX_REPLY) : text);
        String subject = channel + ":" + address;
        Map<String, Object> open = db.row("SELECT id, body FROM \"Activity\" WHERE \"organizationId\" = ? AND \"subjectType\" ="
                + " 'marketing_reply' AND \"subjectId\" = ? AND status::text IN ('todo', 'in_progress') AND \"deletedAt\" IS NULL"
                + " ORDER BY \"createdAt\" DESC LIMIT 1 FOR UPDATE", org(), subject);
        if (open != null) {
            String body = str(open.get("body"));
            if (!body.contains(line) && body.length() < 10_000) { // the provider sends the same reply again now and then
                db.update("UPDATE \"Activity\" SET body = ?, \"updatedAt\" = " + NOW + " WHERE id = ?", body + "\n" + line,
                        open.get("id"));
            }
            return;
        }
        String name = d == null ? address : str(d.get("name"));
        String who = d == null ? null : str(db.row("SELECT COALESCE((SELECT u.id FROM \"Deal\" x JOIN \"User\" u ON u.id ="
                + " x.\"ownerId\" WHERE x.id = ? AND u.\"deletedAt\" IS NULL), (SELECT u.id FROM \"Partner\" p JOIN \"User\" u ON"
                + " u.id = p.\"salespersonId\" WHERE p.id = ? AND u.\"deletedAt\" IS NULL)) AS id", d.get("dealId"), d.get(
                        "partnerId")).get("id"));
        if (who == null) {
            who = parent == null ? str(account.get("updatedById")) : str(parent.get("by"));
        }
        String title = "Answer " + name + (WHATSAPP.equals(channel) ? " on WhatsApp" : " (SMS)");
        String id = CrmDb.newId();
        db.update("INSERT INTO \"Activity\" (id, \"organizationId\", type, title, body, \"subjectType\", \"subjectId\","
                + " \"dealId\", \"partnerId\", \"dueAt\", status, \"assignedToId\", \"occurredAt\", \"updatedAt\") VALUES (?, ?,"
                + " 'task'::\"ActivityType\", ?, ?, 'marketing_reply', ?, ?, ?, " + NOW + ", 'todo'::\"TaskStatus\", ?, " + NOW
                + ", " + NOW + ")", id, org(), title, address + (parent == null ? "" : ", after \"" + parent.get("name") + "\"")
                        + "\n" + line, subject, d == null ? null : d.get("dealId"), d == null ? null : d.get("partnerId"), who);
        if (who != null) {
            messages.tell(Obj.of("by", who), "by", title, line, "/crm/activities");
        }
    }
}
