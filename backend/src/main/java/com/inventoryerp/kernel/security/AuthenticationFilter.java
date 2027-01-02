package com.inventoryerp.kernel.security;

import com.inventoryerp.kernel.tenancy.CompanyMoved;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.kernel.web.GlobalExceptionHandler;
import com.inventoryerp.kernel.web.JsonResponses;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

/**
 * Resolves the request identity and tenant (port of the tenant middleware in Nest {@code main.ts}).
 * Invalid or absent tokens fall through unauthenticated; the access guard enforces.
 *
 * <ul>
 *   <li>{@code Authorization: Bearer} access token; on the SSE paths only, a one-time {@code ?ticket=} from
 *       {@code POST /pos/stream-ticket} (ADR-S097), or {@code ?access_token=} on the pre-ticket streams (legacy clients).
 *   <li>{@code X-Pos-User} (or {@code ?pos_token=} on SSE paths): a valid POS token of the same
 *       organization makes the cashier the acting user. A revoked cashier gets 401 with
 *       {@code X-Pos-Session: revoked}, except on the PIN screens.
 *   <li>{@code X-Device-Token} (when no valid bearer): an enrolled offline device establishes the
 *       organization only (identity travels per sync op).
 * </ul>
 */
public class AuthenticationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AuthenticationFilter.class);

    /** Routes allowed to authenticate from a query-string token (EventSource cannot send headers). */
    public static final List<String> EVENT_STREAM_PATHS =
            List.of("/pos/tables/stream", "/pos/kds/stream", "/communication/stream", "/pos/events/stream",
                    "/loss-prevention/stream");

    /** ADR-S097 §4: the legacy {@code ?access_token=} stays on the pre-ticket streams only; new streams take tickets. */
    static final List<String> LEGACY_TOKEN_STREAM_PATHS =
            List.of("/pos/tables/stream", "/pos/kds/stream", "/communication/stream");

    /** Request attribute holding the enrolled device {@code {id, organizationId, branchId}}. */
    public static final String DEVICE_ATTRIBUTE = "erp.posDevice";

    private static final Pattern PIN_SCREEN = Pattern.compile("/pos/auth/(pin-login|staff)$");

    private final JwtTokenService jwt;
    private final PosSessionCheck posSessionCheck;
    private final JdbcClient jdbc;
    private final JsonMapper mapper;
    private final StreamTicketService tickets;

    public AuthenticationFilter(JwtTokenService jwt, PosSessionCheck posSessionCheck, JdbcClient jdbc,
            JsonMapper mapper) {
        this.jwt = jwt;
        this.posSessionCheck = posSessionCheck;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.tickets = new StreamTicketService(jdbc);
    }

    static boolean isEventStreamPath(String path) {
        return EVENT_STREAM_PATHS.stream().anyMatch(path::endsWith);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            if (resolve(request, response)) {
                chain.doFilter(request, response);
            }
        } catch (RuntimeException | ServletException e) {
            // Work outside the controllers (filters, the guard's own lookups) does not reach the exception handler.
            if (!CompanyMoved.is(e) || response.isCommitted()) {
                throw e;
            }
            JsonResponses.write(mapper, response, 403,
                    GlobalExceptionHandler.nestBody(HttpStatus.FORBIDDEN, CompanyMoved.MESSAGE));
        } finally {
            TenantContext.clear();
            MDC.remove("organizationId");
            MDC.remove("userId");
        }
    }

    /** Returns false when the response was already written (revoked POS session). */
    private boolean resolve(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String path = request.getRequestURI();
        boolean eventStream = isEventStreamPath(path);
        String token = null;
        String header = request.getHeader("Authorization");
        if (eventStream && header == null && request.getParameter("ticket") != null) {
            return resolveTicket(request, response);
        }
        if (header != null && header.startsWith("Bearer ")) {
            token = header.substring("Bearer ".length());
        } else if (eventStream && LEGACY_TOKEN_STREAM_PATHS.stream().anyMatch(path::endsWith)
                && request.getParameter("access_token") != null) {
            token = request.getParameter("access_token");
        }
        if (token != null) {
            JwtTokenService.TokenClaims payload = null;
            try {
                payload = jwt.verifyAccess(token);
            } catch (RuntimeException invalid) {
                // invalid token: continue unauthenticated, guards will reject if needed
            }
            if (payload == null) {
                try {
                    proceedClient(request, jwt.verifyClient(token));
                    return true;
                } catch (RuntimeException notClient) {
                    // not a client token either
                }
            }
            if (payload != null) {
                if (payload.fieldDevice() != null && !fieldDeviceAllowed(payload, path, response)) {
                    return false;
                }
                AuthUser bearer = new AuthUser(payload.sub(), payload.organizationId(), payload.email());
                AuthUser effective = bearer;
                String posUserId = null;
                String posHeader = request.getHeader("X-Pos-User");
                if (posHeader == null && eventStream) {
                    posHeader = request.getParameter("pos_token");
                }
                if (posHeader != null) {
                    try {
                        JwtTokenService.TokenClaims pos = jwt.verifyPos(posHeader);
                        if (payload.organizationId() != null && payload.organizationId().equals(pos.organizationId())) {
                            effective = new AuthUser(pos.sub(), payload.organizationId(), pos.email());
                            posUserId = pos.sub();
                        }
                    } catch (RuntimeException ignored) {
                        // invalid/expired POS token: handled below
                    }
                    // Post-parity hardening (owner-approved 2026-11-10): Nest fell back to the bearer identity when the
                    // cashier's POS token was invalid or expired (JWT_POS_TTL), so a till kept selling as the
                    // back-office user who opened the terminal — often a manager — with that user's rights and
                    // attribution. A POS token that does not verify now sends the till back to the PIN screen.
                    if (posUserId == null && !PIN_SCREEN.matcher(path).find()) {
                        response.setHeader(PosSessionCheck.POS_SESSION_HEADER, "revoked");
                        Map<String, Object> body = new LinkedHashMap<>();
                        body.put("statusCode", 401);
                        body.put("message", "Your POS sign-in has expired. Sign in again with your PIN.");
                        JsonResponses.write(mapper, response, 401, body);
                        return false;
                    }
                }
                if (posUserId == null) {
                    proceed(request, effective, null);
                    return true;
                }
                boolean allowed;
                try {
                    allowed = posSessionCheck.posUserStillAllowed(payload.organizationId(), posUserId);
                } catch (RuntimeException e) {
                    // Never let the check itself lock the tills: a failed lookup trusts the signed token.
                    log.warn("POS session check failed: {}", e.toString());
                    allowed = true;
                }
                if (allowed) {
                    proceed(request, effective, posUserId);
                    return true;
                }
                if (PIN_SCREEN.matcher(path).find()) {
                    proceed(request, bearer, null);
                    return true;
                }
                response.setHeader(PosSessionCheck.POS_SESSION_HEADER, "revoked");
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("statusCode", 401);
                body.put("message", "This cashier can no longer use the POS. Sign in with another PIN.");
                JsonResponses.write(mapper, response, 401, body);
                return false;
            }
        }
        String deviceToken = request.getHeader("X-Device-Token");
        if (deviceToken != null) {
            try {
                String hash = sha256Hex(deviceToken);
                // ADR-S083 S2/C4: revoked and expired devices are still identified (flagged "lapsed") so /sync/push
                // can accept the ops they recorded before the cut-off; every other device route refuses them. The
                // previous token stays valid for a short grace after a rotation (a pull whose response was lost).
                var device = jdbc.sql("""
                                SELECT id, "organizationId", "branchId", "revokedAt", "tokenExpiresAt",
                                       ("tokenHash" = ?) AS "currentToken"
                                FROM "PosDevice"
                                WHERE "tokenHash" = ?
                                   OR ("previousTokenHash" = ? AND "previousTokenValidUntil" > now())
                                ORDER BY ("tokenHash" = ?) DESC LIMIT 1""")
                        .params(hash, hash, hash, hash)
                        .query((rs, n) -> {
                            Map<String, Object> d = new LinkedHashMap<>();
                            d.put("id", rs.getString("id"));
                            d.put("organizationId", rs.getString("organizationId"));
                            d.put("branchId", rs.getString("branchId"));
                            java.sql.Timestamp revoked = rs.getTimestamp("revokedAt");
                            java.sql.Timestamp expires = rs.getTimestamp("tokenExpiresAt");
                            d.put("revokedAt", revoked == null ? null
                                    : revoked.toLocalDateTime().toInstant(java.time.ZoneOffset.UTC));
                            d.put("tokenExpiresAt", expires == null ? null
                                    : expires.toLocalDateTime().toInstant(java.time.ZoneOffset.UTC));
                            d.put("currentToken", rs.getBoolean("currentToken"));
                            return d;
                        })
                        .optional();
                if (device.isPresent()) {
                    Map<String, Object> d = device.get();
                    request.setAttribute(DEVICE_ATTRIBUTE, d);
                    TenantContext.set(new TenantStore((String) d.get("organizationId"), null, null, null,
                            (String) d.get("id"), (String) d.get("branchId")));
                }
            } catch (RuntimeException e) {
                log.warn("Device token lookup failed: {}", e.toString());
            }
        }
        return true;
    }

    /** All a field operator's phone may call: site measurements and its own account. Nothing with a dot or an escape. */
    private static final Pattern FIELD_PATH = Pattern.compile("(/api/v1)?/(sales/measurements(/[A-Za-z0-9_-]+)*|auth/me)/?");

    /**
     * ADR-S111: a token of a field operator's phone. A blocked phone is refused on its next call, whatever its token
     * still says, and no token of a phone opens the rest of the ERP.
     */
    private boolean fieldDeviceAllowed(JwtTokenService.TokenClaims token, String path, HttpServletResponse response)
            throws IOException {
        boolean active = jdbc.sql("""
                        SELECT count(*) FROM "FieldDevice" WHERE id = ? AND "organizationId" = ? AND "userId" = ?
                          AND "revokedAt" IS NULL""")
                .params(token.fieldDevice(), token.organizationId(), token.sub())
                .query(Long.class).single() > 0;
        if (active && FIELD_PATH.matcher(path).matches()) {
            return true;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("statusCode", active ? 403 : 401);
        body.put("message", active ? "The field app can only use site measurements" : "This phone was blocked by the office");
        if (!active) {
            body.put("code", "FIELD_DEVICE_BLOCKED");
        }
        JsonResponses.write(mapper, response, active ? 403 : 401, body);
        return false;
    }

    /**
     * ADR-S097: a one-time stream ticket stands for the identity it was issued to. An unknown, used or expired ticket
     * leaves the request unauthenticated (the guard answers 401); a cashier revoked since then is refused like a header.
     */
    private boolean resolveTicket(HttpServletRequest request, HttpServletResponse response) throws IOException {
        var ticket = tickets.consume(request.getParameter("ticket"));
        if (ticket.isEmpty()) {
            return true;
        }
        StreamTicketService.Ticket t = ticket.get();
        if (t.posUserId() != null) {
            boolean allowed;
            try {
                allowed = posSessionCheck.posUserStillAllowed(t.organizationId(), t.posUserId());
            } catch (RuntimeException e) {
                log.warn("POS session check failed: {}", e.toString());
                allowed = true;
            }
            if (!allowed) {
                response.setHeader(PosSessionCheck.POS_SESSION_HEADER, "revoked");
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("statusCode", 401);
                body.put("message", "This cashier can no longer use the POS. Sign in with another PIN.");
                JsonResponses.write(mapper, response, 401, body);
                return false;
            }
        }
        proceed(request, new AuthUser(t.userId(), t.organizationId(), t.email()), t.posUserId());
        return true;
    }

    /** Request attribute holding the scopes granted to an API client token. */
    public static final String CLIENT_SCOPES_ATTRIBUTE = "erp.clientScopes";

    /** OAuth client token (ADR-S029 §5): no user; the guard grants the token's scopes still held by the client. */
    private static void proceedClient(HttpServletRequest request, JwtTokenService.ClientClaims client) {
        request.setAttribute(AuthUser.ATTRIBUTE, new AuthUser(null, client.organizationId(), null,
                client.clientRowId()));
        request.setAttribute(CLIENT_SCOPES_ATTRIBUTE, client.scopes());
        TenantContext.set(new TenantStore(client.organizationId(), null, null, null, null, null));
        MDC.put("organizationId", String.valueOf(client.organizationId()));
        MDC.put("userId", "client:" + client.clientRowId());
    }

    private static void proceed(HttpServletRequest request, AuthUser identity, String posUserId) {
        request.setAttribute(AuthUser.ATTRIBUTE, identity);
        TenantContext.set(new TenantStore(identity.organizationId(), identity.sub(), identity.email(), posUserId,
                null, null));
        MDC.put("organizationId", String.valueOf(identity.organizationId()));
        MDC.put("userId", String.valueOf(identity.sub()));
    }

    static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
