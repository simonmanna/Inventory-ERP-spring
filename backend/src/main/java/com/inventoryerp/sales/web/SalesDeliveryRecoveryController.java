package com.inventoryerp.sales.web;

import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.sales.application.SalesDeliveryRecoveryService;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** SF-26: send lost units again on the same order; release or scrap goods rejected at delivery. */
@RestController
@RequestMapping("/sales")
public class SalesDeliveryRecoveryController {

    private final SalesDeliveryRecoveryService svc;

    public SalesDeliveryRecoveryController(SalesDeliveryRecoveryService svc) {
        this.svc = svc;
    }

    @GetMapping("/orders/{id}/redeliverable")
    @RequirePermissions(Permissions.SALES__DELIVERY_READ)
    public List<Map<String, Object>> redeliverable(@PathVariable String id) {
        return svc.redeliverable(id);
    }

    @PostMapping("/orders/{id}/redeliver")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.SALES__DELIVERY_WRITE)
    public List<Map<String, Object>> redeliver(@PathVariable String id, @RequestBody Map<String, Object> b) {
        return svc.redeliver(id, SalesController.body(b));
    }

    @GetMapping("/quarantine")
    @RequirePermissions(Permissions.SALES__RETURN_READ)
    public List<Map<String, Object>> quarantine() {
        return svc.quarantine();
    }

    @PostMapping("/quarantine/release")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.SALES__RETURN_WRITE)
    public List<Map<String, Object>> release(@RequestBody Map<String, Object> b) {
        return svc.release(SalesController.body(b));
    }

    @PostMapping("/quarantine/scrap")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.SALES__RETURN_WRITE_OFF)
    public List<Map<String, Object>> scrap(@RequestBody Map<String, Object> b) {
        return svc.scrap(SalesController.body(b));
    }
}
