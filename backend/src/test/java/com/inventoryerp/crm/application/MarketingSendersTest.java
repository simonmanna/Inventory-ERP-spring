package com.inventoryerp.crm.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.crm.application.MarketingSender.Account;
import com.inventoryerp.crm.application.MarketingSender.Line;
import com.inventoryerp.crm.application.MarketingSender.Outcome;
import com.inventoryerp.crm.application.MarketingSender.Outgoing;
import com.inventoryerp.crm.application.MarketingSender.Result;
import com.inventoryerp.crm.application.MarketingSender.Template;
import com.inventoryerp.kernel.webhooks.WebhookUrlGuard;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the senders make of the answers of a mail server, an SMS provider and WhatsApp (ADR-S109). It matters because only
 * a message that certainly did not leave may be sent again.
 */
class MarketingSendersTest {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final MarketingHttp HTTP = new MarketingHttp(JSON);

    final FakeMailServer mail = new FakeMailServer();
    final FakeProvider provider = new FakeProvider();

    @AfterEach
    void close() {
        mail.close();
        provider.close();
    }

    // ------------------------------------------------------------------ e-mail

    Account mailbox(int port) {
        return new Account("email", "smtp", new HashMap<>(Map.of("host", "127.0.0.1", "port", String.valueOf(port), "security",
                "none", "fromAddress", "shop@example.test", "replyTo", "sales@example.test")), Map.of(), "Kampala Drinks");
    }

    static MarketingEmailSender mailer() {
        return new MarketingEmailSender(new WebhookUrlGuard(false), true);
    }

    static Outgoing letter(String to) {
        return new Outgoing("id-1", to, "Offer for ሰላም", "Hello Anna", "<p>Hello Anna</p>",
                "https://shop.test/api/v1/public/crm/marketing/unsubscribe/abc", null);
    }

    Result mail(String to) {
        try (Line l = mailer().open(mailbox(mail.port()))) {
            return l.send(letter(to));
        }
    }

    @Test
    @DisplayName("an e-mail has a text and an HTML part, the company's name and the unsubscribe headers of RFC 8058")
    void email() {
        assertThat(mail("anna@example.test").outcome()).isEqualTo(Outcome.SENT);
        FakeMailServer.Mail m = mail.mails.getFirst();
        assertThat(m.from()).isEqualTo("shop@example.test");
        assertThat(m.to()).isEqualTo("anna@example.test");
        assertThat(m.header("From")).isEqualTo("Kampala Drinks <shop@example.test>");
        assertThat(m.header("Reply-To")).isEqualTo("sales@example.test");
        assertThat(m.header("Message-ID")).isEqualTo("<id-1@example.test>");
        assertThat(m.header("Subject")).contains("=?UTF-8?");
        assertThat(m.header("List-Unsubscribe")).isEqualTo("<https://shop.test/api/v1/public/crm/marketing/unsubscribe/abc>");
        assertThat(m.header("List-Unsubscribe-Post")).isEqualTo("List-Unsubscribe=One-Click");
        assertThat(m.data()).contains("multipart/alternative", "text/plain", "text/html", "<p>Hello Anna</p>");
    }

    @Test
    @DisplayName("one connection carries several e-mails, and a new one is made when the server hung up in between")
    void oneConnection() {
        try (Line l = mailer().open(mailbox(mail.port()))) {
            assertThat(l.send(letter("a@example.test")).outcome()).isEqualTo(Outcome.SENT);
            assertThat(l.send(letter("b@example.test")).outcome()).isEqualTo(Outcome.SENT);
            assertThat(mail.connections).hasValue(1);
            mail.answer = c -> c.startsWith("NOOP") ? "HANG UP" : null;
            assertThat(l.send(letter("c@example.test")).outcome()).isEqualTo(Outcome.SENT);
        }
        assertThat(mail.connections).hasValue(2);
        assertThat(mail.mails).extracting(FakeMailServer.Mail::to).containsExactly("a@example.test", "b@example.test",
                "c@example.test");
    }

    @ParameterizedTest(name = "{0} answered with {1}: {2}")
    @CsvSource(delimiter = '|', textBlock = """
            RCPT TO     | 550 no such user           | REFUSED
            RCPT TO     | 451 mailbox busy           | RETRY
            RCPT TO     | HANG UP                    | RETRY
            MAIL FROM   | 553 sender not allowed     | BLOCKED
            MAIL FROM   | 421 too many messages      | OFFLINE
            MAIL FROM   | HANG UP                    | RETRY
            DATA        | HANG UP                    | RETRY
            END OF DATA | 554 looks like spam        | REFUSED
            END OF DATA | 452 disk full              | RETRY
            END OF DATA | HANG UP                    | UNKNOWN
            """)
    void mailAnswers(String command, String reply, Outcome expected) {
        mail.answer = c -> c.startsWith(command) ? reply : null;
        Result r = mail("anna@example.test");
        assertThat(r.outcome()).as(r.reason()).isEqualTo(expected);
        assertThat(mail.mails).isEmpty();
    }

    @Test
    @DisplayName("a mail server that is not there is offline; a wrong password stops everything")
    void mailLogin() {
        try (Line l = mailer().open(mailbox(1))) {
            assertThat(l.send(letter("a@example.test")).outcome()).isEqualTo(Outcome.OFFLINE);
        }
        Account a = mailbox(mail.port());
        a.settings().put("username", "shop");
        Account login = new Account(a.channel(), a.provider(), a.settings(), Map.of("password", "wrong"), a.senderName());
        mail.answer = c -> c.startsWith("EHLO") ? "250-fake\r\n250 AUTH PLAIN" : c.startsWith("AUTH") ? "535 no" : null;
        assertThat(mailer().check(login).ok()).isFalse();
        try (Line l = mailer().open(login)) {
            Result r = l.send(letter("a@example.test"));
            assertThat(r.outcome()).isEqualTo(Outcome.BLOCKED);
            assertThat(r.reason()).contains("user name and password").doesNotContain("wrong");
        }
    }

    @Test
    @DisplayName("STARTTLS is not left out when the server does not offer it: the password would travel in the open")
    void noTls() {
        Account a = mailbox(mail.port());
        a.settings().put("security", "starttls");
        try (Line l = mailer().open(a)) {
            assertThat(l.send(letter("a@example.test")).outcome()).isEqualTo(Outcome.BLOCKED);
        }
        assertThat(mail.mails).isEmpty();
    }

    @Test
    @DisplayName("without the setting for it, no mail server inside the own network and no other port")
    void mailServerAddress() {
        MarketingEmailSender strict = new MarketingEmailSender(new WebhookUrlGuard(false), false);
        assertThat(strict.refusal("127.0.0.1", 587)).contains("private network");
        assertThat(strict.refusal("10.0.0.5", 25)).contains("private network");
        assertThat(strict.refusal("127.0.0.1", 8080)).contains("25, 465, 587 or 2525");
        assertThat(mailer().refusal("127.0.0.1", 8080)).isNull();
        try (Line l = strict.open(mailbox(mail.port()))) {
            assertThat(l.send(letter("a@example.test")).outcome()).isEqualTo(Outcome.BLOCKED);
        }
        assertThat(mail.connections).hasValue(0);
    }

    // ------------------------------------------------------------------ SMS

    MarketingSmsSender sms() {
        MarketingSmsSender s = new MarketingSmsSender(HTTP, "http://unused", "http://unused", "http://unused");
        s.redirectTo(provider.url());
        return s;
    }

    static final Account AFRICAS_TALKING = new Account("sms", "africastalking", Map.of("username", "shop", "senderId", "SHOP"),
            Map.of("apiKey", "key"), "Shop");
    static final Account TWILIO = new Account("sms", "twilio", Map.of("accountSid", "AC1", "from", "+15550001", "callbackUrl",
            "https://shop.test/cb"), Map.of("authToken", "tok"), "Shop");
    static final Outgoing TEXT = new Outgoing("id-2", "+256772123456", null, "Offer & more", null, null, null);

    Result sms(Account a, int status, String body) {
        provider.answer = r -> new FakeProvider.Answer(status, body);
        return sms().open(a).send(TEXT);
    }

    @Test
    @DisplayName("Africa's Talking: one recipient per request, with id and price of the message")
    void africasTalking() {
        Result r = sms(AFRICAS_TALKING, 201, "{\"SMSMessageData\":{\"Message\":\"Sent\",\"Recipients\":[{\"statusCode\":101,"
                + "\"number\":\"+256772123456\",\"status\":\"Success\",\"cost\":\"UGX 35.0000\",\"messageId\":\"ATXid_1\"}]}}");
        assertThat(r.outcome()).isEqualTo(Outcome.SENT);
        assertThat(r.providerId()).isEqualTo("ATXid_1");
        assertThat(r.cost()).isEqualByComparingTo("35");
        assertThat(r.costCurrency()).isEqualTo("UGX");
        FakeProvider.Request q = provider.requests.getFirst();
        assertThat(q.path()).isEqualTo("/version1/messaging");
        assertThat(q.headers()).containsEntry("apikey", "key");
        assertThat(q.form()).containsEntry("username", "shop").containsEntry("to", "+256772123456").containsEntry("message",
                "Offer & more").containsEntry("from", "SHOP").containsEntry("bulkSMSMode", "1");
    }

    @ParameterizedTest(name = "status code {0}: {1}")
    @CsvSource({"100, SENT", "102, SENT", "402, BLOCKED", "405, BLOCKED", "406, OPTED_OUT", "403, REFUSED", "409, REFUSED",
        "407, REFUSED", "501, RETRY", "999, UNKNOWN"})
    void africasTalkingCodes(int code, Outcome expected) {
        assertThat(sms(AFRICAS_TALKING, 201, "{\"SMSMessageData\":{\"Recipients\":[{\"statusCode\":" + code
                + ",\"status\":\"x\",\"messageId\":\"None\",\"cost\":\"0\"}]}}").outcome()).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0} {1}: {2}")
    @CsvSource(delimiter = '|', textBlock = """
            401 | {}                                                                       | BLOCKED
            400 | {"message":"bad"}                                                        | BLOCKED
            201 | {"SMSMessageData":{"Message":"InvalidSenderId","Recipients":[]}}         | BLOCKED
            201 | not json                                                                 | UNKNOWN
            429 | {}                                                                       | OFFLINE
            503 | {}                                                                       | OFFLINE
            502 | <html>                                                                   | UNKNOWN
            0   | {}                                                                       | UNKNOWN
            """)
    void africasTalkingHttp(int status, String body, Outcome expected) {
        assertThat(sms(AFRICAS_TALKING, status, body).outcome()).isEqualTo(expected);
    }

    @Test
    @DisplayName("a provider that cannot be reached is offline: the message did not leave")
    void notReached() {
        MarketingSmsSender s = sms();
        s.redirectTo("http://127.0.0.1:1");
        assertThat(s.open(AFRICAS_TALKING).send(TEXT).outcome()).isEqualTo(Outcome.OFFLINE);
        assertThat(s.open(TWILIO).send(TEXT).outcome()).isEqualTo(Outcome.OFFLINE);
        assertThat(s.check(AFRICAS_TALKING).ok()).isFalse();
    }

    @Test
    @DisplayName("Twilio: account, sender and the address for its reports; its error codes")
    void twilio() {
        Result r = sms(TWILIO, 201, "{\"sid\":\"SM1\",\"status\":\"queued\"}");
        assertThat(r.outcome()).isEqualTo(Outcome.SENT);
        assertThat(r.providerId()).isEqualTo("SM1");
        FakeProvider.Request q = provider.requests.getFirst();
        assertThat(q.path()).isEqualTo("/2010-04-01/Accounts/AC1/Messages.json");
        assertThat(q.headers().get("authorization")).startsWith("Basic ");
        assertThat(q.form()).containsEntry("To", "+256772123456").containsEntry("From", "+15550001").containsEntry(
                "StatusCallback", "https://shop.test/cb");
        assertThat(sms(TWILIO, 400, "{\"code\":21610}").outcome()).isEqualTo(Outcome.OPTED_OUT);
        assertThat(sms(TWILIO, 400, "{\"code\":21211}").outcome()).isEqualTo(Outcome.REFUSED);
        assertThat(sms(TWILIO, 401, "{\"code\":20003}").outcome()).isEqualTo(Outcome.BLOCKED);
        assertThat(sms(TWILIO, 500, "{}").outcome()).isEqualTo(Outcome.UNKNOWN);
    }

    // ------------------------------------------------------------------ WhatsApp

    static final Account WHATSAPP = new Account("whatsapp", "whatsapp_cloud", Map.of("phoneNumberId", "111",
            "businessAccountId", "222"), Map.of("accessToken", "tok"), "Shop");

    MarketingWhatsAppSender whatsApp() {
        return new MarketingWhatsAppSender(HTTP, provider.url());
    }

    static Outgoing template(List<String> names, String... values) {
        return new Outgoing("id-3", "+256772123456", null, "", null, null, new Template("spring_offer", "en", names,
                List.of(values)));
    }

    @Test
    @DisplayName("WhatsApp: a template with its values, by position or by name")
    void whatsAppTemplate() {
        provider.answer = r -> new FakeProvider.Answer(200, "{\"messages\":[{\"id\":\"wamid.1\"}]}");
        Result r = whatsApp().open(WHATSAPP).send(template(List.of(), "Anna", "10 %"));
        assertThat(r.outcome()).isEqualTo(Outcome.SENT);
        assertThat(r.providerId()).isEqualTo("wamid.1");
        FakeProvider.Request q = provider.requests.getFirst();
        assertThat(q.path()).isEqualTo("/111/messages");
        assertThat(q.headers()).containsEntry("authorization", "Bearer tok");
        assertThat(JSON.readTree(q.body())).isEqualTo(JSON.readTree("""
                {"messaging_product":"whatsapp","recipient_type":"individual","to":"+256772123456","type":"template",
                 "template":{"name":"spring_offer","language":{"code":"en"},"components":[{"type":"body","parameters":[
                   {"type":"text","text":"Anna"},{"type":"text","text":"10 %"}]}]}}"""));
        whatsApp().open(WHATSAPP).send(template(List.of("first_name"), "Anna"));
        assertThat(provider.requests.get(1).body()).contains("\"parameter_name\":\"first_name\"");
    }

    @ParameterizedTest(name = "error {0}: {1}")
    @CsvSource({"131050, OPTED_OUT", "131026, REFUSED", "131049, REFUSED", "130429, OFFLINE", "131016, OFFLINE",
        "131000, RETRY", "131056, RETRY", "190, BLOCKED", "132001, BLOCKED", "132015, BLOCKED", "131042, BLOCKED"})
    void whatsAppCodes(int code, Outcome expected) {
        provider.answer = r -> new FakeProvider.Answer(400, "{\"error\":{\"message\":\"m\",\"code\":" + code
                + ",\"error_data\":{\"details\":\"why\"}}}");
        Result r = whatsApp().open(WHATSAPP).send(template(List.of()));
        assertThat(r.outcome()).isEqualTo(expected);
        assertThat(provider.requests).hasSize(1);
    }

    @Test
    @DisplayName("when marketing is switched off for the usual address, the marketing address is used, once")
    void whatsAppOtherEndpoint() {
        provider.answer = r -> r.path().endsWith("/messages") ? new FakeProvider.Answer(400, "{\"error\":{\"code\":131063}}")
                : new FakeProvider.Answer(200, "{\"messages\":[{\"id\":\"wamid.2\"}]}");
        assertThat(whatsApp().open(WHATSAPP).send(template(List.of())).providerId()).isEqualTo("wamid.2");
        assertThat(provider.requests).extracting(FakeProvider.Request::path).containsExactly("/111/messages",
                "/111/marketing_messages");
        provider.answer = r -> new FakeProvider.Answer(400, "{\"error\":{\"code\":131063}}");
        assertThat(whatsApp().open(WHATSAPP).send(template(List.of())).outcome()).isEqualTo(Outcome.BLOCKED);
        assertThat(provider.requests).hasSize(4);
    }

    @Test
    @DisplayName("only approved templates that can be filled in here are offered, page by page")
    void whatsAppTemplates() {
        provider.answer = r -> new FakeProvider.Answer(200, r.path().contains("after=") ? """
                {"data":[{"name":"plain","status":"APPROVED","category":"UTILITY","language":"am","components":[
                  {"type":"BODY","text":"No variable"}]}]}""" : """
                {"data":[
                 {"name":"offer","status":"APPROVED","category":"MARKETING","language":"en","components":[
                   {"type":"HEADER","format":"TEXT","text":"Hello"},{"type":"BODY","text":"Hi {{1}}, take {{2}} off, {{1}}"},
                   {"type":"BUTTONS","buttons":[{"type":"URL","url":"https://shop.test"}]}]},
                 {"name":"rejected","status":"REJECTED","language":"en","components":[]},
                 {"name":"picture","status":"APPROVED","language":"en","components":[{"type":"HEADER","format":"IMAGE"}]},
                 {"name":"button","status":"APPROVED","language":"en","components":[{"type":"BODY","text":"x"},
                   {"type":"BUTTONS","buttons":[{"type":"URL","url":"https://shop.test/{{1}}"}]}]}],
                 "paging":{"cursors":{"after":"p2"},"next":"https://graph/next"}}""");
        List<Map<String, Object>> t = whatsApp().templates(WHATSAPP);
        assertThat(t).extracting(x -> x.get("name")).containsExactly("offer", "plain");
        assertThat(t.getFirst().get("variables")).isEqualTo(List.of("1", "2"));
        assertThat(provider.requests.getFirst().path()).startsWith("/222/message_templates");
    }
}
