package com.inventoryerp.kernel.auth;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.shared.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Sign-in of field operators' phones (ADR-S111). A phone makes its own id and secret and shows both when a person signs
 * in; from then on every session of that sign-in belongs to the phone and ends with it. The secret also lets a phone
 * whose session is gone ask what became of it.
 */
@Component
public class FieldDevices {

    public static final String ID_HEADER = "X-Field-Device";
    public static final String SECRET_HEADER = "X-Field-Device-Secret";

    /** What a phone says about itself when a person signs in on it. */
    public record Phone(String id, String secret, String label, String appVersion) {}

    /** A phone that showed the right secret. */
    public record Known(String id, String organizationId, String userId, boolean revoked) {}

    private final JdbcClient jdbc;
    private final AuditService audit;

    public FieldDevices(JdbcClient jdbc, AuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    /** Registers the phone at its first sign-in, or checks that it is the same phone and person. Returns its id. */
    String signIn(Phone p, String organizationId, String userId, List<String> permissions) {
        if (!permissions.contains(Permissions.SALES__MEASUREMENT_WRITE)) {
            throw ApiException.forbidden("This account cannot record site measurements. Ask the office for the right");
        }
        String id;
        try {
            id = UUID.fromString(p.id()).toString();
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("The phone's id must be a UUID");
        }
        if (p.secret() == null || p.secret().length() < 32 || p.secret().length() > 200) {
            throw ApiException.badRequest("The phone did not send its secret");
        }
        String label = cut(p.label() == null || p.label().isBlank() ? "Phone" : p.label().trim(), 80);
        int made = jdbc.sql("""
                        INSERT INTO "FieldDevice" (id, "organizationId", "userId", label, "appVersion", "secretHash")
                        VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING""")
                .params(id, organizationId, userId, label, cut(p.appVersion(), 40), AuthenticationHashes.sha256(p.secret()))
                .update();
        if (made == 1) {
            audit.record(AuditInput.of("FieldDevice", id, "create", null, Map.of("label", label, "userId", userId)));
            return id;
        }
        Known known = known(id, p.secret());
        if (known == null || !organizationId.equals(known.organizationId())) {
            throw ApiException.conflict("This phone is already registered elsewhere");
        }
        if (known.revoked()) {
            throw blocked();
        }
        if (!userId.equals(known.userId())) {
            throw ApiException.conflict("This phone belongs to another person. They must sign out on it first");
        }
        jdbc.sql("""
                        UPDATE "FieldDevice" SET label = ?, "appVersion" = ?, "lastSeenAt" = now()
                        WHERE id = ? AND "organizationId" = ?""")
                .params(label, cut(p.appVersion(), 40), id, organizationId).update();
        return id;
    }

    /** The phone with this id and secret, or null. Same answer for an unknown id and a wrong secret. */
    public Known known(String id, String secret) {
        if (id == null || secret == null) {
            return null;
        }
        record Row(String hash, Known known) {}
        Row r = jdbc.sql("""
                        SELECT "secretHash", "organizationId", "userId", "revokedAt" IS NOT NULL AS revoked FROM "FieldDevice"
                        WHERE id = ?""")
                .param(id)
                .query((rs, n) -> new Row(rs.getString(1), new Known(id, rs.getString(2), rs.getString(3), rs.getBoolean(4))))
                .optional().orElse(null);
        String hash = AuthenticationHashes.sha256(secret);
        return r != null && MessageDigest.isEqual(r.hash().getBytes(StandardCharsets.US_ASCII),
                hash.getBytes(StandardCharsets.US_ASCII)) ? r.known() : null;
    }

    /** Refuses a session of a blocked phone. */
    void requireActive(String id, String organizationId) {
        if (jdbc.sql("SELECT count(*) FROM \"FieldDevice\" WHERE id = ? AND \"organizationId\" = ? AND \"revokedAt\" IS NULL")
                .params(id, organizationId).query(Long.class).single() == 0) {
            throw blocked();
        }
    }

    /** Ends every session of the phone, inside the caller's transaction. */
    public void endSessions(String id, String organizationId) {
        jdbc.sql("""
                        UPDATE "RefreshToken" SET "revokedAt" = now()
                        WHERE "fieldDeviceId" = ? AND "organizationId" = ? AND "revokedAt" IS NULL""")
                .params(id, organizationId).update();
    }

    static ApiException blocked() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("statusCode", 401);
        body.put("message", "This phone was blocked by the office");
        body.put("error", "Unauthorized");
        body.put("code", "FIELD_DEVICE_BLOCKED");
        return ApiException.withBody(HttpStatus.UNAUTHORIZED, body);
    }

    private static String cut(String v, int max) {
        return v == null || v.length() <= max ? v : v.substring(0, max);
    }
}
