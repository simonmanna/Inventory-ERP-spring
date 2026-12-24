package com.inventoryerp.crm.application;

import static com.inventoryerp.crm.application.CrmDb.blank;

import com.inventoryerp.kernel.webhooks.WebhookUrlGuard;
import com.inventoryerp.kernel.webhooks.WebhookUrlGuard.Reach;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import java.io.UnsupportedEncodingException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Date;
import java.util.Properties;
import java.util.Set;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.eclipse.angus.mail.smtp.SMTPSenderFailedException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * E-mail over the company's own mail account (SMTP): each person gets a message of their own with a text and an HTML part
 * and the headers behind the "unsubscribe" button of the mail programs (RFC 8058). One connection serves many messages.
 */
@Component
class MarketingEmailSender implements MarketingSender {

    static final String PROVIDER = "smtp";
    static final String STARTTLS = "starttls";
    static final String SSL = "ssl";

    /** Ports of mail servers; with a free choice the account form would be a port scanner. */
    static final Set<Integer> PORTS = Set.of(25, 465, 587, 2525);

    private final WebhookUrlGuard guard;
    /** A mail server in the installation's own network, on any port. */
    private boolean allowPrivate;

    MarketingEmailSender(WebhookUrlGuard guard, @Value("${app.crm.marketing.allow-private-smtp:false}") boolean allowPrivate) {
        this.guard = guard;
        this.allowPrivate = allowPrivate;
    }

    /** For tests: a mail server on this computer. */
    void allowPrivate(boolean allow) {
        this.allowPrivate = allow;
    }

    @Override
    public Set<String> providers() {
        return Set.of(PROVIDER);
    }

    /** Why this server may not connect to {@code host} and {@code port}, or null when it may. */
    String refusal(String host, int port) {
        if (allowPrivate) {
            return null;
        }
        if (!PORTS.contains(port)) {
            return "The port of a mail server is 25, 465, 587 or 2525";
        }
        return guard.reach(host) == Reach.PRIVATE ? "The mail server must have a public address; " + host
                + " lies in a private network" : null;
    }

    @Override
    public Check check(Account a) {
        try (SmtpLine line = new SmtpLine(a)) {
            Result down = line.connect();
            return down == null ? new Check(true, a.setting("fromAddress")) : new Check(false, down.reason());
        }
    }

    @Override
    public Line open(Account a) {
        return new SmtpLine(a);
    }

    private final class SmtpLine implements Line {

        private final Account account;
        private final Session session;
        private Transport transport;

        SmtpLine(Account account) {
            this.account = account;
            Properties p = new Properties();
            String security = account.setting("security");
            p.put("mail.smtp.auth", String.valueOf(account.setting("username") != null));
            p.put("mail.smtp.ssl.enable", String.valueOf(SSL.equals(security)));
            p.put("mail.smtp.starttls.enable", String.valueOf(STARTTLS.equals(security)));
            // never falls back to an open line: the password goes over it
            p.put("mail.smtp.starttls.required", String.valueOf(STARTTLS.equals(security)));
            p.put("mail.smtp.ssl.checkserveridentity", "true");
            p.put("mail.smtp.connectiontimeout", "10000");
            p.put("mail.smtp.timeout", "30000");
            p.put("mail.smtp.writetimeout", "30000");
            this.session = Session.getInstance(p);
        }

        /** Null when connected, else what is wrong. */
        Result connect() {
            if (transport != null && transport.isConnected()) {
                return null;
            }
            String host = account.setting("host");
            int port = Integer.parseInt(account.setting("port"));
            String refusal = refusal(host, port);
            if (refusal != null) {
                return Result.of(Outcome.BLOCKED, refusal);
            }
            close();
            try {
                transport = session.getTransport("smtp");
                transport.connect(host, port, account.setting("username"), account.secret("password"));
                return null;
            } catch (AuthenticationFailedException e) {
                String said = said(e);
                return said.startsWith("4") ? Result.offline("The mail server does not take the login now: " + said, null)
                        : Result.of(Outcome.BLOCKED, "The mail server does not accept the user name and password: " + said);
            } catch (MessagingException e) {
                Throwable cause = cause(e, ConnectException.class, SocketTimeoutException.class, UnknownHostException.class,
                        NoRouteToHostException.class);
                return cause != null ? Result.offline("The mail server " + host + " cannot be reached: " + said(cause), null)
                        : Result.of(Outcome.BLOCKED, "No connection to the mail server " + host + ": " + said(e));
            }
        }

        @Override
        public Result send(Outgoing m) {
            MimeMessage mail;
            try {
                mail = mail(session, account, m);
            } catch (MessagingException | UnsupportedEncodingException e) {
                return Result.of(Outcome.REFUSED, "Not a valid e-mail: " + said(e));
            }
            Result down = connect();
            if (down != null) {
                return down;
            }
            try {
                transport.sendMessage(mail, mail.getAllRecipients());
                return Result.sent(m.id());
            } catch (MessagingException e) {
                return failure(e);
            }
        }

        @Override
        public void close() {
            if (transport != null) {
                try {
                    transport.close();
                } catch (MessagingException e) {
                    // the server hung up first
                }
                transport = null;
            }
        }
    }

    /** What the server refused: this address, us as the sender, or this message. Without an answer nobody knows. */
    private static Result failure(MessagingException e) {
        if (cause(e, SMTPAddressFailedException.class) instanceof SMTPAddressFailedException a) {
            return byCode(a.getReturnCode(), Outcome.REFUSED, "The mail server does not take this address: " + said(a));
        }
        if (cause(e, SMTPSenderFailedException.class) instanceof SMTPSenderFailedException s) {
            return byCode(s.getReturnCode(), Outcome.BLOCKED, "The mail server does not accept the sender: " + said(s));
        }
        if (cause(e, SMTPSendFailedException.class) instanceof SMTPSendFailedException s) {
            if (s.getReturnCode() >= 400) {
                return byCode(s.getReturnCode(), Outcome.REFUSED, "The mail server refused the message: " + said(s));
            }
            if (!".".equals(s.getCommand())) { // hung up before it was given the text
                return Result.of(Outcome.RETRY, "The mail server hung up: " + said(s));
            }
        }
        return Result.of(Outcome.UNKNOWN, "The connection to the mail server broke off: " + said(e));
    }

    /** 421: the server closes for now; other 4xx: this message later; 5xx: {@code no}. */
    private static Result byCode(int code, Outcome no, String text) {
        return code == 421 ? Result.offline(text, null) : Result.of(code >= 500 ? no : Outcome.RETRY, text);
    }

    private static Throwable cause(Throwable e, Class<?>... types) {
        Throwable t = e;
        for (int i = 0; t != null && i < 10; i++) {
            for (Class<?> c : types) {
                if (c.isInstance(t)) {
                    return t;
                }
            }
            t = t instanceof MessagingException m && m.getNextException() != null ? m.getNextException() : t.getCause();
        }
        return null;
    }

    private static String said(Throwable e) {
        return blank(e.getMessage()) ? e.getClass().getSimpleName() : e.getMessage().replaceAll("\\s+", " ").trim();
    }

    /** The e-mail as it goes out. */
    static MimeMessage mail(Session session, Account a, Outgoing m) throws MessagingException, UnsupportedEncodingException {
        String from = a.setting("fromAddress");
        MimeMessage mail = new MimeMessage(session) {
            @Override
            protected void updateMessageID() throws MessagingException {
                setHeader("Message-ID", "<" + m.id() + from.substring(from.indexOf('@')) + ">");
            }
        };
        mail.setFrom(new InternetAddress(from, oneLine(a.senderName()), "UTF-8"));
        if (a.setting("replyTo") != null) {
            mail.setReplyTo(new InternetAddress[] {new InternetAddress(a.setting("replyTo"), true)});
        }
        mail.setRecipient(Message.RecipientType.TO, new InternetAddress(m.to(), true));
        mail.setSubject(oneLine(m.subject()), "UTF-8");
        mail.setSentDate(new Date());
        mail.setHeader("Precedence", "bulk"); // no out-of-office replies
        if (m.unsubscribeUrl() != null) {
            mail.setHeader("List-Unsubscribe", "<" + m.unsubscribeUrl() + ">");
            if (m.unsubscribeUrl().startsWith("https://")) {
                mail.setHeader("List-Unsubscribe-Post", "List-Unsubscribe=One-Click");
            }
        }
        MimeBodyPart text = new MimeBodyPart();
        text.setText(m.text(), "UTF-8");
        MimeBodyPart html = new MimeBodyPart();
        html.setContent(m.html(), "text/html; charset=UTF-8");
        mail.setContent(new MimeMultipart("alternative", text, html));
        mail.saveChanges();
        return mail;
    }

    private static String oneLine(String s) {
        return s == null ? "" : s.replaceAll("[\\r\\n]+", " ").trim();
    }
}
