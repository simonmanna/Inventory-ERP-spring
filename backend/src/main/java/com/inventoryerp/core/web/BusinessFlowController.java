package com.inventoryerp.core.web;

import com.inventoryerp.core.application.BusinessFlowService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /reports/flow-summary}: open records per step of the business flow page. */
@RestController
@RequestMapping("/reports")
public class BusinessFlowController {

    private final BusinessFlowService flow;

    public BusinessFlowController(BusinessFlowService flow) {
        this.flow = flow;
    }

    /** Open to anyone who can open one of the counted lists; each count still needs its own list permission. */
    @GetMapping("/flow-summary")
    @RequirePermissions(value = {Permissions.PROCUREMENT__PURCHASE_ORDER__READ, Permissions.PROCUREMENT__GOODS_RECEIPT__READ,
        Permissions.EXPENSE__READ, Permissions.PAYMENT__READ, Permissions.SALES__QUOTATION_READ,
        Permissions.SALES__ORDER_READ, Permissions.SALES__DELIVERY_READ, Permissions.INVOICE__READ,
        Permissions.SALES__RETURN_READ, Permissions.HR__TIMESHEET, Permissions.HR__PAYROLL, Permissions.HR__PAYSLIP,
        Permissions.INVENTORY_COUNT__READ, Permissions.BANK_ACCOUNT__READ}, anyOf = true)
    public Map<String, Object> summary() {
        return flow.summary();
    }
}
