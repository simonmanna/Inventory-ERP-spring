package com.inventoryerp.crm.application;

import static com.inventoryerp.crm.application.CrmDb.blank;
import static com.inventoryerp.crm.application.CrmDb.org;
import static com.inventoryerp.crm.application.CrmDb.str;
import static com.inventoryerp.crm.application.CrmDb.user;

import com.inventoryerp.crm.application.CrmAudienceService.Person;
import com.inventoryerp.crm.application.CrmAudienceService.Recipient;
import com.inventoryerp.crm.application.CrmMarketingSettingsService.Rules;
import com.inventoryerp.crm.application.MarketingSender.Account;
import com.inventoryerp.crm.application.MarketingSender.Outgoing;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.sales.application.SalesPurchaseHistory;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Follow-ups (ADR-S109): a message that goes out by itself a number of days after a customer was entered, bought for the
 * last time, or was sent a quotation that is still open. Each occasion is written to once, never again. Only what becomes
 * due after the follow-up was switched on counts, and not longer than {@link #WINDOW} ago.
 *
 * <p>When more people than {@code maxPerDay} are due in one day the follow-up switches itself off and tells its owner: a list
 * of customers read in from a file must not write to all of them.
 */
@Service
public class CrmFollowUpService {

    static final String NOT_FOUND = "Follow-up not found";
    static final String NEW_CUSTOMER = "new_customer";
    static final String NO_PURCHASE = "no_purchase";
    static final String OPEN_QUOTATION = "open_quotation";
    static final List<String> TRIGGERS = List.of(NEW_CUSTOMER, NO_PURCHASE, OPEN_QUOTATION);
    /** How long something that became due while the system was not running is still made up for. */
    static final Duration WINDOW = Duration.ofDays(7);
    private static final int PREVIEW_DAYS = 30;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);

    private static final String SELECT = "SELECT f.*, c.name AS \"campaignName\", a.name AS \"audienceName\","
            + " COALESCE(NULLIF(trim(concat_ws(' ', u.\"firstName\", u.\"lastName\")), ''), u.email) AS \"createdByName\", s.*"
            + " FROM \"CrmFollowUp\" f LEFT JOIN \"CrmCampaign\" c ON c.id = f.\"campaignId\" LEFT JOIN \"CrmAudience\" a ON a.id"
            + " = f.\"audienceId\" LEFT JOIN \"User\" u ON u.id = f.\"createdById\" LEFT JOIN LATERAL ("
            + CrmMarketingMessageService.counts("followUpId") + ") s ON true WHERE f.\"organizationId\" = ? AND"
            + " f.\"deletedAt\" IS NULL";

    private final CrmDb db;
    private final CrmMarketingMessageService messages;
    private final CrmAudienceService audiences;
    private final CrmMarketingSettingsService settings;
    private final SalesPurchaseHistory purchases;
    private final AuditService audit;
    private final TransactionTemplate tx;

    CrmFollowUpService(CrmDb db, CrmMarketingMessageService messages, CrmAudienceService audiences,
            CrmMarketingSettingsService settings, SalesPurchaseHistory purchases, AuditService audit,
            PlatformTransactionManager transactions) {
        this.db = db;
        this.messages = messages;
        this.audiences = audiences;
        this.settings = settings;
        this.purchases = purchases;
        this.audit = audit;
        this.tx = new TransactionTemplate(transactions);
    }

    // ------------------------------------------------------------------ rules

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        return db.rows(SELECT + " ORDER BY f.\"isActive\" DESC, lower(f.name), f.id", org());
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(String id) {
        List<Map<String, Object>> r = db.rows(SELECT + " AND f.id = ?", org(), id);
        if (r.isEmpty()) {
            throw ApiException.notFound(NOT_FOUND);
        }
        return r.getFirst();
    }

    private Map<String, Object> lock(String id) {
        Map<String, Object> f = db.row("SELECT * FROM \"CrmFollowUp\" WHERE id = ? AND \"organizationId\" = ? AND"
                + " \"deletedAt\" IS NULL FOR UPDATE", id, org());
        if (f == null) {
            throw ApiException.notFound(NOT_FOUND);
        }
        return f;
    }

    private static List<String> placeholders(String trigger) {
        List<String> out = new ArrayList<>(MarketingText.PLACEHOLDERS);
        if (OPEN_QUOTATION.equals(trigger)) {
            out.addAll(MarketingText.QUOTATION_PLACEHOLDERS);
        }
        return out;
    }

    @Transactional
    public Map<String, Object> save(String id, Map<String, Object> in) {
        Map<String, Object> old = id == null ? null : lock(id);
        if (old != null && Boolean.TRUE.equals(old.get("isActive"))) {
            throw ApiException.conflict("Switch the follow-up off to change it");
        }
        String trigger = in.containsKey("trigger") || old == null ? CrmCampaignService.oneOf(in.get("trigger"), "trigger",
                TRIGGERS) : str(old.get("trigger"));
        Map<String, Object> d = MarketingContent.read(in, old, placeholders(trigger));
        d.put("trigger", trigger);
        if (in.containsKey("name") || old == null) {
            String name = CrmMarketingSettingsService.trimmed(in.get("name"), "name", 120);
            if (name == null) {
                throw ApiException.badRequest("name should not be empty");
            }
            d.put("name", name);
        }
        if (in.containsKey("days") || old == null) {
            Integer days = CrmDb.intOf(in.get("days"), "days");
            int least = NEW_CUSTOMER.equals(trigger) ? 0 : 1;
            if (days == null || days < least || days > 730) {
                throw ApiException.badRequest("days must be between " + least + " and 730");
            }
            d.put("days", days);
        }
        if (in.containsKey("maxPerDay")) {
            Integer max = CrmDb.intOf(in.get("maxPerDay"), "maxPerDay");
            if (max == null || max < 1 || max > 10_000) {
                throw ApiException.badRequest("maxPerDay must be between 1 and 10000");
            }
            d.put("maxPerDay", max);
        }
        messages.reference(in, d, "campaignId", "CrmCampaign", CrmCampaignService.NOT_FOUND);
        messages.reference(in, d, "audienceId", "CrmAudience", CrmAudienceService.NOT_FOUND);
        if (d.get("audienceId") != null && !CrmAudienceService.CUSTOMERS.equals(audiences.get(str(d.get("audienceId"))).get(
                "kind"))) {
            throw ApiException.badRequest("A follow-up takes an audience of customers");
        }
        String key = messages.store("CrmFollowUp", id, d);
        audit.record(AuditInput.of("CrmFollowUp", key, id == null ? "create" : "update", null, d));
        return get(key);
    }

    @Transactional
    public Map<String, Object> delete(String id) {
        Map<String, Object> f = lock(id);
        if (Boolean.TRUE.equals(f.get("isActive"))) {
            throw ApiException.conflict("Switch the follow-up off to delete it");
        }
        db.patch("CrmFollowUp", id, Obj.of("deletedAt", Instant.now(), "audienceId", null), true);
        audit.record(AuditInput.of("CrmFollowUp", id, "delete", Obj.of("name", f.get("name")), null));
        return Obj.of("id", id, "deleted", true);
    }

    private List<String> problems(Map<String, Object> f, Rules rules) {
        MarketingContent content = MarketingContent.of(f);
        List<String> out = content.missing(rules);
        if (settings.account(content.channel()) == null) {
            out.add("no_account");
        }
        if (f.get("campaignId") != null && db.count("SELECT count(*) FROM \"CrmCampaign\" WHERE id = ? AND"
                + " \"organizationId\" = ? AND status IN ('draft', 'active') AND \"deletedAt\" IS NULL", List.of(f.get(
                        "campaignId"), org())) == 0) {
            out.add("campaign_closed");
        }
        return out;
    }

    @Transactional
    public Map<String, Object> activate(String id) {
        Map<String, Object> f = lock(id);
        if (Boolean.TRUE.equals(f.get("isActive"))) {
            return get(id);
        }
        List<String> problems = problems(f, settings.rules());
        if (!problems.isEmpty()) {
            throw ApiException.badRequest(MarketingContent.text(problems.getFirst()));
        }
        db.patch("CrmFollowUp", id, Obj.of("isActive", true, "activeSince", Instant.now(), "activatedById", user(),
                "pausedReason", null, "lastRunAt", null), true);
        audit.record(AuditInput.of("CrmFollowUp", id, "update", Obj.of("isActive", false), Obj.of("isActive", true)));
        return get(id);
    }

    /** Switches it off; what was still waiting to go out does not. */
    @Transactional
    public Map<String, Object> deactivate(String id) {
        Map<String, Object> f = lock(id);
        db.patch("CrmFollowUp", id, Obj.of("isActive", false, "pausedReason", null), true);
        db.update("UPDATE \"CrmMarketingDelivery\" SET status = 'cancelled', \"updatedAt\" = " + CrmDb.NOW + " WHERE"
                + " \"followUpId\" = ? AND \"organizationId\" = ? AND status = 'queued'", id, org());
        if (Boolean.TRUE.equals(f.get("isActive"))) {
            audit.record(AuditInput.of("CrmFollowUp", id, "update", Obj.of("isActive", true), Obj.of("isActive", false)));
        }
        return get(id);
    }

    /** Switches it off by itself, with the reason, and tells whoever switched it on. What waits stays for when it goes on. */
    void hold(Map<String, Object> f, String why) {
        String id = str(f.get("id"));
        if (db.update("UPDATE \"CrmFollowUp\" SET \"isActive\" = false, \"pausedReason\" = ?, \"updatedAt\" = " + CrmDb.NOW
                + " WHERE id = ? AND \"organizationId\" = ? AND \"isActive\"", why, id, org()) > 0) {
            messages.tell(f, "activatedById", "Follow-up switched off: " + f.get("name"), why, "/crm/marketing/follow-ups");
        }
    }

    public Map<String, Object> test(String id, Map<String, Object> in) {
        record Ready(Account account, Outgoing message) {}
        Ready ready = tx.execute(s -> {
            Map<String, Object> f = get(id);
            Rules rules = settings.rules();
            List<String> problems = problems(f, rules);
            problems.remove("campaign_closed");
            return new Ready(settings.account(str(f.get("channel"))), messages.testMessage(MarketingContent.of(f), rules,
                    problems, Obj.of("first_name", "Anna", "name", "Anna Example", "company", "", "salesperson", "",
                            "quotation_number", "QUO-0001", "quotation_total", "100,000", "quotation_valid_until",
                            BusinessZone.today().plusDays(7).format(DAY)), in));
        });
        return messages.sendTest(ready.account(), ready.message());
    }

    // ------------------------------------------------------------------ who is due

    /** Somebody a follow-up is due for. */
    private record Due(Person person, String key, String quotationId, Map<String, Object> data) {}

    /** How many people it would have written to in the last {@link #PREVIEW_DAYS} days, and how it reads. */
    @Transactional
    public Map<String, Object> preview(String id) {
        Map<String, Object> f = get(id);
        Rules rules = settings.rules();
        MarketingContent content = MarketingContent.of(f);
        Instant now = Instant.now();
        List<Due> due = due(f, now.minus(Duration.ofDays(PREVIEW_DAYS)), now, false);
        List<Recipient> all = audiences.recipients(due.stream().map(Due::person).toList(), content.channel(), rules);
        Map<String, Object> data = due.isEmpty() ? Obj.of("first_name", "Anna", "name", "Anna Example") : due.getFirst().data();
        Outgoing sample = content.render("", "", MarketingContent.TEST_TOKEN, data, rules);
        return Obj.of("problems", problems(f, rules), "days", PREVIEW_DAYS, "total", all.size(), "breakdown",
                CrmAudienceService.breakdown(all), "sample", Obj.of("name", data.get("name"), "subject", sample.subject(),
                        "text", sample.text(), "html", sample.html()));
    }

    /** What became due after {@code from} and until {@code to}; with {@code fresh} only what was not written to yet. */
    private List<Due> due(Map<String, Object> f, Instant from, Instant to, boolean fresh) {
        long days = ((Number) f.get("days")).longValue();
        Duration ago = Duration.ofDays(days);
        String trigger = str(f.get("trigger"));
        List<Map<String, Object>> rows = switch (trigger) {
            case NEW_CUSTOMER -> db.rows("SELECT p.id AS \"partnerId\", 'customer:' || p.id AS key FROM \"Partner\" p WHERE"
                    + " p.\"organizationId\" = ? AND p.\"createdAt\" > ? AND p.\"createdAt\" <= ? ORDER BY key", org(), from.minus(
                            ago), to.minus(ago));
            case NO_PURCHASE -> {
                LocalDate first = BusinessZone.day(from).minusDays(days);
                LocalDate last = BusinessZone.day(to).minusDays(days);
                yield purchases.visits(null).entrySet().stream().filter(v -> !v.getValue().last().isBefore(first)
                        && !v.getValue().last().isAfter(last)).sorted(Map.Entry.comparingByKey()).map(v -> Obj.of("partnerId",
                                v.getKey(), "key", "purchase:" + v.getKey() + ":" + v.getValue().last())).toList();
            }
            default -> db.rows("SELECT q.\"partnerId\", 'quotation:' || q.id || ':' || q.revision AS key, q.id AS"
                    + " \"quotationId\", q.number, q.total, q.\"currencyCode\", q.\"validUntil\", c.\"firstName\", c.\"lastName\","
                    + " c.email, c.phone FROM \"SalesQuotation\" q LEFT JOIN \"Contact\" c ON c.id = q.\"contactId\" AND"
                    + " c.\"deletedAt\" IS NULL WHERE q.\"organizationId\" = ? AND " + OPEN_QUOTE + " AND q.\"sentAt\" > ? AND"
                    + " q.\"sentAt\" <= ? ORDER BY key", org(), from.minus(ago), to.minus(ago));
        };
        if (fresh && !rows.isEmpty()) {
            Set<String> written = db.rows("SELECT \"occurrenceKey\" AS key FROM \"CrmMarketingDelivery\" WHERE \"followUpId\" = ?"
                    + " AND \"occurrenceKey\" = ANY(?::text[])", f.get("id"), rows.stream().map(r -> str(r.get("key"))).toList())
                    .stream().map(r -> str(r.get("key"))).collect(Collectors.toSet());
            rows = rows.stream().filter(r -> !written.contains(str(r.get("key")))).toList();
        }
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<String, Person> people = people(f, rows.stream().map(r -> str(r.get("partnerId"))).collect(Collectors.toSet()));
        List<Due> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Person p = people.get(str(r.get("partnerId")));
            if (p == null) {
                continue; // not a customer to write to, or not of the audience
            }
            Person to1 = OPEN_QUOTATION.equals(trigger) ? contact(p, r) : p;
            // a person of their own per occasion: two quotations of one customer are two
            Person person = new Person(to1.partnerId(), null, to1.name(), to1.firstName(), to1.company(), to1.email(),
                    to1.phone(), to1.salesperson());
            Map<String, Object> data = person.data();
            if (OPEN_QUOTATION.equals(trigger)) {
                data.put("quotation_number", r.get("number"));
                data.put("quotation_total", amount(CrmDb.dec(r.get("total")), str(r.get("currencyCode"))));
                data.put("quotation_valid_until", r.get("validUntil") instanceof LocalDate d ? d.format(DAY) : "");
            }
            out.add(new Due(person, str(r.get("key")), str(r.get("quotationId")), data));
        }
        return out;
    }

    private static final String OPEN_QUOTE = "q.status = 'sent' AND q.\"convertedId\" IS NULL AND q.\"deletedAt\" IS NULL AND"
            + " (q.\"validUntil\" IS NULL OR q.\"validUntil\" >= company_today())";

    private Map<String, Person> people(Map<String, Object> f, Set<String> ids) {
        List<Person> found;
        if (f.get("audienceId") == null) {
            found = audiences.people(CrmAudienceService.CUSTOMERS, Obj.of("includeIds", ids));
        } else {
            found = audiences.people(CrmAudienceService.CUSTOMERS, CrmAudienceService.rules(CrmAudienceService.CUSTOMERS,
                    audiences.get(str(f.get("audienceId"))).get("rules")));
        }
        return found.stream().filter(p -> ids.contains(p.partnerId())).collect(Collectors.toMap(Person::partnerId, p -> p,
                (a, b) -> a));
    }

    /** The person the quotation was addressed to, where it names one. */
    private static Person contact(Person p, Map<String, Object> r) {
        String first = str(r.get("firstName"));
        if (blank(first)) {
            return p;
        }
        String last = str(r.get("lastName"));
        return new Person(p.partnerId(), null, blank(last) ? first.trim() : first.trim() + " " + last.trim(), first.trim(),
                p.company(), blank(str(r.get("email"))) ? p.email() : str(r.get("email")), blank(str(r.get("phone")))
                        ? p.phone() : str(r.get("phone")), p.salesperson());
    }

    private static String amount(BigDecimal v, String currency) {
        BigDecimal n = v.stripTrailingZeros();
        return String.format(Locale.ENGLISH, "%,." + (n.scale() > 0 ? 2 : 0) + "f %s", n, currency);
    }

    /** Is the reason for a waiting follow-up still there? A quotation may have been accepted, a customer have come back. */
    boolean stillDue(Map<String, Object> f, Map<String, Object> delivery) {
        String partner = str(delivery.get("partnerId"));
        if (db.count("SELECT count(*) FROM \"Partner\" p WHERE p.id = ? AND p.\"organizationId\" = ? AND "
                + CrmAudienceService.writable("p"), List.of(partner, org())) == 0) {
            return false;
        }
        String key = str(delivery.get("occurrenceKey"));
        return switch (str(f.get("trigger"))) {
            case NO_PURCHASE -> purchases.days(List.of(partner), LocalDate.parse(key.substring(key.lastIndexOf(':') + 1))
                    .plusDays(1), SalesPurchaseHistory.NEVER).isEmpty();
            case OPEN_QUOTATION -> db.count("SELECT count(*) FROM \"SalesQuotation\" q WHERE q.id = ? AND"
                    + " q.\"organizationId\" = ? AND q.revision::text = ? AND " + OPEN_QUOTE, List.of(delivery.get(
                            "quotationId"), org(), key.substring(key.lastIndexOf(':') + 1))) > 0;
            default -> true;
        };
    }

    // ------------------------------------------------------------------ run

    /** Puts what has become due for a follow-up in the queue; returns how many. */
    public int run(String id) {
        Integer n = tx.execute(s -> {
            Map<String, Object> f = db.row("SELECT * FROM \"CrmFollowUp\" WHERE id = ? AND \"organizationId\" = ? AND"
                    + " \"isActive\" AND \"deletedAt\" IS NULL FOR UPDATE SKIP LOCKED", id, org());
            if (f == null) {
                return 0;
            }
            Instant now = Instant.now();
            // purchases are counted by the day, so once a day is enough
            if (NO_PURCHASE.equals(f.get("trigger")) && f.get("lastRunAt") instanceof Instant last && BusinessZone.day(last)
                    .equals(BusinessZone.day(now))) {
                return 0;
            }
            Instant from = now.minus(WINDOW);
            if (((Instant) f.get("activeSince")).isAfter(from)) {
                from = (Instant) f.get("activeSince");
            }
            List<Due> due = due(f, from, now, true);
            db.update("UPDATE \"CrmFollowUp\" SET \"lastRunAt\" = " + CrmDb.NOW + " WHERE id = ?", id);
            if (due.isEmpty()) {
                return 0;
            }
            String channel = str(f.get("channel"));
            Map<Person, Due> of = new IdentityHashMap<>();
            due.forEach(d -> of.put(d.person(), d));
            List<Recipient> all = audiences.recipients(due.stream().map(Due::person).toList(), channel, settings.rules());
            long fresh = all.stream().filter(r -> r.reason() == null).count();
            long today = db.count("SELECT count(*) FROM \"CrmMarketingDelivery\" WHERE \"followUpId\" = ? AND status <>"
                    + " 'skipped' AND company_between(\"createdAt\", company_today(), company_today() + 1)", List.of(id));
            int max = ((Number) f.get("maxPerDay")).intValue();
            if (today + fresh > max) {
                hold(f, (today + fresh) + " people were due today, more than the " + max + " allowed; nobody of them was"
                        + " written to");
                return 0;
            }
            messages.insert(channel, "followUpId", id, all, r -> {
                Due d = of.get(r.person());
                Map<String, Object> more = new LinkedHashMap<>();
                more.put("occurrenceKey", d.key());
                more.put("quotationId", d.quotationId());
                more.put("data", d.data());
                return more;
            });
            return (int) fresh;
        });
        return n == null ? 0 : n;
    }
}
