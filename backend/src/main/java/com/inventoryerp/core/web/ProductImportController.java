package com.inventoryerp.core.web;

import com.inventoryerp.core.application.ProductImportService;
import com.inventoryerp.core.application.ProductImportService.Row;
import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.shared.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * IIP E3 (new routes, no Nest counterpart): product-master import. Preview, Excel reading and import need
 * {@code product:create} (an import that updates existing products also needs {@code product:update}); the import
 * needs an Idempotency-Key and answers 200. The run list needs {@code product:read}.
 */
@RestController
@RequestMapping("/products/import")
public class ProductImportController {

    /** The rows of a CSV / Excel file (parsed by the client), at most 5,000. */
    public record PreviewRequest(@NotNull @Size(min = 1, max = ProductImportService.MAX_ROWS) List<@Valid Row> rows,
            @Size(max = 255) String fileName) {}

    /** The previewed rows again, the preview token and the explicit approval. */
    public record ImportRequest(@NotNull @Size(min = 1, max = ProductImportService.MAX_ROWS) List<@Valid Row> rows,
            @NotNull @Size(min = 1, max = 128) String previewToken, @NotNull Boolean approve,
            @Size(max = 255) String fileName) {}

    private final ProductImportService service;

    public ProductImportController(ProductImportService service) {
        this.service = service;
    }

    @PostMapping("/preview")
    @RequirePermissions(Permissions.PRODUCT__CREATE)
    public Map<String, Object> preview(@Valid @RequestBody PreviewRequest body) {
        return service.preview(body.rows());
    }

    @PostMapping("/apply")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.PRODUCT__CREATE)
    public Map<String, Object> importRun(@Valid @RequestBody ImportRequest body) {
        return service.importRun(body.rows(), body.previewToken(), body.approve(), body.fileName());
    }

    /** The first sheet of an .xlsx upload as a table of strings (header first). */
    @PostMapping("/read-xlsx")
    @RequirePermissions(Permissions.PRODUCT__CREATE)
    public Map<String, Object> readXlsx(@RequestParam(value = "file", required = false) MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("Upload an .xlsx file in the field file");
        }
        try {
            return Map.of("table", service.readSheet(file.getBytes()));
        } catch (IOException e) {
            throw ApiException.badRequest("The file could not be read");
        }
    }

    @GetMapping("/runs")
    @RequirePermissions(Permissions.PRODUCT__READ)
    public List<Map<String, Object>> runs() {
        return service.runs();
    }
}
