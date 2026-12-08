package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.sales.application.SalesDemoSeedContributor;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** The DEMO seed's discount limits by role: Administrator 5 %, Manager 25 % (owner request 2026-12-08). */
class SalesDemoSeedIT extends ApiTestSupport {

    @Autowired
    SalesDemoSeedContributor suiteContributor;

    private String orgWithRoles(String... roles) {
        String org = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Organization\" (id, code, name, \"updatedAt\") VALUES (?, ?, 'Seed Org', now())")
                .params(org, "SEED-" + org.substring(0, 8)).update();
        for (String role : roles) {
            jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                            + " VALUES (?, ?, ?, true, '{}', now())")
                    .params(UUID.randomUUID().toString(), org, role).update();
        }
        return org;
    }

    private List<String> limits(String org) {
        return jdbc.sql("""
                        SELECT r.name || '=' || l."maxDiscountPercent"::int FROM "SalesRoleDiscountLimit" l
                          JOIN "Role" r ON r.id = l."roleId" WHERE l."organizationId" = ? ORDER BY r.name""")
                .param(org).query(String.class).list();
    }

    @Test
    @DisplayName("seeds Administrator 5 % and Manager 25 %, leaves other roles on the company limit, runs twice safely")
    void seedsRoleLimits() {
        String org = orgWithRoles("Administrator", "Manager", "Cashier");
        SalesDemoSeedContributor seed = new SalesDemoSeedContributor(jdbc, true);
        seed.seed(org);
        assertThat(limits(org)).containsExactly("Administrator=5", "Manager=25");

        // an existing limit is kept, and a second run adds nothing
        jdbc.sql("UPDATE \"SalesRoleDiscountLimit\" SET \"maxDiscountPercent\" = 12 WHERE \"organizationId\" = ?"
                        + " AND \"roleId\" = (SELECT id FROM \"Role\" WHERE \"organizationId\" = ? AND name = 'Manager')")
                .params(org, org).update();
        seed.seed(org);
        assertThat(limits(org)).containsExactly("Administrator=5", "Manager=12");

        // a missing role is skipped
        String onlyAdmin = orgWithRoles("Administrator");
        seed.seed(onlyAdmin);
        assertThat(limits(onlyAdmin)).containsExactly("Administrator=5");
    }

    @Test
    @DisplayName("SEED_SALES_DISCOUNT_LIMITS=false (the integration suite) seeds nothing")
    void switchedOff() {
        String org = orgWithRoles("Administrator", "Manager");
        new SalesDemoSeedContributor(jdbc, false).seed(org);
        suiteContributor.seed(org);
        assertThat(limits(org)).isEmpty();
    }
}
