package com.inventoryerp.crm.application;

import static com.inventoryerp.crm.application.CrmDb.blank;
import static com.inventoryerp.crm.application.CrmDb.org;
import static com.inventoryerp.crm.application.CrmDb.str;
import static com.inventoryerp.crm.application.CrmDb.user;
import static com.inventoryerp.crm.application.CrmMarketingSettingsService.SMS;
import static com.inventoryerp.crm.application.CrmMarketingSettingsService.WHATSAPP;

import com.inventoryerp.crm.application.CrmAudienceService.Person;
import com.inventoryerp.crm.application.CrmAudienceService.Recipient;
import com.inventoryerp.crm.application.CrmMarketingSettingsService.Rules;
import com.inventoryerp.crm.application.MarketingSender.Account;
import com.inventoryerp.crm.application.MarketingSender.Line;
import com.inventoryerp.crm.application.MarketingSender.Outcome;
import com.inventoryerp.crm.application.MarketingSender.Outgoing;
import com.inventoryerp.crm.application.MarketingSender.Result;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.BaseCrudService;
import com.inventoryerp.kernel.notifications.NotificationsService;
import com.inventoryerp.kernel.notifications.NotificationsService.SendInput;
import com.inventoryerp.sales.application.SalesPurchaseHistory;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.EntityJson;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Messages to an audience (ADR-S109). A message is written as a draft, checked, and then sent now or at a time. Starting it
 * writes one {@code CrmMarketingDelivery} per person, once and for good; {@link CrmMarketingDispatcher} hands them out.
 *
 * <p>Whoever sends confirms the number of people they were shown. When more would get it by then, nothing starts.
 */
@Service
public class CrmMarketingMessageService {

    private static final Logger log = LoggerFactory.getLogger(CrmMarketingMessageService.class);

    static final String NOT_FOUND = "Message not found";
    static final int MAX_RECIPIENTS = 20_000;
    /** People found by an audience, reachable or not. */
    private static final int MAX_PEOPLE = 100_000;
    /** A planned message this late is not started by itself any more: an offer of yesterday must not go out today. */
    static final Duration TOO_LATE = Duration.ofHours(6);
    /** Days after a message in which a purchase is counted beside it. */
    static final int PURCHASE_DAYS = 14;

    private static final String SELECT = "SELECT m.*, c.name AS \"campaignName\", a.name AS \"audienceName\", a.kind AS"
            + " \"audienceKind\", COALESCE(NULLIF(trim(concat_ws(' ', u.\"firstName\", u.\"lastName\")), ''), u.email) AS"
            + " \"createdByName\", s.* FROM \"CrmMarketingMessage\" m LEFT JOIN \"CrmCampaign\" c ON c.id = m.\"campaignId\" LEFT"
            + " JOIN \"CrmAudience\" a ON a.id = m.\"audienceId\" LEFT JOIN \"User\" u ON u.id = m.\"createdById\" LEFT JOIN"
            + " LATERAL (" + CrmMarketingMessageService.counts("messageId") + ") s ON true WHERE m.\"organizationId\" = ? AND"
            + " m.\"deletedAt\" IS NULL";

    private final CrmDb db;
    private final CrmAudienceService audiences;
    private final CrmMarketingSettingsService settings;
    private final SalesPurchaseHistory purchases;
    private final NotificationsService notifications;
    private final AuditService audit;
    private final TransactionTemplate tx;

    CrmMarketingMessageService(CrmDb db, CrmAudienceService audiences, CrmMarketingSettingsService settings,
            SalesPurchaseHistory purchases, NotificationsService notifications, AuditService audit,
            PlatformTransactionManager transactions) {
        this.db = db;
        this.audiences = audiences;
        this.settings = settings;
        this.purchases = purchases;
        this.notifications = notifications;
        this.audit = audit;
        this.tx = new TransactionTemplate(transactions);
    }

    /** What became of the deliveries of a message or a follow-up; {@code parent} is the column that names it. */
    static String counts(String parent) {
        return "SELECT count(*) FILTER (WHERE v.status IN ('queued', 'sending')) AS waiting, count(*) FILTER (WHERE v.status"
                + " IN ('sent', 'delivered')) AS sent, count(*) FILTER (WHERE v.status = 'delivered') AS delivered, count(*)"
                + " FILTER (WHERE v.status = 'failed') AS failed, count(*) FILTER (WHERE v.status = 'unknown') AS unknown,"
                + " count(*) FILTER (WHERE v.status = 'skipped') AS skipped, count(*) FILTER (WHERE v.clicks > 0) AS clicked,"
                + " count(*) FILTER (WHERE v.\"optedOutAt\" IS NOT NULL) AS \"optedOut\", sum(v.cost) AS \"smsCost\","
                + " min(v.\"costCurrency\") AS \"smsCostCurrency\" FROM \"CrmMarketingDelivery\" v WHERE v.\"" + parent + "\" = "
                + ("messageId".equals(parent) ? "m" : "f") + ".id";
    }

    // ------------------------------------------------------------------ drafts

    @Transactional(readOnly = true)
    public Map<String, Object> list(Map<String, String> q) {
        StringBuilder where = new StringBuilder();
        List<Object> params = new ArrayList<>(List.of(org()));
        for (String k : List.of("status", "channel", "campaignId")) {
            if (!blank(q.get(k))) {
                where.append(" AND m.\"").append(k).append("\" = ?");
                params.add(q.get(k));
            }
        }
        if (!blank(q.get("q"))) {
            where.append(" AND m.name ILIKE ?");
            params.add("%" + BaseCrudService.escapeLike(q.get("q").trim()) + "%");
        }
        long total = db.count("SELECT count(*) FROM \"CrmMarketingMessage\" m WHERE m.\"organizationId\" = ? AND"
                + " m.\"deletedAt\" IS NULL" + where, params);
        return page(q, total, limit -> db.rows(SELECT + where + " ORDER BY m.\"createdAt\" DESC, m.id" + limit, params));
    }

    /** {@code {data, meta}} for the page asked for. */
    static Map<String, Object> page(Map<String, String> q, long total, java.util.function.Function<String,
            List<Map<String, Object>>> rows) {
        int page = Math.max(1, CrmPipelineService.parseInt(q.get("page"), 1));
        int size = Math.clamp(CrmPipelineService.parseInt(q.get("pageSize"), 25), 1, 100);
        return Obj.of("data", rows.apply(" LIMIT " + size + " OFFSET " + (long) (page - 1) * size), "meta", Obj.of("page",
                page, "pageSize", size, "total", total, "totalPages", Math.max(1, (total + size - 1) / size)));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(String id) {
        Map<String, Object> m = find(id);
        m.put("bought", m.get("startedAt") == null ? null : bought(id));
        m.put("reasons", db.rows("SELECT status, reason, count(*) AS n FROM \"CrmMarketingDelivery\" WHERE \"messageId\" = ?"
                + " AND \"organizationId\" = ? AND reason IS NOT NULL GROUP BY 1, 2 ORDER BY 3 DESC, 2 LIMIT 20", id, org()));
        return m;
    }

    private Map<String, Object> find(String id) {
        List<Map<String, Object>> r = db.rows(SELECT + " AND m.id = ?", org(), id);
        if (r.isEmpty()) {
            throw ApiException.notFound(NOT_FOUND);
        }
        return r.getFirst();
    }

    /**
     * Customers who got the message and bought something from that day on within {@link #PURCHASE_DAYS} days. It says
     * nothing about why they bought.
     */
    private long bought(String id) {
        Map<String, LocalDate> got = new HashMap<>();
        db.rows("SELECT \"partnerId\", min(company_day(\"sentAt\")) AS day FROM \"CrmMarketingDelivery\" WHERE \"messageId\" = ? AND"
                + " \"organizationId\" = ? AND \"partnerId\" IS NOT NULL AND status IN ('sent', 'delivered') GROUP BY 1", id,
                org()).forEach(r -> got.put(str(r.get("partnerId")), (LocalDate) r.get("day")));
        if (got.isEmpty()) {
            return 0;
        }
        Map<String, Set<LocalDate>> days = purchases.days(got.keySet(), Collections.min(got.values()), Collections.max(
                got.values()).plusDays(PURCHASE_DAYS));
        return got.entrySet().stream().filter(e -> days.getOrDefault(e.getKey(), Set.of()).stream().anyMatch(d ->
                !d.isBefore(e.getValue()) && !d.isAfter(e.getValue().plusDays(PURCHASE_DAYS)))).count();
    }

    @Transactional
    public Map<String, Object> save(String id, Map<String, Object> in) {
        Map<String, Object> old = id == null ? null : lock(id);
        if (old != null && !"draft".equals(old.get("status"))) {
            throw ApiException.conflict("Only a draft can be changed");
        }
        Map<String, Object> d = MarketingContent.read(in, old, MarketingText.PLACEHOLDERS);
        if (in.containsKey("name") || old == null) {
            String name = CrmMarketingSettingsService.trimmed(in.get("name"), "name", 120);
            if (name == null) {
                throw ApiException.badRequest("name should not be empty");
            }
            d.put("name", name);
        }
        reference(in, d, "campaignId", "CrmCampaign", CrmCampaignService.NOT_FOUND);
        reference(in, d, "audienceId", "CrmAudience", CrmAudienceService.NOT_FOUND);
        String key = store("CrmMarketingMessage", id, d);
        audit.record(AuditInput.of("CrmMarketingMessage", key, id == null ? "create" : "update", null, d));
        return find(key);
    }

    /** Puts the live row a request names into {@code d}; an empty value clears it. */
    void reference(Map<String, Object> in, Map<String, Object> d, String key, String table, String message) {
        if (in.containsKey(key)) {
            String v = str(in.get(key));
            if (!blank(v) && db.count("SELECT count(*) FROM \"" + table + "\" WHERE id = ? AND \"organizationId\" = ? AND"
                    + " \"deletedAt\" IS NULL", List.of(v, org())) == 0) {
                throw ApiException.notFound(message);
            }
            d.put(key, blank(v) ? null : v);
        }
    }

    /** Inserts or updates a message or a follow-up; {@code templateParams} is JSON. Returns the id. */
    String store(String table, String id, Map<String, Object> d) {
        Map<String, Object> plain = new LinkedHashMap<>(d);
        Object params = plain.remove("templateParams");
        String key = id;
        if (id == null) {
            plain.put("createdById", user());
            key = str(db.insert(table, plain).get("id"));
        } else {
            db.patch(table, id, plain, true);
        }
        if (params != null) {
            db.update("UPDATE \"" + table + "\" SET \"templateParams\" = ?::jsonb WHERE id = ? AND \"organizationId\" = ?",
                    EntityJson.toJson(params), key, org());
        }
        return key;
    }

    private Map<String, Object> lock(String id) {
        Map<String, Object> m = db.row("SELECT * FROM \"CrmMarketingMessage\" WHERE id = ? AND \"organizationId\" = ? AND"
                + " \"deletedAt\" IS NULL FOR UPDATE", id, org());
        if (m == null) {
            throw ApiException.notFound(NOT_FOUND);
        }
        return m;
    }

    @Transactional
    public Map<String, Object> copy(String id) {
        Map<String, Object> m = find(id);
        Map<String, Object> d = new LinkedHashMap<>();
        for (String k : List.of("channel", "campaignId", "audienceId", "subject", "body", "linkUrl", "linkLabel",
                "templateName", "templateLanguage", "templateParams")) {
            d.put(k, m.get(k));
        }
        String name = m.get("name") + " (2)";
        d.put("name", name.length() > 120 ? name.substring(0, 120) : name);
        String key = store("CrmMarketingMessage", null, d);
        audit.record(AuditInput.of("CrmMarketingMessage", key, "create", null, Obj.of("copyOf", id)));
        return find(key);
    }

    @Transactional
    public Map<String, Object> delete(String id) {
        Map<String, Object> m = lock(id);
        if (!"draft".equals(m.get("status"))) {
            throw ApiException.conflict("Only a draft can be deleted; a message that was sent stays as the record of it");
        }
        db.patch("CrmMarketingMessage", id, Obj.of("deletedAt", Instant.now()), true);
        audit.record(AuditInput.of("CrmMarketingMessage", id, "delete", Obj.of("name", m.get("name")), null));
        return Obj.of("id", id, "deleted", true);
    }

    // ------------------------------------------------------------------ check and test

    /** A message with everybody of its audience and what keeps it from going out. */
    private record Prepared(MarketingContent content, Rules rules, List<Recipient> all, List<Recipient> reachable,
            List<String> problems) {}

    private Prepared prepare(Map<String, Object> m) {
        MarketingContent content = MarketingContent.of(m);
        Rules rules = settings.rules();
        List<String> problems = content.missing(rules);
        if (settings.account(content.channel()) == null) {
            problems.add("no_account");
        }
        if (m.get("campaignId") != null && db.count("SELECT count(*) FROM \"CrmCampaign\" WHERE id = ? AND"
                + " \"organizationId\" = ? AND status IN ('draft', 'active') AND \"deletedAt\" IS NULL", List.of(m.get(
                        "campaignId"), org())) == 0) {
            problems.add("campaign_closed");
        }
        Map<String, Object> audience = m.get("audienceId") == null ? null : db.row("SELECT kind, rules FROM \"CrmAudience\""
                + " WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL", m.get("audienceId"), org());
        List<Recipient> all = List.of();
        if (audience == null) {
            problems.add("no_audience");
        } else {
            String kind = str(audience.get("kind"));
            all = audiences.recipients(audiences.people(kind, CrmAudienceService.rules(kind, audience.get("rules"))),
                    content.channel(), rules);
        }
        List<Recipient> reachable = all.stream().filter(r -> r.reason() == null).toList();
        if (audience != null && reachable.isEmpty()) {
            problems.add("nobody");
        }
        if (reachable.size() > MAX_RECIPIENTS || all.size() > MAX_PEOPLE) {
            problems.add("too_many");
        }
        return new Prepared(content, rules, all, reachable, problems);
    }

    private static final Person SOMEBODY = new Person(null, null, "Anna Example", "Anna", "", null, null, "");

    /**
     * What sending would do: how many people it reaches and why not the others, how it reads for the first of them, how
     * many SMS it takes and how many days, and what is still missing.
     */
    @Transactional
    public Map<String, Object> check(String id) {
        Map<String, Object> m = find(id);
        Prepared p = prepare(m);
        String channel = p.content().channel();
        Person first = p.reachable().isEmpty() ? SOMEBODY : p.reachable().getFirst().person();
        Outgoing sample = p.content().render("sample", "", MarketingContent.TEST_TOKEN, first.data(), p.rules());
        int parts = 0;
        int longest = 0;
        if (SMS.equals(channel)) {
            // a real token is longer than the word "test"
            String token = "x".repeat(CrmMarketingDispatcher.TOKEN_LENGTH);
            for (Recipient r : p.reachable()) {
                int n = MarketingText.smsParts(p.content().render("", "", token, r.person().data(), p.rules()).text());
                parts += n;
                longest = Math.max(longest, n);
            }
        }
        int limit = p.rules().limits().get(channel);
        long left = Math.max(0, limit - usedToday(channel));
        int n = p.reachable().size();
        List<String> notes = new ArrayList<>();
        if (p.rules().quiet(LocalTime.now(BusinessZone.get()))) {
            notes.add("quiet_now");
        }
        if (longest > 1) {
            notes.add("long_sms");
        }
        Map<String, Object> account = settings.accounts().stream().filter(a -> channel.equals(a.get("channel"))).findFirst()
                .orElseThrow();
        if (account.get("problem") != null) {
            notes.add("account_problem");
        }
        if (WHATSAPP.equals(channel) && !(account.get("secrets") instanceof List<?> l && l.contains("appSecret"))) {
            notes.add("no_replies");
        }
        return Obj.of("problems", p.problems(), "notes", notes, "recipients", n, "total", p.all().size(), "breakdown",
                CrmAudienceService.breakdown(p.all()), "sample", Obj.of("name", first.name(), "subject", sample.subject(),
                        "text", sample.text(), "html", sample.html()), "smsParts", longest, "smsTotal", parts, "dailyLimit", limit,
                "leftToday", left, "days", n <= left ? 1 : (left > 0 ? 1 : 0) + (n - left + limit - 1) / limit, "quietFrom",
                p.rules().quietFrom().toString(), "quietTo", p.rules().quietTo().toString());
    }

    /** How many messages of {@code channel} left today, by the company's calendar. */
    long usedToday(String channel) {
        return db.count("SELECT count(*) FROM \"CrmMarketingDelivery\" WHERE \"organizationId\" = ? AND channel = ? AND"
                + " (status = 'sending' OR company_between(\"sentAt\", company_today(), company_today() + 1))", List.of(org(),
                        channel));
    }

    /** Sends the message to one address, as the first person of the audience would get it. Its links change nothing. */
    public Map<String, Object> test(String id, Map<String, Object> in) {
        record Ready(Account account, Outgoing message) {}
        Ready ready = tx.execute(s -> {
            Map<String, Object> m = find(id);
            Prepared p = prepare(m);
            p.problems().removeAll(List.of("no_audience", "nobody", "too_many", "campaign_closed"));
            return new Ready(settings.account(p.content().channel()), testMessage(p.content(), p.rules(), p.problems(),
                    p.reachable().isEmpty() ? SOMEBODY.data() : p.reachable().getFirst().person().data(), in));
        });
        return sendTest(ready.account(), ready.message());
    }

    Outgoing testMessage(MarketingContent content, Rules rules, List<String> problems, Map<String, Object> data,
            Map<String, Object> in) {
        if (!problems.isEmpty()) {
            throw ApiException.badRequest(MarketingContent.text(problems.getFirst()));
        }
        String to = MarketingText.address(content.channel(), str(in.get("to")), rules.country());
        if (to == null) {
            throw ApiException.badRequest("email".equals(content.channel()) ? "Enter a valid e-mail address"
                    : "Enter a valid phone number, for example +256772123456");
        }
        if (db.count("SELECT count(*) FROM \"CrmContactPreference\" WHERE \"organizationId\" = ? AND channel = ? AND address"
                + " = ? AND status = 'opted_out'", List.of(org(), content.channel(), to)) > 0) {
            throw ApiException.badRequest("This address has opted out");
        }
        return content.render("test-" + CrmDb.newId(), to, MarketingContent.TEST_TOKEN, data, rules);
    }

    Map<String, Object> sendTest(Account account, Outgoing message) {
        Result r;
        try (Line line = settings.sender(account).open(account)) {
            r = line.send(message);
        }
        boolean sent = r.outcome() == Outcome.SENT;
        boolean broken = r.outcome() == Outcome.BLOCKED || r.outcome() == Outcome.OFFLINE;
        if (sent || broken) {
            settings.note(account.channel(), sent ? null : r.reason());
        }
        return Obj.of("sent", sent, "to", message.to(), "reason", r.reason());
    }

    // ------------------------------------------------------------------ send

    /**
     * Sends the message now or, with {@code scheduledAt}, at that time. {@code recipients} is the number of people the
     * sender was shown.
     */
    @Transactional
    public Map<String, Object> send(String id, Map<String, Object> in) {
        Map<String, Object> m = lock(id);
        if (!"draft".equals(m.get("status"))) {
            throw ApiException.conflict("This message has already been sent or planned");
        }
        Integer confirmed = CrmDb.intOf(in.get("recipients"), "recipients");
        if (confirmed == null) {
            throw ApiException.badRequest("Confirm the number of people the message goes to");
        }
        Prepared p = ready(m, confirmed);
        Instant at = CrmDb.instant(str(in.get("scheduledAt")));
        if (at != null) {
            Instant now = Instant.now();
            if (at.isBefore(now) || at.isAfter(now.plus(Duration.ofDays(366)))) {
                throw ApiException.badRequest("Choose a time from now on, within a year");
            }
            db.patch("CrmMarketingMessage", id, Obj.of("status", "scheduled", "scheduledAt", at, "confirmedRecipients",
                    p.reachable().size(), "startedById", user()), true);
        } else {
            start(id, p, user());
        }
        audit.record(AuditInput.of("CrmMarketingMessage", id, "update", Obj.of("status", "draft"), Obj.of("status",
                at == null ? "sending" : "scheduled", "scheduledAt", at, "recipients", p.reachable().size())));
        return find(id);
    }

    private Prepared ready(Map<String, Object> m, int confirmed) {
        Prepared p = prepare(m);
        if (!p.problems().isEmpty()) {
            throw ApiException.badRequest(MarketingContent.text(p.problems().getFirst()));
        }
        if (p.reachable().size() > confirmed) {
            throw ApiException.conflict("The message would now go to " + p.reachable().size() + " people instead of "
                    + confirmed + "; check it again");
        }
        return p;
    }

    /** Writes one row per person, those who get nothing with the reason, and lets the message go. */
    private void start(String id, Prepared p, String by) {
        insert(p.content().channel(), "messageId", id, p.all(), r -> Obj.of("data", r.person().data()));
        db.patch("CrmMarketingMessage", id, Obj.of("status", "sending", "startedAt", Instant.now(), "startedById", by,
                "confirmedRecipients", p.reachable().size(), "pausedReason", null), true);
    }

    /** One delivery per recipient; {@code more} gives the columns that differ between a message and a follow-up. */
    int insert(String channel, String parent, String parentId, List<Recipient> all, java.util.function.Function<Recipient,
            Map<String, Object>> more) {
        int n = 0;
        for (int i = 0; i < all.size(); i += 1_000) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Recipient r : all.subList(i, Math.min(all.size(), i + 1_000))) {
                Map<String, Object> row = Obj.of("id", CrmDb.newId(), "address", r.address(), "name", r.person().name(),
                        "partnerId", r.person().partnerId(), "dealId", r.person().dealId(), "token",
                        CrmMarketingSettingsService.random(CrmMarketingDispatcher.TOKEN_LENGTH), "status", r.reason() == null
                                ? "queued" : "skipped", "reason", r.reason());
                row.putAll(more.apply(r));
                rows.add(row);
            }
            n += db.update("INSERT INTO \"CrmMarketingDelivery\" (id, \"organizationId\", \"" + parent + "\","
                    + " \"occurrenceKey\", channel, address, name, \"partnerId\", \"dealId\", \"quotationId\", data, token,"
                    + " status, reason) SELECT x.id, ?, ?, x.\"occurrenceKey\", ?, x.address, x.name, x.\"partnerId\","
                    + " x.\"dealId\", x.\"quotationId\", x.data, x.token, x.status, x.reason FROM jsonb_to_recordset(?::jsonb)"
                    + " AS x(id text, \"occurrenceKey\" text, address text, name text, \"partnerId\" text, \"dealId\" text,"
                    + " \"quotationId\" text, data jsonb, token text, status text, reason text) ON CONFLICT DO NOTHING", org(),
                    parentId, channel, EntityJson.toJson(rows));
        }
        return n;
    }

    /** Starts a planned message whose time has come, or holds it when something is not as it was. */
    @Transactional
    public void startPlanned(String id) {
        Map<String, Object> m = db.row("SELECT * FROM \"CrmMarketingMessage\" WHERE id = ? AND \"organizationId\" = ? AND"
                + " status = 'scheduled' AND \"scheduledAt\" <= " + CrmDb.NOW + " FOR UPDATE SKIP LOCKED", id, org());
        if (m == null) {
            return;
        }
        int confirmed = ((Number) m.get("confirmedRecipients")).intValue();
        Prepared p = prepare(m);
        String why = null;
        if (((Instant) m.get("scheduledAt")).isBefore(Instant.now().minus(TOO_LATE))) {
            why = "The planned time passed while the system was not running";
        } else if (!p.problems().isEmpty()) {
            why = MarketingContent.text(p.problems().getFirst());
        } else if (p.reachable().size() > confirmed + confirmed / 10 + 10) {
            why = "The audience has grown from " + confirmed + " to " + p.reachable().size() + " people";
        }
        if (why != null) {
            hold(m, why);
        } else {
            start(id, p, str(m.get("startedById")));
        }
    }

    /** Stops a message by itself, with the reason, and tells whoever started it. */
    void hold(Map<String, Object> m, String why) {
        String id = str(m.get("id"));
        if (db.update("UPDATE \"CrmMarketingMessage\" SET status = 'paused', \"pausedReason\" = ?, \"updatedAt\" = "
                + CrmDb.NOW + " WHERE id = ? AND \"organizationId\" = ? AND status IN ('scheduled', 'sending')", why, id,
                org()) > 0) {
            tell(m, "startedById", "Message on hold: " + m.get("name"), why, "/crm/marketing/messages/" + id);
        }
    }

    /** An in-app note to the person in column {@code who} of a message or follow-up, else to its author. */
    void tell(Map<String, Object> row, String who, String title, String body, String link) {
        String to = str(row.get(who)) != null ? str(row.get(who)) : str(row.get("createdById"));
        if (to == null) {
            return;
        }
        try {
            notifications.send(new SendInput(org(), to, "in_app", "crm", title, body, Obj.of("kind", "crm.marketing", "link",
                    link)));
        } catch (RuntimeException e) {
            log.warn("Marketing notice could not be written: {}", e.toString());
        }
    }

    // ------------------------------------------------------------------ pause, resume, cancel

    @Transactional
    public Map<String, Object> pause(String id) {
        change(id, List.of("sending", "scheduled"), "paused", Obj.of("pausedReason", null));
        return find(id);
    }

    /**
     * Lets a held message go on. One that never started needs the number of people again and starts now, unless its time
     * is still to come.
     */
    @Transactional
    public Map<String, Object> resume(String id, Map<String, Object> in) {
        Map<String, Object> m = lock(id);
        if (!"paused".equals(m.get("status"))) {
            throw ApiException.conflict("Only a message on hold can go on");
        }
        String to = "sending";
        if (m.get("startedAt") != null) {
            if (settings.account(str(m.get("channel"))) == null) {
                throw ApiException.badRequest(MarketingContent.text("no_account"));
            }
            db.patch("CrmMarketingMessage", id, Obj.of("status", to, "pausedReason", null), true);
        } else if (m.get("scheduledAt") instanceof Instant at && at.isAfter(Instant.now())) {
            to = "scheduled";
            db.patch("CrmMarketingMessage", id, Obj.of("status", to, "pausedReason", null), true);
        } else {
            Integer confirmed = CrmDb.intOf(in.get("recipients"), "recipients");
            if (confirmed == null) {
                throw ApiException.badRequest("Confirm the number of people the message goes to");
            }
            start(id, ready(m, confirmed), user());
        }
        audit.record(AuditInput.of("CrmMarketingMessage", id, "update", Obj.of("status", "paused"), Obj.of("status", to)));
        return find(id);
    }

    /** Ends a message for good: whoever has not got it yet will not. One that never started becomes a draft again. */
    @Transactional
    public Map<String, Object> cancel(String id) {
        Map<String, Object> m = lock(id);
        boolean started = m.get("startedAt") != null;
        change(id, List.of("sending", "scheduled", "paused"), started ? "cancelled" : "draft", started ? Obj.of("finishedAt",
                Instant.now(), "pausedReason", null) : Obj.of("scheduledAt", null, "confirmedRecipients", null,
                        "startedById", null, "pausedReason", null));
        db.update("UPDATE \"CrmMarketingDelivery\" SET status = 'cancelled', \"updatedAt\" = " + CrmDb.NOW + " WHERE"
                + " \"messageId\" = ? AND \"organizationId\" = ? AND status = 'queued'", id, org());
        return find(id);
    }

    private void change(String id, List<String> from, String to, Map<String, Object> more) {
        Map<String, Object> m = lock(id);
        if (!from.contains(str(m.get("status")))) {
            throw ApiException.conflict("This is not possible: the message is " + m.get("status"));
        }
        db.patch("CrmMarketingMessage", id, Obj.merge(Obj.of("status", to), more), true);
        audit.record(AuditInput.of("CrmMarketingMessage", id, "update", Obj.of("status", m.get("status")), Obj.of("status",
                to)));
    }

    // ------------------------------------------------------------------ recipients

    /** Who got a message or follow-up, who did not and why; {@code parent} is the column that names it. */
    @Transactional(readOnly = true)
    public Map<String, Object> recipients(String parent, String id, Map<String, String> q) {
        String table = "messageId".equals(parent) ? "CrmMarketingMessage" : "CrmFollowUp";
        db.require(table, id, "messageId".equals(parent) ? NOT_FOUND : CrmFollowUpService.NOT_FOUND);
        StringBuilder where = new StringBuilder(" FROM \"CrmMarketingDelivery\" v WHERE v.\"" + parent + "\" = ? AND"
                + " v.\"organizationId\" = ?");
        List<Object> params = new ArrayList<>(List.of(id, org()));
        if (!blank(q.get("status"))) {
            switch (q.get("status")) {
                case "clicked" -> where.append(" AND v.clicks > 0");
                case "opted_out" -> where.append(" AND v.\"optedOutAt\" IS NOT NULL");
                case "waiting" -> where.append(" AND v.status IN ('queued', 'sending')");
                case "sent" -> where.append(" AND v.status IN ('sent', 'delivered')");
                default -> {
                    where.append(" AND v.status = ?");
                    params.add(q.get("status"));
                }
            }
        }
        if (!blank(q.get("q"))) {
            String like = "%" + BaseCrudService.escapeLike(q.get("q").trim()) + "%";
            where.append(" AND (v.name ILIKE ? OR v.address ILIKE ?)");
            params.add(like);
            params.add(like);
        }
        return page(q, db.count("SELECT count(*)" + where, params), limit -> db.rows("SELECT v.id, v.name, v.address,"
                + " v.\"partnerId\", v.\"dealId\", v.\"quotationId\", v.status, v.reason, v.\"sentAt\", v.\"sentSubject\","
                + " v.\"sentText\", v.clicks, v.\"optedOutAt\", v.cost, v.\"costCurrency\", v.\"createdAt\"" + where
                + " ORDER BY v.\"sentAt\" DESC NULLS LAST, lower(v.name), v.id" + limit, params));
    }
}
