package com.inventoryerp.kernel.security;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * ADR-S097: one-time, short-lived tickets that open a server-sent-event stream ({@link AuthenticationFilter
 * #EVENT_STREAM_PATHS}). {@code EventSource} cannot send headers, so the browser used to put its access token in the
 * stream URL; a ticket is useless after one connect or {@value #TTL_SECONDS} s. Only its SHA-256 is stored. A ticket
 * carries the identity it was issued to (the cashier when a POS token was present) and opens nothing but a stream.
 */
@Service
public class StreamTicketService {

    public static final int TTL_SECONDS = 60;
    private static final SecureRandom RANDOM = new SecureRandom();

    /** The identity a consumed ticket stands for. */
    public record Ticket(String organizationId, String userId, String email, String posUserId) {}

    private final JdbcClient jdbc;

    public StreamTicketService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Issue a ticket for {@code user} (the effective identity of the request) — {@code {ticket, expiresInSeconds}}. */
    public Map<String, Object> issue(AuthUser user, String posUserId) {
        if (user == null || user.sub() == null || user.organizationId() == null) {
            throw com.inventoryerp.shared.web.ApiException.unauthorized("Authentication required");
        }
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        jdbc.sql("DELETE FROM \"PosStreamTicket\" WHERE \"expiresAt\" < now() - interval '1 hour'").update();
        jdbc.sql("INSERT INTO \"PosStreamTicket\" (id, \"organizationId\", \"tokenHash\", \"userId\", email,"
                        + " \"posUserId\", \"expiresAt\") VALUES (?, ?, ?, ?, ?, ?, now() + make_interval(secs => ?))")
                .params(UUID.randomUUID().toString(), user.organizationId(), AuthenticationFilter.sha256Hex(token),
                        user.sub(), user.email(), posUserId, TTL_SECONDS)
                .update();
        return Map.of("ticket", token, "expiresInSeconds", TTL_SECONDS);
    }

    /** Use a ticket once: its identity, or empty when unknown, used or expired. */
    Optional<Ticket> consume(String token) {
        if (token == null || token.isBlank() || token.length() > 200) {
            return Optional.empty();
        }
        return jdbc.sql("UPDATE \"PosStreamTicket\" SET \"usedAt\" = now() WHERE \"tokenHash\" = ? AND \"usedAt\" IS NULL"
                        + " AND \"expiresAt\" > now() RETURNING \"organizationId\", \"userId\", email, \"posUserId\"")
                .param(AuthenticationFilter.sha256Hex(token))
                .query((rs, n) -> new Ticket(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)))
                .optional();
    }
}
