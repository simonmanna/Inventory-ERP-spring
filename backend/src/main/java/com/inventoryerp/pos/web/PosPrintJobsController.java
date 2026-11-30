package com.inventoryerp.pos.web;

import static com.inventoryerp.pos.web.PosDtos.STR;

import com.inventoryerp.kernel.security.AuthenticationFilter;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.Public;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.pos.application.PosPrintJobService;
import com.inventoryerp.shared.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code /pos/print-jobs} (ADR-S096): per-order print status, print health, retry / confirm / reprint for people, and
 * the relay routes a POS device calls with its {@code X-Device-Token} (pull, ack, fail).
 */
@RestController
@RequestMapping("/pos/print-jobs")
public class PosPrintJobsController {

    public record ReprintJobRequest(@NotNull(message = STR) @Size(min = 1, max = 300,
            message = "reason must be between 1 and 300 characters") String reason) {}

    public record RelayFailRequest(@Size(max = 500, message = "must be shorter than or equal to 500 characters")
            String error) {}

    private final PosPrintJobService svc;

    public PosPrintJobsController(PosPrintJobService svc) {
        this.svc = svc;
    }

    @GetMapping
    @RequirePermissions(Permissions.POS__READ)
    public List<Map<String, Object>> list(@RequestParam(required = false) String orderId) {
        return svc.list(orderId);
    }

    @GetMapping("/health")
    @RequirePermissions(Permissions.POS__READ)
    public Map<String, Object> health() {
        return svc.health();
    }

    @PostMapping("/{id}/retry")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public Map<String, Object> retry(@PathVariable String id) {
        return svc.retry(id);
    }

    @PostMapping("/{id}/confirm-printed")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public Map<String, Object> confirmPrinted(@PathVariable String id) {
        return svc.confirmPrinted(id);
    }

    @PostMapping("/{id}/reprint")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.POS__OVERRIDE)
    public Map<String, Object> reprint(@PathVariable String id, @Valid @RequestBody ReprintJobRequest dto) {
        return svc.reprint(id, dto.reason());
    }

    // ─────────────────────────── relay (device token) ───────────────────────────

    @Public
    @GetMapping("/relay")
    public List<Map<String, Object>> relayPull(HttpServletRequest request,
            @RequestParam(required = false, defaultValue = "10") int limit) {
        return svc.relayPull(device(request), limit);
    }

    @Public
    @PostMapping("/relay/{id}/ack")
    public Map<String, Object> relayAck(HttpServletRequest request, @PathVariable String id) {
        return svc.relayAck(device(request), id);
    }

    @Public
    @PostMapping("/relay/{id}/fail")
    public Map<String, Object> relayFail(HttpServletRequest request, @PathVariable String id,
            @Valid @RequestBody(required = false) RelayFailRequest dto) {
        return svc.relayFail(device(request), id, dto == null ? null : dto.error());
    }

    /** The calling POS device: neither revoked nor past its token expiry, or 401 (same rules as the sync routes). */
    private static PosPrintJobService.Device device(HttpServletRequest request) {
        if (!(request.getAttribute(AuthenticationFilter.DEVICE_ATTRIBUTE) instanceof Map<?, ?> d)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "A valid X-Device-Token is required");
        }
        if (d.get("revokedAt") != null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "A valid X-Device-Token is required");
        }
        if (d.get("tokenExpiresAt") instanceof Instant exp && exp.isBefore(Instant.now())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "This device's token expired — register the device again");
        }
        return new PosPrintJobService.Device((String) d.get("id"), (String) d.get("organizationId"),
                (String) d.get("branchId"));
    }
}
