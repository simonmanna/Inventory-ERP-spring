package com.inventoryerp.pos.application;

import com.inventoryerp.kernel.common.OfflineReplay;
import com.inventoryerp.shared.web.ApiException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Retail setting {@code registeredTillsOnly}: a payment is taken only on a device registered under Point of Sale &gt;
 * Devices. The till shows its device token next to the cashier's sign-in; a sale that arrives through the device sync was
 * identified there already.
 */
@Component
public class RegisteredTills {

    static final String HEADER = "X-Device-Token";

    private static final String LIVE = " FROM \"PosDevice\" WHERE \"organizationId\" = ? AND \"revokedAt\" IS NULL"
            + " AND (\"tokenExpiresAt\" IS NULL OR \"tokenExpiresAt\" > " + PosSql.NOW + ")";

    private final JdbcClient jdbc;

    public RegisteredTills(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The switch cannot shut every till out: one must be registered before it is turned on. */
    void assertOneRegistered() {
        if (jdbc.sql("SELECT count(*)" + LIVE).param(PosSql.org()).query(Long.class).single() == 0) {
            throw ApiException.badRequest("Register at least one till first, under Point of Sale > Devices");
        }
    }

    /** Refuse a payment from a device that is not registered. */
    void assertThisOne() {
        if (OfflineReplay.active()) {
            return;
        }
        String token = RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a
                ? a.getRequest().getHeader(HEADER) : null;
        if (token == null || token.isBlank() || !known(PosOverridesService.sha256(token))) {
            throw ApiException.forbidden("This device is not a registered till, so it cannot take payments."
                    + " Ask a manager to register it under Point of Sale > Devices.");
        }
    }

    private boolean known(String hash) {
        return jdbc.sql("SELECT count(*)" + LIVE + " AND (\"tokenHash\" = ? OR (\"previousTokenHash\" = ?"
                + " AND \"previousTokenValidUntil\" > " + PosSql.NOW + "))").params(PosSql.org(), hash, hash)
                .query(Long.class).single() > 0;
    }
}
