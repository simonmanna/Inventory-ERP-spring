package com.inventoryerp.crm.web;

import com.inventoryerp.crm.application.CrmCaseService;
import com.inventoryerp.crm.application.CrmConfigService;
import com.inventoryerp.crm.application.CrmBulkService;
import org.springframework.http.MediaType;
import com.inventoryerp.kernel.security.Throttle;
import com.inventoryerp.kernel.security.Public;
import com.inventoryerp.crm.application.CrmCalendarFeedService;
import com.inventoryerp.crm.application.CrmCustomerMergeService;
import com.inventoryerp.crm.application.CrmDealExtrasService;
import com.inventoryerp.crm.application.CrmEmailService;
import com.inventoryerp.crm.application.CrmLeadFormService;
import com.inventoryerp.crm.application.CrmPipelineService;
import com.inventoryerp.crm.application.CrmPlannerService;
import com.inventoryerp.crm.application.CrmPricingService;
import com.inventoryerp.crm.application.CrmQuotationService;
import com.inventoryerp.crm.application.CrmReportService;
import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.PageResult;
import jakarta.servlet.http.HttpServletRequest;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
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
 * CRM sales suite routes (ADR-S010) — configuration, leads / opportunities, planned activities, pricing, quotations,
 * reports, dashboard and customers. The parity routes of the Nest port stay in {@link CrmController}.
 */
public final class CrmSuiteController {

    private CrmSuiteController() {}

    static Map<String, Object> body(Map<String, Object> b) {
        return b == null ? new HashMap<>() : b;
    }

    @SuppressWarnings("unchecked")
    static List<String> ids(Map<String, Object> b) {
        Object ids = body(b).get("ids");
        if (!(ids instanceof List<?> l)) {
            throw ApiException.badRequest("ids must be an array");
        }
        return ((List<Object>) l).stream().map(String::valueOf).toList();
    }

    /** {@code /crm/config}: stages, teams, tags, sources, lost reasons, settings. */
    @RestController
    @RequestMapping("/crm/config")
    public static class ConfigController {

        private final CrmConfigService svc;

        public ConfigController(CrmConfigService svc) {
            this.svc = svc;
        }

        // Stages, owners, tags and policy defaults feed every CRM screen (leads, activities, quotations — also the
        // /sales quotation editor —, cases, reports, marketing, settings), so any of their read permissions may load them.
        @GetMapping("/lookups")
        @RequirePermissions(value = {Permissions.CRM__DEAL_READ, Permissions.CRM__LEAD_READ,
            Permissions.CRM__ACTIVITY_READ, Permissions.CRM__QUOTATION_READ, Permissions.SALES__QUOTATION_READ,
            Permissions.CRM__CASE_READ, Permissions.CRM__REPORT_READ, Permissions.CRM__PRICING_READ,
            Permissions.CRM__MARKETING_READ, Permissions.CRM__CONFIGURE, Permissions.CRM__DASHBOARD_READ}, anyOf = true)
        public Map<String, Object> lookups() {
            return svc.lookups();
        }

        @GetMapping("/stages")
        @RequirePermissions(Permissions.CRM__DEAL_READ)
        public List<Map<String, Object>> stages() {
            svc.ensureDefaults();
            return svc.stages();
        }

        @PostMapping("/stages")
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> createStage(@RequestBody Map<String, Object> b) {
            return svc.createStage(body(b));
        }

        @PostMapping("/stages/reorder")
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public List<Map<String, Object>> reorder(@RequestBody Map<String, Object> b) {
            return svc.reorderStages(ids(b));
        }

        @PatchMapping("/stages/{id}")
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> updateStage(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.updateStage(id, body(b));
        }

        @DeleteMapping("/stages/{id}")
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> deleteStage(@PathVariable String id) {
            return svc.deleteStage(id);
        }

        /** Active HR employees with a login, HR departments and branches for the team editor. */
        @GetMapping("/team-candidates")
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> teamCandidates() {
            return svc.teamCandidates();
        }

        @PostMapping("/teams")
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> createTeam(@RequestBody Map<String, Object> b) {
            return svc.saveTeam(null, body(b));
        }

        @PatchMapping("/teams/{id}")
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> updateTeam(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.saveTeam(id, body(b));
        }

        /** Teams to put an employee on, for the HR employee page (crm:configure or hr:employee). */
        @GetMapping("/team-options")
        @RequirePermissions(value = {Permissions.CRM__CONFIGURE, Permissions.HR__EMPLOYEE}, anyOf = true)
        public List<Map<String, Object>> teamOptions() {
            return svc.teamOptions();
        }

        /** {@code {userId, role?: member | leader}}: put one HR employee's user on the team (atomic). */
        @PostMapping("/teams/{id}/members")
        @RequirePermissions(value = {Permissions.CRM__CONFIGURE, Permissions.HR__EMPLOYEE}, anyOf = true)
        public Map<String, Object> addTeamMember(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.addTeamMember(id, body(b));
        }

        /** Take a user off the team (member and leader). */
        @DeleteMapping("/teams/{id}/members/{userId}")
        @RequirePermissions(value = {Permissions.CRM__CONFIGURE, Permissions.HR__EMPLOYEE}, anyOf = true)
        public Map<String, Object> removeTeamMember(@PathVariable String id, @PathVariable String userId) {
            return svc.removeTeamMember(id, userId);
        }

        @DeleteMapping("/teams/{id}")
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> deleteTeam(@PathVariable String id) {
            return svc.deleteLookup("CrmTeam", id);
        }

        @PostMapping({"/tags", "/sources", "/lost-reasons", "/competitors"})
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> createLookup(HttpServletRequest req, @RequestBody Map<String, Object> b) {
            return svc.saveLookup(table(req), null, body(b));
        }

        @PatchMapping({"/tags/{id}", "/sources/{id}", "/lost-reasons/{id}", "/competitors/{id}"})
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> updateLookup(HttpServletRequest req, @PathVariable String id,
                @RequestBody Map<String, Object> b) {
            return svc.saveLookup(table(req), id, body(b));
        }

        @DeleteMapping({"/tags/{id}", "/sources/{id}", "/lost-reasons/{id}", "/competitors/{id}"})
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> deleteLookup(HttpServletRequest req, @PathVariable String id) {
            return svc.deleteLookup(table(req), id);
        }

        @GetMapping("/settings")
        @RequirePermissions(Permissions.CRM__DEAL_READ)
        public Map<String, Object> settings() {
            return svc.settings();
        }

        @PutMapping("/settings")
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> updateSettings(@RequestBody Map<String, Object> b) {
            return svc.updateSettings(body(b));
        }

        /** Lookup table of the request path ({@code /crm/config/tags|sources|lost-reasons[/id]}). */
        private static String table(HttpServletRequest req) {
            String uri = req.getRequestURI();
            if (uri.contains("/crm/config/tags")) {
                return "CrmTag";
            }
            if (uri.contains("/crm/config/competitors")) {
                return "CrmCompetitor";
            }
            return uri.contains("/crm/config/sources") ? "CrmSource" : "CrmLostReason";
        }
    }

    /** {@code /crm/saved-filters}: per-user favorites (optionally shared). */
    @RestController
    @RequestMapping("/crm/saved-filters")
    public static class SavedFilterController {

        private final CrmConfigService svc;

        public SavedFilterController(CrmConfigService svc) {
            this.svc = svc;
        }

        @GetMapping
        @RequirePermissions(Permissions.CRM__DEAL_READ)
        public List<Map<String, Object>> list(@RequestParam(required = false) String scope) {
            return svc.savedFilters(scope);
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__DEAL_READ)
        public Map<String, Object> create(@RequestBody Map<String, Object> b) {
            return svc.saveFilter(body(b));
        }

        @DeleteMapping("/{id}")
        @RequirePermissions(Permissions.CRM__DEAL_READ)
        public Map<String, Object> delete(@PathVariable String id) {
            return svc.deleteFilter(id);
        }
    }

    /** {@code /crm/cases}: customer complaints and service requests (CRM-1). */
    @RestController
    @RequestMapping("/crm/cases")
    public static class CaseController {

        private final CrmCaseService svc;

        public CaseController(CrmCaseService svc) {
            this.svc = svc;
        }

        @GetMapping
        @RequirePermissions(Permissions.CRM__CASE_READ)
        public PageResult<Map<String, Object>> list(@RequestParam Map<String, String> q) {
            return svc.list(q);
        }

        @GetMapping("/{id}")
        @RequirePermissions(Permissions.CRM__CASE_READ)
        public Map<String, Object> get(@PathVariable String id) {
            return svc.get(id);
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__CASE_WRITE)
        public Map<String, Object> create(@RequestBody Map<String, Object> b) {
            return svc.create(body(b));
        }

        @PostMapping("/from-discrepancy/{discrepancyId}")
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__CASE_WRITE)
        public Map<String, Object> fromDiscrepancy(@PathVariable String discrepancyId,
                @RequestBody(required = false) Map<String, Object> b) {
            return svc.fromDiscrepancy(discrepancyId, body(b));
        }

        @PatchMapping("/{id}")
        @RequirePermissions(Permissions.CRM__CASE_WRITE)
        public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.update(id, body(b));
        }

        @PostMapping("/{id}/assign")
        @RequirePermissions(Permissions.CRM__CASE_WRITE)
        public Map<String, Object> assign(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.assign(id, body(b));
        }

        @PostMapping("/{id}/notes")
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__CASE_WRITE)
        public Map<String, Object> addNote(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.addNote(id, body(b));
        }

        @PostMapping("/{id}/status")
        @RequirePermissions(Permissions.CRM__CASE_WRITE)
        public Map<String, Object> setStatus(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.setStatus(id, body(b));
        }
    }

    /** {@code /crm/opportunities}: pipeline, list, grouped table and the opportunity lifecycle. */
    @RestController
    @RequestMapping("/crm/opportunities")
    public static class OpportunityController {

        private final CrmPipelineService svc;
        private final CrmBulkService bulk;

        public OpportunityController(CrmPipelineService svc, CrmBulkService bulk) {
            this.svc = svc;
            this.bulk = bulk;
        }

        /** Assign / move / lost / archive many opportunities; each one on its own (CRM enhancements T2a). */
        @PostMapping("/bulk")
        @RequirePermissions(Permissions.CRM__DEAL_WRITE)
        public Map<String, Object> bulk(@RequestBody Map<String, Object> b) {
            return bulk.bulk("opportunity", body(b));
        }

        @GetMapping
        @RequirePermissions(Permissions.CRM__DEAL_READ)
        public Map<String, Object> list(@RequestParam Map<String, String> q) {
            Map<String, String> p = new HashMap<>(q);
            p.putIfAbsent("kind", "opportunity");
            return svc.list(p);
        }

        @GetMapping("/kanban")
        @RequirePermissions(Permissions.CRM__DEAL_READ)
        public Map<String, Object> kanban(@RequestParam Map<String, String> q) {
            return svc.kanban(q);
        }

        @GetMapping("/grouped")
        @RequirePermissions(Permissions.CRM__DEAL_READ)
        public List<Map<String, Object>> grouped(@RequestParam Map<String, String> q) {
            Map<String, String> p = new HashMap<>(q);
            p.putIfAbsent("kind", "opportunity");
            return svc.grouped(p.get("groupBy"), p);
        }

        @GetMapping("/{id}")
        @RequirePermissions(Permissions.CRM__DEAL_READ)
        public Map<String, Object> get(@PathVariable String id) {
            return svc.get(id);
        }

        @GetMapping("/{id}/timeline")
        @RequirePermissions(Permissions.CRM__DEAL_READ)
        public List<Map<String, Object>> timeline(@PathVariable String id) {
            return svc.timeline(id);
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__DEAL_WRITE)
        public Map<String, Object> create(@RequestBody Map<String, Object> b) {
            Map<String, Object> in = body(b);
            in.put("kind", "opportunity");
            return svc.create(in);
        }

        @PatchMapping("/{id}")
        @RequirePermissions(Permissions.CRM__DEAL_WRITE)
        public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.update(id, body(b));
        }

        @PostMapping("/{id}/move")
        @RequirePermissions(Permissions.CRM__DEAL_WRITE)
        public Map<String, Object> move(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.move(id, body(b));
        }

        @PostMapping("/{id}/won")
        @RequirePermissions(Permissions.CRM__DEAL_WRITE)
        public Map<String, Object> won(@PathVariable String id) {
            return svc.won(id);
        }

        @PostMapping("/{id}/lost")
        @RequirePermissions(Permissions.CRM__DEAL_WRITE)
        public Map<String, Object> lost(@PathVariable String id, @RequestBody(required = false) Map<String, Object> b) {
            return svc.lost(id, body(b));
        }

        @PostMapping("/{id}/reopen")
        @RequirePermissions(Permissions.CRM__DEAL_WRITE)
        public Map<String, Object> reopen(@PathVariable String id) {
            return svc.reopen(id);
        }

        @PostMapping("/{id}/assign")
        @RequirePermissions(Permissions.CRM__DEAL_WRITE)
        public Map<String, Object> assign(@PathVariable String id, @RequestBody(required = false) Map<String, Object> b) {
            return svc.assign(id, body(b));
        }

        @DeleteMapping("/{id}")
        @RequirePermissions(Permissions.CRM__DEAL_WRITE)
        public Map<String, Object> archive(@PathVariable String id) {
            return svc.archive(id);
        }
    }

    /** {@code /crm/leads}: the unqualified-lead inbox and lead → opportunity conversion. */
    @RestController
    @RequestMapping("/crm/leads")
    public static class LeadController {

        private final CrmPipelineService svc;
        private final CrmBulkService bulk;

        public LeadController(CrmPipelineService svc, CrmBulkService bulk) {
            this.svc = svc;
            this.bulk = bulk;
        }

        /** Assign / lost / archive many leads; each one on its own (CRM enhancements T2a). */
        @PostMapping("/bulk")
        @RequirePermissions(Permissions.CRM__LEAD_WRITE)
        public Map<String, Object> bulk(@RequestBody Map<String, Object> b) {
            return bulk.bulk("lead", body(b));
        }

        /** CSV lead import: {@code dryRun} checks and reports duplicates, otherwise creates the valid rows. */
        @PostMapping("/import")
        @RequirePermissions(Permissions.CRM__LEAD_WRITE)
        public Map<String, Object> importLeads(@RequestBody Map<String, Object> b) {
            return bulk.importLeads(body(b));
        }

        @GetMapping
        @RequirePermissions(Permissions.CRM__LEAD_READ)
        public Map<String, Object> list(@RequestParam Map<String, String> q) {
            Map<String, String> p = new HashMap<>(q);
            p.put("kind", "lead");
            return svc.list(p);
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__LEAD_WRITE)
        public Map<String, Object> create(@RequestBody Map<String, Object> b) {
            Map<String, Object> in = body(b);
            in.put("kind", "lead");
            return svc.create(in);
        }

        /** Possible duplicates of a lead being entered or converted (advisory; CRM enhancements T1). */
        @GetMapping("/duplicates")
        @RequirePermissions(value = {Permissions.CRM__LEAD_READ, Permissions.CRM__DEAL_READ}, anyOf = true)
        public Map<String, Object> duplicates(@RequestParam Map<String, String> q) {
            return svc.duplicates(q);
        }

        // Lead-scoped record routes: same JSON as /crm/opportunities/:id, gated by the lead permissions.
        @GetMapping("/{id}")
        @RequirePermissions(Permissions.CRM__LEAD_READ)
        public Map<String, Object> get(@PathVariable String id) {
            return svc.asLead(id, () -> svc.get(id));
        }

        @GetMapping("/{id}/timeline")
        @RequirePermissions(Permissions.CRM__LEAD_READ)
        public List<Map<String, Object>> timeline(@PathVariable String id) {
            return svc.asLead(id, () -> svc.timeline(id));
        }

        @PatchMapping("/{id}")
        @RequirePermissions(Permissions.CRM__LEAD_WRITE)
        public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> b) {
            Map<String, Object> in = body(b);
            in.remove("stageId"); // a lead moves on the pipeline only after conversion
            return svc.asLead(id, () -> svc.update(id, in));
        }

        @PostMapping("/{id}/lost")
        @RequirePermissions(Permissions.CRM__LEAD_WRITE)
        public Map<String, Object> lost(@PathVariable String id, @RequestBody(required = false) Map<String, Object> b) {
            return svc.asLead(id, () -> svc.lost(id, body(b)));
        }

        @PostMapping("/{id}/reopen")
        @RequirePermissions(Permissions.CRM__LEAD_WRITE)
        public Map<String, Object> reopen(@PathVariable String id) {
            return svc.asLead(id, () -> svc.reopen(id));
        }

        @DeleteMapping("/{id}")
        @RequirePermissions(Permissions.CRM__LEAD_WRITE)
        public Map<String, Object> archive(@PathVariable String id) {
            return svc.asLead(id, () -> svc.archive(id));
        }

        @PostMapping("/{id}/convert")
        @RequirePermissions({Permissions.CRM__LEAD_WRITE, Permissions.CRM__DEAL_WRITE})
        public Map<String, Object> convert(@PathVariable String id,
                @RequestBody(required = false) Map<String, Object> b) {
            return svc.convert(id, body(b));
        }
    }

    /** {@code /crm/planner}: planned activities ("My activities"). */
    @RestController
    @RequestMapping("/crm/planner")
    public static class PlannerController {

        private final CrmPlannerService svc;
        private final CrmCalendarFeedService feeds;

        public PlannerController(CrmPlannerService svc, CrmCalendarFeedService feeds) {
            this.svc = svc;
            this.feeds = feeds;
        }

        /** The caller's personal calendar (ICS) feed: status, (re)create — the path is shown once — and revoke. */
        @GetMapping("/calendar-feed")
        @RequirePermissions(Permissions.CRM__ACTIVITY_READ)
        public Map<String, Object> feed() {
            return feeds.status();
        }

        @PostMapping("/calendar-feed")
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__ACTIVITY_READ)
        public Map<String, Object> createFeed() {
            return feeds.create();
        }

        @DeleteMapping("/calendar-feed")
        @RequirePermissions(Permissions.CRM__ACTIVITY_READ)
        public Map<String, Object> revokeFeed() {
            return feeds.revoke();
        }

        @GetMapping
        @RequirePermissions(Permissions.CRM__ACTIVITY_READ)
        public Map<String, Object> list(@RequestParam Map<String, String> q) {
            return svc.list(q);
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__ACTIVITY_WRITE)
        public Map<String, Object> schedule(@RequestBody Map<String, Object> b) {
            return svc.schedule(body(b));
        }

        @PatchMapping("/{id}")
        @RequirePermissions(Permissions.CRM__ACTIVITY_WRITE)
        public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.update(id, body(b));
        }

        @PostMapping("/{id}/done")
        @RequirePermissions(Permissions.CRM__ACTIVITY_WRITE)
        public Map<String, Object> done(@PathVariable String id, @RequestBody(required = false) Map<String, Object> b) {
            return svc.done(id, body(b));
        }

        @PostMapping("/{id}/cancel")
        @RequirePermissions(Permissions.CRM__ACTIVITY_WRITE)
        public Map<String, Object> cancel(@PathVariable String id) {
            return svc.cancel(id);
        }
    }

    /**
     * Public, token-authorized ICS feed of one user's CRM activities (calendar apps cannot send a bearer token). The
     * token is the secret; unknown or revoked tokens answer 404. Rate limited.
     */
    @RestController
    public static class CalendarFeedPublicController {

        private final CrmCalendarFeedService feeds;

        public CalendarFeedPublicController(CrmCalendarFeedService feeds) {
            this.feeds = feeds;
        }

        @Public
        @Throttle(limit = 30, ttlMs = 60_000, perPathVariable = "token")
        @GetMapping("/public/crm/calendar/{token}.ics")
        public ResponseEntity<byte[]> ics(@PathVariable String token) {
            return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/calendar; charset=utf-8"))
                    .header(HttpHeaders.CACHE_CONTROL, "private, max-age=300")
                    .body(feeds.ics(token).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    /**
     * CRM enhancements T3b on one record: product lines, extra contacts, merge and email ({@code /crm/opportunities/*};
     * merge and email also under {@code /crm/leads/*} with the lead permissions).
     */
    @RestController
    public static class DealExtrasController {

        private final CrmDealExtrasService extras;
        private final CrmEmailService email;
        private final CrmPipelineService pipeline;

        public DealExtrasController(CrmDealExtrasService extras, CrmEmailService email, CrmPipelineService pipeline) {
            this.extras = extras;
            this.email = email;
            this.pipeline = pipeline;
        }

        @PutMapping("/crm/opportunities/{id}/lines")
        @RequirePermissions(Permissions.CRM__DEAL_WRITE)
        public Map<String, Object> lines(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return extras.saveLines(id, body(b));
        }

        @PostMapping("/crm/opportunities/{id}/contacts")
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__DEAL_WRITE)
        public Map<String, Object> addContact(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return extras.addContact(id, body(b));
        }

        @DeleteMapping("/crm/opportunities/{id}/contacts/{contactId}")
        @RequirePermissions(Permissions.CRM__DEAL_WRITE)
        public Map<String, Object> removeContact(@PathVariable String id, @PathVariable String contactId) {
            return extras.removeContact(id, contactId);
        }

        @PostMapping("/crm/opportunities/{id}/merge")
        @RequirePermissions(Permissions.CRM__DEAL_WRITE)
        public Map<String, Object> merge(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return extras.merge(id, body(b));
        }

        @PostMapping("/crm/leads/{id}/merge")
        @RequirePermissions(Permissions.CRM__LEAD_WRITE)
        public Map<String, Object> mergeLead(@PathVariable String id, @RequestBody Map<String, Object> b) {
            Map<String, Object> in = body(b);
            String source = in.get("sourceId") == null ? null : in.get("sourceId").toString();
            if (source != null && !source.equals(id)) {
                pipeline.asLead(source, () -> true); // a lead route merges leads only
            }
            return pipeline.asLead(id, () -> extras.merge(id, in));
        }

        @GetMapping("/crm/opportunities/{id}/email")
        @RequirePermissions(Permissions.CRM__DEAL_READ)
        public Map<String, Object> compose(@PathVariable String id, @RequestParam(required = false) String templateId) {
            return email.compose(id, templateId);
        }

        @PostMapping("/crm/opportunities/{id}/email")
        @RequirePermissions(Permissions.CRM__DEAL_WRITE)
        public Map<String, Object> send(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return email.send(id, body(b));
        }

        @GetMapping("/crm/leads/{id}/email")
        @RequirePermissions(Permissions.CRM__LEAD_READ)
        public Map<String, Object> composeLead(@PathVariable String id, @RequestParam(required = false) String templateId) {
            return pipeline.asLead(id, () -> email.compose(id, templateId));
        }

        @PostMapping("/crm/leads/{id}/email")
        @RequirePermissions(Permissions.CRM__LEAD_WRITE)
        public Map<String, Object> sendLead(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return pipeline.asLead(id, () -> email.send(id, body(b)));
        }
    }

    /** {@code /crm/config/email-templates}: reusable CRM emails (CRM enhancements T3b). */
    @RestController
    @RequestMapping("/crm/config/email-templates")
    public static class EmailTemplateController {

        private final CrmEmailService email;

        public EmailTemplateController(CrmEmailService email) {
            this.email = email;
        }

        @GetMapping
        @RequirePermissions(value = {Permissions.CRM__DEAL_READ, Permissions.CRM__LEAD_READ, Permissions.CRM__CONFIGURE},
                anyOf = true)
        public Map<String, Object> list() {
            return email.templates();
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> create(@RequestBody Map<String, Object> b) {
            return email.saveTemplate(null, body(b));
        }

        @PatchMapping("/{id}")
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return email.saveTemplate(id, body(b));
        }

        @DeleteMapping("/{id}")
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> delete(@PathVariable String id) {
            return email.deleteTemplate(id);
        }
    }

    /** {@code /crm/customers/{id}/merge}: merge a CRM-only duplicate customer into this one (CRM enhancements T3b). */
    @RestController
    @RequestMapping("/crm/customers/{id}")
    public static class CustomerMergeController {

        private final CrmCustomerMergeService merges;

        public CustomerMergeController(CrmCustomerMergeService merges) {
            this.merges = merges;
        }

        @GetMapping("/merge-preview")
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> preview(@PathVariable String id, @RequestParam String sourceId) {
            return merges.preview(id, sourceId);
        }

        /** Merging archives a core Partner, so it also needs {@code partner:delete} (production-readiness P1). */
        @PostMapping("/merge")
        @RequirePermissions({Permissions.CRM__CONFIGURE, Permissions.PARTNER__DELETE})
        public Map<String, Object> merge(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return merges.merge(id, body(b));
        }
    }

    /** {@code /crm/config/lead-forms}: website lead forms (CRM enhancements T3a). */
    @RestController
    @RequestMapping("/crm/config/lead-forms")
    public static class LeadFormController {

        private final CrmLeadFormService forms;

        public LeadFormController(CrmLeadFormService forms) {
            this.forms = forms;
        }

        @GetMapping
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public List<Map<String, Object>> list() {
            return forms.list();
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> create(@RequestBody Map<String, Object> b) {
            return forms.create(body(b));
        }

        @PatchMapping("/{id}")
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return forms.update(id, body(b));
        }

        @PostMapping("/{id}/rotate-key")
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> rotateKey(@PathVariable String id) {
            return forms.rotateKey(id);
        }

        @DeleteMapping("/{id}")
        @RequirePermissions(Permissions.CRM__CONFIGURE)
        public Map<String, Object> delete(@PathVariable String id) {
            return forms.delete(id);
        }
    }

    /**
     * Public website lead form (ADR-S084): the form's public key (not a secret) identifies the organization. Rate
     * limited per address; CORS is open for these two paths only, without credentials (SecurityConfig).
     */
    @RestController
    public static class LeadFormPublicController {

        private final CrmLeadFormService forms;

        public LeadFormPublicController(CrmLeadFormService forms) {
            this.forms = forms;
        }

        @Public
        @Throttle(limit = 60, ttlMs = 60_000, perPathVariable = "key")
        @GetMapping("/public/crm/forms/{key}")
        public Map<String, Object> info(@PathVariable String key) {
            return forms.publicInfo(key);
        }

        @Public
        @Throttle(limit = 10, ttlMs = 60_000, perPathVariable = "key")
        @PostMapping("/public/crm/forms/{key}/submit")
        @ResponseStatus(HttpStatus.CREATED)
        public Map<String, Object> submit(@PathVariable String key, @RequestBody(required = false) Map<String, Object> b,
                @RequestHeader(value = HttpHeaders.ORIGIN, required = false) String origin,
                @RequestHeader(value = HttpHeaders.HOST, required = false) String host) {
            if (b != null && b.size() > 20) {
                throw ApiException.badRequest("Too many fields");
            }
            return forms.submit(key, body(b), origin, host);
        }
    }

    /** {@code /crm/pricing}: customer-specific price rules and price resolution. */
    @RestController
    @RequestMapping("/crm/pricing")
    public static class PricingController {

        private final CrmPricingService svc;

        public PricingController(CrmPricingService svc) {
            this.svc = svc;
        }

        @GetMapping("/rules")
        @RequirePermissions(Permissions.CRM__PRICING_READ)
        public List<Map<String, Object>> rules(@RequestParam Map<String, String> q) {
            return svc.rules(q);
        }

        @PostMapping("/rules")
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__PRICING_MANAGE)
        public Map<String, Object> create(@RequestBody Map<String, Object> b) {
            return svc.saveRule(null, body(b));
        }

        @PatchMapping("/rules/{id}")
        @RequirePermissions(Permissions.CRM__PRICING_MANAGE)
        public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.saveRule(id, body(b));
        }

        @DeleteMapping("/rules/{id}")
        @RequirePermissions(Permissions.CRM__PRICING_MANAGE)
        public Map<String, Object> delete(@PathVariable String id) {
            return svc.deleteRule(id);
        }

        @PostMapping("/resolve")
        @RequirePermissions(Permissions.CRM__PRICING_READ)
        public Map<String, Object> resolve(@RequestBody Map<String, Object> b) {
            return svc.resolve(body(b));
        }
    }

    /** {@code /crm/quotations}: quotation lifecycle, approval and conversion. */
    @RestController
    @RequestMapping("/crm/quotations")
    public static class QuotationController {

        private final CrmQuotationService svc;

        public QuotationController(CrmQuotationService svc) {
            this.svc = svc;
        }

        @GetMapping
        @RequirePermissions(Permissions.CRM__QUOTATION_READ)
        public Map<String, Object> list(@RequestParam Map<String, String> q) {
            return svc.list(q);
        }

        @GetMapping("/{id}")
        @RequirePermissions(Permissions.CRM__QUOTATION_READ)
        public Map<String, Object> get(@PathVariable String id) {
            return svc.get(id);
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__QUOTATION_WRITE)
        public Map<String, Object> create(@RequestBody Map<String, Object> b) {
            return svc.create(body(b));
        }

        @PutMapping("/{id}")
        @RequirePermissions(Permissions.CRM__QUOTATION_WRITE)
        public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> b) {
            return svc.update(id, body(b));
        }

        @DeleteMapping("/{id}")
        @RequirePermissions(Permissions.CRM__QUOTATION_WRITE)
        public Map<String, Object> delete(@PathVariable String id) {
            return svc.delete(id);
        }

        @PostMapping("/{id}/submit")
        @RequirePermissions(Permissions.CRM__QUOTATION_WRITE)
        public Map<String, Object> submit(@PathVariable String id) {
            return svc.submit(id);
        }

        @PostMapping("/{id}/approve")
        @RequirePermissions(Permissions.CRM__QUOTATION_APPROVE)
        public Map<String, Object> approve(@PathVariable String id,
                @RequestBody(required = false) Map<String, Object> b) {
            Object c = body(b).get("comment");
            return svc.approve(id, c == null ? null : c.toString());
        }

        @PostMapping("/{id}/reject")
        @RequirePermissions(Permissions.CRM__QUOTATION_APPROVE)
        public Map<String, Object> reject(@PathVariable String id, @RequestBody(required = false) Map<String, Object> b) {
            Object r = body(b).get("reason");
            return svc.reject(id, r == null ? null : r.toString());
        }

        // PDF / email under /crm too, so a CRM-only user can print and send the quote they work on.
        @GetMapping("/{id}/pdf")
        @RequirePermissions(Permissions.CRM__QUOTATION_READ)
        public ResponseEntity<byte[]> pdf(@PathVariable String id, @RequestParam(required = false) Boolean images) {
            return ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, "application/pdf")
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"quotation-" + id + ".pdf\"")
                    .body(svc.pdf(id, images));
        }

        @PostMapping("/{id}/email")
        @RequirePermissions(Permissions.CRM__QUOTATION_WRITE)
        public Map<String, Object> email(@PathVariable String id, @RequestBody(required = false) Map<String, Object> b) {
            return svc.email(id, body(b));
        }

        @PostMapping("/{id}/send")
        @RequirePermissions(Permissions.CRM__QUOTATION_WRITE)
        public Map<String, Object> send(@PathVariable String id) {
            return svc.send(id);
        }

        @PostMapping("/{id}/accept")
        @RequirePermissions(Permissions.CRM__QUOTATION_WRITE)
        public Map<String, Object> accept(@PathVariable String id, @RequestBody(required = false) Map<String, Object> b) {
            return svc.accept(id, com.inventoryerp.sales.application.SalesQuotationService.optionalLineIds(b));
        }

        @PostMapping("/{id}/duplicate")
        @ResponseStatus(HttpStatus.CREATED)
        @RequirePermissions(Permissions.CRM__QUOTATION_WRITE)
        public Map<String, Object> duplicate(@PathVariable String id, @RequestBody(required = false) Map<String, Object> b) {
            Object name = b == null ? null : b.get("measurementName");
            return svc.duplicate(id, name == null ? null : name.toString());
        }

        @PostMapping("/resolve-prices")
        @RequirePermissions(Permissions.CRM__QUOTATION_WRITE)
        public Map<String, Object> resolvePrices(@RequestBody(required = false) Map<String, Object> b) {
            return svc.previewPrices(body(b));
        }

        @GetMapping("/{id}/revisions")
        @RequirePermissions(Permissions.CRM__QUOTATION_READ)
        public List<Map<String, Object>> revisions(@PathVariable String id) {
            return svc.revisions(id);
        }

        @PostMapping("/{id}/decline")
        @RequirePermissions(Permissions.CRM__QUOTATION_WRITE)
        public Map<String, Object> decline(@PathVariable String id, @RequestBody(required = false) Map<String, Object> b) {
            // audit fix 7: the lost reason was dropped on this facade
            Object r = body(b).get("reason");
            Object lost = body(b).get("lostReasonId");
            return svc.decline(id, r == null ? null : r.toString(), lost == null ? null : lost.toString());
        }

        @PostMapping("/{id}/cancel")
        @RequirePermissions(Permissions.CRM__QUOTATION_WRITE)
        public Map<String, Object> cancel(@PathVariable String id) {
            return svc.cancel(id);
        }

        @PostMapping("/{id}/revise")
        @RequirePermissions(Permissions.CRM__QUOTATION_WRITE)
        public Map<String, Object> revise(@PathVariable String id) {
            return svc.revise(id);
        }

        @PostMapping("/{id}/convert")
        // converting twice would create two sales documents: the Idempotency-Key is mandatory (production-readiness P1)
        @Idempotent(required = true)
        @RequirePermissions(Permissions.CRM__QUOTATION_CONVERT)
        public Map<String, Object> convert(@PathVariable String id, @RequestBody(required = false) Map<String, Object> b) {
            return svc.convert(id, body(b));
        }
    }

    /** {@code /crm/reports}, {@code /crm/dashboard}, {@code /crm/customers}. */
    @RestController
    @RequestMapping("/crm")
    public static class InsightController {

        private final CrmReportService svc;

        public InsightController(CrmReportService svc) {
            this.svc = svc;
        }

        @GetMapping("/reports")
        @RequirePermissions(Permissions.CRM__REPORT_READ)
        public Map<String, Object> report(@RequestParam Map<String, String> q) {
            return svc.report(q);
        }

        @GetMapping("/dashboard")
        @RequirePermissions(Permissions.CRM__DASHBOARD_READ)
        public Map<String, Object> dashboard(@RequestParam(required = false) String scope) {
            return svc.dashboard(scope);
        }

        @GetMapping("/customers")
        @RequirePermissions(Permissions.CRM__DEAL_READ)
        public Map<String, Object> customers(@RequestParam Map<String, String> q) {
            return svc.customers(q);
        }

        @GetMapping("/customers/{partnerId}")
        @RequirePermissions(Permissions.CRM__DEAL_READ)
        public Map<String, Object> customer(@PathVariable String partnerId) {
            return svc.customer(partnerId);
        }
    }
}
