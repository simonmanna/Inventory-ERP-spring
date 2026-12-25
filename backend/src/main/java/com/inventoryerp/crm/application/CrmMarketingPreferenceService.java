package com.inventoryerp.crm.application;

import static com.inventoryerp.crm.application.CrmDb.NOW;
import static com.inventoryerp.crm.application.CrmDb.blank;
import static com.inventoryerp.crm.application.CrmDb.org;
import static com.inventoryerp.crm.application.CrmDb.str;
import static com.inventoryerp.crm.application.CrmDb.user;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.BaseCrudService;
import com.inventoryerp.shared.web.ApiException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Who wants to be written to and who does not (ADR-S109), kept per channel and address. A no counts for the address: it
 * stays when the same number is entered again as another customer.
 */
@Service
public class CrmMarketingPreferenceService {

    private final CrmDb db;
    private final CrmMarketingSettingsService settings;
    private final AuditService audit;

    public CrmMarketingPreferenceService(CrmDb db, CrmMarketingSettingsService settings, AuditService audit) {
        this.db = db;
        this.settings = settings;
        this.audit = audit;
    }

    /** {@code opted_in}, {@code opted_out} or null when the person never said anything. */
    String of(String channel, String address) {
        Map<String, Object> p = db.row("SELECT status FROM \"CrmContactPreference\" WHERE \"organizationId\" = ? AND channel ="
                + " ? AND address = ?", org(), channel, address);
        return p == null ? null : str(p.get("status"));
    }

    /** Records what a person said; {@code address} is in stored form. */
    void set(String channel, String address, String status, String source, String note, String partnerId, String by) {
        db.update("INSERT INTO \"CrmContactPreference\" (id, \"organizationId\", channel, address, status, source, note,"
                + " \"partnerId\", \"changedById\", \"changedAt\") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, " + NOW + ") ON CONFLICT"
                + " (\"organizationId\", channel, address) DO UPDATE SET status = EXCLUDED.status, source = EXCLUDED.source,"
                + " note = EXCLUDED.note, \"partnerId\" = COALESCE(EXCLUDED.\"partnerId\", \"CrmContactPreference\".\"partnerId\"),"
                + " \"changedById\" = EXCLUDED.\"changedById\", \"changedAt\" = EXCLUDED.\"changedAt\"", CrmDb.newId(), org(),
                channel, address, status, source, note, partnerId, by);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> list(Map<String, String> q) {
        StringBuilder where = new StringBuilder(" FROM \"CrmContactPreference\" x LEFT JOIN \"Partner\" p ON p.id ="
                + " x.\"partnerId\" LEFT JOIN \"User\" u ON u.id = x.\"changedById\" WHERE x.\"organizationId\" = ?");
        List<Object> params = new ArrayList<>(List.of(org()));
        for (String k : List.of("status", "channel")) {
            if (!blank(q.get(k))) {
                where.append(" AND x.").append(k).append(" = ?");
                params.add(q.get(k));
            }
        }
        if (!blank(q.get("q"))) {
            String like = "%" + BaseCrudService.escapeLike(q.get("q").trim()) + "%";
            where.append(" AND (x.address ILIKE ? OR p.name ILIKE ?)");
            params.add(like);
            params.add(like);
        }
        return CrmMarketingMessageService.page(q, db.count("SELECT count(*)" + where, params), limit -> db.rows("SELECT x.*,"
                + " p.name AS \"partnerName\", COALESCE(NULLIF(trim(concat_ws(' ', u.\"firstName\", u.\"lastName\")), ''),"
                + " u.email) AS \"changedByName\"" + where + " ORDER BY x.\"changedAt\" DESC, x.id" + limit, params));
    }

    /** What a person told a colleague, with how they told it: a yes needs that as much as a change of mind does. */
    @Transactional
    public Map<String, Object> record(Map<String, Object> in) {
        String channel = CrmMarketingSettingsService.channel(in.get("channel"));
        String status = CrmCampaignService.oneOf(in.get("status"), "status", List.of("opted_in", "opted_out"));
        String address = MarketingText.address(channel, str(in.get("address")), settings.rules().country());
        if (address == null) {
            throw ApiException.badRequest("email".equals(channel) ? "Enter a valid e-mail address"
                    : "Enter a valid phone number, for example +256772123456");
        }
        String note = CrmMarketingSettingsService.trimmed(in.get("note"), "note", 300);
        if (note == null && "opted_in".equals(status)) {
            throw ApiException.badRequest("Say how the person agreed, for example: asked for it by phone");
        }
        String partner = str(in.get("partnerId"));
        if (!blank(partner) && !db.exists("Partner", partner)) {
            throw ApiException.notFound("Partner not found");
        }
        String before = of(channel, address);
        set(channel, address, status, "staff", note, blank(partner) ? null : partner, user());
        audit.record(AuditInput.of("CrmContactPreference", channel + ":" + address, before == null ? "create" : "update",
                before == null ? null : Obj.of("status", before), Obj.of("status", status, "note", note)));
        return db.row("SELECT * FROM \"CrmContactPreference\" WHERE \"organizationId\" = ? AND channel = ? AND address = ?",
                org(), channel, address);
    }
}
