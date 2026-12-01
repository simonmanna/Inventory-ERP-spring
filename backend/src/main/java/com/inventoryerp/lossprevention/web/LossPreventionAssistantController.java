package com.inventoryerp.lossprevention.web;

import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.lossprevention.application.assistant.LpAssistantService;
import com.inventoryerp.lossprevention.application.assistant.LpAssistantService.SettingsInput;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * AI-6 (ADR-S102): {@code /loss-prevention/assistant} — the read-only AI assistant. Settings and log need
 * {@code lp:configure}; a case narrative needs {@code lp:investigate}; a daily summary {@code lp:view}. Off until an
 * organization switches it on.
 */
@RestController
@RequestMapping("/loss-prevention/assistant")
@RequiresModule("loss-prevention")
@ConditionalOnProperty(name = "app.modules.lossprevention", havingValue = "true")
public class LossPreventionAssistantController {

    public record SettingsRequest(Boolean enabled, @Size(max = 40) String provider, @Size(max = 300) String baseUrl,
            @Size(max = 100) String model, @Size(max = 500) String apiKey) {}

    public record SummaryRequest(@Size(max = 10) String date, @Size(max = 100) String branchId) {}

    private final LpAssistantService assistant;

    public LossPreventionAssistantController(LpAssistantService assistant) {
        this.assistant = assistant;
    }

    @GetMapping("/settings")
    @RequirePermissions(Permissions.LOSS_PREVENTION__CONFIGURE)
    public Map<String, Object> settings() {
        return assistant.settings();
    }

    @PutMapping("/settings")
    @RequirePermissions(Permissions.LOSS_PREVENTION__CONFIGURE)
    public Map<String, Object> saveSettings(@Valid @RequestBody SettingsRequest dto) {
        return assistant.saveSettings(new SettingsInput(dto.enabled(), dto.provider(), dto.baseUrl(), dto.model(),
                dto.apiKey()));
    }

    @GetMapping("/log")
    @RequirePermissions(Permissions.LOSS_PREVENTION__CONFIGURE)
    public Map<String, Object> log(@RequestParam(defaultValue = "50") int limit) {
        return assistant.logPage(limit);
    }

    @PostMapping("/cases/{id}/narrative")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.LOSS_PREVENTION__INVESTIGATE)
    public Map<String, Object> narrative(@PathVariable String id) {
        return assistant.caseNarrative(id);
    }

    @PostMapping("/summary")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.LOSS_PREVENTION__VIEW)
    public Map<String, Object> summary(@Valid @RequestBody(required = false) SummaryRequest dto) {
        return assistant.dailySummary(dto == null ? null : dto.date(), dto == null ? null : dto.branchId());
    }
}
