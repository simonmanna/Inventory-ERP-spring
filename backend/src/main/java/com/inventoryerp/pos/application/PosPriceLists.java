package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.org;

import com.inventoryerp.core.application.PricingEngine;
import com.inventoryerp.core.application.PricingEngine.TillList;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.EffectiveTime;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.common.OfflineReplay;
import com.inventoryerp.kernel.common.ReadMemo;
import com.inventoryerp.shared.web.ApiException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * ADR-S113 (docs/spec/pos-retail.md "Price lists"): the price list of a till sale. A cashier may choose one of the
 * lists the company offers at its tills. Without a choice the sale is priced as always: by the customer's own list, the
 * one of the customer's category, or the default one. The prices themselves are the pricing engine's
 * ({@link PricingEngine}); this class says which list a sale may use and which one it was priced with. It knows no list
 * by its name.
 */
@Component
public class PosPriceLists {

    /**
     * Input key set while a sale is replayed from an offline till: what is wrong with the list it was sold on, in
     * words ({@link #flag}). The sale is kept, for somebody to look at ({@link PosSaleApprovals#problem}).
     */
    public static final String OFFLINE_LIST_FLAG = "_offlinePriceList";

    private final JdbcClient jdbc;
    private final ObjectProvider<PricingEngine> engine;
    private final ObjectProvider<PosSettingsService> settings;

    public PosPriceLists(JdbcClient jdbc, ObjectProvider<PricingEngine> engine,
            ObjectProvider<PosSettingsService> settings) {
        this.jdbc = jdbc;
        this.engine = engine;
        this.settings = settings;
    }

    /** True when the tills of this company price with price lists ({@code capabilities.pricelists}). */
    public boolean active() {
        PosSettingsService s = settings.getIfAvailable();
        return s != null && engine.getIfAvailable() != null && ReadMemo.get(
                () -> Boolean.TRUE.equals(s.capabilities().get("pricelists")), "PosPriceLists.active", org());
    }

    // ------------------------------------------------------------------ the list of a sale

    /**
     * The list a request chooses for its sale ({@code pricelistId}), or null when it chooses none. Anything but a list
     * a cashier may choose at this till today is refused before a price is made with it.
     *
     * <p>A sale replayed from an offline till is never refused for its list, because the customer has paid. A list that
     * is no longer offered, or was switched off or deleted since, still prices the sale; one that could not price a
     * sale on that day is left out, and the sale is priced without a choice. The request is told which it was
     * ({@link #OFFLINE_LIST_FLAG}) and is left with the list that is used.
     */
    String chosen(Map<String, Object> request) {
        Object id = request.get("pricelistId");
        if (!PosSql.truthy(id)) {
            if (id != null) {
                request.put("pricelistId", null); // an empty one is none
            }
            return null;
        }
        String cashSessionId = (String) request.get("cashSessionId");
        String branchId = (String) request.get("branchId");
        if (!OfflineReplay.active()) {
            return chosen(id, cashSessionId, branchId);
        }
        PricingEngine e = engine.getIfAvailable();
        TillList list = e == null || !(id instanceof String listId) ? null
                : e.soldWith(listId, branchOf(cashSessionId, branchId), day());
        if (list == null) {
            flag(request, "The price list is not valid any more, the sale was priced without it");
            request.put("pricelistId", null);
            return null;
        }
        if (!list.offered() || !active()) {
            flag(request, "The price list is no longer offered at the tills");
        }
        return list.id();
    }

    /** Note on a sale from an offline till what is wrong with its price list, each thing once. */
    static void flag(Map<String, Object> request, String why) {
        Object before = request.get(OFFLINE_LIST_FLAG);
        if (before == null) {
            request.put(OFFLINE_LIST_FLAG, why);
        } else if (!before.toString().contains(why)) {
            request.put(OFFLINE_LIST_FLAG, before + ". " + why);
        }
    }

    /**
     * The day whose lists count: today, and for a sale from an offline till the day it was made. The customer paid by
     * the lists of that day, so one that ended before the sale got here still prices it.
     */
    static LocalDate day() {
        EffectiveTime.Context sold = OfflineReplay.active() ? EffectiveTime.current() : null;
        return sold == null || sold.at() == null ? BusinessZone.today() : BusinessZone.day(sold.at());
    }

    /** As {@link #chosen(Map)} for the list of a sale made at the till of this shift (else at this branch). */
    String chosen(Object pricelistId, String cashSessionId, String branchId) {
        if (!PosSql.truthy(pricelistId)) {
            return null;
        }
        if (!active()) {
            throw ApiException.forbidden("Price lists are turned off for this till");
        }
        TillList list = find(pricelistId, lists(branchOf(cashSessionId, branchId)));
        if (list == null || !list.offered()) {
            throw ApiException.badRequest("This price list cannot be used at this till. Choose another price list.");
        }
        return list.id();
    }

    /**
     * The list a sale to this customer is priced with: the {@code chosen} one, else the first that applies by itself.
     * Null when no list applies, and at a till that uses none. A sale from an offline till for which nobody chose a
     * list is priced on the day it gets here, as always, so that day also says which list it was.
     */
    public String inForce(String chosen, String partnerId) {
        if (chosen != null) {
            return chosen;
        }
        List<String> lists = active() ? automaticLists(partnerId, BusinessZone.today()) : List.of();
        return lists.isEmpty() ? null : lists.getFirst();
    }

    /**
     * Items moved from one open order to another keep the prices they have. Both orders must be priced with the same
     * list, or a sale would have prices of a list that nobody chose for it.
     */
    void assertSameList(Map<String, Object> source, Map<String, Object> target) {
        if (!Objects.equals(inForce((String) source.get("pricelistId"), (String) source.get("partnerId")),
                inForce((String) target.get("pricelistId"), (String) target.get("partnerId")))) {
            throw ApiException.conflict("These two orders are priced with different price lists. Choose the same price"
                    + " list for both first.");
        }
    }

    /**
     * Whether a manager has to approve {@code chosen} for this customer: every list but those their sales have anyway
     * (their own, the one of their category, the default one), whatever it is called.
     */
    boolean needsApproval(String chosen, String partnerId) {
        return chosen != null && !automaticLists(partnerId, day()).contains(chosen);
    }

    /** The lists that price a sale to this customer on that day when nobody chooses one, the first one first. */
    private List<String> automaticLists(String partnerId, LocalDate on) {
        PricingEngine e = engine.getIfAvailable();
        return e == null ? List.of() : e.automaticLists(namedCustomer(partnerId), on);
    }

    /** The customer whose own lists count: not the walk-in customer, who is nobody in particular, nor a deleted one. */
    String namedCustomer(String partnerId) {
        return partnerId == null ? null : jdbc.sql("SELECT id FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ?"
                + " AND \"deletedAt\" IS NULL AND code IS DISTINCT FROM 'WALKIN'").params(partnerId, org())
                .query(String.class).optional().orElse(null);
    }

    // ------------------------------------------------------------------ what a till shows

    /**
     * For the quote of a cart: the list it is priced with, whether that one was chosen and needs a manager for this
     * customer, and the one the sale would have without a choice. A till sends no list when the cashier picks that last
     * one.
     */
    Map<String, Object> view(String chosen, String partnerId) {
        List<String> own = automaticLists(partnerId, day());
        String automatic = own.isEmpty() ? null : own.getFirst();
        String id = chosen != null ? chosen : automatic;
        return Obj.of("id", id, "name", name(id), "chosen", chosen != null, "needsApproval",
                chosen != null && !own.contains(chosen), "automaticId", automatic);
    }

    /**
     * {@code GET /pos/customers/:partnerId/price-list}: the list of this customer's sales when nobody chooses one, and
     * all those a cashier may choose for them without a manager ({@code ids}, that one first).
     */
    public Map<String, Object> ofCustomer(String partnerId) {
        List<String> own = active() ? automaticLists(partnerId, day()) : List.of();
        String id = own.isEmpty() ? null : own.getFirst();
        return Obj.of("id", id, "name", name(id), "ids", own);
    }

    /** The name of a list of this company, also of one that is not used any more; null when there is none. */
    String name(String id) {
        return id == null ? null : jdbc.sql("SELECT name FROM \"Pricelist\" WHERE id = ? AND \"organizationId\" = ?")
                .params(id, org()).query(String.class).optional().orElse(null);
    }

    /**
     * {@code GET /pos/catalog/price-lists}: the lists a cashier may choose from at the till of this shift, the default
     * one first, with the rules the till shows its prices by. Lists that are not offered themselves are among them when
     * the percentages of another one are taken from them ({@code offered} false). Nothing at all when there is nothing
     * to choose: no list but the default one is offered, or the tills of this company use none.
     */
    public List<Map<String, Object>> forTill(String cashSessionId) {
        List<TillList> usable = active() ? lists(branchOf(cashSessionId, null)) : List.of();
        if (usable.stream().noneMatch(l -> l.offered() && !l.standard())) {
            return List.of();
        }
        List<TillList> needed = new ArrayList<>(usable.stream().filter(TillList::offered).toList());
        for (int i = 0; i < needed.size(); i++) {
            TillList base = find(needed.get(i).basePricelistId(), usable);
            if (base != null && !needed.contains(base)) {
                needed.add(base);
            }
        }
        Map<String, List<Map<String, Object>>> rules = engine.getObject()
                .tillRules(needed.stream().map(TillList::id).toList(), BusinessZone.today());
        List<Map<String, Object>> out = new ArrayList<>();
        for (TillList l : needed) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", l.id());
            row.put("code", l.code());
            row.put("name", l.name());
            row.put("isDefault", l.standard());
            row.put("offered", l.offered());
            row.put("basePricelistId", l.basePricelistId());
            row.put("validFrom", l.validFrom());
            row.put("validTo", l.validTo());
            row.put("items", rules.getOrDefault(l.id(), List.of()));
            out.add(row);
        }
        return out;
    }

    // ------------------------------------------------------------------ helpers

    private static TillList find(Object id, List<TillList> lists) {
        return lists.stream().filter(l -> l.id().equals(id)).findFirst().orElse(null);
    }

    private List<TillList> lists(String branchId) {
        PricingEngine e = engine.getIfAvailable();
        LocalDate day = day();
        return e == null ? List.of() : ReadMemo.get(() -> e.tillLists(branchId, day), "PosPriceLists.lists", org(),
                branchId, day);
    }

    /**
     * The branch a sale is made at: the one of the till's shift (null for a till of no branch), else, where no shift is
     * known yet, the one the request names.
     */
    private String branchOf(String cashSessionId, String branchId) {
        List<String> till = cashSessionId == null ? List.of() : jdbc.sql("SELECT \"branchId\" FROM \"CashSession\""
                + " WHERE id = ? AND \"organizationId\" = ?").params(cashSessionId, org()).query(String.class).list();
        return till.isEmpty() ? branchId : till.getFirst();
    }
}
