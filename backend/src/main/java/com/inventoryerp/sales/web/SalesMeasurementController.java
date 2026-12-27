package com.inventoryerp.sales.web;

import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.sales.application.SalesMeasurementQuoteService;
import com.inventoryerp.sales.application.SalesMeasurementService;
import com.inventoryerp.shared.web.ApiException;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * {@code /sales/measurements}: site measurements and the quotations made from them (ADR-S111, new beside the NestJS
 * reference). Every change sends the {@code revision} it is based on; an older one is refused with 409.
 */
@RestController
@RequestMapping("/sales/measurements")
public class SalesMeasurementController {

    private final SalesMeasurementService svc;
    private final SalesMeasurementQuoteService quotes;

    public SalesMeasurementController(SalesMeasurementService svc, SalesMeasurementQuoteService quotes) {
        this.svc = svc;
        this.quotes = quotes;
    }

    @GetMapping
    @RequirePermissions(Permissions.SALES__MEASUREMENT_READ)
    public Map<String, Object> list(@RequestParam Map<String, String> q) {
        return svc.list(q);
    }

    @GetMapping("/people")
    @RequirePermissions(Permissions.SALES__MEASUREMENT_WRITE)
    public Map<String, Object> people() {
        return svc.people();
    }

    /** {@code stones} and, with {@code sales:measurement:customers}, {@code customers}: for the field app to keep. */
    @GetMapping("/lists")
    @RequirePermissions(Permissions.SALES__MEASUREMENT_WRITE)
    public Map<String, Object> lists() {
        return svc.lists();
    }

    @GetMapping("/{id}")
    @RequirePermissions(Permissions.SALES__MEASUREMENT_READ)
    public Map<String, Object> get(@PathVariable String id) {
        return svc.get(id);
    }

    @GetMapping("/{id}/versions")
    @RequirePermissions(Permissions.SALES__MEASUREMENT_READ)
    public List<Map<String, Object>> versions(@PathVariable String id) {
        return svc.versions(id);
    }

    @GetMapping("/{id}/customer-matches")
    @RequirePermissions(Permissions.SALES__MEASUREMENT_QUOTE)
    public List<Map<String, Object>> matches(@PathVariable String id) {
        return svc.customerMatches(id);
    }

    /** Read a pasted message ({@code text}, {@code unit?}); nothing is stored. */
    @PostMapping("/parse")
    @RequirePermissions(Permissions.SALES__MEASUREMENT_WRITE)
    public Map<String, Object> parse(@RequestBody Map<String, Object> b) {
        return svc.parse(b);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.SALES__MEASUREMENT_WRITE)
    public Map<String, Object> create(@RequestBody Map<String, Object> b) {
        return svc.create(b);
    }

    @PutMapping("/{id}")
    @RequirePermissions(Permissions.SALES__MEASUREMENT_WRITE)
    public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> b) {
        return svc.update(id, b);
    }

    /** {@code rowIds}, {@code width}; nothing is stored. */
    @PostMapping("/{id}/skirting-preview")
    @RequirePermissions(Permissions.SALES__MEASUREMENT_WRITE)
    public Map<String, Object> skirting(@PathVariable String id, @RequestBody Map<String, Object> b) {
        return svc.skirtingPreview(id, b);
    }

    @PostMapping("/{id}/assign")
    @RequirePermissions(Permissions.SALES__MEASUREMENT_ASSIGN)
    public Map<String, Object> assign(@PathVariable String id, @RequestBody Map<String, Object> b) {
        return svc.assign(id, b);
    }

    @PostMapping("/{id}/customer")
    @RequirePermissions(Permissions.SALES__MEASUREMENT_QUOTE)
    public Map<String, Object> customer(@PathVariable String id, @RequestBody Map<String, Object> b) {
        return svc.linkCustomer(id, b);
    }

    @PostMapping("/{id}/submit")
    @RequirePermissions(Permissions.SALES__MEASUREMENT_WRITE)
    public Map<String, Object> submit(@PathVariable String id, @RequestBody Map<String, Object> b) {
        return svc.submit(id, b);
    }

    @PostMapping("/{id}/correct")
    @RequirePermissions(Permissions.SALES__MEASUREMENT_WRITE)
    public Map<String, Object> correct(@PathVariable String id, @RequestBody Map<String, Object> b) {
        return svc.correct(id, b);
    }

    /** {@code question}, {@code rowIds?}: back to the technician, as a new version. */
    @PostMapping("/{id}/send-back")
    @RequirePermissions(Permissions.SALES__MEASUREMENT_QUOTE)
    public Map<String, Object> sendBack(@PathVariable String id, @RequestBody Map<String, Object> b) {
        return svc.sendBack(id, b);
    }

    @PostMapping("/{id}/discard-correction")
    @RequirePermissions(Permissions.SALES__MEASUREMENT_WRITE)
    public Map<String, Object> discard(@PathVariable String id, @RequestBody Map<String, Object> b) {
        return svc.discardCorrection(id, b);
    }

    @PostMapping("/{id}/cancel")
    @RequirePermissions(Permissions.SALES__MEASUREMENT_WRITE)
    public Map<String, Object> cancel(@PathVariable String id, @RequestBody Map<String, Object> b) {
        return svc.cancel(id, b);
    }

    /** A draft quotation from the submitted version; send an Idempotency-Key so a repeat gives the first answer. */
    @PostMapping("/{id}/quotation")
    @Idempotent(keepStatus = true)
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions({Permissions.SALES__MEASUREMENT_QUOTE, Permissions.SALES__QUOTATION_WRITE})
    public Map<String, Object> quotation(@PathVariable String id, @RequestBody Map<String, Object> b) {
        return quotes.create(id, b);
    }

    /** Multipart: {@code file} (JPEG, PNG or WebP) and an optional {@code caption}. */
    @PostMapping("/{id}/photos")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.SALES__MEASUREMENT_WRITE)
    public Map<String, Object> photo(@PathVariable String id, @RequestPart(value = "file", required = false) MultipartFile
            file, @RequestParam(value = "caption", required = false) String caption) throws IOException {
        if (file == null) {
            throw ApiException.badRequest("Missing file");
        }
        return svc.addPhoto(id, file.getOriginalFilename(), file.getBytes(), caption);
    }

    @DeleteMapping("/{id}/photos/{photoId}")
    @RequirePermissions(Permissions.SALES__MEASUREMENT_WRITE)
    public Map<String, Object> removePhoto(@PathVariable String id, @PathVariable String photoId) {
        return svc.removePhoto(id, photoId);
    }
}
