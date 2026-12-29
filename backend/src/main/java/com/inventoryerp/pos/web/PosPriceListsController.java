package com.inventoryerp.pos.web;

import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.pos.application.PosPriceLists;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** ADR-S113: what a till shows of the price lists a cashier may choose from (docs/spec/pos-retail.md "Price lists"). */
@RestController
@RequestMapping("/pos")
public class PosPriceListsController {

    private final PosPriceLists priceLists;

    public PosPriceListsController(PosPriceLists priceLists) {
        this.priceLists = priceLists;
    }

    /** The lists offered at the till of this shift, with their rules; empty when there is nothing to choose. */
    @GetMapping("/catalog/price-lists")
    @RequirePermissions(Permissions.POS__READ)
    public List<Map<String, Object>> priceLists(@RequestParam(required = false) String cashSessionId) {
        return priceLists.forTill(cashSessionId);
    }

    /** The list this customer's sales are priced with when the cashier chooses none. */
    @GetMapping("/customers/{partnerId}/price-list")
    @RequirePermissions(Permissions.POS__READ)
    public Map<String, Object> ofCustomer(@PathVariable String partnerId) {
        return priceLists.ofCustomer(partnerId);
    }
}
