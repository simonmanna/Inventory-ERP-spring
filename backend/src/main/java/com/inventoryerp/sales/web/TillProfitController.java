package com.inventoryerp.sales.web;

import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.sales.application.TillProfitReport;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Profit and loss of the tills (Spring only). It sits beside the other POS reports, and is served from here because the
 * cost rule belongs to the sales reports, which POS may not depend on. It shows what goods cost, so besides
 * {@code pos:reports} it needs {@code sales:cost:read}; expenses need {@code report:accounting} as well.
 */
@RestController
@RequestMapping("/pos/reports")
public class TillProfitController {

    private final TillProfitReport report;

    public TillProfitController(TillProfitReport report) {
        this.report = report;
    }

    @GetMapping("/profit-loss")
    @RequirePermissions({Permissions.POS__REPORTS, Permissions.SALES__COST_READ})
    public Map<String, Object> profitAndLoss(@RequestParam(required = false) String fromDate,
            @RequestParam(required = false) String toDate, @RequestParam(required = false) String groupBy) {
        return report.run(fromDate, toDate, groupBy == null || groupBy.isBlank() ? null : groupBy);
    }
}
