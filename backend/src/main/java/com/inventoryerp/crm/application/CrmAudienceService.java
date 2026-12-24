package com.inventoryerp.crm.application;

import static com.inventoryerp.crm.application.CrmDb.blank;
import static com.inventoryerp.crm.application.CrmDb.org;
import static com.inventoryerp.crm.application.CrmDb.str;
import static com.inventoryerp.crm.application.CrmDb.strings;
import static com.inventoryerp.crm.application.CrmDb.user;

import com.inventoryerp.crm.application.CrmMarketingSettingsService.Rules;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.sales.application.SalesPurchaseHistory;
import com.inventoryerp.sales.application.SalesPurchaseHistory.Visits;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.EntityJson;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Audiences (ADR-S109): who a message goes to, as rules over the customers or the leads that are worked out each time the
 * audience is used. The walk-in customer and everybody inactive, deleted or merged is never part of one. Purchases are those
 * of the sales reports ({@link SalesPurchaseHistory}).
 *
 * <p>People picked by hand ({@code includeIds}) come on top of the rules; without any rule they are the whole audience.
 * {@code excludeIds} always wins.
 */
@Service
public class CrmAudienceService {

    static final String CUSTOMERS = "customers";
    static final String LEADS = "leads";
    static final String NOT_FOUND = "Audience not found";
    private static final int SAMPLE = 10;
    private static final int MAX_LIST = 1_000;
    private static final int MAX_DAYS = 3_650;

    /** Rules that take a list of values: key → column. */
    private static final Map<String, String> CUSTOMER_LISTS = Map.of("customerTypes", "p.\"customerType\"", "categoryIds",
            "p.\"categoryId\"", "branchIds", "p.\"homeBranchId\"", "salespersonIds", "p.\"salespersonId\"", "levels",
            "p.\"membershipLevel\"");
    private static final Map<String, String> LEAD_LISTS = Map.of("kinds", "d.kind", "statuses", "d.status", "stageIds",
            "d.\"stageId\"", "sourceIds", "d.\"sourceId\"", "campaignIds", "d.\"campaignId\"", "ownerIds", "d.\"ownerId\"",
            "teamIds", "d.\"teamId\"", "lostReasonIds", "d.\"lostReasonId\"");
    private static final Set<String> PICKED = Set.of("includeIds", "excludeIds");
    private static final Set<String> CUSTOMER_OTHER = Set.of("districts", "productIds", "productCategoryIds",
            "productDays", "newWithinDays", "boughtWithinDays", "notBoughtForDays", "neverBought", "spentMin", "spentMax",
            "salesMin", "salesMax", "periodDays");
    private static final Set<String> LEAD_OTHER = Set.of("tagIds", "createdWithinDays", "createdBeforeDays");
    private static final Set<String> LISTS = Set.of("districts", "productIds", "productCategoryIds", "tagIds",
            "includeIds", "excludeIds");

    /** A person of an audience, with what a message needs to know about them. */
    record Person(String partnerId, String dealId, String name, String firstName, String company, String email, String phone,
            String salesperson) {

        /** The address of {@code channel} in stored form, or null. */
        String address(String channel, String country) {
            return MarketingText.address(channel, CrmMarketingSettingsService.EMAIL.equals(channel) ? email : phone, country);
        }

        Map<String, Object> data() {
            return Obj.of("first_name", firstName, "name", name, "company", company, "salesperson", salesperson);
        }
    }

    /** Why somebody of the audience gets nothing. */
    static final String NO_ADDRESS = "no_address";
    static final String DUPLICATE = "duplicate";
    static final String OPTED_OUT = "opted_out";
    static final String NO_CONSENT = "no_consent";

    /** A person with the address a message would go to, or the reason why it would not. */
    record Recipient(Person person, String address, String reason) {}

    private final CrmDb db;
    private final SalesPurchaseHistory purchases;
    private final CrmMarketingSettingsService settings;
    private final AuditService audit;

    public CrmAudienceService(CrmDb db, SalesPurchaseHistory purchases, CrmMarketingSettingsService settings,
            AuditService audit) {
        this.db = db;
        this.purchases = purchases;
        this.settings = settings;
        this.audit = audit;
    }

    // ------------------------------------------------------------------ stored audiences

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        return db.rows("SELECT a.*, (SELECT count(*) FROM \"CrmMarketingMessage\" m WHERE m.\"audienceId\" = a.id AND"
                + " m.\"deletedAt\" IS NULL) AS messages, (SELECT count(*) FROM \"CrmFollowUp\" f WHERE f.\"audienceId\" = a.id"
                + " AND f.\"deletedAt\" IS NULL) AS \"followUps\" FROM \"CrmAudience\" a WHERE a.\"organizationId\" = ? AND"
                + " a.\"deletedAt\" IS NULL ORDER BY lower(a.name)", org());
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(String id) {
        Map<String, Object> a = db.row("SELECT * FROM \"CrmAudience\" WHERE id = ? AND \"organizationId\" = ? AND"
                + " \"deletedAt\" IS NULL", id, org());
        if (a == null) {
            throw ApiException.notFound(NOT_FOUND);
        }
        return a;
    }

    /** An audience with the names of the products and people its rules point to ({@code names}: id → name). */
    @Transactional(readOnly = true)
    public Map<String, Object> detail(String id) {
        Map<String, Object> a = get(id);
        String kind = str(a.get("kind"));
        Map<String, Object> rules = rules(kind, a.get("rules"));
        Map<String, Object> names = new LinkedHashMap<>();
        List<String> people = new ArrayList<>(strings(rules.get("includeIds")));
        people.addAll(strings(rules.get("excludeIds")));
        names("Product", strings(rules.get("productIds")), names);
        names(LEADS.equals(kind) ? "Deal" : "Partner", people, names);
        a.put("names", names);
        return a;
    }

    private void names(String table, List<String> ids, Map<String, Object> out) {
        if (!ids.isEmpty()) {
            db.rows("SELECT id, name FROM \"" + table + "\" WHERE \"organizationId\" = ? AND id = ANY(?::text[])", org(), ids)
                    .forEach(r -> out.put(str(r.get("id")), r.get("name")));
        }
    }

    @Transactional
    public Map<String, Object> save(String id, Map<String, Object> in) {
        Map<String, Object> old = id == null ? null : get(id);
        String name = in.containsKey("name") || old == null ? CrmMarketingSettingsService.trimmed(in.get("name"), "name", 120)
                : str(old.get("name"));
        if (name == null) {
            throw ApiException.badRequest("name should not be empty");
        }
        String kind = in.containsKey("kind") || old == null ? kind(in.get("kind")) : str(old.get("kind"));
        Map<String, Object> rules = in.containsKey("rules") || old == null ? rules(kind, in.get("rules"))
                : rules(kind, old.get("rules"));
        String description = in.containsKey("description") || old == null ? CrmMarketingSettingsService.trimmed(in.get(
                "description"), "description", 500) : str(old.get("description"));
        if (db.count("SELECT count(*) FROM \"CrmAudience\" WHERE \"organizationId\" = ? AND lower(name) = lower(?) AND"
                + " \"deletedAt\" IS NULL AND id <> ?", List.of(org(), name, id == null ? "" : id)) > 0) {
            throw ApiException.conflict("There is already an audience with this name");
        }
        String key = id == null ? CrmDb.newId() : id;
        if (id == null) {
            db.update("INSERT INTO \"CrmAudience\" (id, \"organizationId\", name, description, kind, rules, \"createdById\")"
                    + " VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)", key, org(), name, description, kind, EntityJson.toJson(rules),
                    user());
        } else {
            db.update("UPDATE \"CrmAudience\" SET name = ?, description = ?, kind = ?, rules = ?::jsonb, \"updatedAt\" = "
                    + CrmDb.NOW + " WHERE id = ? AND \"organizationId\" = ?", name, description, kind,
                    EntityJson.toJson(rules), id, org());
        }
        audit.record(AuditInput.of("CrmAudience", key, id == null ? "create" : "update", old == null ? null : Obj.of("name",
                old.get("name"), "kind", old.get("kind"), "rules", old.get("rules")), Obj.of("name", name, "kind", kind,
                        "rules", rules)));
        return get(key);
    }

    @Transactional
    public Map<String, Object> delete(String id) {
        get(id);
        if (db.count("SELECT (SELECT count(*) FROM \"CrmMarketingMessage\" WHERE \"audienceId\" = ? AND \"deletedAt\" IS NULL"
                + " AND status IN ('scheduled', 'sending', 'paused')) + (SELECT count(*) FROM \"CrmFollowUp\" WHERE"
                + " \"audienceId\" = ? AND \"deletedAt\" IS NULL)", List.of(id, id)) > 0) {
            throw ApiException.conflict("This audience is used by a message that is being sent or by a follow-up");
        }
        db.patch("CrmAudience", id, Obj.of("deletedAt", java.time.Instant.now()), true);
        audit.record(AuditInput.of("CrmAudience", id, "delete"));
        return Obj.of("id", id, "deleted", true);
    }

    /** Values to choose from that are not in the CRM lookups: types, categories, districts, branches and levels in use. */
    @Transactional(readOnly = true)
    public Map<String, Object> lookups() {
        String in = " FROM \"Partner\" WHERE \"organizationId\" = ? AND \"isCustomer\" AND \"deletedAt\" IS NULL AND ";
        return Obj.of(
                "customerTypes", db.rows("SELECT \"customerType\" AS id, count(*) AS n" + in + "\"customerType\" IS NOT NULL"
                        + " GROUP BY 1 ORDER BY 1", org()),
                "districts", db.rows("SELECT min(trim(district)) AS id, count(*) AS n" + in + "trim(district) <> '' GROUP BY"
                        + " lower(trim(district)) ORDER BY 1", org()),
                "levels", db.rows("SELECT \"membershipLevel\" AS id, count(*) AS n" + in + "\"membershipLevel\" <> '' GROUP BY 1"
                        + " ORDER BY 1", org()),
                "categories", db.rows("SELECT id, name FROM \"PartnerCategory\" WHERE \"organizationId\" = ? AND \"deletedAt\""
                        + " IS NULL ORDER BY name", org()),
                "branches", db.rows("SELECT id, name FROM \"Branch\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL"
                        + " ORDER BY name", org()),
                "productCategories", db.rows("SELECT id, name FROM \"ProductCategory\" WHERE \"organizationId\" = ? AND"
                        + " \"deletedAt\" IS NULL ORDER BY name", org()));
    }

    // ------------------------------------------------------------------ rules

    static String kind(Object v) {
        String k = str(v);
        if (!CUSTOMERS.equals(k) && !LEADS.equals(k)) {
            throw ApiException.badRequest("kind must be one of: customers, leads");
        }
        return k;
    }

    /** The rules with their values checked; an unknown one is refused, because it would widen the audience unseen. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> rules(String kind, Object given) {
        Object raw = EntityJson.plain(given);
        if (raw != null && !(raw instanceof Map<?, ?>)) {
            throw ApiException.badRequest("rules must be an object");
        }
        boolean customers = CUSTOMERS.equals(kind);
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : ((Map<String, Object>) (raw == null ? Map.of() : raw)).entrySet()) {
            String k = e.getKey();
            Object v = e.getValue();
            if (v == null || v instanceof String s && s.isBlank() || v instanceof List<?> l && l.isEmpty()
                    || Boolean.FALSE.equals(v)) {
                continue;
            }
            boolean list = LISTS.contains(k) || (customers ? CUSTOMER_LISTS : LEAD_LISTS).containsKey(k);
            if (!PICKED.contains(k) && !(customers ? CUSTOMER_LISTS : LEAD_LISTS).containsKey(k)
                    && !(customers ? CUSTOMER_OTHER : LEAD_OTHER).contains(k)) {
                throw ApiException.badRequest("Unknown rule for " + kind + ": " + k);
            }
            if (list) {
                List<String> values = strings(v).stream().map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
                if (values.size() > MAX_LIST) {
                    throw ApiException.badRequest(k + " takes at most " + MAX_LIST + " values");
                }
                out.put(k, values);
            } else if ("neverBought".equals(k)) {
                out.put(k, true);
            } else if ("spentMin".equals(k) || "spentMax".equals(k)) {
                BigDecimal amount = CrmDb.dec(v, k);
                if (amount.signum() < 0 || amount.precision() - amount.scale() > 14) {
                    throw ApiException.badRequest(k + " is out of range");
                }
                out.put(k, amount);
            } else {
                Integer n = CrmDb.intOf(v, k);
                boolean count = k.startsWith("sales");
                if (n < (count ? 0 : 1) || n > (count ? 1_000_000 : MAX_DAYS)) {
                    throw ApiException.badRequest(k + " must be between " + (count ? "0 and 1000000" : "1 and " + MAX_DAYS));
                }
                out.put(k, n);
            }
        }
        if (out.containsKey("neverBought") && (out.containsKey("boughtWithinDays") || out.containsKey("notBoughtForDays"))) {
            throw ApiException.badRequest("\"Never bought\" cannot be combined with the time of the last purchase");
        }
        return out;
    }

    /** The conditions of a WHERE with their parameters. */
    private static final class Sql {
        private final StringBuilder where = new StringBuilder();
        private final List<Object> params = new ArrayList<>();

        void and(String condition, Object... values) {
            where.append(" AND ").append(condition);
            params.addAll(Arrays.asList(values));
        }
    }

    private static final String NAME_OF_USER = "COALESCE(NULLIF(trim(concat_ws(' ', u.\"firstName\", u.\"lastName\")), ''),"
            + " u.email)";

    /** Everybody in the audience, by name. */
    List<Person> people(String kind, Map<String, Object> rules) {
        return CUSTOMERS.equals(kind) ? customers(rules) : leads(rules);
    }

    /** Is a customer somebody to write to at all? */
    static String writable(String p) {
        return p + ".\"isCustomer\" AND " + p + ".\"deletedAt\" IS NULL AND " + p + ".status::text = 'active' AND " + p
                + ".\"mergedIntoPartnerId\" IS NULL AND " + p + ".code <> '" + SalesPurchaseHistory.walkInCode() + "'";
    }

    private List<Person> customers(Map<String, Object> r) {
        Sql s = new Sql();
        LocalDate today = BusinessZone.today();
        CUSTOMER_LISTS.forEach((k, column) -> {
            if (r.containsKey(k)) {
                s.and(column + " = ANY(?::text[])", strings(r.get(k)));
            }
        });
        if (r.containsKey("districts")) {
            s.and("lower(trim(p.district)) = ANY(?::text[])", strings(r.get("districts")).stream().map(d ->
                    d.toLowerCase(java.util.Locale.ROOT)).toList());
        }
        if (r.get("newWithinDays") instanceof Number n) {
            s.and("company_day(p.\"createdAt\") >= ?", today.minusDays(n.longValue()));
        }
        List<Predicate<String>> bought = purchaseRules(r, today);
        List<Object> params = new ArrayList<>(List.of(org()));
        String where = picked("p.id", s, bought.isEmpty(), r, params);
        Set<String> picked = Set.copyOf(strings(r.get("includeIds")));
        return db.jdbc().sql("SELECT p.id, p.name, p.\"isCompany\", COALESCE(NULLIF(trim(p.email), ''), c.email) AS email,"
                + " COALESCE(NULLIF(trim(p.phone), ''), NULLIF(trim(p.\"altPhone\"), ''), c.phone) AS phone, c.\"firstName\", "
                + NAME_OF_USER + " AS salesperson FROM \"Partner\" p LEFT JOIN \"User\" u ON u.id = p.\"salespersonId\" LEFT JOIN"
                + " LATERAL (SELECT k.email, k.phone, k.\"firstName\" FROM \"Contact\" k WHERE k.\"partnerId\" = p.id AND"
                + " k.\"deletedAt\" IS NULL ORDER BY k.\"isPrimary\" DESC, k.\"createdAt\", k.id LIMIT 1) c ON true WHERE"
                + " p.\"organizationId\" = ? AND " + writable("p") + where + " ORDER BY lower(p.name), p.id").params(params.stream()
                        .map(CrmDb::param).toList()).query((row, n) -> {
                            String name = row.getString("name");
                            boolean company = row.getBoolean("isCompany");
                            String contact = row.getString("firstName");
                            return new Person(row.getString("id"), null, name, company ? blank(contact) ? name : contact.trim()
                                    : MarketingText.firstName(name), company ? name : "", row.getString("email"), row.getString(
                                            "phone"), or(row.getString("salesperson")));
                        }).stream().filter(p -> picked.contains(p.partnerId()) || bought.stream().allMatch(b -> b.test(
                                p.partnerId()))).toList();
    }

    /** The rules about what a customer bought, each as a test of the customer's id. */
    private List<Predicate<String>> purchaseRules(Map<String, Object> r, LocalDate today) {
        List<Predicate<String>> out = new ArrayList<>();
        LocalDate since = ago(r, "periodDays", today);
        boolean last = r.containsKey("neverBought") || r.containsKey("boughtWithinDays") || r.containsKey("notBoughtForDays");
        boolean often = r.containsKey("salesMin") || r.containsKey("salesMax");
        Map<String, Visits> ever = last || often && since == null ? purchases.visits(null) : Map.of();
        if (r.containsKey("neverBought")) {
            out.add(id -> !ever.containsKey(id));
        }
        LocalDate within = ago(r, "boughtWithinDays", today);
        if (within != null) {
            out.add(id -> ever.containsKey(id) && !ever.get(id).last().isBefore(within));
        }
        LocalDate until = ago(r, "notBoughtForDays", today);
        if (until != null) {
            out.add(id -> ever.containsKey(id) && !ever.get(id).last().isAfter(until));
        }
        if (often) {
            Map<String, Visits> counted = since == null ? ever : purchases.visits(since);
            long min = r.get("salesMin") instanceof Number n ? n.longValue() : 0;
            long max = r.get("salesMax") instanceof Number n ? n.longValue() : Long.MAX_VALUE;
            out.add(id -> {
                long n = counted.containsKey(id) ? counted.get(id).count() : 0;
                return n >= min && n <= max;
            });
        }
        if (r.containsKey("spentMin") || r.containsKey("spentMax")) {
            Map<String, BigDecimal> spent = purchases.spent(since);
            BigDecimal min = r.containsKey("spentMin") ? CrmDb.dec(r.get("spentMin")) : null;
            BigDecimal max = r.containsKey("spentMax") ? CrmDb.dec(r.get("spentMax")) : null;
            out.add(id -> {
                BigDecimal amount = spent.getOrDefault(id, BigDecimal.ZERO);
                return (min == null || amount.compareTo(min) >= 0) && (max == null || amount.compareTo(max) <= 0);
            });
        }
        if (r.containsKey("productIds") || r.containsKey("productCategoryIds")) {
            out.add(purchases.buyersOf(strings(r.get("productIds")), strings(r.get("productCategoryIds")), ago(r, "productDays",
                    today))::contains);
        }
        return out;
    }

    private static LocalDate ago(Map<String, Object> r, String days, LocalDate today) {
        return r.get(days) instanceof Number n ? today.minusDays(n.longValue()) : null;
    }

    private List<Person> leads(Map<String, Object> r) {
        Sql s = new Sql();
        LEAD_LISTS.forEach((k, column) -> {
            if (r.containsKey(k)) {
                s.and(column + " = ANY(?::text[])", strings(r.get(k)));
            }
        });
        if (r.containsKey("tagIds")) {
            s.and("d.\"tagIds\" && ?::text[]", strings(r.get("tagIds")));
        }
        if (r.get("createdWithinDays") instanceof Number n) {
            s.and("company_day(d.\"createdAt\") >= ?", BusinessZone.today().minusDays(n.longValue()));
        }
        if (r.get("createdBeforeDays") instanceof Number n) {
            s.and("company_day(d.\"createdAt\") <= ?", BusinessZone.today().minusDays(n.longValue()));
        }
        List<Object> params = new ArrayList<>();
        params.add(org());
        String where = picked("d.id", s, true, r, params);
        List<Person> out = new ArrayList<>();
        for (Map<String, Object> d : db.rows("SELECT d.id, d.\"partnerId\", d.\"contactName\", COALESCE(d.\"companyName\","
                + " CASE WHEN p.\"isCompany\" THEN p.name END) AS company, COALESCE(d.\"contactName\", d.\"companyName\","
                + " p.name, d.name) AS name, COALESCE(NULLIF(trim(d.email), ''), p.email) AS email, COALESCE(NULLIF(trim("
                + "d.phone), ''), p.phone) AS phone, " + NAME_OF_USER + " AS salesperson FROM \"Deal\" d LEFT JOIN \"Partner\" p"
                + " ON p.id = d.\"partnerId\" LEFT JOIN \"User\" u ON u.id = d.\"ownerId\" WHERE d.\"organizationId\" = ? AND"
                + " d.\"deletedAt\" IS NULL AND (p.id IS NULL OR (" + writable("p") + "))" + where
                + " ORDER BY lower(COALESCE(d.\"contactName\", d.\"companyName\", p.name, d.name)), d.id", params)) {
            String name = str(d.get("name"));
            String contact = str(d.get("contactName"));
            out.add(new Person(str(d.get("partnerId")), str(d.get("id")), name, blank(contact) ? name
                    : MarketingText.firstName(contact), or(d.get("company")), str(d.get("email")), str(d.get("phone")),
                    or(d.get("salesperson"))));
        }
        return out;
    }

    /**
     * {@code AND (rules OR picked) AND NOT left out}, its parameters added to {@code params}. With people picked and no rule at
     * all ({@code only}: there is none outside {@code s} either) it is just them.
     */
    private static String picked(String id, Sql s, boolean only, Map<String, Object> r, List<Object> params) {
        StringBuilder w = new StringBuilder();
        boolean noRule = only && s.where.isEmpty();
        List<String> include = strings(r.get("includeIds"));
        if (!include.isEmpty()) {
            w.append(" AND (").append(noRule ? "false" : "(true" + s.where + ")").append(" OR ").append(id)
                    .append(" = ANY(?::text[]))");
            params.addAll(s.params);
            params.add(include);
        } else {
            w.append(s.where);
            params.addAll(s.params);
        }
        if (r.containsKey("excludeIds")) {
            w.append(" AND NOT ").append(id).append(" = ANY(?::text[])");
            params.add(strings(r.get("excludeIds")));
        }
        return w.toString();
    }

    private static String or(Object v) {
        return v == null ? "" : v.toString();
    }

    // ------------------------------------------------------------------ recipients

    /** What everybody of an organization said about {@code channel}: address → {@code opted_in} or {@code opted_out}. */
    private Map<String, String> preferences(String channel) {
        Map<String, String> out = new LinkedHashMap<>();
        db.rows("SELECT address, status FROM \"CrmContactPreference\" WHERE \"organizationId\" = ? AND channel = ?", org(),
                channel).forEach(p -> out.put(str(p.get("address")), str(p.get("status"))));
        return out;
    }

    /** Each person with the address their message goes to, or why there is none. One address gets one message. */
    List<Recipient> recipients(List<Person> people, String channel, Rules rules) {
        Map<String, String> said = preferences(channel);
        boolean consent = rules.consent().get(channel);
        Set<String> seen = new HashSet<>();
        List<Recipient> out = new ArrayList<>(people.size());
        for (Person p : people) {
            String address = p.address(channel, rules.country());
            String status = address == null ? null : said.get(address);
            String reason = address == null ? NO_ADDRESS : "opted_out".equals(status) ? OPTED_OUT
                    : consent && !"opted_in".equals(status) ? NO_CONSENT : seen.add(address) ? null : DUPLICATE;
            out.add(new Recipient(p, address, reason));
        }
        return out;
    }

    /** How many people the rules find, how many of them each channel reaches, and the first few of them. */
    @Transactional
    public Map<String, Object> preview(Map<String, Object> in) {
        String kind = kind(in.get("kind"));
        List<Person> people = people(kind, rules(kind, in.get("rules")));
        Rules rules = settings.rules();
        Map<String, Object> reach = new LinkedHashMap<>();
        for (String c : CrmMarketingSettingsService.CHANNELS) {
            reach.put(c, breakdown(recipients(people, c, rules)));
        }
        return Obj.of("total", people.size(), "reach", reach, "sample", people.stream().limit(SAMPLE).map(p -> Obj.of(
                "partnerId", p.partnerId(), "dealId", p.dealId(), "name", p.name(), "email", p.email(), "phone", p.phone()))
                .toList());
    }

    /** {@code {reachable, no_address, opted_out, no_consent, duplicate}}. */
    static Map<String, Object> breakdown(List<Recipient> all) {
        Map<String, Object> out = Obj.of("reachable", 0, NO_ADDRESS, 0, OPTED_OUT, 0, NO_CONSENT, 0, DUPLICATE, 0);
        for (Recipient r : all) {
            out.merge(r.reason() == null ? "reachable" : r.reason(), 1, (a, b) -> (Integer) a + (Integer) b);
        }
        return out;
    }

    /**
     * Records that everybody of the audience agreed to messages on {@code channel}, with where they said so. Whoever said
     * no stays out: only they themselves can take that back.
     */
    @Transactional
    public Map<String, Object> recordConsent(String id, Map<String, Object> in) {
        Map<String, Object> a = get(id);
        String channel = CrmMarketingSettingsService.channel(in.get("channel"));
        String note = CrmMarketingSettingsService.trimmed(in.get("note"), "note", 300);
        if (note == null) {
            throw ApiException.badRequest("Say where these people agreed, for example: signed the customer form");
        }
        Rules rules = settings.rules();
        Map<String, String> said = preferences(channel);
        List<Map<String, Object>> rows = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Person p : people(str(a.get("kind")), rules(str(a.get("kind")), a.get("rules")))) {
            String address = p.address(channel, rules.country());
            if (address != null && !said.containsKey(address) && seen.add(address)) {
                rows.add(Obj.of("id", CrmDb.newId(), "address", address, "partnerId", p.partnerId()));
            }
        }
        int n = 0;
        for (int i = 0; i < rows.size(); i += 1_000) {
            n += db.update("INSERT INTO \"CrmContactPreference\" (id, \"organizationId\", channel, address, status, source,"
                    + " note, \"partnerId\", \"changedById\") SELECT x.id, ?, ?, x.address, 'opted_in', 'staff', ?,"
                    + " x.\"partnerId\", ? FROM jsonb_to_recordset(?::jsonb) AS x(id text, address text, \"partnerId\" text)"
                    + " ON CONFLICT DO NOTHING", org(), channel, note, user(), EntityJson.toJson(rows.subList(i, Math.min(
                            rows.size(), i + 1_000))));
        }
        audit.record(AuditInput.of("CrmAudience", id, "update", null, Obj.of("consentRecorded", n, "channel", channel,
                "note", note)));
        return Obj.of("recorded", n);
    }
}
