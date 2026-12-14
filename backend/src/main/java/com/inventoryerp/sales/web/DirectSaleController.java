package com.inventoryerp.sales.web;

import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.sales.application.DirectSaleService;
import com.inventoryerp.sales.application.SalesOrderService;
import java.util.HashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code /sales/direct-sales} (V852, docs/spec/sales-direct.md): register a direct sale in one step, preview it, and
 * complete one that waited for approval. A direct sale is read, listed ({@code GET /sales/orders?saleType=direct}),
 * printed, returned and cancelled through the sales order routes.
 */
@RestController
@RequestMapping("/sales/direct-sales")
public class DirectSaleController {

    private final DirectSaleService svc;
    private final SalesOrderService orders;

    public DirectSaleController(DirectSaleService svc, SalesOrderService orders) {
        this.svc = svc;
        this.orders = orders;
    }

    /** Register: create, confirm, invoice + post, take the tenders, deliver; or wait for an approval. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Idempotent(required = true, keepStatus = true)
    @RequirePermissions({Permissions.SALES__ORDER_WRITE, Permissions.SALES__ORDER_CONFIRM,
            Permissions.SALES__INVOICE_CREATE})
    public Map<String, Object> register(@RequestBody Map<String, Object> b) {
        return svc.register(b == null ? new HashMap<>() : b);
    }

    /** Totals, taxes, prices, stock warnings and approval reasons of a direct sale; nothing is kept. */
    @PostMapping("/preview")
    @ResponseStatus(HttpStatus.OK)
    @RequirePermissions(Permissions.SALES__ORDER_WRITE)
    public Map<String, Object> preview(@RequestBody Map<String, Object> b) {
        Map<String, Object> in = new HashMap<>(b == null ? Map.of() : b);
        in.remove("tenders");
        in.put("saleType", SalesOrderService.DIRECT);
        return orders.preview(null, in);
    }

    /** Complete a draft (from a quotation) or approved direct sale with its payment and delivery details. */
    @PostMapping("/{id}/complete")
    @ResponseStatus(HttpStatus.OK)
    @Idempotent(required = true)
    @RequirePermissions({Permissions.SALES__ORDER_CONFIRM, Permissions.SALES__INVOICE_CREATE})
    public Map<String, Object> complete(@PathVariable String id, @RequestBody(required = false) Map<String, Object> b) {
        return svc.complete(id, b);
    }
}
