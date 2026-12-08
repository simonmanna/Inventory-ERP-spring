package com.inventoryerp.fixedasset.web;

import com.inventoryerp.fixedasset.application.AssetImportService;
import com.inventoryerp.fixedasset.application.AssetImportService.ImportInput;
import com.inventoryerp.fixedasset.application.AssetImportService.Row;
import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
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
 * ADR-S103: go-live import of assets already depreciated in a legacy system (new routes, no Nest counterpart). The
 * preview validates the file and shows the opening journal; the import must present the preview's token and post
 * nothing else; both need {@code fixed_asset:create}. The import and its reversal post journals: they require an
 * {@code Idempotency-Key}. The reversal needs {@code fixed_asset:delete}.
 */
@RestController
@RequestMapping("/fixed-assets/import")
@RequiresModule("fixed-asset")
@ConditionalOnProperty(name = "app.modules.assets", havingValue = "true")
public class AssetImportController {

    /** The rows of the file (parsed by the client) and the balance date. */
    public record PreviewRequest(
            @NotNull @Pattern(regexp = FixedAssetDtos.DATE_ONLY, message = FixedAssetDtos.DATE_ONLY_MSG)
            String openingDate,
            @Pattern(regexp = FixedAssetDtos.MONTH, message = FixedAssetDtos.MONTH_MSG) String depreciatedThrough,
            Boolean costAlreadyPosted,
            @NotNull @Size(min = 1, max = AssetImportService.MAX_ROWS) List<@Valid Row> rows) {}

    /** The previewed file again, the preview token and the explicit approval. */
    public record ImportRequest(
            @NotNull @Pattern(regexp = FixedAssetDtos.DATE_ONLY, message = FixedAssetDtos.DATE_ONLY_MSG)
            String openingDate,
            @Pattern(regexp = FixedAssetDtos.MONTH, message = FixedAssetDtos.MONTH_MSG) String depreciatedThrough,
            Boolean costAlreadyPosted,
            @NotNull @Size(min = 1, max = AssetImportService.MAX_ROWS) List<@Valid Row> rows,
            @NotNull @Size(min = 1, max = 128) String previewToken,
            @NotNull Boolean approve) {}

    private final AssetImportService service;

    public AssetImportController(AssetImportService service) {
        this.service = service;
    }

    @PostMapping("/preview")
    @ResponseStatus(HttpStatus.OK)
    @RequirePermissions(Permissions.FIXED_ASSET__CREATE)
    public Map<String, Object> preview(@Valid @RequestBody PreviewRequest body) {
        return service.preview(new ImportInput(body.openingDate(), body.depreciatedThrough(),
                body.costAlreadyPosted(), body.rows()));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Idempotent(required = true, keepStatus = true)
    @RequirePermissions(Permissions.FIXED_ASSET__CREATE)
    public Map<String, Object> importRun(@Valid @RequestBody ImportRequest body) {
        return service.importRun(new ImportInput(body.openingDate(), body.depreciatedThrough(),
                body.costAlreadyPosted(), body.rows()), body.previewToken(), body.approve());
    }

    @GetMapping("/batches")
    @RequirePermissions(Permissions.FIXED_ASSET__READ)
    public List<Map<String, Object>> batches() {
        return service.imports();
    }

    @PostMapping("/batches/{id}/reverse")
    @ResponseStatus(HttpStatus.CREATED)
    @Idempotent(required = true, keepStatus = true)
    @RequirePermissions(Permissions.FIXED_ASSET__DELETE)
    public Map<String, Object> reverse(@PathVariable String id) {
        return service.reverse(id);
    }
}
