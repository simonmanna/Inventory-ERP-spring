package com.inventoryerp.sync.application;

import com.inventoryerp.accounting.domain.CashRegister;
import com.inventoryerp.core.domain.Partner;
import com.inventoryerp.core.domain.ProductCategory;
import com.inventoryerp.core.domain.Tax;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.pos.domain.AccompanimentGroup;
import com.inventoryerp.pos.domain.MenuCategory;
import com.inventoryerp.pos.domain.MenuItem;
import com.inventoryerp.pos.domain.ModifierGroup;
import com.inventoryerp.pos.domain.PosTable;
import com.inventoryerp.shared.web.ApiException;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Who may make which entry from a till or phone (docs/spec/sync.md, "Entries from a device: who may"). One of the named
 * rights is enough. They are the rights of the matching web page; where the phone opens its screen with another right,
 * that one counts too, so that work the phone allowed is not refused afterwards. Entries that are not listed here are
 * checked where they are carried out, or only record what has happened at the till (sales, cash, opened drawers).
 */
final class SyncEntryRights {

    /** {@code add} for a new row, {@code change} for one that exists ({@code entity}); without entity only {@code add}. */
    private record Rule(Class<?> entity, List<String> add, List<String> change) {}

    private static final Map<String, Rule> RULES = Map.ofEntries(
            // A seller adds the customer of a sale at the till; refusing it would make the sale fail too.
            upsert("customer.upsert", Partner.class, List.of(Permissions.PARTNER__CREATE, Permissions.POS__CHECKOUT),
                    Permissions.PARTNER__UPDATE),
            only("customer.delete", Permissions.PARTNER__DELETE),
            upsert("menuCategory.upsert", MenuCategory.class, List.of(Permissions.MENU_CATEGORIES__CREATE,
                    Permissions.PRODUCT__CREATE, Permissions.PRODUCT__UPDATE), Permissions.MENU_CATEGORIES__EDIT,
                    Permissions.PRODUCT__UPDATE),
            only("menuCategory.delete", Permissions.MENU_CATEGORIES__DELETE, Permissions.PRODUCT__DELETE),
            upsert("menuItem.upsert", MenuItem.class, List.of(Permissions.MENU__CREATE, Permissions.PRODUCT__CREATE,
                    Permissions.PRODUCT__UPDATE), Permissions.MENU__EDIT, Permissions.PRODUCT__UPDATE),
            only("menuItem.delete", Permissions.MENU__DELETE, Permissions.PRODUCT__DELETE),
            upsert("modifierGroup.upsert", ModifierGroup.class, List.of(Permissions.PRODUCT__CREATE,
                    Permissions.PRODUCT__UPDATE), Permissions.PRODUCT__UPDATE),
            only("modifierGroup.delete", Permissions.PRODUCT__DELETE),
            upsert("accompanimentGroup.upsert", AccompanimentGroup.class, List.of(Permissions.PRODUCT__CREATE,
                    Permissions.PRODUCT__UPDATE), Permissions.PRODUCT__UPDATE),
            only("accompanimentGroup.delete", Permissions.PRODUCT__DELETE),
            upsert("tax.upsert", Tax.class, List.of(Permissions.TAX__CREATE, Permissions.TAX__UPDATE),
                    Permissions.TAX__UPDATE),
            only("tax.delete", Permissions.TAX__DELETE),
            upsert("productCategory.upsert", ProductCategory.class, List.of(Permissions.PRODUCT_CATEGORY__CREATE,
                    Permissions.PRODUCT__CREATE, Permissions.PRODUCT__UPDATE), Permissions.PRODUCT_CATEGORY__UPDATE,
                    Permissions.PRODUCT__UPDATE),
            only("productCategory.delete", Permissions.PRODUCT_CATEGORY__DELETE, Permissions.PRODUCT__DELETE),
            upsert("posTable.upsert", PosTable.class, List.of(Permissions.TABLES__CREATE, Permissions.TABLES__EDIT),
                    Permissions.TABLES__EDIT),
            only("posTable.delete", Permissions.TABLES__DELETE),
            upsert("cashRegister.upsert", CashRegister.class, List.of(Permissions.CASH_REGISTER__CREATE,
                    Permissions.CASH_REGISTER__UPDATE), Permissions.CASH_REGISTER__UPDATE),
            only("cashRegister.delete", Permissions.CASH_REGISTER__DELETE),
            only("reservation.create", Permissions.TABLES__RESERVE),
            only("reservation.seat", Permissions.TABLES__RESERVE),
            only("reservation.cancel", Permissions.TABLES__RESERVE),
            only("reservation.noShow", Permissions.TABLES__RESERVE),
            only("stock.in", Permissions.INVENTORY_DOC__CREATE, Permissions.PROCUREMENT__PURCHASE_ORDER__RECEIVE),
            only("stock.out", Permissions.INVENTORY_DOC__CREATE),
            only("stock.count", Permissions.INVENTORY_COUNT__COUNT),
            only("expense.create", Permissions.EXPENSE__CREATE));

    private SyncEntryRights() {}

    private static Map.Entry<String, Rule> upsert(String type, Class<?> entity, List<String> add, String... change) {
        return Map.entry(type, new Rule(entity, add, List.of(change)));
    }

    private static Map.Entry<String, Rule> only(String type, String... rights) {
        return Map.entry(type, new Rule(null, List.of(rights), List.of()));
    }

    /** 403 when the person of the current context may not make this entry; {@code exists} looks an entity up. */
    static void check(String type, Predicate<Class<?>> exists) {
        Rule rule = RULES.get(type);
        if (rule == null) {
            return;
        }
        List<String> need = rule.entity() != null && exists.test(rule.entity()) ? rule.change() : rule.add();
        if (need.stream().noneMatch(TenantContext::has)) {
            throw ApiException.forbidden("Missing required permission(s): " + need.get(0));
        }
    }
}
