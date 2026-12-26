package com.inventoryerp.kernel.auth;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Loads users with their roles the way the Nest auth code does ({@code user.findFirst({ include:
 * { roles: true } })} through the tenancy extension: organization-scoped, soft-deleted rows excluded).
 */
@Component
public class UserAccounts {

    /** A role as included on a user. */
    public record RoleRef(String id, String name, List<String> permissions) {}

    /** The user columns the auth flows need, plus roles. */
    public record UserWithRoles(String id, String organizationId, String email, String firstName, String lastName,
            String passwordHash, boolean isActive, String mfaSecret, String mfaSecretIv, String mfaSecretTag,
            int failedLoginCount, Instant lockedUntil, List<RoleRef> roles) {

        public List<String> permissions() {
            LinkedHashSet<String> all = new LinkedHashSet<>();
            for (RoleRef r : roles) {
                all.addAll(r.permissions());
            }
            return List.copyOf(all);
        }

        /** {@code sanitize(user)}: the public login/refresh user shape. */
        public Map<String, Object> sanitize() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", id);
            out.put("email", email);
            out.put("firstName", firstName);
            out.put("lastName", lastName);
            out.put("roles", roles.stream().map(RoleRef::name).toList());
            out.put("mfaEnrolled", mfaSecret != null && !mfaSecret.isEmpty());
            return out;
        }
    }

    private static final String COLUMNS = """
            u.id, u."organizationId", u.email, u."firstName", u."lastName", u."passwordHash", u."isActive",
            u."mfaSecret", u."mfaSecretIv", u."mfaSecretTag", u."failedLoginCount", u."lockedUntil" """;

    private final JdbcClient jdbc;
    private final AuditService audit;

    public UserAccounts(JdbcClient jdbc, AuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    /**
     * By email within an organization (active only when {@code activeOnly}), whatever its capitals: a phone starts a
     * line with one, and the right password was refused. The exact spelling goes first, for two accounts made before
     * {@link #emailTaken} refused an email that differs in capitals only.
     */
    public Optional<UserWithRoles> byEmail(String organizationId, String email, boolean activeOnly) {
        String active = activeOnly ? " AND u.\"isActive\" = true" : "";
        Optional<UserWithRoles> exact = one("u.\"organizationId\" = ? AND u.email = ?" + active, organizationId, email);
        return exact.isPresent() ? exact : one("u.\"organizationId\" = ? AND lower(u.email) = lower(?)" + active,
                organizationId, email);
    }

    /** Whether another user of the organization has the email, whatever its capitals: one address is one person. */
    public boolean emailTaken(String organizationId, String email, String exceptUserId) {
        return jdbc.sql("""
                        SELECT count(*) FROM "User" WHERE "organizationId" = ? AND lower(email) = lower(?)
                          AND id <> COALESCE(?::text, '') AND "deletedAt" IS NULL""")
                .params(organizationId, email, exceptUserId).query(Long.class).single() > 0;
    }

    /**
     * A removed user keeps the row for the history, and with it the email, which is unique in the organization: someone
     * who came back, or was removed by mistake, could not be entered again and the answer named no reason. The old row
     * gives the address up; its audit trail says which it was. In the transaction that gives the email to someone.
     */
    public void releaseEmailOfRemovedUser(String organizationId, String email) {
        record Removed(String id, String email) {}
        for (Removed old : jdbc.sql("""
                        SELECT id, email FROM "User" WHERE "organizationId" = ? AND lower(email) = lower(?)
                          AND "deletedAt" IS NOT NULL FOR UPDATE""")
                .params(organizationId, email)
                .query((rs, n) -> new Removed(rs.getString("id"), rs.getString("email"))).list()) {
            String released = "removed-" + old.id().substring(0, Math.min(8, old.id().length())) + "-" + old.email();
            jdbc.sql("UPDATE \"User\" SET email = ?, \"updatedAt\" = now() WHERE id = ? AND \"organizationId\" = ?")
                    .params(released, old.id(), organizationId).update();
            audit.recordInTx(AuditInput.of("User", old.id(), "update", Map.of("email", old.email()),
                    Map.of("email", released)));
        }
    }

    /** By id within an organization (active only when {@code activeOnly}). */
    public Optional<UserWithRoles> byId(String organizationId, String id, boolean activeOnly) {
        return one("u.\"organizationId\" = ? AND u.id = ?" + (activeOnly ? " AND u.\"isActive\" = true" : ""),
                organizationId, id);
    }

    /** Roles of a user (Prisma include, no soft-delete filter on the relation). */
    public List<RoleRef> roles(String userId) {
        return jdbc.sql("""
                        SELECT r.id, r.name, r.permissions FROM "Role" r JOIN "_UserRoles" ur ON ur."A" = r.id
                        WHERE ur."B" = ? ORDER BY r."createdAt", r.id""")
                .param(userId)
                .query((rs, n) -> new RoleRef(rs.getString("id"), rs.getString("name"), array(rs, "permissions")))
                .list();
    }

    private Optional<UserWithRoles> one(String where, Object... params) {
        Optional<UserWithRoles> base = jdbc.sql("SELECT " + COLUMNS + " FROM \"User\" u WHERE " + where
                        + " AND u.\"deletedAt\" IS NULL LIMIT 1")
                .params(params)
                .query((rs, n) -> map(rs, List.of()))
                .optional();
        return base.map(u -> new UserWithRoles(u.id(), u.organizationId(), u.email(), u.firstName(), u.lastName(),
                u.passwordHash(), u.isActive(), u.mfaSecret(), u.mfaSecretIv(), u.mfaSecretTag(), u.failedLoginCount(),
                u.lockedUntil(), roles(u.id())));
    }

    private static UserWithRoles map(ResultSet rs, List<RoleRef> roles) throws SQLException {
        Timestamp locked = rs.getTimestamp("lockedUntil");
        return new UserWithRoles(rs.getString("id"), rs.getString("organizationId"), rs.getString("email"),
                rs.getString("firstName"), rs.getString("lastName"), rs.getString("passwordHash"),
                rs.getBoolean("isActive"), rs.getString("mfaSecret"), rs.getString("mfaSecretIv"),
                rs.getString("mfaSecretTag"), rs.getInt("failedLoginCount"), locked == null ? null : locked.toInstant(),
                roles);
    }

    public static List<String> array(ResultSet rs, String column) throws SQLException {
        Array a = rs.getArray(column);
        if (a == null) {
            return List.of();
        }
        return new ArrayList<>(List.of((String[]) a.getArray()));
    }
}
