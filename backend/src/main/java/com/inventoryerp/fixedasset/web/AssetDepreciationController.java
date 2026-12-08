package com.inventoryerp.fixedasset.web;

import com.inventoryerp.fixedasset.application.AssetDepreciationService;
import com.inventoryerp.fixedasset.web.FixedAssetDtos.RecordUsageRequest;
import com.inventoryerp.fixedasset.web.FixedAssetDtos.RunDepreciationRequest;
import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code /fixed-assets/:assetId/depreciation} (port of {@code asset-depreciation.controller.ts}). As in Nest,
 * {@code period/:period} and {@code run} ignore {@code :assetId} (a run targets one asset only via the body).
 * {@code usage} (R14, extension) records the units an asset used per month for units-of-production depreciation.
 * ADR-S103: {@code period} is a {@code YYYY-MM} month, a run catches each asset up month by month, the routes that post
 * require an {@code Idempotency-Key}, and a posted month can be reversed ({@code /:id/reverse}).
 */
@RestController
@RequestMapping("/fixed-assets/{assetId}/depreciation")
@RequiresModule("fixed-asset")
@ConditionalOnProperty(name = "app.modules.assets", havingValue = "true")
public class AssetDepreciationController {

    private final AssetDepreciationService service;

    public AssetDepreciationController(AssetDepreciationService service) {
        this.service = service;
    }

    @GetMapping
    @RequirePermissions(Permissions.ASSET_DEPRECIATION__READ)
    public List<Map<String, Object>> list(@PathVariable String assetId) {
        return service.findByAsset(assetId);
    }

    @GetMapping("/period/{period}")
    @RequirePermissions(Permissions.ASSET_DEPRECIATION__READ)
    public List<Map<String, Object>> byPeriod(@PathVariable String period) {
        return service.findByPeriod(period);
    }

    @PostMapping("/run")
    @ResponseStatus(HttpStatus.CREATED)
    @Idempotent(required = true, keepStatus = true)
    @RequirePermissions(Permissions.ASSET_DEPRECIATION__RUN)
    public List<Map<String, Object>> run(@Valid @RequestBody RunDepreciationRequest dto) {
        return service.run(dto.period(), dto.postEntries(), dto.assetId());
    }

    @GetMapping("/usage")
    @RequirePermissions(Permissions.ASSET_DEPRECIATION__READ)
    public List<Map<String, Object>> usage(@PathVariable String assetId) {
        return service.usage(assetId);
    }

    @PostMapping("/usage")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.ASSET_DEPRECIATION__RUN)
    public Map<String, Object> recordUsage(@PathVariable String assetId, @Valid @RequestBody RecordUsageRequest dto) {
        return service.recordUsage(assetId, dto.period(), dto.units(), dto.notes());
    }

    @PostMapping("/{id}/post")
    @ResponseStatus(HttpStatus.CREATED)
    @Idempotent(required = true, keepStatus = true)
    @RequirePermissions(Permissions.ASSET_DEPRECIATION__RUN)
    public Map<String, Object> post(@PathVariable String id) {
        return service.postEntry(id);
    }

    /** ADR-S103: reverse a posted month while it is the asset's latest movement (the entry becomes a draft). */
    @PostMapping("/{id}/reverse")
    @ResponseStatus(HttpStatus.CREATED)
    @Idempotent(required = true, keepStatus = true)
    @RequirePermissions(Permissions.ASSET_DEPRECIATION__APPROVE)
    public Map<String, Object> reverse(@PathVariable String assetId, @PathVariable String id) {
        return service.reverse(assetId, id);
    }
}
