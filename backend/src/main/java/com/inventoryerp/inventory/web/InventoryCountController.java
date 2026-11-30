package com.inventoryerp.inventory.web;

import static com.inventoryerp.inventory.web.InventoryDtos.COUNT_TYPES;

import com.inventoryerp.inventory.application.InventoryCountService;
import com.inventoryerp.inventory.application.InventoryCountService.DraftLine;
import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.shared.validation.OneOf;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** {@code /inventory/counts} guided physical counts (port of {@code inventory-count.controller.ts}). */
@RestController
@RequestMapping("/inventory/counts")
public class InventoryCountController {

    /**
     * IIP S12: request size limits. A count sheet carries every line of a location (the screen saves them all at once),
     * so its limits are above the stock documents' {@code MAX_LINES} (1000); text limits match the stock documents.
     */
    static final int MAX_COUNT_LINES = 10_000;

    static final int MAX_SERIALS = 10_000;

    static final int MAX_CATEGORIES = 1_000;

    private static final String COUNT_LINES = "must contain no more than " + MAX_COUNT_LINES + " elements";
    private static final String SERIALS = "must contain no more than " + MAX_SERIALS + " elements";
    private static final String CATEGORIES = "must contain no more than " + MAX_CATEGORIES + " elements";
    private static final String NOTES = "must be shorter than or equal to 2000 characters";
    private static final String TEXT = "must be shorter than or equal to 1000 characters";

    /** {@code StartCountDto}; {@code freezeLocation} is an IPR 1b extension (count spec section 6). */
    public record StartCountRequest(
            @NotNull(message = "must be a string") @NotEmpty(message = "should not be empty") String locationId,
            @OneOf({"opening", "closing", "cycle", "spot"}) String countType,
            @Size(max = 2000, message = NOTES) String notes,
            Boolean blind,
            @Size(max = MAX_CATEGORIES, message = CATEGORIES) List<String> scopeCategoryIds,
            @Size(max = MAX_COUNT_LINES, message = COUNT_LINES) List<String> scopeProductIds,
            Boolean restart,
            Boolean freezeLocation) {}

    /**
     * {@code SaveCountLineDto}; {@code missingSerials} / {@code foundSerials} (serial-tracked lines) are an extension:
     * omitted keeps the stored list, an empty array clears it.
     */
    public record SaveCountLine(
            @NotNull(message = "must be a string") @NotEmpty(message = "should not be empty") String lineId,
            @DecimalMin(value = "0", message = "must not be less than 0") BigDecimal countedQty,
            @Size(max = 1000, message = TEXT) String reason,
            @Size(max = MAX_SERIALS, message = SERIALS) List<String> missingSerials,
            @Size(max = MAX_SERIALS, message = SERIALS) List<String> foundSerials) {}

    /** {@code SaveCountDraftDto}. */
    public record SaveCountDraftRequest(
            @NotNull(message = "must be an array") @Size(max = MAX_COUNT_LINES, message = COUNT_LINES)
                    List<@Valid SaveCountLine> lines,
            @Size(max = 200, message = "must be shorter than or equal to 200 characters") String name,
            @Size(max = 2000, message = NOTES) String notes) {}

    /** {@code SubmitCountDto}. */
    public record SubmitCountRequest(Boolean force, @Size(max = 1000, message = TEXT) String forceReason) {}

    private final InventoryCountService counts;

    public InventoryCountController(InventoryCountService counts) {
        this.counts = counts;
    }

    @GetMapping
    @RequirePermissions(Permissions.INVENTORY_COUNT__READ)
    public List<Map<String, Object>> list() {
        return counts.list();
    }

    @GetMapping("/preview")
    @RequirePermissions(Permissions.INVENTORY_COUNT__READ)
    public Map<String, Object> preview(@RequestParam Map<String, String> query) {
        new InventoryDtos.Check(query, "locationId", "countType", "scopeCategoryIds", "scopeProductIds")
                .required("locationId").oneOf("countType", COUNT_TYPES).done();
        return counts.preview(query.get("locationId"), query.get("countType"),
                InventoryDtos.idList(query.get("scopeCategoryIds")), InventoryDtos.idList(query.get("scopeProductIds")));
    }

    @GetMapping("/{id}")
    @RequirePermissions(Permissions.INVENTORY_COUNT__READ)
    public Map<String, Object> get(@PathVariable String id) {
        return counts.get(id, false);
    }

    @GetMapping("/{id}/review")
    @RequirePermissions(Permissions.INVENTORY_COUNT__SUBMIT)
    public Map<String, Object> review(@PathVariable String id) {
        return counts.get(id, true);
    }

    @PostMapping("/start")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.INVENTORY_COUNT__COUNT)
    public Map<String, Object> start(@Valid @RequestBody StartCountRequest dto) {
        return counts.startChecked(dto.locationId(), dto.countType(), dto.notes(), dto.blind(), dto.scopeCategoryIds(),
                dto.scopeProductIds(), dto.restart(), dto.freezeLocation());
    }

    @PatchMapping("/{id}/draft")
    @RequirePermissions(Permissions.INVENTORY_COUNT__COUNT)
    public Map<String, Object> saveDraft(@PathVariable String id, @Valid @RequestBody SaveCountDraftRequest dto) {
        return counts.saveDraftChecked(id, dto.lines().stream().map(l -> new DraftLine(l.lineId(), l.countedQty(),
                l.reason(), l.missingSerials(), l.foundSerials())).toList(), dto.name(), dto.notes());
    }

    /** Posts the variance adjustment: an {@code Idempotency-Key} is required (deviation 16). */
    @PostMapping("/{id}/submit")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.INVENTORY_COUNT__SUBMIT)
    public Map<String, Object> submit(@PathVariable String id,
            @Valid @RequestBody(required = false) SubmitCountRequest dto) {
        return counts.submitChecked(id, dto == null ? null : dto.force(), dto == null ? null : dto.forceReason());
    }

    @PostMapping("/{id}/cancel")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.INVENTORY_COUNT__COUNT)
    public Map<String, Object> cancel(@PathVariable String id) {
        return counts.cancel(id);
    }
}
