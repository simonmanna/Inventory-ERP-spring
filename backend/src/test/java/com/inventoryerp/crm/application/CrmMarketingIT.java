package com.inventoryerp.crm.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.crm.application.FakeProvider.Answer;
import com.inventoryerp.crm.web.CrmMarketingController;
import com.inventoryerp.kernel.security.Permissions;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.JsonNode;

/**
 * Marketing in CRM (ADR-S109): campaigns with their results, audiences on real sales, messages that reach each person at
 * most once, opting out, provider reports and follow-ups. A mail server and a provider on this computer stand in for the
 * real ones. The people of each test live in a district of their own, so the shared demo company does not matter.
 */
class CrmMarketingIT extends ApiTestSupport {

    static final String M = "/crm/marketing";
    static final String SECRET = "0123456789abcdef0123456789abcdef";

    @Autowired
    CrmMarketingDispatcher dispatcher;
    @Autowired
    MarketingSmsSender sms;
    @Autowired
    MarketingWhatsAppSender whatsApp;
    @Autowired
    MarketingEmailSender mailer;
    @Autowired
    CrmLeadFormService forms;

    final String sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
    final AtomicInteger seq = new AtomicInteger();
    FakeProvider provider;
    FakeMailServer mail;
    String service;
    String smsKey;
    String whatsAppKey;

    @BeforeAll
    void fixtures() {
        provider = new FakeProvider();
        mail = new FakeMailServer();
        sms.redirectTo(provider.url());
        whatsApp.redirectTo(provider.url());
        mailer.allowPrivate(true);
        service = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"salesPrice\", \"costPrice\","
                + " \"trackInventory\", \"updatedAt\") VALUES (?, ?, ?, ?, 'service', 100, 0, false, now())").params(service,
                        demoOrg, "MKT-" + sfx, "Marketing service " + sfx).update();
        ok(200, "PUT", M + "/settings", Map.of("publicUrl", "https://shop.test/", "senderName", "Kampala Drinks",
                "phoneCountryCode", "+256"));
        ok(200, "PUT", M + "/accounts/sms", Map.of("provider", "africastalking", "settings", Map.of("username", "shop",
                "senderId", "SHOP"), "secrets", Map.of("apiKey", "very-secret-key")));
        ok(200, "PUT", M + "/accounts/email", Map.of("provider", "smtp", "settings", Map.of("host", "127.0.0.1", "port",
                mail.port(), "security", "none", "fromAddress", "shop@example.test")));
        ok(200, "PUT", M + "/accounts/whatsapp", Map.of("provider", "whatsapp_cloud", "settings", Map.of("phoneNumberId",
                "11111", "businessAccountId", "22222"), "secrets", Map.of("accessToken", "wa-token", "appSecret", SECRET)));
        for (JsonNode a : ok(200, "GET", M + "/accounts", null)) {
            String url = a.path("callbackUrl").asString("");
            if ("sms".equals(a.get("channel").asString())) {
                smsKey = url.substring(url.lastIndexOf('/') + 1);
            } else if ("whatsapp".equals(a.get("channel").asString())) {
                whatsAppKey = url.substring(url.lastIndexOf('/') + 1);
            }
        }
    }

    /** No quiet hours, generous limits, a provider that takes everything, nothing left over from another test. */
    @BeforeEach
    void calm() {
        settings("quietFrom", "00:00", "quietTo", "00:00", "smsDailyLimit", 5000, "emailDailyLimit", 5000,
                "whatsappDailyLimit", 5000, "whatsappNeedsConsent", false);
        jdbc.sql("UPDATE \"CrmMarketingMessage\" SET status = 'cancelled' WHERE status IN ('scheduled', 'sending', 'paused')")
                .update();
        jdbc.sql("UPDATE \"CrmFollowUp\" SET \"isActive\" = false").update();
        provider.requests.clear();
        mail.mails.clear();
        mail.answer = c -> null;
        provider.answer = r -> r.path().startsWith("/version1/messaging") ? taken() : new Answer(200,
                "{\"messages\":[{\"id\":\"wamid." + UUID.randomUUID() + "\"}]}");
    }

    @AfterAll
    void close() {
        // the application is shared with the tests that come after this one; the senders keep pointing at the server that
        // is gone, so that no test can ever reach a real provider
        mailer.allowPrivate(false);
        provider.close();
        mail.close();
    }

    static Answer taken() {
        return new Answer(201, "{\"SMSMessageData\":{\"Recipients\":[{\"statusCode\":101,\"status\":\"Success\",\"cost\":"
                + "\"UGX 35\",\"messageId\":\"AT-" + UUID.randomUUID() + "\"}]}}");
    }

    void settings(Object... kv) {
        Map<String, Object> b = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            b.put((String) kv[i], kv[i + 1]);
        }
        ok(200, "PUT", M + "/settings", b);
    }

    int send() {
        return dispatcher.run(Duration.ofSeconds(30));
    }

    static String district(String test) {
        return "District " + test + " " + UUID.randomUUID().toString().substring(0, 8);
    }

    /** A number nobody else has. */
    String phone() {
        return "+2567" + String.format("%08d", Math.floorMod(sfx.hashCode() * 1_000 + seq.incrementAndGet(), 100_000_000));
    }

    String customer(String district, String name, String email, String phone) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", email, phone, district,"
                + " \"updatedAt\") VALUES (?, ?, ?, ?, true, ?, ?, ?, now())").params(id, demoOrg, "MK-" + sfx + "-"
                        + seq.incrementAndGet(), name, email, phone, district).update();
        return id;
    }

    /** {@code n} customers of a district, each with a number and an address of their own. */
    List<String> customers(String district, int n) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int k = seq.incrementAndGet();
            ids.add(customer(district, "Person " + k, "p" + k + "-" + sfx.toLowerCase() + "@example.test", phone()));
        }
        return ids;
    }

    String audience(String district) {
        return ok(201, "POST", M + "/audiences", Map.of("name", "Audience " + UUID.randomUUID(), "kind", "customers", "rules",
                Map.of("districts", List.of(district)))).get("id").asString();
    }

    String message(String channel, String audience, Object... more) {
        Map<String, Object> b = new LinkedHashMap<>(Map.of("name", "Message " + UUID.randomUUID(), "channel", channel,
                "audienceId", audience, "body", "Hello {{first_name}}"));
        if ("email".equals(channel)) {
            b.put("subject", "News for {{first_name}}");
        }
        if ("whatsapp".equals(channel)) {
            b.putAll(Map.of("templateName", "offer", "templateLanguage", "en", "body", "Hello {{1}}", "templateParams", List.of(
                    Map.of("name", "1", "value", "{{first_name}}"))));
        }
        for (int i = 0; i < more.length; i += 2) {
            b.put((String) more[i], more[i + 1]);
        }
        return ok(201, "POST", M + "/messages", b).get("id").asString();
    }

    JsonNode go(String message, int recipients) {
        return ok(200, "POST", M + "/messages/" + message + "/send", Map.of("recipients", recipients));
    }

    JsonNode message(String id) {
        return ok(200, "GET", M + "/messages/" + id, null);
    }

    JsonNode recipients(String id) {
        return ok(200, "GET", M + "/messages/" + id + "/recipients?pageSize=100", null).get("data");
    }

    String token(String message, String address) {
        return jdbc.sql("SELECT token FROM \"CrmMarketingDelivery\" WHERE \"messageId\" = ? AND address = ? AND status <>"
                + " 'skipped'").params(message, address).query(String.class).single();
    }

    Res anon(String method, String path, Object body) {
        return call(method, path, body, (String) null);
    }

    static List<String> list(JsonNode n) {
        List<String> out = new ArrayList<>();
        n.forEach(x -> out.add(x.asString()));
        return out;
    }

    /** A posted invoice of {@code amount} on a day. */
    void bought(String partner, int daysAgo, int amount) {
        String day = demoToday().minusDays(daysAgo).toString();
        String id = ok(200, "POST", "/invoices", Map.of("partnerId", partner, "issueDate", day, "dueDate", day, "lines",
                List.of(Map.of("productId", service, "quantity", 1, "unitPrice", amount)))).get("id").asString();
        ok(200, "POST", "/invoices/" + id + "/post", null);
    }

    // ------------------------------------------------------------------ access

    @Test
    @DisplayName("every route needs its permission; preparing a message is not sending it; public routes need no login")
    void access() {
        assertThat(assertAuthorizationMatrix(CrmMarketingController.SetupController.class,
                CrmMarketingController.CampaignController.class, CrmMarketingController.AudienceController.class,
                CrmMarketingController.MessageController.class, CrmMarketingController.FollowUpController.class,
                CrmMarketingController.PublicController.class)).isGreaterThan(50);
        String d = district("access");
        customers(d, 1);
        String id = message("sms", audience(d));
        String writer = tokenHolding(Permissions.CRM__MARKETING_READ, Permissions.CRM__MARKETING_WRITE);
        assertThat(call("GET", M + "/messages/" + id, null, writer).status()).isEqualTo(200);
        for (String action : List.of("send", "test", "pause", "resume", "cancel")) {
            assertThat(call("POST", M + "/messages/" + id + "/" + action, Map.of("recipients", 1), writer).status()).as(action)
                    .isEqualTo(403);
        }
        assertThat(call("GET", "/crm/config/lookups", null, writer).status()).as("owners and sources for the forms").isEqualTo(200);
        assertThat(call("GET", M + "/accounts", null, writer).status()).isEqualTo(403);
        assertThat(call("PUT", M + "/settings", Map.of(), writer).status()).isEqualTo(403);
    }

    @Test
    @DisplayName("the migration gives the rights to administrators, once, and to no other role")
    void rightsOfExistingRoles() throws Exception {
        List<String> rights = List.of(Permissions.CRM__MARKETING_READ, Permissions.CRM__MARKETING_WRITE,
                Permissions.CRM__MARKETING_SEND);
        String all = new String(new ClassPathResource("db/migration/V879_0_1__crm_marketing.sql").getInputStream().readAllBytes(),
                StandardCharsets.UTF_8);
        String part = all.substring(all.indexOf("INSERT INTO \"Permission\""));
        // roles as they were before the marketing existed
        String org = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Organization\" (id, code, name, \"updatedAt\") VALUES (?, ?, ?, now())").params(org, "RIGHTS-"
                + sfx, "Rights " + sfx).update();
        for (String name : List.of("Administrator", "Sales Manager")) {
            jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\") VALUES (?, ?,"
                    + " ?, false, ARRAY['crm:lead:read'], now())").params(UUID.randomUUID().toString(), org, name).update();
        }
        jdbc.sql(part).update();
        jdbc.sql(part).update();
        assertThat(jdbc.sql("SELECT unnest(permissions) FROM \"Role\" WHERE \"organizationId\" = ? AND name = 'Administrator'")
                .param(org).query(String.class).list()).containsExactlyInAnyOrder("crm:lead:read", rights.get(0), rights.get(1),
                        rights.get(2));
        assertThat(jdbc.sql("SELECT unnest(permissions) FROM \"Role\" WHERE \"organizationId\" = ? AND name = 'Sales Manager'")
                .param(org).query(String.class).list()).containsExactly("crm:lead:read");
        assertThat(jdbc.sql("SELECT resource || ' ' || action FROM \"Permission\" WHERE key LIKE 'crm:marketing:%' ORDER BY 1")
                .query(String.class).list()).containsExactly("crm:marketing read", "crm:marketing send", "crm:marketing write");
    }

    @Test
    @DisplayName("another company sees and touches nothing of ours")
    void otherCompany() {
        String d = district("other");
        customers(d, 1);
        String audience = audience(d);
        String message = message("sms", audience);
        String campaign = ok(201, "POST", M + "/campaigns", Map.of("name", "Ours " + sfx)).get("id").asString();
        String followUp = ok(201, "POST", M + "/follow-ups", Map.of("name", "Ours", "trigger", "new_customer", "days", 0,
                "channel", "sms", "body", "Welcome")).get("id").asString();
        for (String path : List.of("/audiences/" + audience, "/messages/" + message, "/messages/" + message + "/check",
                "/messages/" + message + "/recipients", "/campaigns/" + campaign, "/follow-ups/" + followUp, "/follow-ups/"
                        + followUp + "/preview")) {
            assertThat(call("GET", M + path, null, otherToken).status()).as(path).isEqualTo(404);
        }
        assertThat(call("POST", M + "/messages/" + message + "/send", Map.of("recipients", 1), otherToken).status()).isEqualTo(404);
        assertThat(call("PATCH", M + "/audiences/" + audience, Map.of("name", "x"), otherToken).status()).isEqualTo(404);
        assertThat(call("POST", M + "/messages", Map.of("name", "x", "channel", "sms", "audienceId", audience), otherToken)
                .status()).isEqualTo(404);
        assertThat(call("GET", M + "/messages", null, otherToken).body().get("meta").get("total").asInt()).isZero();
        assertThat(call("GET", M + "/campaigns", null, otherToken).body()).isEmpty();
        assertThat(call("GET", M + "/settings", null, otherToken).body().get("publicUrl").isNull()).isTrue();
        assertThat(call("GET", M + "/preferences", null, otherToken).body().get("data")).isEmpty();
        // the numbers of an audience are counted in the caller's own company
        assertThat(call("POST", M + "/audiences/preview", Map.of("kind", "customers", "rules", Map.of("districts", List.of(d))),
                otherToken).body().get("total").asInt()).isZero();
    }

    // ------------------------------------------------------------------ settings and accounts

    @Test
    @DisplayName("passwords and keys never come back, and a mail server changes only together with its password")
    void accounts() {
        JsonNode all = ok(200, "GET", M + "/accounts", null);
        assertThat(all.toString()).doesNotContain("very-secret-key", "wa-token", SECRET, "secretCiphertext");
        assertThat(jdbc.sql("SELECT settings::text || \"secretCiphertext\" FROM \"CrmMarketingAccount\" WHERE channel = 'sms' AND"
                + " \"organizationId\" = ?").param(demoOrg).query(String.class).single()).doesNotContain("very-secret-key");
        assertThat(jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE \"organizationId\" = ? AND (\"newValues\"::text LIKE"
                + " '%very-secret-key%' OR \"newValues\"::text LIKE '%wa-token%')").param(demoOrg).query(Long.class).single())
                .isZero();
        assertThat(all.get(1).get("secrets").toString()).isEqualTo("[\"apiKey\"]");

        // a change without the key keeps it
        provider.answer = r -> new Answer(200, "{\"UserData\":{\"balance\":\"UGX 5000\"}}");
        JsonNode saved = ok(200, "PUT", M + "/accounts/sms", Map.of("provider", "africastalking", "settings", Map.of("username",
                "shop", "senderId", "SHOP"), "secrets", Map.of()));
        assertThat(saved.get("problem").isNull()).isTrue();
        assertThat(saved.get("answer").asString()).isEqualTo("UGX 5000");
        assertThat(provider.requests.getLast().headers()).containsEntry("apikey", "very-secret-key");
        assertThat(as("PUT", M + "/accounts/sms", Map.of("provider", "twilio", "settings", Map.of("accountSid", "AC"
                + "0".repeat(32), "from", "+15550001"))).status()).as("the key of another provider is no use").isEqualTo(400);

        Map<String, Object> box = new LinkedHashMap<>(Map.of("host", "127.0.0.1", "port", mail.port(), "security", "starttls",
                "username", "shop", "fromAddress", "shop@example.test"));
        assertThat(call("PUT", M + "/accounts/email", Map.of("provider", "smtp", "settings", box), otherToken).status())
                .as("a login needs a password").isEqualTo(400);
        assertThat(call("PUT", M + "/accounts/email", Map.of("provider", "smtp", "settings", box, "secrets", Map.of("password",
                "pw")), otherToken).status()).isEqualTo(200);
        box.put("host", "localhost");
        Res moved = call("PUT", M + "/accounts/email", Map.of("provider", "smtp", "settings", box), otherToken);
        assertThat(moved.status()).isEqualTo(400);
        assertThat(moved.raw().body()).contains("Enter the password again");
        box.put("security", "none");
        assertThat(call("PUT", M + "/accounts/email", Map.of("provider", "smtp", "settings", box, "secrets", Map.of("password",
                "pw")), otherToken).raw().body()).contains("encrypted connection");
        for (Map<String, Object> bad : List.<Map<String, Object>>of(Map.of("publicUrl", "ftp://x"), Map.of("quietFrom", "25:00"),
                Map.of("smsDailyLimit", 0), Map.of("smsFooter", "no link"), Map.of("phoneCountryCode", "abc"))) {
            assertThat(as("PUT", M + "/settings", bad).status()).as(bad.toString()).isEqualTo(400);
        }
    }

    // ------------------------------------------------------------------ campaigns

    @Test
    @DisplayName("a campaign shows its leads, deals, won sales, costs and what each lead cost")
    void campaignResults() {
        String id = ok(201, "POST", M + "/campaigns", Map.of("name", "Été Sale " + sfx, "type", "social", "budget", 1000,
                "startDate", demoToday().toString())).get("id").asString();
        JsonNode c = ok(200, "GET", M + "/campaigns/" + id, null);
        String code = c.get("code").asString();
        assertThat(code).isEqualTo("ETE-SALE-" + sfx);
        assertThat(c.get("costPerLead").isNull()).isTrue();
        assertThat(as("POST", M + "/campaigns", Map.of("name", "x", "code", code)).status()).isEqualTo(409);
        assertThat(as("PATCH", M + "/campaigns/" + id, Map.of("endDate", demoToday().minusDays(1).toString())).status()).isEqualTo(400);
        ok(200, "POST", M + "/campaigns/" + id + "/status", Map.of("status", "active"));

        // two leads by hand, one through the website link of the campaign
        String lead = ok(201, "POST", "/crm/leads", Map.of("name", "Lead " + sfx, "campaignId", id)).get("id")
                .asString();
        String deal = ok(201, "POST", "/crm/opportunities", Map.of("name", "Deal " + sfx, "amount", 400,
                "campaignId", id)).get("id").asString();
        assertThat(as("POST", "/crm/opportunities", Map.of("name", "x", "campaignId", UUID.randomUUID().toString())).status())
                .isEqualTo(404);
        JsonNode form = ok(201, "POST", "/crm/config/lead-forms", Map.of("name", "Offer form " + sfx, "askConsent", true));
        String mailbox = "web-" + sfx.toLowerCase() + "@example.test";
        Map<String, Object> entry = new LinkedHashMap<>(Map.of("name", "Web " + sfx, "email", mailbox, "campaign",
                code.toLowerCase(), "consent", true, "_t", forms.issueToken(form.get("id").asString(), System.currentTimeMillis()
                        - 5000)));
        String submit = "/public/crm/forms/" + form.get("publicKey").asString() + "/submit";
        assertThat(anon("GET", "/public/crm/forms/" + form.get("publicKey").asString(), null).body().get("askConsent")
                .asBoolean()).isTrue();
        assertThat(anon("POST", submit, entry).status()).isEqualTo(201);
        assertThat(jdbc.sql("SELECT status || source FROM \"CrmContactPreference\" WHERE \"organizationId\" = ? AND address = ?")
                .params(demoOrg, mailbox).query(String.class).single()).isEqualTo("opted_inform");
        entry.putAll(Map.of("name", "Web2 " + sfx, "campaign", "NO-SUCH-CODE"));
        assertThat(anon("POST", submit, entry).status()).as("an unknown code loses no enquiry").isEqualTo(201);

        assertThat(ok(200, "GET", M + "/campaigns/" + id, null).get("openCount").asInt()).isEqualTo(1);
        ok(200, "POST", "/crm/opportunities/" + deal + "/won", Map.of());
        assertThat(ok(200, "GET", M + "/campaigns/" + id, null).get("openCount").asInt()).as("won is not open").isZero();
        ok(201, "POST", M + "/campaigns/" + id + "/costs", Map.of("description", "Posts", "amount", 90));
        c = ok(201, "POST", M + "/campaigns/" + id + "/costs", Map.of("description", "Photos", "amount", "30.50", "date",
                demoToday().minusDays(3).toString()));
        assertThat(c.get("leads").asInt()).isEqualTo(3);
        assertThat(c.get("opportunities").asInt()).isEqualTo(1);
        assertThat(c.get("won").asInt()).isEqualTo(1);
        assertThat(c.get("wonValue").asDouble()).isEqualTo(400);
        assertThat(c.get("cost").asDouble()).isEqualTo(120.5);
        assertThat(c.get("costPerLead").asDouble()).isEqualTo(40.17);
        assertThat(c.get("salesPerCost").asDouble()).isEqualTo(3.32);
        assertThat(c.get("costs")).hasSize(2);
        assertThat(ok(200, "GET", "/crm/leads?campaignId=" + id, null).toString()).contains(lead).doesNotContain(deal);
        assertThat(ok(200, "GET", "/crm/opportunities?campaignId=" + id, null).toString()).contains(deal).doesNotContain(lead);
        assertThat(ok(200, "GET", "/crm/opportunities/grouped?groupBy=campaign&campaignId=" + id, null).toString()).contains(
                "\u00c9t\u00e9 Sale");
        assertThat(as("POST", M + "/campaigns/" + id + "/costs", Map.of("description", "x", "amount", 0)).status()).isEqualTo(400);

        JsonNode dash = ok(200, "GET", M + "/dashboard?from=" + demoToday().minusDays(5) + "&to=" + demoToday(), null);
        assertThat(dash.get("now").get("leads").asInt()).isGreaterThanOrEqualTo(3);
        assertThat(dash.get("now").get("cost").asDouble()).isGreaterThanOrEqualTo(120.5);
        assertThat(dash.get("campaigns").toString()).contains(id);
        // a planned campaign is listed from its first result on, so that the list explains the figures above it
        String planned = ok(201, "POST", M + "/campaigns", Map.of("name", "Planned " + sfx)).get("id").asString();
        assertThat(ok(200, "GET", M + "/dashboard", null).get("campaigns").toString()).doesNotContain(planned);
        String early = ok(201, "POST", "/crm/opportunities", Map.of("name", "Early " + sfx, "amount", 5000, "campaignId",
                planned)).get("id").asString();
        ok(200, "POST", "/crm/opportunities/" + early + "/won", Map.of());
        JsonNode best = ok(200, "GET", M + "/dashboard", null).get("campaigns").get(0);
        assertThat(best.get("id").asString()).isEqualTo(planned);
        assertThat(best.get("status").asString()).isEqualTo("draft");
        assertThat(as("DELETE", M + "/campaigns/" + id, null).status()).as("it has results").isEqualTo(409);
        String empty = ok(201, "POST", M + "/campaigns", Map.of("name", "Empty " + sfx, "code", "EMPTY-" + sfx)).get("id").asString();
        ok(200, "DELETE", M + "/campaigns/" + empty, null);
        ok(201, "POST", M + "/campaigns", Map.of("name", "Again", "code", "EMPTY-" + sfx));
        JsonNode cost = c.get("costs").get(0);
        c = ok(200, "DELETE", M + "/campaigns/" + id + "/costs/" + cost.get("id").asString(), null);
        assertThat(c.get("costs")).hasSize(1);
        assertThat(as("DELETE", M + "/campaigns/" + empty + "/costs/" + c.get("costs").get(0).get("id").asString(), null).status())
                .isEqualTo(404);
    }

    @Test
    @DisplayName("a campaign that is paused holds its messages and switches its follow-ups off")
    void campaignPaused() {
        String d = district("paused");
        customers(d, 1);
        String c = ok(201, "POST", M + "/campaigns", Map.of("name", "Pause " + sfx)).get("id").asString();
        ok(200, "POST", M + "/campaigns/" + c + "/status", Map.of("status", "active"));
        String m = message("sms", audience(d), "campaignId", c);
        go(m, 1);
        String f = ok(201, "POST", M + "/follow-ups", Map.of("name", "F " + sfx, "trigger", "new_customer", "days", 0, "channel",
                "sms", "body", "Welcome", "campaignId", c)).get("id").asString();
        ok(200, "POST", M + "/follow-ups/" + f + "/activate", null);
        JsonNode r = ok(200, "POST", M + "/campaigns/" + c + "/status", Map.of("status", "paused"));
        assertThat(r.get("heldMessages").asInt()).isEqualTo(1);
        assertThat(r.get("stoppedFollowUps").asInt()).isEqualTo(1);
        assertThat(send()).isZero();
        assertThat(message(m).get("status").asString()).isEqualTo("paused");
        String next = message("sms", audience(d), "campaignId", c);
        assertThat(as("POST", M + "/messages/" + next + "/send", Map.of("recipients", 1)).raw().body()).contains(
                "The campaign is not active");
    }

    // ------------------------------------------------------------------ audiences

    @Test
    @DisplayName("audiences follow the sales: when somebody bought last, how often, for how much, and what")
    void audienceRules() {
        String d = district("rules");
        String recent = customer(d, "Recent", null, phone());
        String away = customer(d, "Away", null, phone());
        String never = customer(d, "Never", null, phone());
        String big = customer(d, "Big", null, phone());
        customer(d, "Closed", null, phone());
        jdbc.sql("UPDATE \"Partner\" SET status = 'archived' WHERE \"organizationId\" = ? AND district = ? AND name = 'Closed'")
                .params(demoOrg, d).update();
        bought(recent, 5, 100);
        bought(away, 90, 200);
        bought(big, 40, 5000);
        bought(big, 2, 3000);
        jdbc.sql("UPDATE \"Partner\" SET \"customerType\" = 'retail', \"createdAt\" = now() - interval '400 days' WHERE id = ?")
                .param(big).update();

        assertThat(names(d)).containsExactly("Away", "Big", "Never", "Recent");
        assertThat(names(d, "notBoughtForDays", 60)).containsExactly("Away");
        assertThat(names(d, "boughtWithinDays", 7)).containsExactly("Big", "Recent");
        assertThat(names(d, "neverBought", true)).containsExactly("Never");
        assertThat(names(d, "spentMin", 200, "spentMax", 7999)).containsExactly("Away");
        assertThat(names(d, "spentMin", 5000)).containsExactly("Big");
        assertThat(names(d, "spentMin", 3001, "periodDays", 30)).isEmpty();
        assertThat(names(d, "spentMax", 0)).containsExactly("Never");
        assertThat(names(d, "salesMin", 2)).containsExactly("Big");
        assertThat(names(d, "salesMax", 0)).containsExactly("Never");
        assertThat(names(d, "salesMax", 0, "periodDays", 10)).containsExactly("Away", "Never");
        assertThat(names(d, "productIds", List.of(service))).containsExactly("Away", "Big", "Recent");
        assertThat(names(d, "productIds", List.of(service), "productDays", 30)).containsExactly("Big", "Recent");
        assertThat(names(d, "productIds", List.of(UUID.randomUUID().toString()))).isEmpty();
        assertThat(names(d, "customerTypes", List.of("retail"))).containsExactly("Big");
        assertThat(names(d, "newWithinDays", 30)).containsExactly("Away", "Never", "Recent");
        assertThat(names(d.toUpperCase())).as("districts are compared without case").hasSize(4);
        assertThat(names(d, "excludeIds", List.of(big))).containsExactly("Away", "Never", "Recent");
        assertThat(names(d, "neverBought", true, "includeIds", List.of(big))).containsExactly("Big", "Never");
        assertThat(names(null, "includeIds", List.of(big, away))).as("only the people picked").containsExactly("Away", "Big");

        for (Map<String, Object> bad : List.<Map<String, Object>>of(Map.of("nonsense", 1), Map.of("boughtWithinDays", 0),
                Map.of("boughtWithinDays", 3, "neverBought", true), Map.of("spentMin", "a lot"), Map.of("tagIds", List.of("x")))) {
            assertThat(as("POST", M + "/audiences/preview", Map.of("kind", "customers", "rules", bad)).status()).as(
                    bad.toString()).isEqualTo(400);
        }
        // the customer of anonymous sales is nobody to write to; a fresh company has none until its first sale
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", phone, \"updatedAt\") VALUES (?, ?,"
                + " 'WALKIN', 'Walk-in', true, '0700000001', now()) ON CONFLICT DO NOTHING").params(UUID.randomUUID().toString(),
                        demoOrg).update();
        assertThat(preview("customers", Map.of()).get("sample").toString()).doesNotContain("Walk-in");
        long all = jdbc.sql("SELECT count(*) FROM \"Partner\" WHERE \"organizationId\" = ? AND \"isCustomer\" AND \"deletedAt\" IS"
                + " NULL AND status = 'active' AND \"mergedIntoPartnerId\" IS NULL").param(demoOrg).query(Long.class).single();
        assertThat(preview("customers", Map.of()).get("total").asLong()).isEqualTo(all - 1);
    }

    JsonNode preview(String kind, Map<String, Object> rules) {
        return ok(200, "POST", M + "/audiences/preview", Map.of("kind", kind, "rules", rules));
    }

    List<String> names(String district, Object... more) {
        Map<String, Object> rules = new LinkedHashMap<>();
        if (district != null) {
            rules.put("districts", List.of(district));
        }
        for (int i = 0; i < more.length; i += 2) {
            rules.put((String) more[i], more[i + 1]);
        }
        List<String> out = new ArrayList<>();
        preview("customers", rules).get("sample").forEach(p -> out.add(p.get("name").asString()));
        return out;
    }

    @Test
    @DisplayName("an audience of leads, and the contact person of a company")
    void leadAudience() {
        String c = ok(201, "POST", M + "/campaigns", Map.of("name", "Leads " + sfx)).get("id").asString();
        String a = ok(201, "POST", "/crm/leads", Map.of("name", "One", "contactName", "Ruth Odele", "email",
                "ruth@example.test", "campaignId", c)).get("id").asString();
        ok(201, "POST", "/crm/opportunities", Map.of("name", "Two", "contactName", "Abel", "phone", phone(),
                "campaignId", c));
        assertThat(preview("leads", Map.of("campaignIds", List.of(c))).get("total").asInt()).isEqualTo(2);
        JsonNode one = preview("leads", Map.of("campaignIds", List.of(c), "kinds", List.of("lead")));
        assertThat(one.get("sample").get(0).get("dealId").asString()).isEqualTo(a);
        assertThat(one.get("reach").get("email").get("reachable").asInt()).isEqualTo(1);
        assertThat(one.get("reach").get("sms").get("no_address").asInt()).isEqualTo(1);

        String d = district("company");
        String company = customer(d, "Lake Hotel Ltd", null, null);
        jdbc.sql("UPDATE \"Partner\" SET \"isCompany\" = true WHERE id = ?").param(company).update();
        String number = phone();
        jdbc.sql("INSERT INTO \"Contact\" (id, \"organizationId\", \"partnerId\", \"firstName\", phone, \"isPrimary\","
                + " \"updatedAt\") VALUES (?, ?, ?, 'Grace', ?, true, now())").params(UUID.randomUUID().toString(), demoOrg,
                        company, number).update();
        String m = message("sms", audience(d), "body", "Dear {{first_name}} of {{company}}");
        JsonNode check = ok(200, "GET", M + "/messages/" + m + "/check", null);
        assertThat(check.get("sample").get("text").asString()).startsWith("Dear Grace of Lake Hotel Ltd\nStop: https://shop.test/u/");
        go(m, 1);
        send();
        assertThat(provider.requests.getFirst().form()).containsEntry("to", number);
    }

    // ------------------------------------------------------------------ sending

    @Test
    @DisplayName("a message goes once to each person who can and wants to get it, and says why the others get nothing")
    void sendOnce() {
        String d = district("once");
        String shared = phone();
        customer(d, "Anna Example", null, shared);
        customer(d, "Ben Double", null, shared.replace("+256", "0"));
        customer(d, "Carl Without", null, null);
        String gone = phone();
        customer(d, "Dora Gone", null, gone);
        ok(200, "POST", M + "/preferences", Map.of("channel", "sms", "address", gone.replace("+256", "0"), "status", "opted_out"));
        String m = message("sms", audience(d), "linkUrl", "https://shop.example/offer");

        JsonNode check = ok(200, "GET", M + "/messages/" + m + "/check", null);
        assertThat(check.get("problems")).isEmpty();
        assertThat(check.get("recipients").asInt()).isEqualTo(1);
        assertThat(check.get("breakdown").toString()).isEqualTo("{\"reachable\":1,\"no_address\":1,\"opted_out\":1,"
                + "\"no_consent\":0,\"duplicate\":1}");
        assertThat(check.get("smsParts").asInt()).isEqualTo(1);

        assertThat(as("POST", M + "/messages/" + m + "/send", Map.of()).status()).as("nobody confirmed the number").isEqualTo(400);
        assertThat(as("POST", M + "/messages/" + m + "/send", Map.of("recipients", 0)).status()).isEqualTo(409);
        go(m, 1);
        assertThat(as("POST", M + "/messages/" + m + "/send", Map.of("recipients", 1)).status()).as("twice").isEqualTo(409);
        assertThat(as("PATCH", M + "/messages/" + m, Map.of("body", "changed")).status()).isEqualTo(409);
        assertThat(send()).isEqualTo(1);
        assertThat(send()).isZero();

        assertThat(provider.requests).hasSize(1);
        String token = token(m, shared);
        assertThat(provider.requests.getFirst().form()).containsEntry("to", shared).containsEntry("message", "Hello Anna"
                + " https://shop.test/api/v1/public/go/" + token + "\nStop: https://shop.test/u/" + token);
        JsonNode r = message(m);
        assertThat(r.get("status").asString()).isEqualTo("sent");
        assertThat(r.get("sent").asInt()).isEqualTo(1);
        assertThat(r.get("skipped").asInt()).isEqualTo(3);
        assertThat(r.get("smsCost").asDouble()).isEqualTo(35);
        assertThat(recipients(m)).extracting(x -> x.get("name").asString() + " " + x.get("status").asString() + " "
                + x.get("reason").asString("-")).containsExactly("Anna Example sent -", "Ben Double skipped duplicate",
                        "Carl Without skipped no_address", "Dora Gone skipped opted_out");
        assertThat(jdbc.sql("SELECT count(*) FROM \"Notification\" WHERE \"organizationId\" = ? AND title = ?").params(demoOrg,
                "Message sent: " + r.get("name").asString()).query(Long.class).single()).isEqualTo(1);
        assertThat(as("DELETE", M + "/messages/" + m, null).status()).isEqualTo(409);
        JsonNode copy = ok(201, "POST", M + "/messages/" + m + "/copy", null);
        assertThat(copy.get("status").asString()).isEqualTo("draft");
        assertThat(copy.get("body").asString()).isEqualTo("Hello {{first_name}}");
    }

    @Test
    @DisplayName("several servers at work at once: everybody gets the message exactly once, and never more than the day's limit")
    void inParallel() {
        String d = district("parallel");
        customers(d, 40);
        String m = message("sms", audience(d));
        go(m, 40);
        long used = jdbc.sql("SELECT count(*) FROM \"CrmMarketingDelivery\" WHERE \"organizationId\" = ? AND channel = 'sms' AND"
                + " \"sentAt\" IS NOT NULL").param(demoOrg).query(Long.class).single();
        settings("smsDailyLimit", used + 25);
        provider.answer = r -> {
            pause(5);
            return taken();
        };
        atOnce(6, i -> {
            send();
            return null;
        });
        assertThat(provider.requests).hasSize(25);
        assertThat(message(m).get("status").asString()).isEqualTo("sending");
        settings("smsDailyLimit", used + 500);
        atOnce(6, i -> {
            send();
            return null;
        });
        assertThat(provider.requests).extracting(r -> r.form().get("to")).hasSize(40).doesNotHaveDuplicates();
        assertThat(message(m).get("status").asString()).isEqualTo("sent");
        assertThat(message(m).get("sent").asInt()).isEqualTo(40);
    }

    static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    @DisplayName("two people pressing Send at the same moment start one message")
    void sendTwiceAtOnce() {
        String d = district("race");
        customers(d, 3);
        String m = message("sms", audience(d));
        assertThat(atOnce(5, i -> as("POST", M + "/messages/" + m + "/send", Map.of("recipients", 3)))).extracting(Res::status)
                .containsOnlyOnce(200).filteredOn(s -> s != 200).containsOnly(409);
        send();
        assertThat(provider.requests).hasSize(3);
    }

    @Test
    @DisplayName("nothing leaves in the quiet hours, and what waited leaves afterwards")
    void quietHours() {
        String d = district("quiet");
        customers(d, 1);
        String m = message("sms", audience(d));
        LocalTime now = LocalTime.now(ZoneId.of("Africa/Kampala"));
        String from = now.minusHours(1).toString().substring(0, 5);
        String to = now.plusHours(1).toString().substring(0, 5);
        settings("quietFrom", from, "quietTo", to);
        assertThat(list(ok(200, "GET", M + "/messages/" + m + "/check", null).get("notes"))).contains("quiet_now");
        go(m, 1);
        assertThat(send()).isZero();
        settings("quietFrom", to, "quietTo", from);
        assertThat(send()).isEqualTo(1);
    }

    @Test
    @DisplayName("only a message that certainly did not leave is sent again; one without an answer is not")
    void triedAgain() {
        String d = district("again");
        List<String> numbers = new ArrayList<>();
        for (String name : List.of("A Fine", "B Later", "C Silent", "D Wrong", "E Stopped")) {
            numbers.add(phone());
            customer(d, name, null, numbers.getLast());
        }
        AtomicInteger later = new AtomicInteger();
        provider.answer = r -> switch (numbers.indexOf(r.form().get("to"))) {
            case 1 -> later.incrementAndGet() < 3 ? code(500) : taken();
            case 2 -> new Answer(0, "");
            case 3 -> code(403);
            case 4 -> code(406);
            default -> taken();
        };
        String m = message("sms", audience(d));
        go(m, 5);
        send();
        assertThat(statuses(m)).containsExactly("A Fine sent", "B Later queued", "C Silent unknown", "D Wrong failed",
                "E Stopped skipped");
        assertThat(message(m).get("status").asString()).isEqualTo("sending");
        for (int i = 0; i < 2; i++) {
            assertThat(send()).as("not before its time").isZero();
            jdbc.sql("UPDATE \"CrmMarketingDelivery\" SET \"nextAttemptAt\" = \"nextAttemptAt\" - interval '6 minutes' WHERE"
                    + " \"messageId\" = ?").param(m).update();
            send();
        }
        assertThat(statuses(m)).containsExactly("A Fine sent", "B Later sent", "C Silent unknown", "D Wrong failed",
                "E Stopped skipped");
        assertThat(provider.requests).extracting(r -> numbers.indexOf(r.form().get("to"))).containsExactlyInAnyOrder(0, 1, 1, 1,
                2, 3, 4);
        assertThat(message(m).get("status").asString()).isEqualTo("sent");
        assertThat(jdbc.sql("SELECT source FROM \"CrmContactPreference\" WHERE \"organizationId\" = ? AND address = ? AND status ="
                + " 'opted_out'").params(demoOrg, numbers.get(4)).query(String.class).single()).isEqualTo("provider");
    }

    static Answer code(int code) {
        return new Answer(201, "{\"SMSMessageData\":{\"Recipients\":[{\"statusCode\":" + code + ",\"status\":\"x\"}]}}");
    }

    List<String> statuses(String m) {
        List<String> out = new ArrayList<>();
        recipients(m).forEach(r -> out.add(r.get("name").asString() + " " + r.get("status").asString()));
        out.sort(null);
        return out;
    }

    @Test
    @DisplayName("a provider that is down costs nobody their message; it goes on when the provider is back")
    void providerDown() {
        String d = district("down");
        customers(d, 3);
        String m = message("sms", audience(d));
        go(m, 3);
        provider.answer = r -> new Answer(503, "{}");
        assertThat(send()).isZero();
        assertThat(provider.requests).as("one try, then the others wait").hasSize(1);
        assertThat(send()).isZero();
        assertThat(provider.requests).as("not again at once").hasSize(1);
        JsonNode channel = ok(200, "GET", M + "/settings", null).get("channels").get(1);
        assertThat(channel.get("problem").asString()).contains("busy");
        assertThat(jdbc.sql("SELECT max(attempts) FROM \"CrmMarketingDelivery\" WHERE \"messageId\" = ?").param(m).query(
                Integer.class).single()).isZero();
        dispatcher.forgetWaiting();
        provider.answer = r -> taken();
        assertThat(send()).isEqualTo(3);
        assertThat(ok(200, "GET", M + "/settings", null).get("channels").get(1).get("problem").isNull()).isTrue();
    }

    @Test
    @DisplayName("an account problem holds the message and tells the sender; it goes on from where it stopped")
    void accountProblem() {
        String d = district("blocked");
        customers(d, 3);
        String m = message("sms", audience(d));
        go(m, 3);
        AtomicInteger n = new AtomicInteger();
        provider.answer = r -> n.incrementAndGet() == 2 ? code(405) : taken();
        assertThat(send()).isEqualTo(1);
        JsonNode r = message(m);
        assertThat(r.get("status").asString()).isEqualTo("paused");
        assertThat(r.get("pausedReason").asString()).contains("no credit left");
        assertThat(r.get("waiting").asInt()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT count(*) FROM \"Notification\" WHERE \"organizationId\" = ? AND title = ?").params(demoOrg,
                "Message on hold: " + r.get("name").asString()).query(Long.class).single()).isEqualTo(1);
        assertThat(ok(200, "GET", M + "/dashboard", null).get("attention").toString()).contains(m);
        assertThat(send()).isZero();
        ok(200, "POST", M + "/messages/" + m + "/resume", null);
        assertThat(send()).isEqualTo(2);
        assertThat(message(m).get("status").asString()).isEqualTo("sent");
    }

    @Test
    @DisplayName("twenty refusals in a row hold the message before everybody is tried")
    void streak() {
        String d = district("streak");
        customers(d, 30);
        String m = message("sms", audience(d));
        go(m, 30);
        provider.answer = r -> code(407);
        send();
        assertThat(provider.requests).hasSize(CrmMarketingDispatcher.STREAK);
        assertThat(message(m).get("pausedReason").asString()).startsWith("The last 20 people could not be reached");
        ok(200, "POST", M + "/messages/" + m + "/cancel", null);
        assertThat(message(m).get("waiting").asInt()).isZero();
        assertThat(message(m).get("status").asString()).isEqualTo("cancelled");
    }

    @Test
    @DisplayName("what was being sent when the server stopped is marked as unknown and never sent again")
    void serverStopped() {
        String d = district("stopped");
        customers(d, 1);
        String m = message("sms", audience(d));
        go(m, 1);
        jdbc.sql("UPDATE \"CrmMarketingDelivery\" SET status = 'sending', attempts = 1, \"claimedAt\" = now() AT TIME ZONE 'UTC' -"
                + " interval '3 minutes' WHERE \"messageId\" = ?").param(m).update();
        assertThat(send()).as("somebody else may still be at it").isZero();
        assertThat(message(m).get("status").asString()).isEqualTo("sending");
        jdbc.sql("UPDATE \"CrmMarketingDelivery\" SET \"claimedAt\" = \"claimedAt\" - interval '8 minutes' WHERE \"messageId\" = ?")
                .param(m).update();
        send();
        assertThat(provider.requests).isEmpty();
        assertThat(statuses(m).getFirst()).endsWith("unknown");
        assertThat(message(m).get("status").asString()).isEqualTo("sent");
    }

    @Test
    @DisplayName("a planned message starts at its time; not when the audience has grown or the time is long past")
    void planned() {
        String d = district("planned");
        customers(d, 2);
        String a = audience(d);
        String m = message("sms", a);
        assertThat(as("POST", M + "/messages/" + m + "/send", Map.of("recipients", 2, "scheduledAt", Instant.now().minusSeconds(
                60).toString())).status()).isEqualTo(400);
        String at = Instant.now().plus(Duration.ofHours(2)).toString();
        JsonNode r = ok(200, "POST", M + "/messages/" + m + "/send", Map.of("recipients", 2, "scheduledAt", at));
        assertThat(r.get("status").asString()).isEqualTo("scheduled");
        assertThat(send()).isZero();
        customers(d, 1);
        due(m, "1 minute");
        assertThat(send()).as("one more person is fine").isEqualTo(3);

        String grown = message("sms", a);
        ok(200, "POST", M + "/messages/" + grown + "/send", Map.of("recipients", 3, "scheduledAt", at));
        customers(d, 11);
        due(grown, "1 minute");
        assertThat(send()).isZero();
        assertThat(message(grown).get("pausedReason").asString()).isEqualTo("The audience has grown from 3 to 14 people");
        assertThat(as("POST", M + "/messages/" + grown + "/resume", Map.of("recipients", 3)).status()).isEqualTo(409);
        ok(200, "POST", M + "/messages/" + grown + "/resume", Map.of("recipients", 14));
        assertThat(send()).isEqualTo(14);

        String late = message("sms", a);
        ok(200, "POST", M + "/messages/" + late + "/send", Map.of("recipients", 14, "scheduledAt", at));
        due(late, "7 hours");
        assertThat(send()).isZero();
        assertThat(message(late).get("pausedReason").asString()).contains("planned time passed");
        JsonNode back = ok(200, "POST", M + "/messages/" + late + "/cancel", null);
        assertThat(back.get("status").asString()).as("it never started").isEqualTo("draft");
        assertThat(back.get("scheduledAt").isNull()).isTrue();
    }

    void due(String message, String ago) {
        jdbc.sql("UPDATE \"CrmMarketingMessage\" SET \"scheduledAt\" = now() AT TIME ZONE 'UTC' - ?::interval WHERE id = ?")
                .params(ago, message).update();
    }

    @Test
    @DisplayName("a company with CRM switched off or without an account sends nothing")
    void switchedOff() {
        String d = district("off");
        customers(d, 1);
        String m = message("sms", audience(d));
        go(m, 1);
        jdbc.sql("UPDATE \"Organization\" SET settings = jsonb_set(settings, '{features}', COALESCE(settings->'features',"
                + " '{}'::jsonb) || '{\"crm\": false}') WHERE id = ?").param(demoOrg).update();
        try {
            assertThat(send()).isZero();
        } finally {
            jdbc.sql("UPDATE \"Organization\" SET settings = settings #- '{features,crm}' WHERE id = ?").param(demoOrg).update();
        }
        jdbc.sql("UPDATE \"CrmMarketingAccount\" SET \"isActive\" = false WHERE channel = 'sms' AND \"organizationId\" = ?").param(
                demoOrg).update();
        try {
            assertThat(send()).isZero();
            assertThat(message(m).get("pausedReason").asString()).contains("no account");
            assertThat(list(ok(200, "GET", M + "/messages/" + m + "/check", null).get("problems"))).contains("no_account");
        } finally {
            jdbc.sql("UPDATE \"CrmMarketingAccount\" SET \"isActive\" = true WHERE channel = 'sms' AND \"organizationId\" = ?")
                    .param(demoOrg).update();
        }
    }

    @Test
    @DisplayName("e-mail: subject, both parts and the unsubscribe button; a test message goes to one address only")
    void email() {
        String d = district("mail");
        customers(d, 2);
        String m = message("email", audience(d), "linkUrl", "https://shop.example/x", "linkLabel", "Look");
        JsonNode t = ok(200, "POST", M + "/messages/" + m + "/test", Map.of("to", "Me@Example.test"));
        assertThat(t.get("sent").asBoolean()).isTrue();
        assertThat(mail.mails).hasSize(1);
        assertThat(mail.mails.getFirst().to()).isEqualTo("me@example.test");
        assertThat(mail.mails.getFirst().data()).contains("https://shop.test/u/test");
        assertThat(message(m).get("sent").asInt()).isZero();
        assertThat(as("POST", M + "/messages/" + m + "/test", Map.of("to", "nobody")).status()).isEqualTo(400);
        go(m, 2);
        assertThat(send()).isEqualTo(2);
        assertThat(mail.mails).hasSize(3);
        FakeMailServer.Mail one = mail.mails.get(1);
        String token = token(m, one.to());
        assertThat(one.header("List-Unsubscribe")).isEqualTo("<https://shop.test/api/v1/public/crm/marketing/unsubscribe/"
                + token + ">");
        assertThat(one.header("Subject")).isEqualTo("News for Person");
    }

    // ------------------------------------------------------------------ opting out

    @Test
    @DisplayName("the opt-out link works without a login, for one channel or all, and can be taken back")
    void optOut() throws Exception {
        String d = district("optout");
        String number = phone();
        String mailbox = "opt-" + sfx.toLowerCase() + "@example.test";
        String id = customer(d, "Olga Out", mailbox, number);
        String a = audience(d);
        String m = message("sms", a, "linkUrl", "https://shop.example/offer?x=1&y=2");
        go(m, 1);
        send();
        String token = token(m, number);
        String page = "/public/crm/marketing/opt-out/" + token;
        JsonNode p = anon("GET", page, null).body();
        assertThat(p.get("organization").asString()).isEqualTo("Kampala Drinks");
        assertThat(p.get("address").asString()).contains("***").isNotEqualTo(number);
        assertThat(p.get("optedOut").asBoolean()).isFalse();
        assertThat(p.toString()).doesNotContain("Olga", number, id, demoOrg);

        // the link of the message leads to the page of the message, whatever is in the address
        HttpResponse<String> click = plain("GET", "/public/go/" + token + "?url=https://evil.test", null, Map.of());
        assertThat(click.statusCode()).isEqualTo(302);
        assertThat(click.headers().firstValue("location")).hasValue("https://shop.example/offer?x=1&y=2");
        assertThat(message(m).get("clicked").asInt()).isEqualTo(1);

        assertThat(anon("POST", page, Map.of("everything", false)).body().get("optedOut").asBoolean()).isTrue();
        assertThat(preference("sms", number)).isEqualTo("opted_out");
        assertThat(preference("email", mailbox)).isNull();
        assertThat(anon("POST", page.replace("opt-out", "opt-in"), null).body().get("optedOut").asBoolean()).isFalse();
        assertThat(preference("sms", number)).isEqualTo("opted_in");
        anon("POST", page, Map.of("everything", true));
        assertThat(List.of(preference("sms", number), preference("email", mailbox), preference("whatsapp", number))).containsOnly(
                "opted_out");
        assertThat(message(m).get("optedOut").asInt()).isEqualTo(1);
        assertThat(preview("customers", Map.of("districts", List.of(d))).get("reach").get("email").get("opted_out").asInt())
                .isEqualTo(1);
        // a colleague records consent for the whole audience: whoever said no stays out
        JsonNode consent = ok(200, "POST", M + "/audiences/" + a + "/consent", Map.of("channel", "email", "note", "Signed form"));
        assertThat(consent.get("recorded").asInt()).isZero();
        assertThat(preference("email", mailbox)).isEqualTo("opted_out");

        for (String wrong : List.of("nosuchtoken0", "x".repeat(100))) {
            assertThat(anon("GET", "/public/crm/marketing/opt-out/" + wrong, null).status()).isEqualTo(404);
            assertThat(anon("POST", "/public/crm/marketing/opt-out/" + wrong, null).status()).isEqualTo(404);
            assertThat(plain("GET", "/public/go/" + wrong, null, Map.of()).statusCode()).isEqualTo(404);
        }
        assertThat(anon("GET", "/public/crm/marketing/opt-out/test", null).body().get("test").asBoolean()).isTrue();
    }

    String preference(String channel, String address) {
        return jdbc.sql("SELECT status FROM \"CrmContactPreference\" WHERE \"organizationId\" = ? AND channel = ? AND address = ?")
                .params(demoOrg, channel, address).query(String.class).optional().orElse(null);
    }

    HttpResponse<String> plain(String method, String path, String body, Map<String, String> headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + path)).method(method,
                body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        headers.forEach(b::header);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @DisplayName("the unsubscribe button of a mail program posts a form and that is all it takes; opening the link asks first")
    void oneClick() throws Exception {
        String d = district("oneclick");
        customers(d, 1);
        String m = message("email", audience(d));
        go(m, 1);
        send();
        String address = mail.mails.getFirst().to();
        String url = "/public/crm/marketing/unsubscribe/" + token(m, address);
        HttpResponse<String> open = plain("GET", url, null, Map.of());
        assertThat(open.statusCode()).isEqualTo(302);
        assertThat(open.headers().firstValue("location")).hasValue("/u/" + token(m, address));
        assertThat(preference("email", address)).isNull();
        assertThat(plain("POST", url, "List-Unsubscribe=One-Click", Map.of("Content-Type",
                "application/x-www-form-urlencoded")).statusCode()).isEqualTo(200);
        assertThat(preference("email", address)).isEqualTo("opted_out");
    }

    @Test
    @DisplayName("somebody who opts out between the start and their turn gets nothing")
    void optedOutMeanwhile() {
        String d = district("meanwhile");
        String number = phone();
        customer(d, "Quick", null, number);
        String m = message("sms", audience(d));
        go(m, 1);
        ok(200, "POST", M + "/preferences", Map.of("channel", "sms", "address", number, "status", "opted_out", "note", "By phone"));
        assertThat(send()).isZero();
        assertThat(provider.requests).isEmpty();
        assertThat(recipients(m).get(0).get("reason").asString()).isEqualTo("opted_out");
        assertThat(as("POST", M + "/preferences", Map.of("channel", "sms", "address", number, "status", "opted_in")).status())
                .as("a yes needs a word on how it was given").isEqualTo(400);
        assertThat(as("POST", M + "/messages/" + message("sms", audience(d)) + "/test", Map.of("to", number)).status()).isEqualTo(400);
    }

    // ------------------------------------------------------------------ WhatsApp and provider reports

    @Test
    @DisplayName("WhatsApp: only with consent, reports only with Meta's signature, stop and questions are both heard")
    void whatsAppReports() throws Exception {
        String d = district("whatsapp");
        String number = phone();
        String id = customer(d, "Wanda", null, number);
        String a = audience(d);
        settings("whatsappNeedsConsent", true);
        String m = message("whatsapp", a);
        assertThat(list(ok(200, "GET", M + "/messages/" + m + "/check", null).get("problems"))).containsExactly("nobody");
        assertThat(as("POST", M + "/audiences/" + a + "/consent", Map.of("channel", "whatsapp")).status()).isEqualTo(400);
        assertThat(ok(200, "POST", M + "/audiences/" + a + "/consent", Map.of("channel", "whatsapp", "note", "Asked in the shop"))
                .get("recorded").asInt()).isEqualTo(1);
        provider.answer = r -> new Answer(200, "{\"messages\":[{\"id\":\"wamid.W" + sfx + "\"}]}");
        go(m, 1);
        assertThat(send()).isEqualTo(1);
        assertThat(provider.requests.getFirst().path()).isEqualTo("/11111/messages");
        assertThat(recipients(m).get(0).get("sentText").asString()).isEqualTo("Hello Wanda");

        String hook = "/public/crm/marketing/callbacks/whatsapp/" + whatsAppKey;
        assertThat(plain("GET", hook + "?hub.mode=subscribe&hub.verify_token=" + whatsAppKey + "&hub.challenge=12345", null,
                Map.of()).body()).isEqualTo("12345");
        assertThat(plain("GET", hook + "?hub.mode=subscribe&hub.verify_token=wrong&hub.challenge=12345", null, Map.of())
                .statusCode()).isEqualTo(403);

        String delivered = "{\"entry\":[{\"changes\":[{\"value\":{\"statuses\":[{\"id\":\"wamid.W" + sfx
                + "\",\"status\":\"delivered\"}]}}]}]}";
        assertThat(plain("POST", hook, delivered, Map.of("X-Hub-Signature-256", "sha256=" + "0".repeat(64))).statusCode())
                .isEqualTo(403);
        assertThat(plain("POST", hook, delivered, Map.of()).statusCode()).isEqualTo(403);
        assertThat(message(m).get("delivered").asInt()).isZero();
        assertThat(signed(hook, delivered)).isEqualTo(200);
        assertThat(message(m).get("delivered").asInt()).isEqualTo(1);
        assertThat(signed(hook, delivered.replace("delivered", "sent"))).as("late news change nothing").isEqualTo(200);
        assertThat(message(m).get("delivered").asInt()).isEqualTo(1);

        // a question becomes a task for the salesperson, once, however often Meta repeats it
        String question = "{\"entry\":[{\"changes\":[{\"value\":{\"messages\":[{\"from\":\"" + number.substring(1)
                + "\",\"timestamp\":\"1790000000\",\"type\":\"text\",\"text\":{\"body\":\"How much is a crate?\"}}]}}]}]}";
        assertThat(signed(hook, question)).isEqualTo(200);
        assertThat(signed(hook, question)).isEqualTo(200);
        assertThat(signed(hook, question.replace("How much is a crate?", "And two?"))).isEqualTo(200);
        List<Map<String, Object>> tasks = jdbc.sql("SELECT title, body, \"assignedToId\" AS who FROM \"Activity\" WHERE"
                + " \"organizationId\" = ? AND \"partnerId\" = ? AND status = 'todo'").params(demoOrg, id).query().listOfRows();
        assertThat(tasks).hasSize(1);
        assertThat(tasks.getFirst().get("title")).isEqualTo("Answer Wanda on WhatsApp");
        assertThat(tasks.getFirst().get("body").toString()).containsOnlyOnce("How much is a crate?").contains("And two?");
        assertThat(tasks.getFirst().get("who")).isNotNull();

        assertThat(signed(hook, question.replace("How much is a crate?", "STOP"))).isEqualTo(200);
        assertThat(preference("whatsapp", number)).isEqualTo("opted_out");
        assertThat(message(m).get("optedOut").asInt()).isEqualTo(1);
        assertThat(signed(hook, "{\"entry\":[{\"changes\":[{\"value\":{\"user_preferences\":[{\"wa_id\":\"" + number.substring(1)
                + "\",\"value\":\"resume\"}]}}]}]}")).isEqualTo(200);
        assertThat(preference("whatsapp", number)).isEqualTo("opted_in");
        assertThat(plain("POST", hook.replace(whatsAppKey, "nobody"), delivered, Map.of()).statusCode()).isEqualTo(404);
    }

    int signed(String path, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return plain("POST", path, body, Map.of("Content-Type", "application/json", "X-Hub-Signature-256", "sha256=" + HexFormat
                .of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8))))).statusCode();
    }

    @Test
    @DisplayName("SMS reports: delivered, not delivered, a reply of stop, and the network's own stop list")
    void smsReports() throws Exception {
        String d = district("reports");
        List<String> numbers = List.of(phone(), phone(), phone());
        for (int i = 0; i < 3; i++) {
            customer(d, "R" + i, null, numbers.get(i));
        }
        provider.answer = r -> new Answer(201, "{\"SMSMessageData\":{\"Recipients\":[{\"statusCode\":101,\"messageId\":\"ID"
                + r.form().get("to").substring(1) + "\"}]}}");
        String m = message("sms", audience(d));
        go(m, 3);
        send();
        String hook = "/public/crm/marketing/callbacks/sms/" + smsKey;
        Map<String, String> form = Map.of("Content-Type", "application/x-www-form-urlencoded");
        assertThat(plain("POST", hook, "id=ID" + numbers.get(0).substring(1) + "&status=Success&phoneNumber=%2B1", form)
                .statusCode()).isEqualTo(200);
        plain("POST", hook, "id=ID" + numbers.get(1).substring(1) + "&status=Failed&failureReason=AbsentSubscriber", form);
        assertThat(jdbc.sql("SELECT reason FROM \"CrmMarketingDelivery\" WHERE \"messageId\" = ? AND status = 'failed'").param(m)
                .query(String.class).single()).isEqualTo("The phone was off or out of reach");
        plain("POST", hook, "from=%2B" + numbers.get(2).substring(1) + "&to=SHOP&text=Stop.&date=x&id=y", form);
        assertThat(statuses(m)).containsExactly("R0 delivered", "R1 failed", "R2 sent");
        assertThat(preference("sms", numbers.get(2))).isEqualTo("opted_out");
        plain("POST", hook, "senderId=SHOP&phoneNumber=%2B" + numbers.get(0).substring(1), form);
        assertThat(preference("sms", numbers.get(0))).isEqualTo("opted_out");
        // a delivery that is not ours changes nothing
        assertThat(plain("POST", hook, "id=unknown&status=Success", form).statusCode()).isEqualTo(200);
        assertThat(plain("POST", hook.replace(smsKey, "nobody"), "id=x&status=Success", form).statusCode()).isEqualTo(404);
    }

    // ------------------------------------------------------------------ follow-ups

    String followUp(String trigger, int days, String district, Object... more) {
        Map<String, Object> b = new LinkedHashMap<>(Map.of("name", trigger + " " + UUID.randomUUID(), "trigger", trigger, "days",
                days, "channel", "sms", "body", "Hello {{first_name}}", "audienceId", audience(district)));
        for (int i = 0; i < more.length; i += 2) {
            b.put((String) more[i], more[i + 1]);
        }
        String id = ok(201, "POST", M + "/follow-ups", b).get("id").asString();
        ok(200, "POST", M + "/follow-ups/" + id + "/activate", null);
        return id;
    }

    void since(String followUp, String ago) {
        jdbc.sql("UPDATE \"CrmFollowUp\" SET \"activeSince\" = now() AT TIME ZONE 'UTC' - ?::interval, \"lastRunAt\" = NULL WHERE"
                + " id = ?").params(ago, followUp).update();
    }

    @Test
    @DisplayName("a new customer is welcomed once; whoever was there before is not written to")
    void welcome() {
        String d = district("welcome");
        customers(d, 2);
        String f = followUp("new_customer", 0, d);
        assertThat(dispatcher.runFollowUps()).as("they were there before").isZero();
        customer(d, "Nina New", null, phone());
        assertThat(dispatcher.runFollowUps()).isEqualTo(1);
        assertThat(dispatcher.runFollowUps()).isZero();
        assertThat(send()).isEqualTo(1);
        assertThat(provider.requests.getFirst().form().get("message")).startsWith("Hello Nina");
        assertThat(atOnce(4, i -> {
            dispatcher.runFollowUps();
            return null;
        })).hasSize(4);
        assertThat(send()).isZero();
        assertThat(ok(200, "GET", M + "/follow-ups/" + f, null).get("sent").asInt()).isEqualTo(1);
        assertThat(as("PATCH", M + "/follow-ups/" + f, Map.of("body", "x")).status()).as("while it is on").isEqualTo(409);
        JsonNode p = ok(200, "GET", M + "/follow-ups/" + f + "/preview", null);
        assertThat(p.get("total").asInt()).as("in the last 30 days").isEqualTo(3);
        ok(200, "POST", M + "/follow-ups/" + f + "/deactivate", null);
        customers(d, 1);
        assertThat(dispatcher.runFollowUps()).isZero();
        ok(200, "DELETE", M + "/follow-ups/" + f, null);
    }

    @Test
    @DisplayName("more people at once than allowed switches the follow-up off before anybody is written to")
    void importedList() {
        String d = district("import");
        String f = followUp("new_customer", 0, d, "maxPerDay", 5);
        customers(d, 6);
        assertThat(dispatcher.runFollowUps()).isZero();
        JsonNode r = ok(200, "GET", M + "/follow-ups/" + f, null);
        assertThat(r.get("isActive").asBoolean()).isFalse();
        assertThat(r.get("pausedReason").asString()).startsWith("6 people were due today, more than the 5 allowed");
        assertThat(send()).isZero();
        assertThat(provider.requests).isEmpty();
        // switched on again it starts from now
        ok(200, "POST", M + "/follow-ups/" + f + "/activate", null);
        assertThat(dispatcher.runFollowUps()).isZero();
    }

    @Test
    @DisplayName("a customer who has not bought for so many days is written to once, unless they come back before")
    void winBack() {
        String d = district("winback");
        List<String> c = customers(d, 4);
        bought(c.get(0), 30, 10);
        bought(c.get(1), 30, 10);
        bought(c.get(2), 45, 10);
        bought(c.get(3), 10, 10);
        String f = followUp("no_purchase", 30, d);
        since(f, "3 days");
        assertThat(dispatcher.runFollowUps()).as("day 30 is today for two; the third was due long before").isEqualTo(2);
        bought(c.get(1), 0, 10);
        assertThat(send()).as("one came back meanwhile").isEqualTo(1);
        since(f, "3 days");
        assertThat(dispatcher.runFollowUps()).as("once per absence").isZero();
        List<Map<String, Object>> rows = jdbc.sql("SELECT status, reason FROM \"CrmMarketingDelivery\" WHERE \"followUpId\" = ?"
                + " ORDER BY status").param(f).query().listOfRows();
        assertThat(rows).extracting(r -> r.get("status")).containsExactly("sent", "skipped");
        assertThat(rows.getLast()).containsEntry("reason", "no_longer_due");
    }

    @Test
    @DisplayName("an open quotation is followed up with its number, to its contact person; an accepted one is not")
    void quotation() {
        String d = district("quote");
        String partner = customer(d, "Quoted Ltd", null, phone());
        String contact = UUID.randomUUID().toString();
        String number = phone();
        jdbc.sql("INSERT INTO \"Contact\" (id, \"organizationId\", \"partnerId\", \"firstName\", \"lastName\", phone,"
                + " \"updatedAt\") VALUES (?, ?, ?, 'Peter', 'Buyer', ?, now())").params(contact, demoOrg, partner, number).update();
        String f = followUp("open_quotation", 3, d, "body", "Dear {{first_name}}, {{quotation_number}} over"
                + " {{quotation_total}} is valid until {{quotation_valid_until}}.");
        since(f, "1 day");
        String open = quote(partner, contact);
        String accepted = quote(partner, contact);
        assertThat(dispatcher.runFollowUps()).as("sent today").isZero();
        jdbc.sql("UPDATE \"SalesQuotation\" SET \"sentAt\" = now() AT TIME ZONE 'UTC' - interval '3 days 1 minute' WHERE id = ANY("
                + "?)").param(new String[] {open, accepted}).update();
        jdbc.sql("UPDATE \"SalesQuotation\" SET status = 'accepted' WHERE id = ?").param(accepted).update();
        assertThat(dispatcher.runFollowUps()).isEqualTo(1);
        assertThat(dispatcher.runFollowUps()).isZero();
        assertThat(send()).isEqualTo(1);
        String quoteNumber = jdbc.sql("SELECT number FROM \"SalesQuotation\" WHERE id = ?").param(open).query(String.class).single();
        assertThat(provider.requests.getFirst().form()).containsEntry("to", number).extractingByKey("message").asString()
                .startsWith("Dear Peter, " + quoteNumber + " over 1,250 ").contains(" is valid until ");
        assertThat(as("POST", M + "/follow-ups", Map.of("name", "x", "trigger", "new_customer", "days", 1, "channel", "sms",
                "body", "{{quotation_number}}")).status()).as("no quotation there").isEqualTo(400);
    }

    String quote(String partner, String contact) {
        String id = ok(201, "POST", "/sales/quotations", Map.of("partnerId", partner, "contactId", contact, "validUntil",
                demoToday().plusDays(10).toString(), "lines", List.of(Map.of("productId", service, "quantity", 1, "unitPrice",
                        1250)))).get("id").asString();
        jdbc.sql("UPDATE \"SalesQuotation\" SET status = 'sent', \"sentAt\" = now() AT TIME ZONE 'UTC' WHERE id = ?").param(id)
                .update();
        return id;
    }

    // ------------------------------------------------------------------ around it

    @Test
    @DisplayName("purchases in the two weeks after a message stand beside it; a merged customer keeps what they were sent")
    void afterwards() {
        String d = district("after");
        List<String> c = customers(d, 2);
        bought(c.get(1), 20, 10);
        String m = message("sms", audience(d));
        go(m, 2);
        send();
        assertThat(message(m).get("bought").asInt()).isZero();
        bought(c.getFirst(), 0, 50);
        assertThat(message(m).get("bought").asInt()).isEqualTo(1);

        String keep = customer(d, "Keeper", null, phone());
        String twin = customer(d, "Twin", null, phone());
        String again = message("sms", ok(201, "POST", M + "/audiences", Map.of("name", "Twin " + sfx, "kind", "customers",
                "rules", Map.of("includeIds", List.of(twin)))).get("id").asString());
        go(again, 1);
        send();
        ok(200, "POST", "/crm/customers/" + keep + "/merge", Map.of("sourceId", twin));
        assertThat(jdbc.sql("SELECT count(*) FROM \"CrmMarketingDelivery\" WHERE \"partnerId\" = ?").param(keep).query(Long.class)
                .single()).isEqualTo(1);
    }

    @Test
    @DisplayName("an audience in use stays; its name is unique")
    void audienceInUse() {
        String d = district("inuse");
        customers(d, 1);
        String a = audience(d);
        String name = ok(200, "GET", M + "/audiences/" + a, null).get("name").asString();
        String left = customer(d, "Left out", null, phone());
        JsonNode named = ok(200, "PATCH", M + "/audiences/" + a, Map.of("rules", Map.of("districts", List.of(d), "excludeIds",
                List.of(left), "productIds", List.of())));
        assertThat(named.get("rules").has("productIds")).as("an empty rule is no rule").isFalse();
        assertThat(ok(200, "GET", M + "/audiences/" + a, null).get("names").get(left).asString()).isEqualTo("Left out");
        assertThat(as("POST", M + "/audiences", Map.of("name", name.toUpperCase(), "kind", "customers")).status()).isEqualTo(409);
        String m = message("sms", a);
        ok(200, "POST", M + "/messages/" + m + "/send", Map.of("recipients", 1, "scheduledAt", Instant.now().plusSeconds(3600)
                .toString()));
        assertThat(as("DELETE", M + "/audiences/" + a, null).status()).isEqualTo(409);
        ok(200, "POST", M + "/messages/" + m + "/cancel", null);
        ok(200, "DELETE", M + "/audiences/" + a, null);
        assertThat(list(ok(200, "GET", M + "/messages/" + m + "/check", null).get("problems"))).contains("no_audience");
        assertThat(ok(200, "GET", M + "/audiences/lookups", null).has("districts")).isTrue();
        assertThat(ok(200, "GET", M + "/templates", null)).isEmpty();
    }
}
