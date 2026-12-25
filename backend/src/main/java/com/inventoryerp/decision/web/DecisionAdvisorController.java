package com.inventoryerp.decision.web;

import com.inventoryerp.decision.application.DcAdvisorService;
import com.inventoryerp.decision.application.DcBriefService;
import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The AI Business Advisor and the executive brief (ADR-S107 DC-7). The answer card is deterministic; a model writes
 * only an optional narrative, and only when the company switched it on.
 */
@RestController
@RequestMapping("/decision")
@RequiresModule("decision")
public class DecisionAdvisorController {

    /** Body of {@code POST /decision/advisor/ask}. */
    public record Ask(@NotBlank @Size(max = 500) String question) {}

    /** Body of {@code PUT /decision/advisor/settings}. A blank {@code apiKey} removes the key. */
    public record Settings(Boolean enabled, @Size(max = 40) String provider, @Size(max = 300) String baseUrl,
            @Size(max = 100) String model, @Size(max = 500) String apiKey, @Size(max = 3) List<String> categories,
            @Size(max = 1000) String retentionNote, Boolean acknowledge, Integer dailyLimit) {}

    private final DcAdvisorService advisor;
    private final DcBriefService brief;

    public DecisionAdvisorController(DcAdvisorService advisor, DcBriefService brief) {
        this.advisor = advisor;
        this.brief = brief;
    }

    @PostMapping("/advisor/ask")
    @RequirePermissions({Permissions.DECISION__VIEW, Permissions.DECISION__ADVISOR})
    public DcAdvisorService.Card ask(@Valid @RequestBody Ask b) {
        return advisor.ask(b.question());
    }

    @GetMapping("/advisor/settings")
    @RequirePermissions(Permissions.DECISION__CONFIGURE)
    public Map<String, Object> settings() {
        return advisor.settings();
    }

    @PutMapping("/advisor/settings")
    @RequirePermissions(Permissions.DECISION__CONFIGURE)
    public Map<String, Object> saveSettings(@Valid @RequestBody Settings b) {
        return advisor.saveSettings(new DcAdvisorService.SettingsInput(b.enabled(), b.provider(), b.baseUrl(),
                b.model(), b.apiKey(), b.categories(), b.retentionNote(), b.acknowledge(), b.dailyLimit()));
    }

    @GetMapping("/advisor/outbound")
    @RequirePermissions(Permissions.DECISION__CONFIGURE)
    public List<Map<String, Object>> outbound() {
        return advisor.outboundLog();
    }

    @GetMapping("/brief")
    @RequirePermissions({Permissions.DECISION__VIEW, Permissions.DECISION__FINANCE})
    public List<DcAdvisorService.Card> briefCards() {
        return brief.cards();
    }

    @GetMapping("/brief/pdf")
    @RequirePermissions({Permissions.DECISION__VIEW, Permissions.DECISION__FINANCE})
    public ResponseEntity<byte[]> briefPdf() {
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, "application/pdf").header(
                HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"executive-brief.pdf\"").body(brief.pdf());
    }
}
