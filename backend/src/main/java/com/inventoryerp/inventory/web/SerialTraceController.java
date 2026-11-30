package com.inventoryerp.inventory.web;

import com.inventoryerp.inventory.application.SerialTraceService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * IIP E1 (new routes, no Nest counterpart): a product's serial numbers and the "where is serial X" lookup. Both need
 * {@code inventory:read}; unit costs are null without {@code inventory_valuation:read}.
 */
@RestController
@RequestMapping("/inventory")
public class SerialTraceController {

    private final SerialTraceService service;

    public SerialTraceController(SerialTraceService service) {
        this.service = service;
    }

    @GetMapping("/items/{productId}/serials")
    @RequirePermissions(Permissions.INVENTORY__READ)
    public List<Map<String, Object>> productSerials(@PathVariable String productId,
            @RequestParam(required = false) String status, @RequestParam(required = false) String locationId) {
        return service.productSerials(productId, status, locationId);
    }

    @GetMapping("/serials/lookup")
    @RequirePermissions(Permissions.INVENTORY__READ)
    public List<Map<String, Object>> lookup(@RequestParam(required = false) String serial) {
        return service.lookup(serial);
    }
}
