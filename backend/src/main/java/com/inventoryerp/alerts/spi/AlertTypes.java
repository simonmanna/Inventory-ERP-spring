package com.inventoryerp.alerts.spi;

import com.inventoryerp.kernel.security.Permissions;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/** The alert catalog: every type with its defaults. A type is added here and fed by one or more sources. */
public final class AlertTypes {

    public static final String STOCK_BELOW_REORDER = "stock_below_reorder";
    public static final String WEIGHBRIDGE_EXCEPTION = "weighbridge_exception";
    public static final String YIELD_BELOW_THRESHOLD = "yield_below_threshold";
    public static final String CURING_RELEASE_DUE = "curing_release_due";
    public static final String EXPIRING_DOCUMENT = "expiring_document";
    public static final String OVERDUE_MAINTENANCE = "overdue_maintenance";
    public static final String CREDIT_LIMIT_BREACH = "credit_limit_breach";
    public static final String BUDGET_OVERRUN = "budget_overrun";
    public static final String CAPA_OVERDUE = "capa_overdue";
    public static final String LP_AGENT_HEALTH = "lp_agent_health";
    public static final String QUALITY_ALERT_OPEN = "quality_alert_open";
    /** IIP E2: active lots with stock that expire within the lead days (or already expired). */
    public static final String EXPIRING_LOT = "expiring_lot";
    /** IIP E8: locations with ABC-classified products due for a cycle count (opt-in setting). */
    public static final String CYCLE_COUNT_DUE = "cycle_count_due";
    /** POS readiness W3: kitchen print jobs that failed, may have printed, or are stuck in the queue. */
    public static final String POS_PRINT_FAILED = "pos_print_failed";
    /** POS readiness W3: POS fiscal operations that failed, or whose outcome has stayed unknown. */
    public static final String POS_FISCAL_FAILED = "pos_fiscal_failed";
    /** Sales and other money of a till that the server refused and nobody has dealt with. */
    public static final String POS_SALES_REFUSED = "pos_sales_refused";
    /** Closed shifts nobody has reconciled. */
    public static final String SHIFT_NOT_RECONCILED = "shift_not_reconciled";

    /** ADR-S107 DC-FC-10: a forecast whose actuals fell outside its 80 % range three months running. */
    public static final String FORECAST_DRIFT = "forecast_drift";
    /** Decision Center early warnings: cash, budget, stock-out, credit limit (ADR-S107 DC-INS-9). */
    public static final String DECISION_WARNING = "decision_warning";
    /** Decision Register: implemented decisions whose review date has come (ADR-S107 DC-DEC-7). */
    public static final String DECISION_REVIEW_DUE = "decision_review_due";
    /** Scanned every hour: what the yard should act on today. */
    public static final String HOURLY = "hourly";
    /** Scanned once a day, before the working day. */
    public static final String DAILY = "daily";

    public static final String CHANNEL_IN_APP = "in_app";
    public static final String CHANNEL_EMAIL = "email";
    public static final String CHANNEL_WHATSAPP = "whatsapp";
    public static final List<String> CHANNELS = List.of(CHANNEL_IN_APP, CHANNEL_EMAIL, CHANNEL_WHATSAPP);

    public static final String REPEAT_DAILY = "daily";
    public static final String REPEAT_WEEKLY = "weekly";
    public static final String REPEAT_MONTHLY = "monthly";
    public static final List<String> REPEATS = List.of(REPEAT_DAILY, REPEAT_WEEKLY, REPEAT_MONTHLY);

    /**
     * One alert type.
     *
     * @param thresholdUnit {@code percent}, {@code days} or {@code hours}; null when the type has no threshold
     * @param thresholdHelp what the threshold means, shown on the rule form
     */
    public record Definition(String type, String label, String cadence, BigDecimal defaultThreshold,
            String thresholdUnit, String thresholdHelp, String defaultRepeat, List<String> defaultChannels) {}

    private static final List<String> BELL_AND_EMAIL = List.of(CHANNEL_IN_APP, CHANNEL_EMAIL);

    public static final List<Definition> ALL = List.of(
            // The replenishment scan already rings the bell when an alert opens, so this type starts on e-mail alone.
            new Definition(STOCK_BELOW_REORDER, "Stock below reorder level", HOURLY, null, null, null, REPEAT_DAILY,
                    List.of(CHANNEL_EMAIL)),
            new Definition(WEIGHBRIDGE_EXCEPTION, "Weighbridge exceptions", HOURLY, BigDecimal.ZERO, "hours",
                    "Alert when an exception has waited for a decision this many hours", REPEAT_DAILY, BELL_AND_EMAIL),
            new Definition(CURING_RELEASE_DUE, "Curing release due", HOURLY, new BigDecimal("24"), "hours",
                    "Alert this many hours before the minimum curing time ends", REPEAT_DAILY,
                    List.of(CHANNEL_IN_APP)),
            new Definition(YIELD_BELOW_THRESHOLD, "Yield below threshold", DAILY, new BigDecimal("90"), "percent",
                    "Minimum yield over the last 7 days: crushing output on feed, good blocks on blocks cured",
                    REPEAT_WEEKLY, BELL_AND_EMAIL),
            new Definition(EXPIRING_DOCUMENT, "Expiring documents and licences", DAILY, new BigDecimal("30"), "days",
                    "Lead days for quarry licences and employee documents; fleet documents use their own lead days",
                    REPEAT_WEEKLY, BELL_AND_EMAIL),
            new Definition(OVERDUE_MAINTENANCE, "Overdue maintenance", DAILY, BigDecimal.ZERO, "days",
                    "Alert when an asset's maintenance is this many days late; fleet services alert when overdue",
                    REPEAT_WEEKLY, BELL_AND_EMAIL),
            new Definition(CREDIT_LIMIT_BREACH, "Credit limit breaches", DAILY, new BigDecimal("100"), "percent",
                    "Alert when a customer's exposure reaches this share of their limit", REPEAT_WEEKLY,
                    BELL_AND_EMAIL),
            new Definition(BUDGET_OVERRUN, "Budget overruns", DAILY, new BigDecimal("100"), "percent",
                    "Alert when spending reaches this share of the budget so far", REPEAT_WEEKLY, BELL_AND_EMAIL),
            new Definition(CAPA_OVERDUE, "Overdue corrective actions", DAILY, null, null, null, REPEAT_WEEKLY,
                    BELL_AND_EMAIL),
            new Definition(FORECAST_DRIFT, "Forecasts off track", DAILY, null, null, null, REPEAT_MONTHLY,
                    BELL_AND_EMAIL),
            new Definition(DECISION_WARNING, "Decision Center warnings", DAILY, null, null, null, REPEAT_WEEKLY,
                    BELL_AND_EMAIL),
            new Definition(DECISION_REVIEW_DUE, "Decisions due for review", DAILY, null, null, null, REPEAT_WEEKLY,
                    BELL_AND_EMAIL),
            new Definition(LP_AGENT_HEALTH, "Loss-prevention edge agents offline or degraded", HOURLY, BigDecimal.ZERO,
                    "hours", "Alert when an edge agent has been offline or degraded this many hours", REPEAT_DAILY,
                    BELL_AND_EMAIL),
            new Definition(QUALITY_ALERT_OPEN, "Quality alerts left open", DAILY, new BigDecimal("3"), "days",
                    "Alert when a quality alert has stayed open this many days", REPEAT_WEEKLY, BELL_AND_EMAIL),
            new Definition(EXPIRING_LOT, "Expiring lots", DAILY, null, "days",
                    "Lead days before a lot expires; blank uses the inventory setting Expiry Alert Lead Days (default"
                            + " 30)", REPEAT_WEEKLY, BELL_AND_EMAIL),
            new Definition(CYCLE_COUNT_DUE, "Cycle counts due", DAILY, null, null, null, REPEAT_WEEKLY,
                    BELL_AND_EMAIL),
            new Definition(POS_PRINT_FAILED, "Kitchen tickets not printed", HOURLY, BigDecimal.ZERO, "hours",
                    "Alert when a kitchen ticket has been failed, unconfirmed or waiting this many hours (a waiting"
                            + " ticket always gets 10 minutes)", REPEAT_DAILY, BELL_AND_EMAIL),
            new Definition(POS_FISCAL_FAILED, "POS fiscal receipts not issued", HOURLY, new BigDecimal("1"), "hours",
                    "Alert when a fiscal operation has been unanswered this many hours; a failed one alerts at once",
                    REPEAT_DAILY, BELL_AND_EMAIL),
            new Definition(POS_SALES_REFUSED, "Till sales the server refused", HOURLY, BigDecimal.ZERO, "hours",
                    "Alert when a refused sale, refund, payment or expense of a till has waited this many hours",
                    REPEAT_DAILY, BELL_AND_EMAIL),
            new Definition(SHIFT_NOT_RECONCILED, "Shifts not reconciled", DAILY, new BigDecimal("24"), "hours",
                    "Alert when a closed shift has waited this many hours to be reconciled", REPEAT_WEEKLY,
                    BELL_AND_EMAIL));

    /** Who receives a type until its rule says otherwise. */
    public static final String DEFAULT_RECIPIENT_PERMISSION = Permissions.ALERTS__READ;

    /**
     * IIP E2/E8: types whose recipients default to an inventory permission instead of {@code alerts:read} (the people
     * who can act on them). A rule's own recipient permission still wins.
     */
    private static final Map<String, String> TYPE_RECIPIENT_PERMISSIONS = Map.of(EXPIRING_LOT,
            Permissions.INVENTORY_DOC__APPROVE, CYCLE_COUNT_DUE, Permissions.INVENTORY_COUNT__SUBMIT,
            // POS readiness W3: the people who can reprint a ticket or retry a fiscal operation
            POS_PRINT_FAILED, Permissions.POS__OVERRIDE, POS_FISCAL_FAILED, Permissions.POS__OVERRIDE,
            // the people who can book a refused sale, and those who can reconcile a shift
            POS_SALES_REFUSED, Permissions.POS__OVERRIDE, SHIFT_NOT_RECONCILED, Permissions.CASH_SESSION__RECONCILE,
            // ADR-S107: the people who read the Decision Center's financial pages
            FORECAST_DRIFT, Permissions.DECISION__FINANCE,
            DECISION_WARNING, Permissions.DECISION__FINANCE, DECISION_REVIEW_DUE, Permissions.DECISION__APPROVE);

    /** Who receives {@code type} until its rule says otherwise. */
    public static String defaultRecipientPermission(String type) {
        return TYPE_RECIPIENT_PERMISSIONS.getOrDefault(type, DEFAULT_RECIPIENT_PERMISSION);
    }

    private AlertTypes() {}

    /** The definition of {@code type}, or null when the catalog has no such type. */
    public static Definition definition(String type) {
        return ALL.stream().filter(d -> d.type().equals(type)).findFirst().orElse(null);
    }
}
