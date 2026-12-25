package com.inventoryerp.crm.web;

import static com.inventoryerp.crm.web.CrmSuiteController.body;

import com.inventoryerp.crm.application.CrmAudienceService;
import com.inventoryerp.crm.application.CrmCampaignService;
import com.inventoryerp.crm.application.CrmFollowUpService;
import com.inventoryerp.crm.application.CrmMarketingMessageService;
import com.inventoryerp.crm.application.CrmMarketingPreferenceService;
import com.inventoryerp.crm.application.CrmMarketingPublicService;
import com.inventoryerp.crm.application.CrmMarketingSettingsService;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.idempotency.CachedBodyFilter;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.Public;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.kernel.security.Throttle;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Marketing routes (ADR-S109). {@code crm:marketing:read} sees campaigns, results and audiences with their contact details,
 * {@code crm:marketing:write} prepares, {@code crm:marketing:send} lets messages go out; accounts and rules need
 * {@code crm:configure}.
 */
public final class CrmMarketingController {

    private CrmMarketingController() {}

    /** {@code /crm/marketing}: the dashboard, the settings and the accounts. */
    @RestController
    @RequestMapping("/crm/marketing")
    public static class SetupController {

        private final CrmCampaignService campaigns;
        private final CrmMarketingSettingsService settings;
        private final CrmMarketingPreferenceService preferences;

        public SetupController(CrmCampaignService campaigns, CrmMarketingSettingsService settings,
                CrmMarketingPreferenceService preferences) {
            this.campaigns = campaigns;
            this.settings = settings;
            this.preferences = preferences;
        }

        @GetMapping("/dashboard")
        @RequirePermissions(Permissions.CRM__MARKETING_READ)
        public Map<String, Object> dashboard(@RequestParam(required = false) String from,
                @RequestParam(required = false) String to) {
            return campaigns.dashboard(from, to);
        }

        @GetMapping("/settings")
        @RequirePermissions(Permissions.CRM__MARKETING_READ)
        public Map<String, Object> settings() {
            return settings.settings();
        }

        @PutMapping("/settings")
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> updateSettings(@RequestBody Map<String, Object> b) {
            return settings.updateSettings(body(b));
        }

        @GetMapping("/accounts")
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public List<Map<String, Object>> accounts() {
            return settings.accounts();
        }

        @PutMapping("/accounts/{channel}")
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> saveAccount(@PathVariable String channel, @RequestBody Map<String, Object> b) {
            return settings.saveAccount(channel, body(b));
        }

        @PostMapping("/accounts/{channel}/test")
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> checkAccount(@PathVariable String channel) {
            return settings.checkAccount(channel);
        }

        @DeleteMapping("/accounts/{channel}")
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> removeAccount(@PathVariable String channel) {
            return settings.removeAccount(channel);
        }

        /** The approved WhatsApp templates, asked from Meta. */
        @GetMapping("/templates")
        @RequirePermissions(Permissions.CRM__MARKETING_WRITE)
        public List<Map<String, Object>> templates() {
            return settings.templates();
        }

        @GetMapping("/preferences")
        @RequirePermissions(Permissions.CRM__MARKETING_READ)
        public Map<String, Object> preferences(@RequestParam Map<String, String> q) {
            return preferences.list(q);
        }

        @PostMapping("/preferences")
        @RequirePermissions(Permissions.CRM__MARKETING_WRITE)
        public Map<String, Object> recordPreference(@RequestBody Map<String, Object> b) {
            return preferences.record(body(b));
        }
    }

    /** {@code /crm/marketing/campaigns}. */
    @RestController
    @RequestMapping("/crm/marketing/campaigns")
    public static class CampaignController {

        private final CrmCampaignService svc;

        public CampaignController(CrmCampaignService svc) {
            this.svc = svc;
        }

        @GetMapping
        @RequirePermissions(Permissions.CRM__MARKETING_READ)
        public List<Map<String, Object>> list(@RequestParam Map<String, String> q) {
            return svc.list(q);
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__MARKETING_WRITE)
        public Map<String, Object> create(@RequestBody Map<String, Object> b) {
            return svc.create(body(b));
        }

        @GetMapping("/{id}")
        @RequirePermissions(Permissions.CRM__MARKETING_READ)
        public Map<String, Object> get(@PathVariable String id) {
            return svc.get(id);
        }

        @PatchMapping("/{id}")
        @RequirePermissions(Permissions.CRM__MARKETING_WRITE)
        public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.update(id, body(b));
        }

        @DeleteMapping("/{id}")
        @RequirePermissions(Permissions.CRM__MARKETING_WRITE)
        public Map<String, Object> delete(@PathVariable String id) {
            return svc.delete(id);
        }

        @PostMapping("/{id}/status")
        @RequirePermissions(Permissions.CRM__MARKETING_WRITE)
        public Map<String, Object> status(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.status(id, body(b));
        }

        @PostMapping("/{id}/costs")
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__MARKETING_WRITE)
        public Map<String, Object> addCost(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.addCost(id, body(b));
        }

        @PatchMapping("/{id}/costs/{costId}")
        @RequirePermissions(Permissions.CRM__MARKETING_WRITE)
        public Map<String, Object> updateCost(@PathVariable String id, @PathVariable String costId,
                @RequestBody Map<String, Object> b) {
            return svc.updateCost(id, costId, body(b));
        }

        @DeleteMapping("/{id}/costs/{costId}")
        @RequirePermissions(Permissions.CRM__MARKETING_WRITE)
        public Map<String, Object> deleteCost(@PathVariable String id, @PathVariable String costId) {
            return svc.deleteCost(id, costId);
        }
    }

    /** {@code /crm/marketing/audiences}. */
    @RestController
    @RequestMapping("/crm/marketing/audiences")
    public static class AudienceController {

        private final CrmAudienceService svc;

        public AudienceController(CrmAudienceService svc) {
            this.svc = svc;
        }

        @GetMapping
        @RequirePermissions(Permissions.CRM__MARKETING_READ)
        public List<Map<String, Object>> list() {
            return svc.list();
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__MARKETING_WRITE)
        public Map<String, Object> create(@RequestBody Map<String, Object> b) {
            return svc.save(null, body(b));
        }

        @GetMapping("/lookups")
        @RequirePermissions(Permissions.CRM__MARKETING_READ)
        public Map<String, Object> lookups() {
            return svc.lookups();
        }

        /** Counts what the rules in the body find, saved or not. */
        @PostMapping("/preview")
        @RequirePermissions(Permissions.CRM__MARKETING_READ)
        public Map<String, Object> preview(@RequestBody Map<String, Object> b) {
            return svc.preview(body(b));
        }

        @GetMapping("/{id}")
        @RequirePermissions(Permissions.CRM__MARKETING_READ)
        public Map<String, Object> get(@PathVariable String id) {
            return svc.detail(id);
        }

        @PatchMapping("/{id}")
        @RequirePermissions(Permissions.CRM__MARKETING_WRITE)
        public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.save(id, body(b));
        }

        @DeleteMapping("/{id}")
        @RequirePermissions(Permissions.CRM__MARKETING_WRITE)
        public Map<String, Object> delete(@PathVariable String id) {
            return svc.delete(id);
        }

        /** Records that everybody of the audience agreed to a channel; whoever said no stays out. */
        @PostMapping("/{id}/consent")
        @RequirePermissions(Permissions.CRM__MARKETING_SEND)
        public Map<String, Object> consent(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.recordConsent(id, body(b));
        }
    }

    /** {@code /crm/marketing/messages}. */
    @RestController
    @RequestMapping("/crm/marketing/messages")
    public static class MessageController {

        private final CrmMarketingMessageService svc;

        public MessageController(CrmMarketingMessageService svc) {
            this.svc = svc;
        }

        @GetMapping
        @RequirePermissions(Permissions.CRM__MARKETING_READ)
        public Map<String, Object> list(@RequestParam Map<String, String> q) {
            return svc.list(q);
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__MARKETING_WRITE)
        public Map<String, Object> create(@RequestBody Map<String, Object> b) {
            return svc.save(null, body(b));
        }

        @GetMapping("/{id}")
        @RequirePermissions(Permissions.CRM__MARKETING_READ)
        public Map<String, Object> get(@PathVariable String id) {
            return svc.get(id);
        }

        @PatchMapping("/{id}")
        @RequirePermissions(Permissions.CRM__MARKETING_WRITE)
        public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.save(id, body(b));
        }

        @DeleteMapping("/{id}")
        @RequirePermissions(Permissions.CRM__MARKETING_WRITE)
        public Map<String, Object> delete(@PathVariable String id) {
            return svc.delete(id);
        }

        @PostMapping("/{id}/copy")
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__MARKETING_WRITE)
        public Map<String, Object> copy(@PathVariable String id) {
            return svc.copy(id);
        }

        @GetMapping("/{id}/check")
        @RequirePermissions(Permissions.CRM__MARKETING_READ)
        public Map<String, Object> check(@PathVariable String id) {
            return svc.check(id);
        }

        @PostMapping("/{id}/test")
        @RequirePermissions(Permissions.CRM__MARKETING_SEND)
        public Map<String, Object> test(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.test(id, body(b));
        }

        @PostMapping("/{id}/send")
        @RequirePermissions(Permissions.CRM__MARKETING_SEND)
        public Map<String, Object> send(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.send(id, body(b));
        }

        @PostMapping("/{id}/pause")
        @RequirePermissions(Permissions.CRM__MARKETING_SEND)
        public Map<String, Object> pause(@PathVariable String id) {
            return svc.pause(id);
        }

        @PostMapping("/{id}/resume")
        @RequirePermissions(Permissions.CRM__MARKETING_SEND)
        public Map<String, Object> resume(@PathVariable String id, @RequestBody(required = false) Map<String, Object> b) {
            return svc.resume(id, body(b));
        }

        @PostMapping("/{id}/cancel")
        @RequirePermissions(Permissions.CRM__MARKETING_SEND)
        public Map<String, Object> cancel(@PathVariable String id) {
            return svc.cancel(id);
        }

        @GetMapping("/{id}/recipients")
        @RequirePermissions(Permissions.CRM__MARKETING_READ)
        public Map<String, Object> recipients(@PathVariable String id, @RequestParam Map<String, String> q) {
            return svc.recipients("messageId", id, q);
        }
    }

    /** {@code /crm/marketing/follow-ups}. */
    @RestController
    @RequestMapping("/crm/marketing/follow-ups")
    public static class FollowUpController {

        private final CrmFollowUpService svc;
        private final CrmMarketingMessageService messages;

        public FollowUpController(CrmFollowUpService svc, CrmMarketingMessageService messages) {
            this.svc = svc;
            this.messages = messages;
        }

        @GetMapping
        @RequirePermissions(Permissions.CRM__MARKETING_READ)
        public List<Map<String, Object>> list() {
            return svc.list();
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__MARKETING_WRITE)
        public Map<String, Object> create(@RequestBody Map<String, Object> b) {
            return svc.save(null, body(b));
        }

        @GetMapping("/{id}")
        @RequirePermissions(Permissions.CRM__MARKETING_READ)
        public Map<String, Object> get(@PathVariable String id) {
            return svc.get(id);
        }

        @PatchMapping("/{id}")
        @RequirePermissions(Permissions.CRM__MARKETING_WRITE)
        public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.save(id, body(b));
        }

        @DeleteMapping("/{id}")
        @RequirePermissions(Permissions.CRM__MARKETING_WRITE)
        public Map<String, Object> delete(@PathVariable String id) {
            return svc.delete(id);
        }

        @GetMapping("/{id}/preview")
        @RequirePermissions(Permissions.CRM__MARKETING_READ)
        public Map<String, Object> preview(@PathVariable String id) {
            return svc.preview(id);
        }

        @PostMapping("/{id}/test")
        @RequirePermissions(Permissions.CRM__MARKETING_SEND)
        public Map<String, Object> test(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.test(id, body(b));
        }

        @PostMapping("/{id}/activate")
        @RequirePermissions(Permissions.CRM__MARKETING_SEND)
        public Map<String, Object> activate(@PathVariable String id) {
            return svc.activate(id);
        }

        @PostMapping("/{id}/deactivate")
        @RequirePermissions(Permissions.CRM__MARKETING_SEND)
        public Map<String, Object> deactivate(@PathVariable String id) {
            return svc.deactivate(id);
        }

        @GetMapping("/{id}/recipients")
        @RequirePermissions(Permissions.CRM__MARKETING_READ)
        public Map<String, Object> recipients(@PathVariable String id, @RequestParam Map<String, String> q) {
            return messages.recipients("followUpId", id, q);
        }
    }

    /**
     * What customers and providers reach without signing in. The random token of a message or the random key of a callback
     * address says whose it is.
     */
    @RestController
    public static class PublicController {

        private final CrmMarketingPublicService svc;

        public PublicController(CrmMarketingPublicService svc) {
            this.svc = svc;
        }

        @Public
        @Throttle(limit = 60, ttlMs = 60_000, perPathVariable = "token")
        @GetMapping("/public/crm/marketing/opt-out/{token}")
        public Map<String, Object> page(@PathVariable String token) {
            return svc.page(token);
        }

        @Public
        @Throttle(limit = 30, ttlMs = 60_000, perPathVariable = "token")
        @PostMapping("/public/crm/marketing/opt-out/{token}")
        public Map<String, Object> optOut(@PathVariable String token, @RequestBody(required = false) Map<String, Object> b) {
            return svc.optOut(token, Boolean.TRUE.equals(body(b).get("everything")));
        }

        @Public
        @Throttle(limit = 30, ttlMs = 60_000, perPathVariable = "token")
        @PostMapping("/public/crm/marketing/opt-in/{token}")
        public Map<String, Object> optIn(@PathVariable String token) {
            return svc.optIn(token);
        }

        /** The link of the List-Unsubscribe header, opened: the page asks first, because link scanners open it too. */
        @Public
        @Throttle(limit = 60, ttlMs = 60_000, perPathVariable = "token")
        @GetMapping("/public/crm/marketing/unsubscribe/{token}")
        public ResponseEntity<Void> unsubscribePage(@PathVariable String token) {
            svc.page(token);
            return redirect("/u/" + token);
        }

        /** The same link, posted to by the unsubscribe button of a mail program (RFC 8058): done at once. */
        @Public
        @Throttle(limit = 30, ttlMs = 60_000, perPathVariable = "token")
        @PostMapping("/public/crm/marketing/unsubscribe/{token}")
        public Map<String, Object> unsubscribe(@PathVariable String token) {
            svc.optOut(token, false);
            return Obj.of("ok", true);
        }

        /** The link of a message. */
        @Public
        @Throttle(limit = 60, ttlMs = 60_000, perPathVariable = "token")
        @GetMapping("/public/go/{token}")
        public ResponseEntity<Void> go(@PathVariable String token) {
            return redirect(svc.click(token));
        }

        private static ResponseEntity<Void> redirect(String to) {
            return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(to)).header(HttpHeaders.CACHE_CONTROL,
                    "no-store").header("Referrer-Policy", "no-referrer").build();
        }

        @Public
        @Throttle(limit = 60, ttlMs = 60_000, perPathVariable = "key")
        @GetMapping(value = "/public/crm/marketing/callbacks/whatsapp/{key}", produces = MediaType.TEXT_PLAIN_VALUE)
        public String verify(@PathVariable String key, @RequestParam(name = "hub.mode", required = false) String mode,
                @RequestParam(name = "hub.verify_token", required = false) String token,
                @RequestParam(name = "hub.challenge", required = false) String challenge) {
            return svc.verifyWhatsApp(key, mode, token, challenge);
        }

        @Public
        @Throttle(limit = 6_000, ttlMs = 60_000, perPathVariable = "key")
        @PostMapping("/public/crm/marketing/callbacks/whatsapp/{key}")
        public Map<String, Object> whatsApp(@PathVariable String key, HttpServletRequest request,
                @RequestHeader(name = "X-Hub-Signature-256", required = false) String signature) {
            svc.whatsApp(key, raw(request), signature);
            return Obj.of("ok", true);
        }

        @Public
        @Throttle(limit = 6_000, ttlMs = 60_000, perPathVariable = "key")
        @PostMapping("/public/crm/marketing/callbacks/sms/{key}")
        public Map<String, Object> sms(@PathVariable String key, HttpServletRequest request) {
            svc.sms(key, form(new String(raw(request), StandardCharsets.UTF_8)));
            return Obj.of("ok", true);
        }

        private static byte[] raw(HttpServletRequest request) {
            return request.getAttribute(CachedBodyFilter.RAW_BODY) instanceof byte[] b ? b : new byte[0];
        }

        private static Map<String, String> form(String body) {
            Map<String, String> out = new LinkedHashMap<>();
            for (String pair : body.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0 && out.size() < 50) {
                    try {
                        out.putIfAbsent(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8), URLDecoder.decode(
                                pair.substring(eq + 1), StandardCharsets.UTF_8));
                    } catch (IllegalArgumentException e) {
                        // not a form field
                    }
                }
            }
            return out;
        }
    }
}
