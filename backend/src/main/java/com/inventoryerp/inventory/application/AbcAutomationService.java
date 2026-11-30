package com.inventoryerp.inventory.application;

import com.inventoryerp.kernel.settings.SettingResolverService;
import com.inventoryerp.kernel.settings.SettingResolverService.SettingContext;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * IIP E8 (not in Nest): opt-in ABC automation. {@code inventory.abcAutoRefresh} recomputes, every night, the classes of
 * each location that already has them; {@code inventory.cycleCountDueAlerts} feeds the {@code cycle_count_due} alert.
 * Both settings default to off. Runs in the caller's tenant scope.
 */
@Service
public class AbcAutomationService {

    static final String REFRESH_SETTING = "inventory.abcAutoRefresh";
    static final String ALERT_SETTING = "inventory.cycleCountDueAlerts";
    private static final Logger log = LoggerFactory.getLogger(AbcAutomationService.class);

    private final JdbcClient jdbc;
    private final WarehouseAbcService abc;
    private final SettingResolverService settings;
    private final TransactionTemplate readTx;

    public AbcAutomationService(JdbcClient jdbc, WarehouseAbcService abc, SettingResolverService settings,
            PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.abc = abc;
        this.settings = settings;
        this.readTx = new TransactionTemplate(txm);
        this.readTx.setReadOnly(true);
    }

    /** Every organization (the nightly job switches into each one's tenant scope). */
    public List<String> organizations() {
        return jdbc.sql("SELECT id FROM \"Organization\" ORDER BY 1").query(String.class).list();
    }

    /** Locations of the current organization that have ABC classes (read in a tenant transaction: RLS). */
    List<String> classifiedLocations() {
        return readTx.execute(st -> jdbc.sql("SELECT DISTINCT \"locationId\" FROM \"WarehouseAbcClass\" WHERE \"organizationId\" = ?"
                + " ORDER BY 1").param(TenantContext.organizationId()).query(String.class).list());
    }

    /**
     * Reclassify every classified location of the current organization when the setting is on; returns the number of
     * locations refreshed (0 when off). One location failing (for example warehouse management switched off there)
     * does not stop the others; each runs in its own transaction.
     */
    public int refreshIfEnabled() {
        if (!settings.resolveBool(REFRESH_SETTING, SettingContext.EMPTY)) {
            return 0;
        }
        int done = 0;
        for (String loc : classifiedLocations()) {
            try {
                abc.classify(loc);
                done++;
            } catch (RuntimeException e) {
                log.info("ABC refresh skipped location {}: {}", loc, e.getMessage());
            }
        }
        return done;
    }

    /** Locations with products due and not yet scheduled, when the alert setting is on (else none). */
    public List<Map<String, Object>> dueLocations() {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!settings.resolveBool(ALERT_SETTING, SettingContext.EMPTY)) {
            return out;
        }
        for (String loc : classifiedLocations()) {
            Map<String, Object> list = abc.list(loc);
            long due = ((Number) list.get("due")).longValue();
            if (due > 0) {
                out.add(Map.of("locationId", loc, "due", due));
            }
        }
        return out;
    }
}
