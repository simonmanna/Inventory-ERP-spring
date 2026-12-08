package com.inventoryerp.sales.application;

import com.inventoryerp.kernel.seed.SeedContributor;
import java.math.BigDecimal;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Sales part of the demo seed: the discount limits by role (V833, owner request 2026-12-08). On DEMO, Administrator
 * needs approval above 5 % and Manager above 25 %; every other role keeps the company-wide limit. On by default; set
 * {@code SEED_SALES_DISCOUNT_LIMITS=false} to leave them out (the integration suite does, see
 * {@code src/test/resources/config/application.properties}). A role that does not exist is skipped, and an existing
 * limit is kept.
 */
@Component
public class SalesDemoSeedContributor implements SeedContributor {

    /** Role name to the discount above which that role's orders need approval. */
    static final Map<String, BigDecimal> ROLE_DISCOUNT_LIMITS =
            Map.of("Administrator", new BigDecimal("5"), "Manager", new BigDecimal("25"));

    private final JdbcClient jdbc;
    private final boolean enabled;

    public SalesDemoSeedContributor(JdbcClient jdbc,
            @Value("${SEED_SALES_DISCOUNT_LIMITS:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.enabled = enabled;
    }

    @Override
    public int order() {
        return 500;
    }

    @Override
    public void seed(String organizationId) {
        if (!enabled) {
            return;
        }
        ROLE_DISCOUNT_LIMITS.forEach((role, limit) -> jdbc.sql("""
                        INSERT INTO "SalesRoleDiscountLimit" ("organizationId", "roleId", "maxDiscountPercent")
                        SELECT r."organizationId", r.id, ? FROM "Role" r
                         WHERE r."organizationId" = ? AND r.name = ? AND r."deletedAt" IS NULL
                        ON CONFLICT ("organizationId", "roleId") DO NOTHING""")
                .params(limit, organizationId, role)
                .update());
    }
}
