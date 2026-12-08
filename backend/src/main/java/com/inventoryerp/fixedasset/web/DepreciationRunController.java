package com.inventoryerp.fixedasset.web;

import com.inventoryerp.fixedasset.application.AssetDepreciationService;
import com.inventoryerp.fixedasset.web.FixedAssetDtos.PreviewDepreciationRequest;
import com.inventoryerp.fixedasset.web.FixedAssetDtos.RunDepreciationRequest;
import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import jakarta.validation.Valid;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * ADR-S103: the organization's monthly depreciation run (new routes; the Nest {@code /:assetId/depreciation/run} route
 * stays for compatibility). The preview computes each asset's due months through {@code period} and writes nothing;
 * the run catches every asset (or {@code assetId}) up through {@code period}, one asset at a time, and reports what it
 * posted, what it left as drafts and what it skipped and why.
 */
@RestController
@RequestMapping("/fixed-assets/depreciation")
@RequiresModule("fixed-asset")
@ConditionalOnProperty(name = "app.modules.assets", havingValue = "true")
public class DepreciationRunController {

    private final AssetDepreciationService service;

    public DepreciationRunController(AssetDepreciationService service) {
        this.service = service;
    }

    @PostMapping("/preview")
    @ResponseStatus(HttpStatus.OK)
    @RequirePermissions(value = {Permissions.ASSET_DEPRECIATION__READ, Permissions.ASSET_DEPRECIATION__RUN},
            anyOf = true)
    public Map<String, Object> preview(@Valid @RequestBody PreviewDepreciationRequest dto) {
        return service.preview(dto.period(), dto.assetId());
    }

    @PostMapping("/run")
    @ResponseStatus(HttpStatus.CREATED)
    @Idempotent(required = true, keepStatus = true)
    @RequirePermissions(Permissions.ASSET_DEPRECIATION__RUN)
    public Map<String, Object> run(@Valid @RequestBody RunDepreciationRequest dto) {
        return service.runAll(dto.period(), dto.postEntries(), dto.assetId()).json();
    }
}
