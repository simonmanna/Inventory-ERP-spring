package com.inventoryerp.pos.web;

import com.inventoryerp.kernel.crud.QueryParams;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.pos.application.PosCatalogService;
import com.inventoryerp.shared.web.PageResult;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * POS terminals readiness W4: the product catalogue as a till reads it. A till role sells with {@code pos:read}
 * and has no back-office product permission, so these routes stand in for {@code GET /products},
 * {@code /product-categories}, {@code /products/resolve-barcode} and {@code /product-variants} at the till.
 */
@RestController
@RequestMapping("/pos/catalog")
public class PosCatalogController {

    private final PosCatalogService catalog;

    public PosCatalogController(PosCatalogService catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/products")
    @RequirePermissions(Permissions.POS__READ)
    public PageResult<Map<String, Object>> products(@RequestParam Map<String, String> query) {
        return catalog.products(QueryParams.page(query, "categoryId"), query.get("categoryId"));
    }

    @GetMapping("/categories")
    @RequirePermissions(Permissions.POS__READ)
    public List<Map<String, Object>> categories() {
        return catalog.categories();
    }

    /** {@code null} (an empty 200) when the code matches nothing, as {@code GET /products/resolve-barcode}. */
    @GetMapping("/resolve-barcode")
    @RequirePermissions(Permissions.POS__READ)
    public Map<String, Object> resolveBarcode(@RequestParam(required = false) String code) {
        return catalog.resolveBarcode(code);
    }

    @GetMapping("/variants")
    @RequirePermissions(Permissions.POS__READ)
    public List<Map<String, Object>> variants(@RequestParam(required = false) String productId) {
        return catalog.variants(productId);
    }
}
