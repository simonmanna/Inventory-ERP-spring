package com.inventoryerp.core.web;

import com.inventoryerp.core.application.PriceListService;
import com.inventoryerp.core.application.PriceListService.ListPrice;
import com.inventoryerp.core.application.PriceListService.PriceQuery;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** {@code POST /price-lists/resolve}: the price of one line, for the forms of invoices and orders. */
@RestController
@RequestMapping("/price-lists")
public class PriceListController {

    public record ResolveRequest(
            String partnerId,
            @NotBlank(message = "should not be empty") String productId,
            BigDecimal quantity,
            String uomId,
            String branchId,
            String siteId,
            LocalDate date,
            // ADR-S058 addendum (audit P-1): price this product variant (optional, additive).
            String variantId) {}

    private final PriceListService lists;

    public PriceListController(PriceListService lists) {
        this.lists = lists;
    }

    @PostMapping("/resolve")
    @RequirePermissions(Permissions.PRICE_LIST__READ)
    public Map<String, Object> resolve(@Valid @RequestBody ResolveRequest dto) {
        ListPrice p = lists.resolve(new PriceQuery(dto.partnerId(), dto.productId(), dto.quantity(), dto.uomId(),
                dto.branchId(), dto.siteId(), dto.date(), dto.variantId()));
        if (p == null) {
            return Obj.of("matched", false);
        }
        return Obj.of("matched", true, "unitPrice", p.unitPrice() == null ? null : JsNumbers.js(p.unitPrice()),
                "discountPercent", JsNumbers.js(p.discountPercent()), "priceListId", p.priceListId(), "priceListName",
                p.priceListName());
    }
}
