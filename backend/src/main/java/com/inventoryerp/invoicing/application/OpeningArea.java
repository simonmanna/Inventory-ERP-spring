package com.inventoryerp.invoicing.application;

import com.inventoryerp.kernel.security.Permissions;
import java.util.Arrays;
import java.util.List;

/**
 * ADR-S108: what a line of an opening balance entry is about. A debt or an advance is between the company and a
 * customer or a supplier; every other old balance stands on an account of its own.
 *
 * <p>Also who may see it. The right to enter old balances is given to people who look after customers only (Sales
 * Manager) as well. What the company owes its suppliers, and its money, loans and taxes, are open to them here only if
 * they may see them elsewhere too.
 */
enum OpeningArea {

    CUSTOMER_DEBT("customer_debt", With.CUSTOMER, "debt", "old invoice"),
    CUSTOMER_ADVANCE("customer_advance", With.CUSTOMER, "advance", "old advance"),
    SUPPLIER_DEBT("supplier_debt", With.SUPPLIER, "debt", "old bill"),
    SUPPLIER_ADVANCE("supplier_advance", With.SUPPLIER, "advance", "old advance"),
    BANK("bank", With.ACCOUNT, "balance", "old balance"),
    CASH("cash", With.ACCOUNT, "balance", "old balance"),
    TAX("tax", With.ACCOUNT, "balance", "old balance"),
    ACCOUNT("account", With.ACCOUNT, "balance", "old balance");

    /** The side of an account that says the company has it, and the one that says the company owes it. */
    static final String DEBIT = "debit";
    static final String CREDIT = "credit";

    /** Whoever holds one of these answers for the entries, and sees every one of them. */
    private static final List<String> EVERYTHING = List.of(Permissions.OPENING_BALANCE__APPROVE,
            Permissions.OPENING_BALANCE__CLOSE, Permissions.OPENING_BALANCE__READ);

    private enum With {
        CUSTOMER(null, null),
        SUPPLIER(Permissions.EXPENSE__READ, "old balances of suppliers, because you may not see supplier bills"),
        ACCOUNT(Permissions.ACCOUNT__READ, "old balances of the company's own accounts, because you may not see these"
                + " accounts");

        private final String permission;
        private final String refusal;

        With(String permission, String refusal) {
            this.permission = permission;
            this.refusal = refusal;
        }
    }

    private final String value;
    private final With with;
    private final String kind;
    private final String noun;

    OpeningArea(String value, With with, String kind, String noun) {
        this.value = value;
        this.with = with;
        this.kind = kind;
        this.noun = noun;
    }

    static OpeningArea of(String value) {
        return Arrays.stream(values()).filter(a -> a.value.equals(value)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No area " + value));
    }

    /** Whether somebody with these permissions may see and enter it. */
    boolean openTo(List<String> permissions) {
        return with.permission == null || permissions.contains(with.permission)
                || EVERYTHING.stream().anyMatch(permissions::contains);
    }

    /** The areas somebody with these permissions does not see, as in the database. */
    static String[] hiddenFrom(List<String> permissions) {
        return Arrays.stream(values()).filter(a -> !a.openTo(permissions)).map(OpeningArea::value)
                .toArray(String[]::new);
    }

    /** What somebody it is not open to cannot see or enter, and why. */
    String refusal() {
        return with.refusal;
    }

    /** As in the database and in the API. */
    String value() {
        return value;
    }

    boolean ofSupplier() {
        return with == With.SUPPLIER;
    }

    /** Whether the line names an account instead of a customer or supplier. */
    boolean ofAccount() {
        return with == With.ACCOUNT;
    }

    /** Whether it is an old invoice or bill, which has a due date and stays open until it is paid. */
    boolean isDebt() {
        return this == CUSTOMER_DEBT || this == SUPPLIER_DEBT;
    }

    /**
     * Whether the company has it or is owed it, so that its account is debited. An account can stand on either side.
     */
    boolean debit(String side) {
        return ofAccount() ? DEBIT.equals(side) : this == CUSTOMER_DEBT || this == SUPPLIER_ADVANCE;
    }

    /** Within what an old number stands once: for an account that is the account, whatever it is entered as. */
    String scope() {
        return ofAccount() ? ACCOUNT.value : value;
    }

    /** debt, advance or balance. */
    String kind() {
        return kind;
    }

    /** What one line of it is called. */
    String noun() {
        return noun;
    }
}
