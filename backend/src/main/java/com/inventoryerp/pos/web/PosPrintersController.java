package com.inventoryerp.pos.web;

import static com.inventoryerp.pos.web.PosDtos.STR;

import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.pos.application.PosPrintJobService;
import com.inventoryerp.shared.validation.MaxLength;
import com.inventoryerp.shared.validation.OneOf;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** {@code /pos/printers}: kitchen / bar / receipt printers and how their tickets are delivered (ADR-S096). */
@RestController
@RequestMapping("/pos/printers")
public class PosPrintersController {

    public record CreatePrinterRequest(
            @NotNull(message = STR) @MaxLength(80) String name,
            @OneOf({"kitchen", "bar", "receipt"}) String kind,
            String branchId,
            @Size(max = 200, message = "must be shorter than or equal to 200 characters") String connection,
            @OneOf({"server", "relay", "browser"}) String deliveryMode,
            String relayDeviceId,
            Boolean enabled) {}

    public record UpdatePrinterRequest(
            @Size(max = 80, message = "must be shorter than or equal to 80 characters") String name,
            @OneOf({"kitchen", "bar", "receipt"}) String kind,
            String branchId,
            @Size(max = 200, message = "must be shorter than or equal to 200 characters") String connection,
            @OneOf({"server", "relay", "browser"}) String deliveryMode,
            String relayDeviceId,
            Boolean enabled) {}

    private final PosPrintJobService svc;

    public PosPrintersController(PosPrintJobService svc) {
        this.svc = svc;
    }

    @GetMapping
    @RequirePermissions(Permissions.POS__READ)
    public List<Map<String, Object>> list() {
        return svc.listPrinters();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.POS__OVERRIDE)
    public Map<String, Object> create(@Valid @RequestBody CreatePrinterRequest dto) {
        return svc.createPrinter(PosDtos.data(dto));
    }

    @PatchMapping("/{id}")
    @RequirePermissions(Permissions.POS__OVERRIDE)
    public Map<String, Object> update(@PathVariable String id, @Valid @RequestBody UpdatePrinterRequest dto) {
        // Only the fields present in the request change (an explicit null clears an optional field).
        Map<String, Object> data = new LinkedHashMap<>(PosDtos.data(dto));
        return svc.updatePrinter(id, data);
    }

    @DeleteMapping("/{id}")
    @RequirePermissions(Permissions.POS__OVERRIDE)
    public Map<String, Object> delete(@PathVariable String id) {
        return svc.deletePrinter(id);
    }
}
