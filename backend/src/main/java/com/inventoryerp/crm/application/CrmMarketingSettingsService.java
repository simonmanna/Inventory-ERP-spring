package com.inventoryerp.crm.application;

import static com.inventoryerp.crm.application.CrmDb.blank;
import static com.inventoryerp.crm.application.CrmDb.org;
import static com.inventoryerp.crm.application.CrmDb.str;
import static com.inventoryerp.crm.application.CrmDb.user;

import com.inventoryerp.crm.application.MarketingSender.Account;
import com.inventoryerp.crm.application.MarketingSender.Check;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.auth.EncryptionService;
import com.inventoryerp.kernel.auth.EncryptionService.Encrypted;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.EntityJson;
import java.security.SecureRandom;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * How a company sends marketing messages (ADR-S109): the rules (public address, quiet hours, daily limits, consent,
 * footers) and its own mail, SMS and WhatsApp account. Passwords and keys are encrypted, never returned and never logged;
 * the mail server of a stored password can only be changed together with the password.
 */
@Service
public class CrmMarketingSettingsService {

    static final String EMAIL = "email";
    static final String SMS = "sms";
    static final String WHATSAPP = "whatsapp";
    static final List<String> CHANNELS = List.of(EMAIL, SMS, WHATSAPP);

    static final String DEFAULT_EMAIL_FOOTER = "You receive this e-mail because you are a customer or contact of"
            + " {{organization}}. Unsubscribe: {{opt_out_link}}";
    static final String DEFAULT_SMS_FOOTER = "Stop: {{opt_out_link}}";

    private static final String LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern PUBLIC_URL = Pattern.compile("^https?://[A-Za-z0-9.-]+(:[0-9]{1,5})?$");
    private static final Pattern TIME = Pattern.compile("^([01][0-9]|2[0-3]):[0-5][0-9]$");

    /** What an account of a provider consists of; a field maps to the form its value must have. */
    private record Provider(String channel, String title, Map<String, String> required, Map<String, String> optional,
            List<String> secrets, List<String> optionalSecrets) {}

    private static final Map<String, Provider> PROVIDERS = Map.of(
            MarketingEmailSender.PROVIDER, new Provider(EMAIL, "mail server",
                    Map.of("host", "[A-Za-z0-9.-]{1,253}", "port", "[0-9]{1,5}", "security", "ssl|starttls|none",
                            "fromAddress", "[^\\s@<>,;]+@[^\\s@<>,;]+\\.[^\\s@<>,;]+"),
                    Map.of("username", ".{1,200}", "replyTo", "[^\\s@<>,;]+@[^\\s@<>,;]+\\.[^\\s@<>,;]+"),
                    List.of(), List.of("password")),
            MarketingSmsSender.AFRICAS_TALKING, new Provider(SMS, "Africa's Talking", Map.of("username",
                    "[A-Za-z0-9_.-]{1,60}"), Map.of("senderId", "[A-Za-z0-9 _.-]{1,15}"), List.of("apiKey"), List.of()),
            MarketingSmsSender.TWILIO, new Provider(SMS, "Twilio", Map.of("accountSid", "AC[0-9a-fA-F]{32}"),
                    Map.of("from", "\\+?[A-Za-z0-9 ]{2,20}", "messagingServiceSid", "MG[0-9a-fA-F]{32}"),
                    List.of("authToken"), List.of()),
            MarketingWhatsAppSender.PROVIDER, new Provider(WHATSAPP, "WhatsApp", Map.of("phoneNumberId", "[0-9]{5,25}"),
                    Map.of("businessAccountId", "[0-9]{5,25}"), List.of("accessToken"), List.of("appSecret")));

    /** The rules in force, with the defaults filled in. */
    record Rules(String publicUrl, String senderName, String country, LocalTime quietFrom, LocalTime quietTo,
            Map<String, Integer> limits, Map<String, Boolean> consent, String emailFooter, String smsFooter) {

        /** Is {@code now} a time of day at which nobody is written to? */
        boolean quiet(LocalTime now) {
            if (quietFrom.equals(quietTo)) {
                return false;
            }
            boolean after = !now.isBefore(quietFrom);
            boolean before = now.isBefore(quietTo);
            return quietFrom.isBefore(quietTo) ? after && before : after || before;
        }

        String footer(String channel) {
            return EMAIL.equals(channel) ? emailFooter : smsFooter;
        }
    }

    private final CrmDb db;
    private final EncryptionService encryption;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final Map<String, MarketingSender> senders = new LinkedHashMap<>();
    private final MarketingEmailSender mail;
    private final MarketingWhatsAppSender whatsApp;

    CrmMarketingSettingsService(CrmDb db, EncryptionService encryption, AuditService audit,
            PlatformTransactionManager transactions, List<MarketingSender> senders, MarketingEmailSender mail,
            MarketingWhatsAppSender whatsApp) {
        this.db = db;
        this.encryption = encryption;
        this.audit = audit;
        this.tx = new TransactionTemplate(transactions);
        senders.forEach(s -> s.providers().forEach(p -> this.senders.put(p, s)));
        this.mail = mail;
        this.whatsApp = whatsApp;
    }

    static String channel(Object v) {
        String c = str(v);
        if (c == null || !CHANNELS.contains(c)) {
            throw ApiException.badRequest("channel must be one of: " + String.join(", ", CHANNELS));
        }
        return c;
    }

    /** A random word of {@code length} letters and digits that are not mixed up when read aloud. */
    static String random(int length) {
        StringBuilder b = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            b.append(LETTERS.charAt(RANDOM.nextInt(LETTERS.length())));
        }
        return b.toString();
    }

    // ------------------------------------------------------------------ rules

    @Transactional
    public Map<String, Object> settings() {
        Map<String, Object> s = row();
        s.put("organizationName", s.remove("orgName"));
        s.put("suggestedCountryCode", MarketingText.callingCode(str(s.remove("currencyCode"))));
        s.put("defaultEmailFooter", DEFAULT_EMAIL_FOOTER);
        s.put("defaultSmsFooter", DEFAULT_SMS_FOOTER);
        List<Map<String, Object>> channels = new ArrayList<>();
        for (Map<String, Object> a : accounts()) {
            channels.add(Obj.of("channel", a.get("channel"), "provider", a.get("provider"), "ready", a.get("isActive"),
                    "problem", a.get("problem")));
        }
        s.put("channels", channels);
        return s;
    }

    private Map<String, Object> row() {
        db.update("INSERT INTO \"CrmMarketingSettings\" (\"organizationId\") VALUES (?) ON CONFLICT DO NOTHING", org());
        return db.row("SELECT s.*, o.name AS \"orgName\", o.\"currencyCode\" FROM \"CrmMarketingSettings\" s JOIN"
                + " \"Organization\" o ON o.id = s.\"organizationId\" WHERE s.\"organizationId\" = ?", org());
    }

    /** The rules of the current organization. */
    @Transactional
    Rules rules() {
        Map<String, Object> s = row();
        Map<String, Integer> limits = new LinkedHashMap<>();
        Map<String, Boolean> consent = new LinkedHashMap<>();
        for (String c : CHANNELS) {
            limits.put(c, ((Number) s.get(c + "DailyLimit")).intValue());
            consent.put(c, Boolean.TRUE.equals(s.get(c + "NeedsConsent")));
        }
        return new Rules(str(s.get("publicUrl")), or(s.get("senderName"), str(s.get("orgName"))), or(s.get(
                "phoneCountryCode"), MarketingText.callingCode(str(s.get("currencyCode")))), LocalTime.parse(str(s.get(
                        "quietFrom"))), LocalTime.parse(str(s.get("quietTo"))), limits, consent, or(s.get("emailFooter"),
                                DEFAULT_EMAIL_FOOTER), or(s.get("smsFooter"), DEFAULT_SMS_FOOTER));
    }

    private static String or(Object v, String other) {
        return v == null || v.toString().isBlank() ? other : v.toString();
    }

    @Transactional
    public Map<String, Object> updateSettings(Map<String, Object> in) {
        Map<String, Object> before = row();
        Map<String, Object> d = new LinkedHashMap<>();
        if (in.containsKey("publicUrl")) {
            String url = trimmed(in.get("publicUrl"), "publicUrl", 200);
            url = url == null ? null : url.replaceAll("/+$", "");
            if (url != null && !PUBLIC_URL.matcher(url).matches()) {
                throw ApiException.badRequest("The public address must look like https://www.example.com");
            }
            d.put("publicUrl", url);
        }
        if (in.containsKey("senderName")) {
            d.put("senderName", trimmed(in.get("senderName"), "senderName", 60));
        }
        if (in.containsKey("phoneCountryCode")) {
            String code = trimmed(in.get("phoneCountryCode"), "phoneCountryCode", 6);
            code = code == null ? null : code.replaceFirst("^(\\+|00)", "");
            if (code != null && !code.matches("[1-9][0-9]{0,3}")) {
                throw ApiException.badRequest("The country code must look like 256");
            }
            d.put("phoneCountryCode", code);
        }
        for (String k : List.of("quietFrom", "quietTo")) {
            if (in.containsKey(k)) {
                String t = str(in.get(k));
                if (t == null || !TIME.matcher(t).matches()) {
                    throw ApiException.badRequest(k + " must be a time like 20:00");
                }
                d.put(k, t);
            }
        }
        for (String c : CHANNELS) {
            if (in.containsKey(c + "DailyLimit")) {
                Integer n = CrmDb.intOf(in.get(c + "DailyLimit"), c + "DailyLimit");
                if (n == null || n < 1 || n > 100_000) {
                    throw ApiException.badRequest(c + "DailyLimit must be between 1 and 100000");
                }
                d.put(c + "DailyLimit", n);
            }
            if (in.containsKey(c + "NeedsConsent")) {
                d.put(c + "NeedsConsent", Boolean.TRUE.equals(in.get(c + "NeedsConsent")));
            }
        }
        for (String k : List.of("emailFooter", "smsFooter")) {
            if (in.containsKey(k)) {
                String f = trimmed(in.get(k), k, 400);
                if (f != null) {
                    MarketingText.checkPlaceholders(f, List.of("organization", MarketingText.OPT_OUT));
                    if (!MarketingText.used(f).contains(MarketingText.OPT_OUT)) {
                        throw ApiException.badRequest("The footer must contain {{opt_out_link}}");
                    }
                }
                d.put(k, f);
            }
        }
        List<String> sets = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        d.forEach((k, v) -> {
            sets.add("\"" + k + "\" = ?");
            params.add(v);
        });
        params.add(user());
        params.add(org());
        db.update("UPDATE \"CrmMarketingSettings\" SET " + String.join(", ", sets) + (sets.isEmpty() ? "" : ", ")
                + "\"updatedById\" = ?, \"updatedAt\" = " + CrmDb.NOW + " WHERE \"organizationId\" = ?", params.toArray());
        Map<String, Object> old = new LinkedHashMap<>();
        d.keySet().forEach(k -> old.put(k, before.get(k)));
        audit.record(AuditInput.of("CrmMarketingSettings", org(), "update", old, d));
        return settings();
    }

    static String trimmed(Object v, String field, int max) {
        if (v != null && !(v instanceof String) && !(v instanceof Number)) {
            throw ApiException.badRequest(field + " must be a string");
        }
        String s = v == null ? "" : v.toString().trim();
        if (s.length() > max) {
            throw ApiException.badRequest(field + " must be at most " + max + " characters");
        }
        return s.isEmpty() ? null : s;
    }

    // ------------------------------------------------------------------ accounts

    /** The three channels with their account, if any: what it is, which secrets are stored, whether it works. */
    @Transactional
    public List<Map<String, Object>> accounts() {
        Rules rules = rules();
        List<Map<String, Object>> out = new ArrayList<>();
        for (String c : CHANNELS) {
            Map<String, Object> a = accountRow(c);
            out.add(a == null ? Obj.of("channel", c, "provider", null, "isActive", false) : view(a, rules));
        }
        return out;
    }

    private Map<String, Object> view(Map<String, Object> a, Rules rules) {
        String c = str(a.get("channel"));
        Map<String, String> secrets = secrets(a);
        return Obj.of("channel", c, "provider", a.get("provider"), "settings", a.get("settings"), "secrets", secrets == null
                ? List.of() : List.copyOf(secrets.keySet()), "isActive", a.get("isActive"), "checkedAt", a.get("checkedAt"),
                "problem", secrets == null ? UNREADABLE : a.get("problem"), "callbackUrl", EMAIL.equals(c) || rules.publicUrl() == null ? null : callbackUrl(rules, c,
                        str(a.get("callbackKey"))), "verifyToken", WHATSAPP.equals(c) ? a.get("callbackKey") : null);
    }

    static String callbackUrl(Rules rules, String channel, String key) {
        return rules.publicUrl() + "/api/v1/public/crm/marketing/callbacks/" + channel + "/" + key;
    }

    private Map<String, Object> accountRow(String channel) {
        return db.row("SELECT * FROM \"CrmMarketingAccount\" WHERE \"organizationId\" = ? AND channel = ?", org(), channel);
    }

    static final String UNREADABLE = "The stored password or key cannot be read any more; enter it again";

    /** The passwords and keys of an account row; null when they cannot be opened, because the server's key has changed. */
    @SuppressWarnings("unchecked")
    private Map<String, String> secrets(Map<String, Object> a) {
        if (a == null || a.get("secretCiphertext") == null) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        try {
            ((Map<String, Object>) EntityJson.plain(EntityJson.parseJson(encryption.decrypt(new Encrypted(str(a.get(
                    "secretCiphertext")), str(a.get("secretIv")), str(a.get("secretTag"))))))).forEach((k, v) -> out.put(k, str(v)));
        } catch (RuntimeException e) {
            return null;
        }
        return out;
    }

    /** Stores the account of a channel and tries it; the answer says whether it works. A secret left out stays. */
    public Map<String, Object> saveAccount(String channel, Map<String, Object> in) {
        channel(channel);
        tx.executeWithoutResult(s -> store(channel, in));
        return checkAccount(channel);
    }

    @SuppressWarnings("unchecked")
    private void store(String channel, Map<String, Object> in) {
        String name = str(in.get("provider"));
        Provider p = name == null ? null : PROVIDERS.get(name);
        if (p == null || !p.channel().equals(channel)) {
            throw ApiException.badRequest("provider is not one for " + channel);
        }
        Map<String, Object> given = in.get("settings") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        Map<String, Object> settings = new LinkedHashMap<>();
        p.required().forEach((k, form) -> settings.put(k, field(given, k, form, true)));
        p.optional().forEach((k, form) -> settings.put(k, field(given, k, form, false)));
        settings.values().removeIf(v -> v == null);

        Map<String, Object> old = accountRow(channel);
        boolean same = old != null && name.equals(old.get("provider"));
        Map<String, String> kept = same && secrets(old) != null ? secrets(old) : Map.of();
        Map<String, Object> entered = in.get("secrets") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        Map<String, String> secrets = new LinkedHashMap<>();
        for (List<String> names : List.of(p.secrets(), p.optionalSecrets())) {
            for (String k : names) {
                String v = trimmed(entered.get(k), k, 2_000);
                if (v != null && v.matches("password".equals(k) ? ".*\\p{Cntrl}.*" : ".*[\\s\\p{Cntrl}].*")) {
                    throw ApiException.badRequest(k + " is not valid");
                }
                secrets.put(k, v != null ? v : kept.get(k));
            }
        }
        secrets.values().removeIf(v -> v == null);
        for (String k : p.secrets()) {
            if (!secrets.containsKey(k)) {
                throw ApiException.badRequest("Enter the " + k + " of " + p.title());
            }
        }
        if (EMAIL.equals(channel)) {
            checkMail(settings, secrets, same ? old : null, trimmed(entered.get("password"), "password", 2_000) != null);
        }
        if (MarketingSmsSender.TWILIO.equals(name) && settings.get("from") == null
                && settings.get("messagingServiceSid") == null) {
            throw ApiException.badRequest("Enter the number the messages come from or a messaging service");
        }
        Encrypted sealed = secrets.isEmpty() ? null : encryption.encrypt(EntityJson.toJson(secrets));
        db.update("INSERT INTO \"CrmMarketingAccount\" (id, \"organizationId\", channel, provider, settings,"
                + " \"secretCiphertext\", \"secretIv\", \"secretTag\", \"callbackKey\", \"isActive\", \"updatedById\") VALUES"
                + " (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?) ON CONFLICT (\"organizationId\", channel) DO UPDATE SET provider ="
                + " EXCLUDED.provider, settings = EXCLUDED.settings, \"secretCiphertext\" = EXCLUDED.\"secretCiphertext\","
                + " \"secretIv\" = EXCLUDED.\"secretIv\", \"secretTag\" = EXCLUDED.\"secretTag\", \"isActive\" ="
                + " EXCLUDED.\"isActive\", \"updatedById\" = EXCLUDED.\"updatedById\", \"updatedAt\" = " + CrmDb.NOW,
                CrmDb.newId(), org(), channel, name, EntityJson.toJson(settings), sealed == null ? null : sealed.ciphertext(),
                sealed == null ? null : sealed.iv(), sealed == null ? null : sealed.tag(), random(32),
                !Boolean.FALSE.equals(in.get("isActive")), user());
        audit.record(AuditInput.of("CrmMarketingAccount", channel, old == null ? "create" : "update",
                old == null ? null : Obj.of("provider", old.get("provider"), "settings", old.get("settings")),
                Obj.of("provider", name, "settings", settings, "secretsEntered", entered.entrySet().stream().filter(e ->
                        e.getValue() != null && !e.getValue().toString().isBlank()).map(Map.Entry::getKey).toList())));
    }

    private void checkMail(Map<String, Object> settings, Map<String, String> secrets, Map<String, Object> old,
            boolean passwordEntered) {
        boolean login = settings.get("username") != null;
        if (!login) {
            secrets.remove("password");
        } else if (!secrets.containsKey("password")) {
            throw ApiException.badRequest("Enter the password of the mail account");
        } else if ("none".equals(settings.get("security"))) {
            throw ApiException.badRequest("A password needs an encrypted connection: choose STARTTLS or SSL");
        }
        if (login && old != null && !passwordEntered && EntityJson.plain(old.get("settings")) instanceof Map<?, ?> o
                && !(settings.get("host").equals(o.get("host")) && settings.get("port").equals(o.get("port"))
                        && settings.get("security").equals(o.get("security")))) {
            throw ApiException.badRequest("Enter the password again: the mail server has changed");
        }
        String refusal = mail.refusal(str(settings.get("host")), Integer.parseInt(str(settings.get("port"))));
        if (refusal != null) {
            throw ApiException.badRequest(refusal);
        }
    }

    private static String field(Map<String, Object> in, String key, String form, boolean required) {
        String v = trimmed(in.get(key), key, 253);
        if (v == null) {
            if (required) {
                throw ApiException.badRequest(key + " is missing");
            }
            return null;
        }
        if (!v.matches(form)) {
            throw ApiException.badRequest(key + " is not valid");
        }
        return v;
    }

    /** Tries the account without writing to anybody and remembers the answer. */
    public Map<String, Object> checkAccount(String channel) {
        channel(channel);
        Account a = tx.execute(s -> account(channel, true));
        if (a == null) {
            throw ApiException.notFound("There is no account for this channel yet");
        }
        Check c = senders.get(a.provider()).check(a);
        return tx.execute(s -> {
            note(channel, c.ok() ? null : c.text());
            Map<String, Object> out = view(accountRow(channel), rules());
            out.put("answer", c.text());
            return out;
        });
    }

    /** Remembers whether the provider works: {@code problem} is null when it does. */
    @Transactional
    void note(String channel, String problem) {
        db.update("UPDATE \"CrmMarketingAccount\" SET problem = ?, \"checkedAt\" = " + CrmDb.NOW + " WHERE"
                + " \"organizationId\" = ? AND channel = ?", problem, org(), channel);
    }

    @Transactional
    public Map<String, Object> removeAccount(String channel) {
        channel(channel);
        int n = db.update("DELETE FROM \"CrmMarketingAccount\" WHERE \"organizationId\" = ? AND channel = ?", org(), channel);
        if (n > 0) {
            audit.record(AuditInput.of("CrmMarketingAccount", channel, "delete"));
        }
        return Obj.of("channel", channel, "deleted", n > 0);
    }

    /** The account messages of {@code channel} go out with, or null when there is none or it is switched off. */
    @Transactional
    Account account(String channel) {
        return account(channel, false);
    }

    @SuppressWarnings("unchecked")
    private Account account(String channel, boolean evenOff) {
        Map<String, Object> a = accountRow(channel);
        if (a == null || !evenOff && !Boolean.TRUE.equals(a.get("isActive"))) {
            return null;
        }
        Map<String, Object> settings = new LinkedHashMap<>((Map<String, Object>) EntityJson.plain(a.get("settings")));
        Rules rules = rules();
        if (rules.publicUrl() != null) {
            settings.put("callbackUrl", callbackUrl(rules, channel, str(a.get("callbackKey"))));
        }
        Map<String, String> secrets = secrets(a);
        if (secrets == null) {
            throw ApiException.conflict(UNREADABLE);
        }
        return new Account(channel, str(a.get("provider")), settings, secrets, rules.senderName());
    }

    MarketingSender sender(Account a) {
        return senders.get(a.provider());
    }

    /** Approved WhatsApp templates, straight from Meta. */
    public List<Map<String, Object>> templates() {
        Account a = tx.execute(s -> account(WHATSAPP));
        if (a == null) {
            throw ApiException.badRequest("Set up the WhatsApp account first");
        }
        return whatsApp.templates(a);
    }

    /** The organization, provider and editor of the account behind the random part of a callback address, or null. */
    Map<String, Object> byCallbackKey(String channel, String key) {
        return blank(key) || key.length() > 60 ? null : db.row("SELECT \"organizationId\", provider, \"updatedById\" FROM"
                + " \"CrmMarketingAccount\" WHERE channel = ? AND \"callbackKey\" = ? AND \"isActive\"", channel, key);
    }
}
