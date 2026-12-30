package com.inventoryerp.invoicing.application;

import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Whether a till sale on credit is settled, from what is still owed on it. The till writes this itself when it takes the
 * payment; one recorded in the back office goes past the till. (Such a payment is not voided: the sale is refunded.)
 */
final class CreditBillStatus {

    private CreditBillStatus() {}

    /**
     * Brings {@code settlementStatus} in step with what is owed. Sales on credit only: another sale is settled by the till
     * together with its order. A balance that was written off, and a refunded or cancelled sale, keep what they have.
     */
    static void follow(JdbcClient jdbc, String org, Object invoiceId) {
        jdbc.sql("""
                UPDATE "Invoice" SET "settlementStatus" = (CASE WHEN "amountResidual" <= 0 THEN 'settled'
                        WHEN "amountPaid" > 0 THEN 'partially_settled' ELSE 'unsettled' END)::"InvoiceSettlementStatus"
                WHERE id = ? AND "organizationId" = ? AND "paymentMode"::text = 'credit'
                  AND status::text IN ('posted', 'paid') AND "settlementStatus"::text <> 'written_off'""")
                .params(invoiceId, org).update();
    }
}
