package com.inventoryerp.decision.application;

import com.inventoryerp.alerts.spi.AlertItem;
import com.inventoryerp.alerts.spi.AlertScan;
import com.inventoryerp.alerts.spi.AlertSource;
import com.inventoryerp.alerts.spi.AlertTypes;
import com.inventoryerp.kernel.modules.ModuleAccess;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** DC-FC-10: a series whose actuals fell outside the forecast's 80 % range in each of the last three tracked months. */
@Component
public class DcForecastDriftAlertSource implements AlertSource {

    private final DcForecastService forecasts;
    private final ModuleAccess modules;

    DcForecastDriftAlertSource(DcForecastService forecasts, ModuleAccess modules) {
        this.forecasts = forecasts;
        this.modules = modules;
    }

    @Override
    public String alertType() {
        return AlertTypes.FORECAST_DRIFT;
    }

    @Override
    @Transactional(readOnly = true)
    public List<AlertItem> collect(AlertScan scan) {
        if (!modules.allowed("decision")) {
            return List.of();
        }
        List<AlertItem> out = new ArrayList<>();
        for (DcForecastService.Monitor m : forecasts.monitoring()) {
            if (!m.drift()) {
                continue;
            }
            String last = m.months().getLast().month();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("seriesKey", m.seriesKey());
            data.put("lastMonth", last);
            data.put("mae", m.mae());
            out.add(new AlertItem(m.seriesKey() + ":" + last, AlertItem.WARNING, "Forecast off track: " + m.label(),
                    "The actual figure was outside the forecast's 80 % range in each of the last "
                            + DcForecastService.DRIFT_MONTHS + " months. Check what changed and run the forecasts again.",
                    "/decision/forecasts", data));
        }
        return out;
    }
}
