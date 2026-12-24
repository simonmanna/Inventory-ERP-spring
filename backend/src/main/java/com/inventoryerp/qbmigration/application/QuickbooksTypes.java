package com.inventoryerp.qbmigration.application;

import java.util.Map;
import java.util.Set;

/** What the type codes of a QuickBooks list file (IIF) mean here. */
final class QuickbooksTypes {

    /** {@code ACCNTTYPE} → the account category a new account gets unless the user picks another one. */
    static final Map<String, String> CATEGORY = Map.ofEntries(Map.entry("BANK", "bank"), Map.entry("AR", "receivable"),
            Map.entry("OCASSET", "current_asset"), Map.entry("FIXASSET", "non_current_asset"),
            Map.entry("OASSET", "non_current_asset"), Map.entry("AP", "payable"),
            Map.entry("CCARD", "current_liability"), Map.entry("OCLIAB", "current_liability"),
            Map.entry("LTLIAB", "non_current_liability"), Map.entry("EQUITY", "equity"), Map.entry("INC", "revenue"),
            Map.entry("COGS", "cost_of_goods_sold"), Map.entry("EXP", "operating_expense"),
            Map.entry("EXINC", "other_income"), Map.entry("EXEXP", "other_expense"));

    /** {@code ACCNTTYPE} → the classification its account must have here. */
    static final Map<String, String> CLASSIFICATION = Map.ofEntries(Map.entry("BANK", "asset"), Map.entry("AR", "asset"),
            Map.entry("OCASSET", "asset"), Map.entry("FIXASSET", "asset"), Map.entry("OASSET", "asset"),
            Map.entry("AP", "liability"), Map.entry("CCARD", "liability"), Map.entry("OCLIAB", "liability"),
            Map.entry("LTLIAB", "liability"), Map.entry("EQUITY", "equity"), Map.entry("INC", "revenue"),
            Map.entry("COGS", "expense"), Map.entry("EXP", "expense"), Map.entry("EXINC", "revenue"),
            Map.entry("EXEXP", "expense"));

    /** The accounts invoices and bills post to: they are matched to the ones here, never created a second time. */
    static final Set<String> CONTROL = Set.of("AR", "AP");

    /** {@code INVITEMTYPE} → product type; every other type is not a product here. */
    static final Map<String, String> PRODUCT = Map.of("INVENTORY", "stockable", "PART", "consumable", "SERV", "service",
            "OTHC", "service");

    private QuickbooksTypes() {}
}
