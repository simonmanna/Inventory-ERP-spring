package com.inventoryerp.crm.application;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Hands marketing messages to one kind of provider (ADR-S109). A sender never throws: it says what is known about each
 * message, because what happens next depends on it. Only {@link Outcome#RETRY} and {@link Outcome#OFFLINE} are ever sent
 * again; when it is not known whether a message left, the answer is {@link Outcome#UNKNOWN} and nobody gets it twice.
 */
interface MarketingSender {

    enum Outcome {
        /** Accepted by the provider. */
        SENT,
        /** This person cannot get it (wrong number, no such mailbox); the others can. */
        REFUSED,
        /** The provider knows that this person does not want messages. */
        OPTED_OUT,
        /** It certainly did not leave and may work later. */
        RETRY,
        /** The provider cannot be reached or takes nothing right now: everything waits, no attempt is used up. */
        OFFLINE,
        /** It may have left. */
        UNKNOWN,
        /** Nobody would get it (wrong password, no credit, template not approved): stop and tell the sender. */
        BLOCKED
    }

    /** The company's account with a provider; {@code senderName} is what customers know the company by. */
    record Account(String channel, String provider, Map<String, Object> settings, Map<String, String> secrets,
            String senderName) {

        String setting(String key) {
            Object v = settings.get(key);
            return v == null || v.toString().isBlank() ? null : v.toString().trim();
        }

        String secret(String key) {
            String v = secrets.get(key);
            return v == null || v.isBlank() ? null : v;
        }
    }

    /**
     * One message, ready to go.
     *
     * @param id our own id of it, unique
     * @param to e-mail address, or number as {@code +256...}
     * @param unsubscribeUrl address a mail program posts to when the reader taps "unsubscribe"; e-mail only
     * @param template WhatsApp template; {@code text} is not sent then
     */
    record Outgoing(String id, String to, String subject, String text, String html, String unsubscribeUrl,
            Template template) {}

    /** An approved WhatsApp template with the values of its variables; {@code names} is empty for {{1}}, {{2}}, .... */
    record Template(String name, String language, List<String> names, List<String> values) {}

    /**
     * @param providerId the provider's id of the message, by which it reports back
     * @param reason what went wrong, in words for the person who sends
     */
    record Result(Outcome outcome, String providerId, String reason, Long retryAfterSeconds, BigDecimal cost,
            String costCurrency) {

        static Result sent(String providerId) {
            return new Result(Outcome.SENT, providerId, null, null, null, null);
        }

        static Result of(Outcome outcome, String reason) {
            return new Result(outcome, null, shorten(reason), null, null, null);
        }

        static Result offline(String reason, Long afterSeconds) {
            return new Result(Outcome.OFFLINE, null, shorten(reason), afterSeconds, null, null);
        }

        private static String shorten(String s) {
            String t = s == null ? "" : s.replaceAll("\\s+", " ").trim();
            return t.length() > 400 ? t.substring(0, 400) : t;
        }
    }

    /** Whether the account works, and a word about it: the balance, the name behind the number, or what is wrong. */
    record Check(boolean ok, String text) {}

    /** An open line to the provider for several messages. */
    interface Line extends AutoCloseable {
        Result send(Outgoing message);

        @Override
        default void close() {}
    }

    Set<String> providers();

    /** Tries the account without sending anything to anybody. */
    Check check(Account account);

    Line open(Account account);
}
