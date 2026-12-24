package com.inventoryerp.qbmigration.web;

import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.qbmigration.application.QuickbooksImportService;
import com.inventoryerp.qbmigration.application.QuickbooksImportService.Row;
import com.inventoryerp.shared.validation.OneOf;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * ADR-S110 (new routes, no Nest counterpart): the lists of a QuickBooks Desktop company. Every route needs
 * {@code account:create}; customers and vendors also need {@code partner:create}, items {@code product:create}.
 */
@RestController
@RequestMapping("/quickbooks/lists")
@RequirePermissions(Permissions.ACCOUNT__CREATE)
public class QuickbooksImportController {

    /** Rows of one list, parsed by the client, at most {@value QuickbooksImportService#MAX_ROWS} at a time. */
    public record RowsRequest(@NotNull @OneOf({"account", "customer", "vendor", "item"}) String kind,
            @NotNull @Size(min = 1, max = QuickbooksImportService.MAX_ROWS) List<@Valid Row> rows) {}

    /** The files an import is made from. */
    public record StartRequest(@NotBlank @Size(max = 1000) String fileNames) {}

    private final QuickbooksImportService service;

    public QuickbooksImportController(QuickbooksImportService service) {
        this.service = service;
    }

    @PostMapping("/check")
    public Map<String, Object> check(@Valid @RequestBody RowsRequest body) {
        return service.check(body.kind(), body.rows());
    }

    @PostMapping("/runs")
    @Idempotent(required = true)
    public Map<String, Object> start(@Valid @RequestBody StartRequest body) {
        return service.start(body.fileNames());
    }

    @PostMapping("/runs/{id}/rows")
    @Idempotent(required = true)
    public Map<String, Object> importRows(@PathVariable String id, @Valid @RequestBody RowsRequest body) {
        return service.importRows(id, body.kind(), body.rows());
    }

    @GetMapping("/runs")
    public List<Map<String, Object>> runs() {
        return service.runs();
    }
}
