package com.inventoryerp.crm.application;

import static com.inventoryerp.crm.application.CrmDb.blank;
import static com.inventoryerp.crm.application.CrmDb.org;
import static com.inventoryerp.crm.application.CrmDb.str;
import static com.inventoryerp.crm.application.CrmDb.user;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.BaseCrudService;
import com.inventoryerp.sales.application.SalesPurchaseHistory;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Marketing campaigns (ADR-S109): what is planned, what it cost, and what came of it. The results count every lead and
 * opportunity that names the campaign, whoever it belongs to; amounts are in the company's currency, a won deal at the rate
 * of the day it was won. Costs are figures for the comparison and post nothing.
 */
@Service
public class CrmCampaignService {

    static final String NOT_FOUND = "Campaign not found";
    static final List<String> TYPES = List.of("email", "sms", "whatsapp", "social", "event", "print", "broadcast",
            "referral", "other");
    static final List<String> STATUSES = List.of("draft", "active", "paused", "done", "cancelled");
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("1000000000000");
    private static final int MAX_MONTHS = 24;

    private static final String OWNER = "COALESCE(NULLIF(trim(concat_ws(' ', u.\"firstName\", u.\"lastName\")), ''),"
            + " u.email)";

    /** One row per campaign with its results. Leads: everybody who came through it; opportunities and won are part of them. */
    private static final String SELECT = "SELECT c.*, " + OWNER + " AS \"ownerName\", COALESCE(k.cost, 0) AS cost,"
            + " COALESCE(r.leads, 0) AS leads, COALESCE(r.opportunities, 0) AS opportunities, COALESCE(r.won, 0) AS won,"
            + " COALESCE(r.\"wonValue\", 0) AS \"wonValue\", COALESCE(r.\"openValue\", 0) AS \"openValue\","
            + " COALESCE(r.\"openCount\", 0) AS \"openCount\","
            + " COALESCE(m.sent, 0) AS sent, COALESCE(m.clicked, 0) AS clicked FROM \"CrmCampaign\" c LEFT JOIN \"User\" u ON"
            + " u.id = c.\"ownerId\""
            + " LEFT JOIN LATERAL (SELECT sum(x.amount) AS cost FROM \"CrmCampaignCost\" x WHERE x.\"campaignId\" = c.id) k ON true"
            + " LEFT JOIN LATERAL (SELECT count(*) AS leads, count(*) FILTER (WHERE d.kind = 'opportunity') AS opportunities,"
            + " count(*) FILTER (WHERE d.status = 'won') AS won, round(sum(d.amount * " + SalesPurchaseHistory.dealRate("d")
            + ") FILTER (WHERE d.status = 'won'), 2) AS \"wonValue\", round(sum(d.amount * "
            + SalesPurchaseHistory.dealRate("d") + ") FILTER (WHERE d.status = 'open' AND d.kind = 'opportunity'), 2) AS"
            + " \"openValue\", count(*) FILTER (WHERE d.status = 'open' AND d.kind = 'opportunity') AS \"openCount\" FROM"
            + " \"Deal\" d WHERE d.\"campaignId\" = c.id AND d.\"deletedAt\" IS NULL) r ON true"
            + " LEFT JOIN LATERAL (SELECT count(*) FILTER (WHERE v.status IN ('sent', 'delivered')) AS sent, count(*) FILTER"
            + " (WHERE v.clicks > 0) AS clicked FROM \"CrmMarketingDelivery\" v LEFT JOIN \"CrmMarketingMessage\" g ON g.id ="
            + " v.\"messageId\" LEFT JOIN \"CrmFollowUp\" f ON f.id = v.\"followUpId\" WHERE COALESCE(g.\"campaignId\","
            + " f.\"campaignId\") = c.id) m ON true WHERE c.\"organizationId\" = ? AND c.\"deletedAt\" IS NULL";

    private final CrmDb db;
    private final CrmConfigService config;
    private final AuditService audit;

    public CrmCampaignService(CrmDb db, CrmConfigService config, AuditService audit) {
        this.db = db;
        this.config = config;
        this.audit = audit;
    }

    // ------------------------------------------------------------------ campaigns

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(Map<String, String> q) {
        StringBuilder sql = new StringBuilder(SELECT);
        List<Object> params = new ArrayList<>(List.of(org()));
        if (!blank(q.get("status"))) {
            sql.append(" AND c.status = ANY(?::text[])");
            params.add(List.of(q.get("status").split(",")));
        }
        if (!blank(q.get("type"))) {
            sql.append(" AND c.type = ?");
            params.add(q.get("type"));
        }
        if (!blank(q.get("q"))) {
            sql.append(" AND (c.name ILIKE ? OR c.code ILIKE ?)");
            String like = "%" + BaseCrudService.escapeLike(q.get("q").trim()) + "%";
            params.add(like);
            params.add(like);
        }
        sql.append(" ORDER BY array_position(ARRAY['active', 'draft', 'paused', 'done', 'cancelled'], c.status),"
                + " c.\"startDate\" DESC NULLS LAST, c.\"createdAt\" DESC, c.id LIMIT 500");
        return db.rows(sql.toString(), params).stream().map(CrmCampaignService::ratios).toList();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(String id) {
        Map<String, Object> c = find(id);
        c.put("costs", db.rows("SELECT x.*, e.\"expenseCode\", e.title AS \"expenseTitle\" FROM \"CrmCampaignCost\" x LEFT"
                + " JOIN \"Expense\" e ON e.id = x.\"expenseId\" AND e.\"organizationId\" = x.\"organizationId\" WHERE"
                + " x.\"campaignId\" = ? AND x.\"organizationId\" = ? ORDER BY x.date DESC, x.\"createdAt\" DESC", id, org()));
        c.put("bySource", db.rows("SELECT s.name, count(*) AS leads, count(*) FILTER (WHERE d.status = 'won') AS won FROM"
                + " \"Deal\" d LEFT JOIN \"CrmSource\" s ON s.id = d.\"sourceId\" WHERE d.\"campaignId\" = ? AND"
                + " d.\"organizationId\" = ? AND d.\"deletedAt\" IS NULL GROUP BY 1 ORDER BY 2 DESC, 1 LIMIT 20", id, org()));
        c.put("months", months(LocalDate.of(1970, 1, 1), BusinessZone.today(), id));
        return c;
    }

    private Map<String, Object> find(String id) {
        List<Map<String, Object>> r = db.rows(SELECT + " AND c.id = ?", org(), id);
        if (r.isEmpty()) {
            throw ApiException.notFound(NOT_FOUND);
        }
        return ratios(r.getFirst());
    }

    /** Cost per lead and per won deal, and what each unit of money spent brought back; null where there is nothing to divide. */
    private static Map<String, Object> ratios(Map<String, Object> c) {
        BigDecimal cost = CrmDb.dec(c.get("cost"));
        c.put("costPerLead", ratio(cost, CrmDb.dec(c.get("leads"))));
        c.put("costPerWon", ratio(cost, CrmDb.dec(c.get("won"))));
        c.put("salesPerCost", ratio(CrmDb.dec(c.get("wonValue")), cost));
        return c;
    }

    private static Object ratio(BigDecimal a, BigDecimal b) {
        return b.signum() == 0 || a.signum() == 0 ? null : JsNumbers.js(a.divide(b, 2, RoundingMode.HALF_UP));
    }

    @Transactional
    public Map<String, Object> create(Map<String, Object> in) {
        Map<String, Object> d = data(in, null);
        if (d.get("name") == null) {
            throw ApiException.badRequest("name should not be empty");
        }
        d.putIfAbsent("type", "other");
        d.putIfAbsent("ownerId", user());
        if (d.get("code") == null) {
            d.put("code", freeCode(str(d.get("name"))));
        }
        d.put("createdById", user());
        String id = str(db.insert("CrmCampaign", d).get("id"));
        audit.record(AuditInput.of("CrmCampaign", id, "create", null, d));
        return get(id);
    }

    @Transactional
    public Map<String, Object> update(String id, Map<String, Object> in) {
        Map<String, Object> old = find(id);
        Map<String, Object> d = data(in, old);
        if (d.isEmpty()) {
            return get(id);
        }
        if (d.containsKey("code") && d.get("code") == null) {
            d.remove("code");
        }
        db.patch("CrmCampaign", id, d, true);
        Map<String, Object> before = new LinkedHashMap<>();
        d.keySet().forEach(k -> before.put(k, old.get(k)));
        audit.record(AuditInput.of("CrmCampaign", id, "update", before, d));
        return get(id);
    }

    private Map<String, Object> data(Map<String, Object> in, Map<String, Object> old) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (in.containsKey("name")) {
            String name = CrmMarketingSettingsService.trimmed(in.get("name"), "name", 120);
            if (name == null) {
                throw ApiException.badRequest("name should not be empty");
            }
            d.put("name", name);
        }
        if (in.containsKey("code")) {
            String code = CrmMarketingSettingsService.trimmed(in.get("code"), "code", 30);
            code = code == null ? null : code.toUpperCase(Locale.ROOT);
            if (code != null && !code.matches("[A-Z0-9-]{2,30}")) {
                throw ApiException.badRequest("The code takes 2 to 30 letters, digits and dashes");
            }
            if (code != null && db.count("SELECT count(*) FROM \"CrmCampaign\" WHERE \"organizationId\" = ? AND code = ? AND"
                    + " id <> ?", List.of(org(), code, old == null ? "" : str(old.get("id")))) > 0) {
                throw ApiException.conflict("The code " + code + " is taken");
            }
            d.put("code", code);
        }
        if (in.containsKey("type")) {
            d.put("type", oneOf(in.get("type"), "type", TYPES));
        }
        if (in.containsKey("goal")) {
            d.put("goal", CrmMarketingSettingsService.trimmed(in.get("goal"), "goal", 2_000));
        }
        for (String k : List.of("startDate", "endDate")) {
            if (in.containsKey(k)) {
                d.put(k, CrmDb.date(str(in.get(k))));
            }
        }
        LocalDate start = (LocalDate) (d.containsKey("startDate") ? d.get("startDate") : old == null ? null : old.get("startDate"));
        LocalDate end = (LocalDate) (d.containsKey("endDate") ? d.get("endDate") : old == null ? null : old.get("endDate"));
        if (start != null && end != null && end.isBefore(start)) {
            throw ApiException.badRequest("The campaign cannot end before it starts");
        }
        if (in.containsKey("budget")) {
            d.put("budget", amount(in.get("budget"), "budget"));
        }
        if (in.containsKey("expectedSales")) {
            d.put("expectedSales", blank(str(in.get("expectedSales"))) ? null : amount(in.get("expectedSales"), "expectedSales"));
        }
        if (in.containsKey("expectedLeads")) {
            Integer n = CrmDb.intOf(in.get("expectedLeads"), "expectedLeads");
            if (n != null && n < 0) {
                throw ApiException.badRequest("expectedLeads must not be less than 0");
            }
            d.put("expectedLeads", n);
        }
        if (in.containsKey("ownerId")) {
            String owner = str(in.get("ownerId"));
            d.put("ownerId", blank(owner) ? null : config.requireUser(owner));
        }
        return d;
    }

    private static BigDecimal amount(Object v, String field) {
        BigDecimal a = CrmDb.dec(v, field);
        if (a.signum() < 0) {
            throw ApiException.badRequest(field + " must not be less than 0");
        }
        if (a.compareTo(MAX_AMOUNT) > 0) {
            throw ApiException.badRequest(field + " is out of range");
        }
        return a;
    }

    static String oneOf(Object v, String field, List<String> values) {
        String s = str(v);
        if (s == null || !values.contains(s)) {
            throw ApiException.badRequest(field + " must be one of: " + String.join(", ", values));
        }
        return s;
    }

    /** A code made from the name; a number follows when it is taken. */
    private String freeCode(String name) {
        // letters lose their accents, which stand on their own once the name is taken apart
        String base = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}+", "")
                .toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]+", "-").replaceAll("^-+|-+$", "");
        base = base.length() > 20 ? base.substring(0, 20).replaceAll("-+$", "") : base;
        base = base.length() < 2 ? "CAMPAIGN" : base;
        for (int i = 1; i < 1_000; i++) {
            String code = i == 1 ? base : base + "-" + i;
            if (db.count("SELECT count(*) FROM \"CrmCampaign\" WHERE \"organizationId\" = ? AND code = ?", List.of(org(),
                    code)) == 0) {
                return code;
            }
        }
        return base + "-" + CrmMarketingSettingsService.random(6).toUpperCase(Locale.ROOT);
    }

    /**
     * Changes the state. A campaign that is paused, ended or cancelled holds its planned messages and switches its follow-ups
     * off, so nothing goes out for it unseen; the answer says how many.
     */
    @Transactional
    public Map<String, Object> status(String id, Map<String, Object> in) {
        Map<String, Object> old = find(id);
        String status = oneOf(in.get("status"), "status", STATUSES);
        int messages = 0;
        int followUps = 0;
        if (!status.equals(old.get("status"))) {
            db.patch("CrmCampaign", id, Obj.of("status", status), true);
            if (!"active".equals(status)) {
                String why = "The campaign is " + ("done".equals(status) ? "over" : "draft".equals(status) ? "a draft again"
                        : status);
                messages = db.update("UPDATE \"CrmMarketingMessage\" SET status = 'paused', \"pausedReason\" = ?,"
                        + " \"updatedAt\" = " + CrmDb.NOW + " WHERE \"campaignId\" = ? AND \"organizationId\" = ? AND status IN"
                        + " ('scheduled', 'sending')", why, id, org());
                followUps = db.update("UPDATE \"CrmFollowUp\" SET \"isActive\" = false, \"pausedReason\" = ?, \"updatedAt\" = "
                        + CrmDb.NOW + " WHERE \"campaignId\" = ? AND \"organizationId\" = ? AND \"isActive\"", why, id, org());
            }
            audit.record(AuditInput.of("CrmCampaign", id, "update", Obj.of("status", old.get("status")), Obj.of("status",
                    status)));
        }
        Map<String, Object> out = get(id);
        out.put("heldMessages", messages);
        out.put("stoppedFollowUps", followUps);
        return out;
    }

    /** Only a campaign nothing hangs on can be deleted; the others keep their results and are cancelled or ended. */
    @Transactional
    public Map<String, Object> delete(String id) {
        Map<String, Object> c = find(id);
        if (db.count("SELECT (SELECT count(*) FROM \"Deal\" WHERE \"campaignId\" = ? AND \"deletedAt\" IS NULL) + (SELECT"
                + " count(*) FROM \"CrmCampaignCost\" WHERE \"campaignId\" = ?) + (SELECT count(*) FROM \"CrmMarketingMessage\""
                + " WHERE \"campaignId\" = ? AND \"deletedAt\" IS NULL) + (SELECT count(*) FROM \"CrmFollowUp\" WHERE"
                + " \"campaignId\" = ? AND \"deletedAt\" IS NULL)", List.of(id, id, id, id)) > 0) {
            throw ApiException.conflict("This campaign has leads, costs or messages; end or cancel it instead");
        }
        // the code becomes free again
        db.patch("CrmCampaign", id, Obj.of("deletedAt", Instant.now(), "code", "DELETED-"
                + CrmMarketingSettingsService.random(12).toUpperCase(Locale.ROOT)), true);
        audit.record(AuditInput.of("CrmCampaign", id, "delete", Obj.of("name", c.get("name"), "code", c.get("code")), null));
        return Obj.of("id", id, "deleted", true);
    }

    /** The campaign of a code as it stands in a link, or null. */
    String idOfCode(String code) {
        Map<String, Object> c = blank(code) ? null : db.row("SELECT id FROM \"CrmCampaign\" WHERE \"organizationId\" = ? AND"
                + " code = ? AND \"deletedAt\" IS NULL", org(), code.trim().toUpperCase(Locale.ROOT));
        return c == null ? null : str(c.get("id"));
    }

    // ------------------------------------------------------------------ costs

    @Transactional
    public Map<String, Object> addCost(String campaignId, Map<String, Object> in) {
        find(campaignId);
        Map<String, Object> d = cost(in, true);
        d.put("campaignId", campaignId);
        d.put("createdById", user());
        String id = str(db.insert("CrmCampaignCost", d).get("id"));
        audit.record(AuditInput.of("CrmCampaignCost", id, "create", null, d));
        return get(campaignId);
    }

    @Transactional
    public Map<String, Object> updateCost(String campaignId, String id, Map<String, Object> in) {
        Map<String, Object> old = requireCost(campaignId, id);
        Map<String, Object> d = cost(in, false);
        db.patch("CrmCampaignCost", id, d, true);
        audit.record(AuditInput.of("CrmCampaignCost", id, "update", old, d));
        return get(campaignId);
    }

    @Transactional
    public Map<String, Object> deleteCost(String campaignId, String id) {
        Map<String, Object> old = requireCost(campaignId, id);
        db.update("DELETE FROM \"CrmCampaignCost\" WHERE id = ? AND \"organizationId\" = ?", id, org());
        audit.record(AuditInput.of("CrmCampaignCost", id, "delete", old, null));
        return get(campaignId);
    }

    private Map<String, Object> requireCost(String campaignId, String id) {
        find(campaignId);
        Map<String, Object> c = db.require("CrmCampaignCost", id, "Cost not found");
        if (!campaignId.equals(c.get("campaignId"))) {
            throw ApiException.notFound("Cost not found");
        }
        return c;
    }

    private Map<String, Object> cost(Map<String, Object> in, boolean create) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (create || in.containsKey("date")) {
            LocalDate date = blank(str(in.get("date"))) ? BusinessZone.today() : CrmDb.date(str(in.get("date")));
            d.put("date", date);
        }
        if (create || in.containsKey("description")) {
            String text = CrmMarketingSettingsService.trimmed(in.get("description"), "description", 200);
            if (text == null) {
                throw ApiException.badRequest("Say what the money was spent on");
            }
            d.put("description", text);
        }
        if (create || in.containsKey("amount")) {
            BigDecimal a = amount(in.get("amount"), "amount");
            if (a.signum() == 0) {
                throw ApiException.badRequest("amount must be more than 0");
            }
            d.put("amount", a);
        }
        if (in.containsKey("expenseId")) {
            String e = str(in.get("expenseId"));
            if (!blank(e) && !db.exists("Expense", e)) {
                throw ApiException.notFound("Expense not found");
            }
            d.put("expenseId", blank(e) ? null : e);
        }
        return d;
    }

    // ------------------------------------------------------------------ dashboard

    /**
     * The marketing dashboard of a period: what was spent, who came, what was sold and sent, month by month and by
     * campaign, and what needs a look. The previous period of the same length stands beside each figure.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> dashboard(String fromText, String toText) {
        LocalDate to = blank(toText) ? BusinessZone.today() : CrmDb.date(toText);
        LocalDate from = blank(fromText) ? to.minusDays(89) : CrmDb.date(fromText);
        if (from.isAfter(to)) {
            throw ApiException.badRequest("from must be on or before to");
        }
        long days = ChronoUnit.DAYS.between(from, to) + 1;
        if (days > 3_660) {
            throw ApiException.badRequest("The period cannot exceed 10 years");
        }
        // a planned one belongs here as soon as it has cost something or brought somebody: the figures above contain it too
        List<Map<String, Object>> top = list(Map.of()).stream().filter(c -> !"draft".equals(c.get("status")) || CrmDb.dec(c.get(
                "cost")).signum() > 0 || CrmDb.dec(c.get("leads")).signum() > 0).sorted(
                java.util.Comparator.comparing((Map<String, Object> c) -> CrmDb.dec(c.get("wonValue"))).thenComparing(c ->
                        CrmDb.dec(c.get("leads"))).reversed()).limit(8).toList();
        return Obj.of("from", from, "to", to, "now", figures(from, to), "before", figures(from.minusDays(days),
                from.minusDays(1)), "months", months(from, to, null), "campaigns", top, "channels", channels(from, to),
                "running", db.count("SELECT count(*) FROM \"CrmCampaign\" WHERE \"organizationId\" = ? AND status = 'active'"
                        + " AND \"deletedAt\" IS NULL", List.of(org())), "upcoming", upcoming(), "attention", attention());
    }

    private Map<String, Object> figures(LocalDate from, LocalDate to) {
        LocalDate until = to.plusDays(1);
        String rate = SalesPurchaseHistory.dealRate("d");
        Map<String, Object> f = db.row("SELECT (SELECT COALESCE(sum(amount), 0) FROM \"CrmCampaignCost\" WHERE"
                + " \"organizationId\" = ? AND date >= ? AND date < ?) AS cost, (SELECT count(*) FROM \"Deal\" d WHERE"
                + " d.\"organizationId\" = ? AND d.\"campaignId\" IS NOT NULL AND d.\"deletedAt\" IS NULL AND company_between("
                + "d.\"createdAt\", ?, ?)) AS leads, w.won, w.value AS \"wonValue\", s.sent, s.clicked, s.\"optedOut\" FROM (SELECT"
                + " count(*) AS won, COALESCE(round(sum(d.amount * " + rate + "), 2), 0) AS value FROM \"Deal\" d WHERE"
                + " d.\"organizationId\" = ? AND d.\"campaignId\" IS NOT NULL AND d.\"deletedAt\" IS NULL AND d.status = 'won' AND"
                + " company_between(d.\"wonAt\", ?, ?)) w, (SELECT count(*) FILTER (WHERE status IN ('sent', 'delivered')) AS"
                + " sent, count(*) FILTER (WHERE clicks > 0) AS clicked, count(*) FILTER (WHERE \"optedOutAt\" IS NOT NULL) AS"
                + " \"optedOut\" FROM \"CrmMarketingDelivery\" WHERE \"organizationId\" = ? AND company_between(\"sentAt\", ?, ?))"
                + " s", org(), from, until, org(), from, until, org(), from, until, org(), from, until);
        return ratios(f);
    }

    /** Money spent, leads and sales won per month, without gaps; all campaigns or one. At most {@link #MAX_MONTHS}. */
    private List<Map<String, Object>> months(LocalDate from, LocalDate to, String campaignId) {
        String one = campaignId == null ? "" : " AND \"campaignId\" = ?";
        LocalDate until = to.plusDays(1);
        List<Object> params = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            params.addAll(List.of(org(), from, until));
            if (campaignId != null) {
                params.add(campaignId);
            }
        }
        List<Map<String, Object>> rows = db.rows("SELECT to_char(day, 'YYYY-MM') AS month, sum(cost) AS cost, sum(leads) AS"
                + " leads, sum(won) AS won FROM (SELECT date AS day, amount AS cost, 0 AS leads, 0 AS won FROM"
                + " \"CrmCampaignCost\" WHERE \"organizationId\" = ? AND date >= ? AND date < ?" + one
                + " UNION ALL SELECT company_day(\"createdAt\"), 0, 1, 0 FROM \"Deal\" WHERE \"organizationId\" = ? AND"
                + " \"campaignId\" IS NOT NULL AND \"deletedAt\" IS NULL AND company_between(\"createdAt\", ?, ?)" + one
                + " UNION ALL SELECT company_day(d.\"wonAt\"), 0, 0, d.amount * " + SalesPurchaseHistory.dealRate("d")
                + " FROM \"Deal\" d WHERE d.\"organizationId\" = ? AND d.\"campaignId\" IS NOT NULL AND d.\"deletedAt\" IS NULL"
                + " AND d.status = 'won' AND company_between(d.\"wonAt\", ?, ?)" + one.replace("\"campaignId\"",
                        "d.\"campaignId\"") + ") x GROUP BY 1 ORDER BY 1", params);
        if (rows.isEmpty()) {
            return rows;
        }
        Map<String, Map<String, Object>> byMonth = new LinkedHashMap<>();
        rows.forEach(r -> byMonth.put(str(r.get("month")), r));
        LocalDate first = LocalDate.parse(rows.getFirst().get("month") + "-01");
        LocalDate last = campaignId == null ? to.withDayOfMonth(1) : LocalDate.parse(rows.getLast().get("month") + "-01");
        if (campaignId == null && from.withDayOfMonth(1).isBefore(first)) {
            first = from.withDayOfMonth(1);
        }
        if (first.isBefore(last.minusMonths(MAX_MONTHS - 1L))) {
            first = last.minusMonths(MAX_MONTHS - 1L);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (LocalDate m = first; !m.isAfter(last); m = m.plusMonths(1)) {
            String key = m.toString().substring(0, 7);
            out.add(byMonth.getOrDefault(key, Obj.of("month", key, "cost", 0, "leads", 0, "won", 0)));
        }
        return out;
    }

    private List<Map<String, Object>> channels(LocalDate from, LocalDate to) {
        return db.rows("SELECT channel, count(*) FILTER (WHERE status IN ('sent', 'delivered')) AS sent, count(*) FILTER"
                + " (WHERE status = 'delivered') AS delivered, count(*) FILTER (WHERE status = 'failed') AS failed, count(*)"
                + " FILTER (WHERE clicks > 0) AS clicked, count(*) FILTER (WHERE \"optedOutAt\" IS NOT NULL) AS \"optedOut\" FROM"
                + " \"CrmMarketingDelivery\" WHERE \"organizationId\" = ? AND company_between(COALESCE(\"sentAt\","
                + " \"updatedAt\"), ?, ?) AND status IN ('sent', 'delivered', 'failed') GROUP BY 1 ORDER BY 1", org(), from,
                to.plusDays(1));
    }

    private List<Map<String, Object>> upcoming() {
        return db.rows("SELECT id, name, channel, status, \"scheduledAt\", \"confirmedRecipients\" FROM"
                + " \"CrmMarketingMessage\" WHERE \"organizationId\" = ? AND status IN ('scheduled', 'sending') AND"
                + " \"deletedAt\" IS NULL ORDER BY \"scheduledAt\" NULLS FIRST, \"createdAt\" LIMIT 10", org());
    }

    /** Held messages, follow-ups that switched themselves off, accounts that do not work, campaigns over their budget or time. */
    private List<Map<String, Object>> attention() {
        return db.rows("SELECT * FROM (SELECT 'message' AS kind, id, name, \"pausedReason\" AS reason, \"updatedAt\" AS at FROM"
                + " \"CrmMarketingMessage\" WHERE \"organizationId\" = ? AND status = 'paused' AND \"deletedAt\" IS NULL UNION ALL"
                + " SELECT 'followUp', id, name, \"pausedReason\", \"updatedAt\" FROM \"CrmFollowUp\" WHERE \"organizationId\" = ?"
                + " AND NOT \"isActive\" AND \"pausedReason\" IS NOT NULL AND \"deletedAt\" IS NULL UNION ALL SELECT 'account',"
                + " channel, channel, problem, \"checkedAt\" FROM \"CrmMarketingAccount\" WHERE \"organizationId\" = ? AND"
                + " \"isActive\" AND problem IS NOT NULL UNION ALL SELECT 'budget', c.id, c.name, NULL, c.\"updatedAt\" FROM"
                + " \"CrmCampaign\" c WHERE c.\"organizationId\" = ? AND c.status = 'active' AND c.\"deletedAt\" IS NULL AND"
                + " c.budget > 0 AND (SELECT sum(x.amount) FROM \"CrmCampaignCost\" x WHERE x.\"campaignId\" = c.id) > c.budget"
                + " UNION ALL SELECT 'ended', c.id, c.name, c.\"endDate\"::text, c.\"updatedAt\" FROM \"CrmCampaign\" c WHERE"
                + " c.\"organizationId\" = ? AND c.status = 'active' AND c.\"deletedAt\" IS NULL AND c.\"endDate\" <"
                + " company_today()) x ORDER BY at DESC NULLS LAST LIMIT 20", org(), org(), org(), org(), org());
    }
}
