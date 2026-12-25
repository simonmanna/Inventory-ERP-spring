package com.inventoryerp.accounting.application;

import com.inventoryerp.kernel.common.ReadMemo;
import com.inventoryerp.shared.web.ApiException;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * One tender-account resolver for POS, invoice collections and refunds (port of {@code tender-account.ts});
 * no electronic-to-cash fallback.
 */
public final class TenderAccount {

    private TenderAccount() {}

    /** Tender kinds a POS payment method may be configured as. */
    public static final List<String> POS_TENDER_METHODS = List.of("cash", "bank", "card", "mobile_money", "store_credit");

    /** Account category keys that may back each tender method. */
    public static final Map<String, List<String>> ALLOWED_CATEGORIES_BY_METHOD = Map.of(
            "cash", List.of("cash", "petty_cash"),
            "bank", List.of("bank"),
            "cheque", List.of("bank"),
            "card", List.of("bank", "current_asset"),
            "mobile_money", List.of("mobile_money"),
            "store_credit", List.of("current_liabilities", "other_current_liabilities"),
            "gift_card", List.of("current_liability", "current_liabilities"));

    private static final Map<String, String> MAPPING_BY_METHOD = Map.of("cash", "default_cash", "bank", "default_bank",
            "cheque", "default_bank", "card", "card_clearing", "mobile_money", "mobile_money", "store_credit", "store_credit",
            "gift_card", "gift_card");

    /** Resolved tender: account, journal and (for a register shift) the session id. */
    public record Resolved(String accountId, String journalCode, String cashSessionId) {}

    public static Resolved resolve(JdbcClient jdbc, AccountDeterminationService determination, String organizationId,
            String method, String accountId, String cashSessionId) {
        return resolve(jdbc, determination, organizationId, method, accountId, cashSessionId, null);
    }

    /**
     * As {@link #resolve(JdbcClient, AccountDeterminationService, String, String, String, String)}; a payment in
     * {@code foreignCurrency} (R-8, ADR-S076) may also use a designated bank, cash or mobile-money account held in that
     * same currency, outside a register shift. POS tenders and functional-currency payments keep the old rule.
     */
    public static Resolved resolve(JdbcClient jdbc, AccountDeterminationService determination, String organizationId,
            String method, String accountId, String cashSessionId, String foreignCurrency) {
        if (method == null || !List.of("cash", "bank", "cheque", "card", "mobile_money", "store_credit", "gift_card")
                .contains(method)) {
            throw ApiException.badRequest("Unsupported payment method");
        }
        String sessionId = null;
        if (cashSessionId != null) {
            jdbc.sql("SELECT id FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                    .params(cashSessionId, organizationId).query(String.class).list();
            record Session(String id, String status, String drawer) {}
            Session session = jdbc.sql("SELECT s.id, s.status::text AS status,"
                            + " coalesce(s.\"drawerAccountId\", r.\"defaultAccountId\") AS drawer FROM \"CashSession\" s"
                            + " JOIN \"CashRegister\" r ON r.id = s.\"cashRegisterId\" WHERE s.id = ? AND s.\"organizationId\" = ?")
                    .params(cashSessionId, organizationId)
                    .query((rs, n) -> new Session(rs.getString("id"), rs.getString("status"), rs.getString("drawer")))
                    .optional().orElse(null);
            if (session == null || !"open".equals(session.status())) {
                throw ApiException.badRequest("The selected register session is closed or unavailable. Resolve this sale"
                        + " before changing its register.");
            }
            sessionId = session.id();
            if ("cash".equals(method)) {
                if (accountId != null && !accountId.equals(session.drawer())) {
                    throw ApiException.badRequest("Cash must use the selected register’s drawer account");
                }
                accountId = session.drawer();
            }
        }
        if (accountId == null) {
            try {
                accountId = determination.mapped(MAPPING_BY_METHOD.get(method));
            } catch (ApiException e) {
                throw ApiException.badRequest("Select a named " + method.replaceFirst("_", " ")
                        + " account or configure its account mapping");
            }
        }
        record Acct(String id, String name, String currencyId, String category, String code, String controlType) {}
        Acct account = jdbc.sql("SELECT a.id, a.name, a.\"currencyId\", c.key, a.code, a.\"controlAccountType\"::text"
                        + " FROM \"Account\" a LEFT JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\""
                        + " WHERE a.id = ? AND a.\"organizationId\" = ? AND a.\"isActive\" = true AND a.\"deletedAt\" IS NULL")
                .params(accountId, organizationId)
                .query((rs, n) -> new Acct(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6)))
                .optional().orElse(null);
        if (account == null) {
            throw ApiException.badRequest("Payment account is inactive or unavailable");
        }
        if ("ar".equals(account.controlType()) || "ap".equals(account.controlType())) {
            // Control-account policy (V518, "close now"): a payment whose cash side is AR / AP books receivable against
            // payable directly, outside both sub-ledgers, whatever the method or the account's category.
            throw ApiException.badRequest(ControlAccountGuards.refusal("Payment account",
                    new ControlAccountGuards.ControlAccount(account.id(), account.code(), account.name(),
                            account.controlType())));
        }
        if (account.currencyId() != null) {
            String orgCurrency = ReadMemo.get(() -> jdbc.sql("SELECT \"currencyCode\" FROM \"Organization\" WHERE id = ?")
                    .param(organizationId).query(String.class).optional().orElse(null), "org.currencyCode", organizationId);
            if (orgCurrency != null && !account.currencyId().equals(orgCurrency)) {
                if (foreignCurrency == null || sessionId != null || "store_credit".equals(method)
                        || "gift_card".equals(method) || "card".equals(method)) {
                    throw ApiException.badRequest("POS tenders must use the organization currency; convert foreign"
                            + " currency through treasury first");
                }
                if (!account.currencyId().equalsIgnoreCase(foreignCurrency)) {
                    throw ApiException.badRequest("Account " + account.name() + " is held in " + account.currencyId()
                            + "; a payment through it must be in " + account.currencyId());
                }
                ForeignCash.requireDesignated(ForeignCash.of(jdbc, organizationId, account.id()));
            }
        }
        if ("store_credit".equals(method)) {
            if (!account.id().equals(determination.mapped("store_credit"))) {
                throw ApiException.badRequest("Store credit must use its configured liability account");
            }
        } else if ("gift_card".equals(method)) {
            // R-series: a gift card tender spends the Gift Cards Outstanding liability, nothing else
            if (!account.id().equals(determination.mappedOptional("gift_card"))) {
                throw ApiException.badRequest("Gift cards must use their configured liability account");
            }
        } else if (!ALLOWED_CATEGORIES_BY_METHOD.get(method).contains(account.category())) {
            throw ApiException.badRequest("Account " + account.name() + " is not a " + method.replaceFirst("_", " ") + " account");
        }
        if ("card".equals(method) && "current_asset".equals(account.category())
                && !account.id().equals(determination.mapped("card_clearing"))) {
            throw ApiException.badRequest("Card clearing must use the configured card clearing account");
        }
        String journal = "cash".equals(method) ? "CASH"
                : "store_credit".equals(method) || "gift_card".equals(method) ? "GEN" : "BANK";
        return new Resolved(account.id(), journal, sessionId);
    }

    /**
     * ADR-S106: the account of a till tender in {@code currency}, a currency other than the company's own. Cash goes to
     * the drawer the shift's register keeps for that currency ({@code CashRegisterCurrencyAccount}); a bank or
     * mobile-money tender to the named account, which must be held in that currency. In this release the tender
     * currency is the account's currency; anything else is refused. Card, gift card and store credit stay in the
     * company's currency and never reach this method.
     */
    public static Resolved resolveTill(JdbcClient jdbc, AccountDeterminationService determination, String organizationId,
            String method, String accountId, String cashSessionId, String currency) {
        if (method == null || !List.of("cash", "bank", "mobile_money").contains(method)) {
            throw ApiException.badRequest("Unsupported payment method");
        }
        String sessionId = null;
        if (cashSessionId != null) {
            jdbc.sql("SELECT id FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                    .params(cashSessionId, organizationId).query(String.class).list();
            record Session(String id, String status, String registerId, String registerCode) {}
            Session session = jdbc.sql("SELECT s.id, s.status::text AS status, s.\"cashRegisterId\", r.code FROM"
                            + " \"CashSession\" s JOIN \"CashRegister\" r ON r.id = s.\"cashRegisterId\" WHERE s.id = ?"
                            + " AND s.\"organizationId\" = ?")
                    .params(cashSessionId, organizationId)
                    .query((rs, n) -> new Session(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)))
                    .optional().orElse(null);
            if (session == null || !"open".equals(session.status())) {
                throw ApiException.badRequest("The selected register session is closed or unavailable. Resolve this sale"
                        + " before changing its register.");
            }
            sessionId = session.id();
            if ("cash".equals(method)) {
                String drawer = TillTenderService.drawerAccount(jdbc, organizationId, session.registerId(), currency)
                        .orElseThrow(() -> ApiException.badRequest("Register " + session.registerCode() + " has no "
                                + currency + " drawer. Name its " + currency + " drawer account under till currencies"));
                if (accountId != null && !accountId.equals(drawer)) {
                    throw ApiException.badRequest("Cash must use the selected register’s drawer account");
                }
                accountId = drawer;
            }
        } else if ("cash".equals(method)) {
            throw ApiException.badRequest("Select an open register for a cash payment");
        }
        if (accountId == null) {
            throw ApiException.badRequest("Select the " + currency + " " + method.replaceFirst("_", " ")
                    + " account for this payment");
        }
        record Acct(String id, String name, String currencyId, String category, String code, String controlType) {}
        Acct account = jdbc.sql("SELECT a.id, a.name, a.\"currencyId\", c.key, a.code, a.\"controlAccountType\"::text"
                        + " FROM \"Account\" a LEFT JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\""
                        + " WHERE a.id = ? AND a.\"organizationId\" = ? AND a.\"isActive\" = true AND a.\"deletedAt\" IS NULL")
                .params(accountId, organizationId)
                .query((rs, n) -> new Acct(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6)))
                .optional().orElse(null);
        if (account == null) {
            throw ApiException.badRequest("Payment account is inactive or unavailable");
        }
        if ("ar".equals(account.controlType()) || "ap".equals(account.controlType())) {
            throw ApiException.badRequest(ControlAccountGuards.refusal("Payment account",
                    new ControlAccountGuards.ControlAccount(account.id(), account.code(), account.name(),
                            account.controlType())));
        }
        if (!ALLOWED_CATEGORIES_BY_METHOD.get(method).contains(account.category())) {
            throw ApiException.badRequest("Account " + account.name() + " is not a " + method.replaceFirst("_", " ")
                    + " account");
        }
        ForeignCash.Denomination held = ForeignCash.of(jdbc, organizationId, account.id());
        if (held == null || !held.currency().equalsIgnoreCase(currency)) {
            throw ApiException.badRequest("Account " + account.name() + " is not held in " + currency + "; a " + currency
                    + " payment needs an account held in " + currency);
        }
        ForeignCash.requireDesignated(held);
        return new Resolved(account.id(), "cash".equals(method) ? "CASH" : "BANK", sessionId);
    }
}
