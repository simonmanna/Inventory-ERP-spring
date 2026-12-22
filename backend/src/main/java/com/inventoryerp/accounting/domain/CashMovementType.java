package com.inventoryerp.accounting.domain;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.inventoryerp.shared.persistence.DbEnum;
import com.inventoryerp.shared.persistence.DbEnumConverter;
import jakarta.persistence.Converter;

/**
 * Postgres enum {@code "CashMovementType"}. {@link #value()} is the exact DB and JSON value.
 *
 * <p>{@code change} (V872, ADR-S106) is not in the Nest schema: change given from the company's drawer for a tender
 * taken in another currency.
 */
public enum CashMovementType implements DbEnum {
    SALE("sale"),
    REFUND("refund"),
    SUPPLIER_PAYMENT("supplier_payment"),
    PAY_IN("pay_in"),
    PAY_OUT("pay_out"),
    ADJUSTMENT("adjustment"),
    CHANGE("change");

    private final String value;

    CashMovementType(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static CashMovementType fromValue(String value) {
        return DbEnum.fromValue(CashMovementType.class, value);
    }

    @Converter(autoApply = true)
    public static class JpaConverter extends DbEnumConverter<CashMovementType> {
        public JpaConverter() {
            super(CashMovementType.class);
        }
    }
}
