package com.inventoryerp.accounting.opening;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S108: an old balance is never business of the day it was entered. Three companies do the same business; one has
 * no old balances, one entered them on the older Opening Balances page, one moved with a cut-off date. Every report of
 * the library and of Sales → Reporting, and the other routes with figures, must say the same in all three. Old balances
 * show where they belong: in {@link #OPEN_AMOUNTS} and in the fields of {@link #BESIDES}, nowhere else.
 */
class OldBalancesInReportsIT extends SameBusinessFixtures {

    /**
     * Routes with figures that are neither in the report library nor in Sales → Reporting. {@code {period}} is
     * {@code from} and {@code to}, a name in {@code <>} the id of that partner, a code in {@code <>} that account.
     */
    private static final List<String> ROUTES = List.of(
            // sold, bought, taxed
            "/reports/ar/revenue-by-customer?{period}", "/reports/ar/revenue-by-period?{period}",
            "/reports/ar/sales-analysis?groupBy=customer&{period}",
            "/reports/ar/sales-analysis?groupBy=product&{period}",
            "/reports/ar/sales-analysis?groupBy=branch&{period}", "/reports/ar/sales-analysis?groupBy=month&{period}",
            "/reports/tax/summary?{period}", "/reports/tax/pack?{period}", "/tax-settlements/preview?{period}",
            "/reports/branches/comparison?{period}", "/reports/flow-summary?{period}", "/analytics/sales?{period}",
            "/analytics/finance?{period}", "/analytics/procurement?{period}", "/analytics/branches?{period}",
            "/analytics/aggregates?{period}", "/analytics/sales/documents?kpi=invoices&{period}",
            "/sales/analytics/dashboard", "/sales/analytics/kpis?{period}", "/sales/analytics/profitability?{period}",
            "/sales/analytics/forecast", "/sales/analytics/presentation?{period}", "/sales/reports/summary",
            "/sales/report-center/dashboard?{period}", "/procurement/analytics/dashboard?{period}",
            "/procurement/analytics/spend?{period}", "/procurement/suppliers/stats", "/procurement/suppliers/balances",
            "/procurement/suppliers", "/sales/customers/stats", "/sales/customers/balances",
            "/sales/customers/<Buyer A>/profile", "/crm/analytics/partner/<Buyer A>", "/crm/customers/<Buyer A>",
            "/crm/dashboard", "/crm/reports",
            // the ledger
            "/analytic-dimensions/reports/trial-balance?{period}", "/analytic-dimensions/reports/lines?{period}",
            "/reports/accounting/consolidated?statement=tb&{period}",
            "/reports/accounting/consolidated?statement=pl&{period}",
            "/withholding-certificates/report?{period}", "/reports/accounting/trial-balance?{period}",
            "/reports/accounting/detailed?{period}",
            "/reports/accounting/account-ledger/<1100>?{period}", "/reports/accounting/account-ledger/<1300>?{period}",
            "/reports/accounting/general-ledger?{period}", "/reports/accounting/profit-and-loss?{period}",
            "/reports/accounting/cash-flow?{period}", "/reports/accounting/balance-sheet?asOf={to}",
            "/reports/accounting/balance-sheet/detailed?asOf={to}", "/reports/accounting/tieout",
            "/cost-centers/reports/profit-and-loss?{period}", "/accounts/cash-flow",
            "/accounts/cash-flow/report?{period}",
            "/accounts/cash-flow/overview", "/accounts/cash-flow/activity?{period}", "/reports/dashboard-kpi",
            "/reports/dashboard-activity",
            // owed
            "/reports/ar/aging", "/reports/ar/customer-balances", "/reports/ar/outstanding", "/reports/ap/aging",
                    "/reports/ar/customers/<Buyer A>/statement?{period}",
                    "/reports/ap/suppliers/<Supplier S>/statement?{period}",
                    "/vendor-bills/suppliers/<Supplier S>/ledger", "/vendor-bills/payment-schedule",
                    "/analytics/sales/documents?kpi=receivables&{period}",
                    "/analytics/finance/documents?kpi=receivables&{period}",
                    "/analytics/finance/documents?kpi=payables&{period}", "/credit-control/customers", "/invoices",
                    "/vendor-bills", "/customer-deposits", "/payments", "/supplier-payments",
                    "/sales/statements/outstanding", "/sales/statements/<Buyer A>?{period}",
                    "/sales/collections/worklist");

    /** What is owed or held on a day, and lists of all documents or entries: old balances belong there. */
    private static final Set<String> OPEN_AMOUNTS = Set.of("fs.balance-sheet", "ar.aging-summary", "ar.aging-detail",
            "ar.open-invoices", "ar.overdue", "ar.summary", "ar.credit-utilization", "ar.reconciliation",
            "ar.customer-advances", "ap.aging-summary", "ap.aging-detail", "ap.open-bills", "ap.upcoming-payments",
            "ap.payment-forecast", "ap.liability-summary", "ap.reconciliation", "cash.forecast", "cash.position",
            "mgmt.ratios", "branch.trial-balance", "branch.balance-sheet", "fx.currency-balances", "adv.ecl",
            "sales outstanding-invoices", "sales overdue-invoices", "sales invoice-aging", "sales outstanding-balances",
            "/reports/accounting/balance-sheet", "/reports/accounting/balance-sheet/detailed", "/reports/ar/aging",
            "/reports/ar/customer-balances", "/reports/ar/outstanding", "/reports/ap/aging",
            "/vendor-bills/payment-schedule", "/vendor-bills/suppliers/<Supplier S>/ledger",
            "/sales/statements/outstanding", "/sales/collections/worklist", "/accounts/cash-flow",
            "/accounts/cash-flow/overview", "/analytics/sales/documents?kpi=receivables",
            "/analytics/finance/documents?kpi=receivables", "/analytics/finance/documents?kpi=payables",
            // everything that was entered
            "/invoices", "/vendor-bills", "/customer-deposits", "gl.journal-register",
            "/reports/accounting/general-ledger", "audit.trail", "audit.backdated", "audit.manual-journals",
            "audit.anomalies",
            // a customer taken over from the old books is not a new one
            "sales customer-acquisition");

    private static final Besides NOTHING = Besides.of("", "");

    /** The fields that show old balances in a report about something else. */
    private static final Map<String, Besides> BESIDES = new LinkedHashMap<>();

    /**
     * Those of them that show the ledger. Balances of the older page have no balance date, so there they are movements
     * of their day, as before; only the company with a cut-off date is compared.
     */
    private static final Set<String> LEDGER = new HashSet<>();

    static {
        // what customers and suppliers owe, beside other figures
        besides("outstanding|overdue|oldestDue", "invoiced|collected", "sales customer-receivables");
        besides("due|count|rate", "", "sales collection-performance");
        besides("outstanding|overdue|rate", "", "sales salesperson-collections");
        besides("Opening balance|old|balance|count|totals/amount", "", "sales advance-payments");
        besides("openReceivables", "", "/reports/branches/comparison", "/analytics/branches");
        besides("billsToPay|invoicesToCollect", "", "/reports/flow-summary");
        besides("customerDebt|overdueDebt|customerDebtAging|customerDebtByCustomer", "", "/analytics/sales");
        besides("receivables|payables|receivablesAging|payablesAging|receivablesByCustomer|payablesBySupplier"
                + "|closingCash", "", "/analytics/finance");
        besides("overdueReceivables", "", "/sales/analytics/dashboard");
        besides("newCustomers", "", "/sales/analytics/kpis");
        besides("newCustomers|receivables", "", "/sales/analytics/presentation");
        besides("outstanding|overdue", "", "/sales/report-center/dashboard", "/sales/customers/<Buyer A>/profile");
        besides("outstanding|overdue|withBalance", "", "/sales/customers/stats");
        besides("overdue|payable|withBalance", "", "/procurement/suppliers/stats");
        besides("overdueBills|toPay", "", "/procurement/analytics/dashboard");
        besides("openReceivable", "", "/crm/analytics/partner/<Buyer A>");
        // "oldDebts": those that wait until the move is finished, beside the credit that is left
        besides("openReceivables|overdueReceivables|invoices|oldDebts", "", "/crm/customers/<Buyer A>");
        besides("arAging|apAging|cashPosition|openInvoices|overdueInvoices", "", "/reports/dashboard-kpi");
        besides("glBalance|subLedgerBalance", "", "/reports/accounting/tieout");
        // the ledger over a period: opening and closing figures, never a movement
        ledger("openingDebit|openingCredit|oldDebit|oldCredit|closingDebit|closingCredit|count", "debit|credit",
                "fs.trial-balance");
        ledger("opening|old|closing|count", "debit|credit", "gl.account-activity", "adv.deferred-revenue");
        ledger("OPENING_CASH|OLD_BALANCES|CLOSING_CASH|openingCash|closingCash", "", "fs.cash-flow",
                "fs.cash-flow-direct");
        ledger("OPENING|OLD_BALANCES|CLOSING", "", "fs.changes-in-equity");
        ledger("OLD:|balance", "debit|credit", "gl.general-ledger", "cash.cash-book", "ar.customer-ledger",
                "ap.supplier-ledger", "ar.customer-statement", "ap.supplier-statement");
        ledger("old", "", "gl.journal-lines");
        ledger("", "", "adv.retained-earnings", "/analytic-dimensions/reports/lines");
        ledger("oldBalances", "", "/analytic-dimensions/reports/trial-balance", "/reports/accounting/trial-balance",
                "/reports/accounting/consolidated?statement=tb");
        ledger("oldBalances|opening|closing|balance", "debit|credit", "/reports/accounting/detailed");
        ledger("oldBalances|openingBalance|closingBalance|balance", "", "/reports/accounting/account-ledger/<1100>",
                "/reports/accounting/account-ledger/<1300>");
        ledger("oldBalances|openingCash|closingCash|actualClosingCash", "", "/reports/accounting/cash-flow");
        ledger("oldBalances|openingBalance|closingBalance|runningBalance", "", "/accounts/cash-flow/report");
        ledger("oldBalances|openingBalance|closingBalance|balance|aging|netBalance|documentsTotal|openInvoices", "",
                "/reports/ar/customers/<Buyer A>/statement", "/reports/ap/suppliers/<Supplier S>/statement",
                "/sales/statements/<Buyer A>");
    }

    private static void besides(String hidden, String moved, String... reports) {
        for (String r : reports) {
            BESIDES.put(r, Besides.of(hidden, moved));
        }
    }

    private static void ledger(String hidden, String moved, String... reports) {
        besides(hidden, moved, reports);
        LEDGER.addAll(List.of(reports));
    }

    /** Reports about one partner. */
    private static final Map<String, String> PARTNER_OF = Map.of("ar.customer-statement", "Buyer A",
            "ap.supplier-statement", "Supplier S");

    private static final Pattern NAME = Pattern.compile("<([^>]+)>");

    private final Map<String, Shop> shops = new LinkedHashMap<>();

    @BeforeAll
    void sameBusiness() {
        for (String kind : List.of("without old balances", "older page", "cut-off date")) {
            Shop s = shop();
            shops.put(kind, s);
            if (kind.equals("cut-off date")) {
                cutOff(s.books, lastMonth());
                postOld(s.books, with(debt(s.partner("Buyer A"), 2_500_000, "OLD-001"), "dueDate", lastMonth()
                        .minusDays(20).toString()), debt(s.partner("Old debtor"), 750_000, "OLD-002"),
                        advance(s.partner("Old debtor"), 300_000, "not_declared"));
                oldBank(s, start(lastMonth(), KAMPALA), 10_000_000);
            }
            lastMonthsBusiness(s);
            if (kind.equals("older page")) {
                olderPage(s, lastMonth().plusDays(2));
            }
            closePeriod(s.books, lastMonth().plusDays(3).toString());
            if (kind.equals("cut-off date")) {
                postOld(s.books, debt(s.partner("Buyer B"), 333_000, "OLD-009"));
                oldBank(s, Instant.now(), 3_000_000);
            }
            thisMonthsBusiness(s);
            nightlyTieOut(s);
            nameAccounts(s);
        }
    }

    @Test
    @DisplayName("every report says the same with old balances as without, except where it shows open amounts")
    void sameFigures() {
        Shop plain = shops.get("without old balances");
        Map<String, Request> requests = requests(plain);
        Map<String, JsonNode> expected = new LinkedHashMap<>();
        requests.forEach((name, r) -> expected.put(name, answer(plain, r)));
        List<String> unanswered = expected.entrySet().stream().filter(e -> !"200".equals(e.getValue()
                .get("status").asString()) || e.getValue().get("answer").isNull()).map(e -> e.getKey() + ": "
                + e.getValue()).toList();
        assertThat(unanswered).as("reports that answer nothing prove nothing").isEmpty();
        assertThat(requests.values().stream().map(Request::report).toList()).as("reports named above")
                .containsAll(OPEN_AMOUNTS).containsAll(BESIDES.keySet());
        List<String> wrong = new ArrayList<>();
        for (String kind : List.of("older page", "cut-off date")) {
            requests.forEach((name, r) -> {
                Besides besides = kind.equals("older page") && LEDGER.contains(r.report()) ? null
                        : BESIDES.getOrDefault(r.report(), NOTHING);
                if (besides != null && !OPEN_AMOUNTS.contains(r.report())) {
                    Map<String, String> found = differences(without(besides, expected.get(name)),
                            without(besides, answer(shops.get(kind), r)));
                    if (!found.isEmpty()) {
                        wrong.add(kind + ": " + name + "\n      " + String.join("\n      ", found.entrySet().stream()
                                .limit(6).map(e -> e.getKey() + ": " + e.getValue()).toList()));
                    }
                }
            });
        }
        assertThat(wrong).as(wrong.size() + " reports count old balances").isEmpty();
    }

    // ------------------------------------------------------------------ what is asked

    /** One request; {@code report} is the id or route it asks. */
    private record Request(String report, String method, String path, Map<String, Object> body) {}

    private JsonNode answer(Shop s, Request r) {
        Map<String, Object> body = r.body() == null ? null : new LinkedHashMap<>(r.body());
        if (PARTNER_OF.containsKey(r.report())) {
            body.put("partnerIds", List.of(s.partner(PARTNER_OF.get(r.report()))));
        }
        Res res = as(s.books, r.method(), NAME.matcher(r.path()).replaceAll(m -> s.partners.containsKey(m.group(1))
                ? s.partner(m.group(1)) : account(s.books.org(), m.group(1))), body);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", res.status());
        out.put("answer", res.body());
        return named(s, mapper.valueToTree(out));
    }

    /**
     * Every report for last month, in which the cut-off date lies, and for this month, in which one more balance is
     * found.
     */
    private Map<String, Request> requests(Shop s) {
        Map<String, Request> out = new LinkedHashMap<>();
        Map<String, String[]> periods = new LinkedHashMap<>();
        String today = today(s.books);
        periods.put("last month", new String[] {lastMonth().toString(), thisMonth().minusDays(1).toString()});
        periods.put("this month", new String[] {thisMonth().toString(), today});
        for (JsonNode category : okAs(s.books, 200, "GET", "/reports/library", null)) {
            for (JsonNode d : category.get("reports")) {
                if (d.get("engine").asBoolean()) {
                    library(d, periods, out);
                }
            }
        }
        for (JsonNode category : okAs(s.books, 200, "GET", "/sales/report-center/catalog", null).get("categories")) {
            for (JsonNode d : category.get("reports")) {
                String key = d.get("key").asString();
                periods.forEach((name, p) -> out.put("sales " + key + ", " + name, new Request("sales " + key, "GET",
                        "/sales/report-center/run/" + key + "?from=" + p[0] + "&to=" + p[1], null)));
            }
        }
        for (String route : ROUTES) {
            String report = route.replaceAll("[?&](\\{period}|asOf=\\{to})", "");
            if (!route.contains("{")) {
                out.put(report, new Request(report, "GET", route, null));
                continue;
            }
            periods.forEach((name, p) -> out.put(report + ", " + name, new Request(report, "GET", route.replace(
                    "{period}", "from=" + p[0] + "&to=" + p[1]).replace("{to}", p[1]), null)));
        }
        return out;
    }

    private static void library(JsonNode definition, Map<String, String[]> periods, Map<String, Request> out) {
        String id = definition.get("id").asString();
        Set<String> filters = new LinkedHashSet<>();
        definition.get("filters").forEach(f -> filters.add(f.asString()));
        String path = "/reports/run/" + id;
        if (filters.contains("PERIOD")) {
            periods.forEach((name, p) -> out.put(id + ", " + name, new Request(id, "POST", path, Map.of("from", p[0],
                    "to", p[1], "limit", 500))));
        } else if (filters.contains("AS_OF")) {
            List.of("last month", "this month").forEach(name -> out.put(id + ", " + name, new Request(id, "POST", path,
                    Map.of("asOf", periods.get(name)[1], "limit", 500))));
        } else {
            out.put(id, new Request(id, "POST", path, Map.of()));
        }
    }
}
