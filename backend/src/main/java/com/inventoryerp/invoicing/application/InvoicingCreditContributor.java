package com.inventoryerp.invoicing.application;

import com.inventoryerp.credit.application.CreditExposureContributor;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.persistence.OpeningDocument;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Invoicing share of credit exposure (credit.md §2): open residual of posted sales invoices and debit notes
 * (receivables, with the oldest overdue day count), draft invoices not raised from a sales order (other), and
 * unapplied credit notes and on-account payments (credits), and unapplied customer deposits (deposits, S6). Old debts
 * that wait for the end of the move from other books ({@link OpeningDocument#waits}) are given apart from all of these.
 */
@Component
public class InvoicingCreditContributor implements CreditExposureContributor {

    private final JdbcClient jdbc;

    public InvoicingCreditContributor(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Contribution contribute(String partnerId) {
        return contribute(partnerId, null);
    }

    /** {@code excludeDocumentId}: the invoice being posted, which the check adds itself. */
    @Override
    public Contribution contribute(String partnerId, String excludeDocumentId) {
        String org = TenantContext.organizationId();
        Map<String, Object> r = jdbc.sql("""
                SELECT COALESCE(sum("amountResidual" * r.fx) FILTER (WHERE "documentType"::text IN ('sales_invoice',
                           'debit_note') AND status::text IN ('posted', 'paid') AND NOT r.waits), 0) AS receivables,
                       COALESCE(sum("amountResidual" * r.fx) FILTER (WHERE "documentType"::text IN ('sales_invoice',
                           'debit_note') AND status::text IN ('posted', 'paid') AND company_day("dueDate") < company_today()
                           AND NOT r.waits), 0) AS overdue,
                       COALESCE(max(company_today() - company_day("dueDate")) FILTER (WHERE "documentType"::text IN
                           ('sales_invoice', 'debit_note') AND status::text IN ('posted', 'paid') AND "amountResidual" > 0
                           AND company_day("dueDate") < company_today() AND NOT r.waits), 0) AS days,
                       COALESCE(sum("amountResidual" * r.fx) FILTER (WHERE r.waits), 0) AS old,
                       COALESCE(sum("amountResidual" * r.fx) FILTER (WHERE r.waits
                           AND company_day("dueDate") < company_today()), 0) AS "oldOverdue",
                       COALESCE(max(company_today() - company_day("dueDate")) FILTER (WHERE r.waits
                           AND "amountResidual" > 0 AND company_day("dueDate") < company_today()), 0) AS "oldDays",
                       COALESCE(sum("totalAmount" * r.fx) FILTER (WHERE "documentType"::text = 'sales_invoice'
                           AND status::text IN ('draft', 'submitted', 'approved')
                           AND COALESCE("sourceType", '') <> 'sales_order' AND id <> ?), 0) AS other,
                       COALESCE(sum("amountResidual" * r.fx) FILTER (WHERE "documentType"::text = 'credit_note'
                           AND status::text IN ('posted', 'paid')), 0) AS credits
                  FROM "Document"
                  -- SF-14: credit limits are in the company currency; a foreign document counts at its own rate
                  CROSS JOIN LATERAL (SELECT COALESCE(NULLIF("exchangeRate", 0), 1) AS fx,
                      "documentType"::text = 'sales_invoice' AND status::text IN ('posted', 'paid') AND {waits} AS waits) r
                 WHERE "organizationId" = ? AND "partnerId" = ?""".replace("{waits}",
                        OpeningDocument.waits("\"Document\"")))
                .params(excludeDocumentId == null ? "" : excludeDocumentId, org, partnerId).query().singleRow();
        BigDecimal onAccount = jdbc.sql("SELECT COALESCE(sum(\"unallocatedAmount\" * COALESCE(NULLIF(\"exchangeRate\", 0), 1)),"
                + " 0) FROM \"Payment\" WHERE"
                + " \"organizationId\" = ? AND \"partnerId\" = ? AND direction::text = 'inbound' AND status::text ="
                + " 'posted'").params(org, partnerId).query(BigDecimal.class).single();
        // functional value at each deposit's own rate (ADR-S080; functional deposits have rate 1)
        BigDecimal deposits = jdbc.sql("SELECT COALESCE(sum((amount - \"appliedAmount\" - \"refundedAmount\") *"
                + " \"exchangeRate\"), 0) FROM"
                + " \"CustomerDeposit\" WHERE \"organizationId\" = ? AND \"partnerId\" = ? AND status = 'open'")
                .params(org, partnerId).query(BigDecimal.class).single();
        return new Contribution(BigDecimal.ZERO, BigDecimal.ZERO, d(r.get("receivables")), d(r.get("other")),
                d(deposits), d(r.get("credits")).add(d(onAccount)), d(r.get("overdue")),
                d(r.get("days")).intValue(), new OldDebts(d(r.get("old")), d(r.get("oldOverdue")),
                d(r.get("oldDays")).intValue()));
    }

    private static BigDecimal d(Object v) {
        return v == null ? BigDecimal.ZERO : new BigDecimal(v.toString()).setScale(2, RoundingMode.HALF_UP);
    }
}
