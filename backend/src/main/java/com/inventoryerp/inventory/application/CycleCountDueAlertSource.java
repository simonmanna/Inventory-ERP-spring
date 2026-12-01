package com.inventoryerp.inventory.application;

import com.inventoryerp.alerts.spi.AlertItem;
import com.inventoryerp.alerts.spi.AlertScan;
import com.inventoryerp.alerts.spi.AlertSource;
import com.inventoryerp.alerts.spi.AlertTypes;
import com.inventoryerp.kernel.common.Obj;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * IIP E8 (not in Nest): one alert per location whose ABC-classified products are due for a cycle count and not in an
 * open one. Only when the organization switched {@code inventory.cycleCountDueAlerts} on (default off). Deduped per
 * location and period by the alert engine.
 */
@Component
public class CycleCountDueAlertSource implements AlertSource {

    private static final String LINK = "/inventory/warehouse";

    private final AbcAutomationService automation;
    private final JdbcClient jdbc;

    public CycleCountDueAlertSource(AbcAutomationService automation, JdbcClient jdbc) {
        this.automation = automation;
        this.jdbc = jdbc;
    }

    @Override
    public String alertType() {
        return AlertTypes.CYCLE_COUNT_DUE;
    }

    @Override
    public List<AlertItem> collect(AlertScan scan) {
        List<AlertItem> out = new ArrayList<>();
        for (Map<String, Object> d : automation.dueLocations()) {
            String loc = (String) d.get("locationId");
            String name = jdbc.sql("SELECT name FROM \"InventoryLocation\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(loc, scan.organizationId()).query(String.class).optional().orElse(loc);
            long due = (Long) d.get("due");
            out.add(new AlertItem("location:" + loc, AlertItem.WARNING,
                    name + ": " + due + " product(s) due for a cycle count",
                    "Generate a cycle count from the ABC screen of the warehouse.", LINK,
                    Obj.of("locationId", loc, "due", due)));
        }
        return out;
    }
}
