package com.inventoryerp.sales.web;

import com.inventoryerp.kernel.auth.FieldDevices;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.Public;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.kernel.security.Throttle;
import com.inventoryerp.sales.application.SalesFieldDeviceService;
import com.inventoryerp.shared.web.ApiException;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** {@code /sales/field-devices}: phones of field operators (ADR-S111). The {@code /self} routes are the phone's own. */
@RestController
@RequestMapping("/sales/field-devices")
public class SalesFieldDeviceController {

    private final SalesFieldDeviceService svc;

    public SalesFieldDeviceController(SalesFieldDeviceService svc) {
        this.svc = svc;
    }

    @GetMapping
    @RequirePermissions(Permissions.SALES__FIELD_DEVICE_MANAGE)
    public List<Map<String, Object>> list() {
        return svc.list();
    }

    @PostMapping("/{id}/revoke")
    @RequirePermissions(Permissions.SALES__FIELD_DEVICE_MANAGE)
    public Map<String, Object> revoke(@PathVariable String id, @RequestBody Map<String, Object> b) {
        return svc.revoke(id, b);
    }

    @PostMapping("/{id}/decide")
    @RequirePermissions(Permissions.SALES__FIELD_DEVICE_MANAGE)
    public Map<String, Object> decide(@PathVariable String id, @RequestBody Map<String, Object> b) {
        return svc.decide(id, b);
    }

    @GetMapping("/recovered")
    @RequirePermissions(Permissions.SALES__FIELD_DEVICE_MANAGE)
    public List<Map<String, Object>> recovered(@RequestParam(value = "all", defaultValue = "false") boolean all) {
        return svc.recovered(all);
    }

    @PostMapping("/recovered/{id}/accept")
    @RequirePermissions({Permissions.SALES__FIELD_DEVICE_MANAGE, Permissions.SALES__MEASUREMENT_ASSIGN})
    public Map<String, Object> accept(@PathVariable String id) {
        return svc.accept(id);
    }

    @PostMapping("/recovered/{id}/dismiss")
    @RequirePermissions(Permissions.SALES__FIELD_DEVICE_MANAGE)
    public Map<String, Object> dismiss(@PathVariable String id) {
        return svc.dismiss(id);
    }

    // The phone shows its id and secret here, not a session: a blocked phone has none.

    @Public
    @Throttle(limit = 60, ttlMs = 60_000)
    @PostMapping("/self/check-in")
    public Map<String, Object> checkIn(@RequestHeader(value = FieldDevices.ID_HEADER, required = false) String id,
            @RequestHeader(value = FieldDevices.SECRET_HEADER, required = false) String secret,
            @RequestBody Map<String, Object> b) {
        return svc.checkIn(id, secret, b);
    }

    @Public
    @PutMapping("/self/recovery/{jobId}")
    public Map<String, Object> recoverJob(@RequestHeader(value = FieldDevices.ID_HEADER, required = false) String id,
            @RequestHeader(value = FieldDevices.SECRET_HEADER, required = false) String secret, @PathVariable String jobId,
            @RequestBody Map<String, Object> b) {
        return svc.recoverJob(id, secret, jobId, b);
    }

    @Public
    @PostMapping("/self/recovery/{jobId}/photos")
    public Map<String, Object> recoverPhoto(@RequestHeader(value = FieldDevices.ID_HEADER, required = false) String id,
            @RequestHeader(value = FieldDevices.SECRET_HEADER, required = false) String secret, @PathVariable String jobId,
            @RequestPart(value = "file", required = false) MultipartFile file) throws IOException {
        if (file == null) {
            throw ApiException.badRequest("Missing file");
        }
        return svc.recoverPhoto(id, secret, jobId, file.getBytes());
    }

    @Public
    @PostMapping("/self/recovery-done")
    public Map<String, Object> recoveryDone(@RequestHeader(value = FieldDevices.ID_HEADER, required = false) String id,
            @RequestHeader(value = FieldDevices.SECRET_HEADER, required = false) String secret,
            @RequestBody Map<String, Object> b) {
        return svc.recoveryDone(id, secret, b);
    }

    @Public
    @PostMapping("/self/wiped")
    public Map<String, Object> wiped(@RequestHeader(value = FieldDevices.ID_HEADER, required = false) String id,
            @RequestHeader(value = FieldDevices.SECRET_HEADER, required = false) String secret) {
        return svc.wiped(id, secret);
    }

    @Public
    @PostMapping("/self/signed-out")
    public Map<String, Object> signedOut(@RequestHeader(value = FieldDevices.ID_HEADER, required = false) String id,
            @RequestHeader(value = FieldDevices.SECRET_HEADER, required = false) String secret,
            @RequestBody Map<String, Object> b) {
        return svc.signedOut(id, secret, b);
    }
}
