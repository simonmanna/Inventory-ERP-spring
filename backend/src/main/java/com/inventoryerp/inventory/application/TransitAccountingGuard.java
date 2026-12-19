package com.inventoryerp.inventory.application;

import com.inventoryerp.kernel.settings.SettingChangeGuard;
import com.inventoryerp.kernel.settings.SettingResolverService;
import com.inventoryerp.kernel.settings.SettingResolverService.SettingContext;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Goods in transit are valued in the account {@code inventory.transitGlSeparation} chose when they were dispatched
 * (IPR S13). Switching it while stock is in transit would leave that value in one account and book the arrival out of
 * the other, so the change is refused until every transit location is empty.
 */
@Component
public class TransitAccountingGuard implements SettingChangeGuard {

    static final String KEY = "inventory.transitGlSeparation";

    private final JdbcClient jdbc;
    private final SettingResolverService settings;

    public TransitAccountingGuard(JdbcClient jdbc, SettingResolverService settings) {
        this.jdbc = jdbc;
        this.settings = settings;
    }

    @Override
    public void beforeChange(String key, Object value) {
        if (!KEY.equals(key) || Boolean.TRUE.equals(value) == settings.resolveBool(KEY, SettingContext.EMPTY)) {
            return;
        }
        long open = jdbc.sql("SELECT count(*) FROM \"StockItem\" s JOIN \"InventoryLocation\" l ON l.id = s.\"locationId\""
                + " WHERE s.\"organizationId\" = ? AND l.type::text = 'transit' AND s.quantity <> 0")
                .param(TenantContext.organizationId()).query(Long.class).single();
        if (open > 0) {
            throw ApiException.badRequest("Stock is in transit. Receive or recall the open transfers before changing how"
                    + " goods in transit are kept in the accounts");
        }
    }
}
