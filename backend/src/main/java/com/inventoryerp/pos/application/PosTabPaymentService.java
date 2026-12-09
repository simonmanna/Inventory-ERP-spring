package com.inventoryerp.pos.application;

import com.inventoryerp.invoicing.application.PaymentService;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.web.JsonConfig;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A payment on a customer's tab (POS readiness 2026-12-08, finding 5; owner decision 2026-12-08, deviation from Nest).
 *
 * <p>{@code POST /pos/loyalty/tab/settle} only lowered the tab balance: the till took the money and nothing else
 * knew — no payment, no journal, no drawer movement, nothing on the Z report. It is now a real receipt in the
 * cashier's open shift:
 * <ol>
 *   <li>it pays the customer's unpaid on-account (credit) POS sales, oldest first, through the same
 *       {@link PosInvoiceService#receivePayment} a payment at the till uses (Dr tender / Cr receivable, receipt,
 *       invoice settled, drawer movement for cash);</li>
 *   <li>what is left (a tab charge that stands for no credit sale) is a receipt on the customer's account
 *       ({@link PaymentService#createReceipt}, unallocated: Dr tender / Cr receivable);</li>
 *   <li>the tab's own ledger row names the payment.</li>
 * </ol>
 * One transaction, under the customer's tab lock: the money and the tab move together or not at all.
 */
@Service
public class PosTabPaymentService {

    private static final List<String> METHODS = List.of("cash", "card", "mobile_money", "bank");

    private final JdbcClient jdbc;
    private final PosLoyaltyService loyalty;
    private final PosInvoiceService billing;
    private final PaymentService payments;
    private final TransactionTemplate tx;

    public PosTabPaymentService(JdbcClient jdbc, PosLoyaltyService loyalty, PosInvoiceService billing,
            PaymentService payments, PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.loyalty = loyalty;
        this.billing = billing;
        this.payments = payments;
        this.tx = new TransactionTemplate(txm);
    }

    /** The tender of a tab payment; {@code method} defaults to cash, {@code cashSessionId} to the caller's open shift. */
    public record Tender(String method, String accountId, String reference, String cashSessionId) {}

    /** Take {@code amount} from the customer against their tab. */
    public Map<String, Object> settle(String partnerId, BigDecimal amount, Tender tender, String reason) {
        String orgId = TenantContext.organizationId();
        if (amount == null || amount.signum() <= 0) {
            throw ApiException.badRequest("Amount must be positive");
        }
        String method = tender == null || tender.method() == null ? "cash" : tender.method();
        if (!METHODS.contains(method)) {
            throw ApiException.badRequest("A tab is paid in cash, by card, by mobile money or by bank transfer");
        }
        String accountId = tender == null ? null : tender.accountId();
        String reference = tender == null ? null : tender.reference();
        return tx.execute(st -> {
            String sessionId = openShift(orgId, tender == null ? null : tender.cashSessionId());
            Map<String, Object> tab = loyalty.lockOpenTab(partnerId);
            BigDecimal balance = PosSql.dec(tab.get("balance"));
            if (amount.compareTo(balance) > 0) {
                throw ApiException.badRequest("Payment " + plain(amount) + " is more than the tab balance "
                        + plain(balance));
            }
            BigDecimal left = amount;
            List<String> paymentIds = new ArrayList<>();
            List<Map<String, Object>> applied = new ArrayList<>();
            for (Map<String, Object> inv : SqlRows.list(jdbc.sql("SELECT id, \"invoiceNumber\", \"amountResidual\" FROM"
                    + " \"Invoice\" WHERE \"organizationId\" = ? AND \"partnerId\" = ? AND \"paymentMode\" = 'credit'"
                    + " AND \"settlementStatus\"::text IN ('unsettled', 'partially_settled')"
                    + " AND status::text NOT IN ('cancelled', 'refunded') AND \"amountResidual\" > 0"
                    + " AND \"receivableAccountId\" IS NOT NULL ORDER BY \"issueDate\", \"invoiceNumber\"")
                    .params(orgId, partnerId))) {
                if (left.signum() <= 0) {
                    break;
                }
                BigDecimal pay = left.min(PosSql.dec(inv.get("amountResidual")));
                Map<String, Object> paid = billing.receivePayment((String) inv.get("id"), Obj.of("tenders",
                        List.of(Obj.of("method", method, "amount", pay, "accountId", accountId, "reference", reference)),
                        "cashSessionId", sessionId, "allowPartial", true), true);
                paymentIds.addAll(PosSql.strings(paid.get("paymentIds")));
                applied.add(Obj.of("invoiceId", inv.get("id"), "invoiceNumber", inv.get("invoiceNumber"),
                        "amount", PosSql.js(pay), "settled", "settled".equals(String.valueOf(paid.get("settlementStatus")))));
                left = left.subtract(pay);
            }
            if (left.signum() > 0) {
                Map<String, Object> receipt = payments.createReceipt(new PaymentService.PaymentInput(partnerId,
                        JsonConfig.toJsIso(Instant.now()), left, method, accountId,
                        reference != null && !reference.isBlank() ? reference : "Tab payment", null, List.of(), sessionId,
                        Boolean.TRUE, null, null), true, false);
                if (receipt != null && receipt.get("id") != null) {
                    paymentIds.add((String) receipt.get("id"));
                }
            }
            Map<String, Object> out = loyalty.settleTab(partnerId, amount, paymentIds.isEmpty() ? null
                    : paymentIds.getLast(), reason);
            out.put("paymentIds", paymentIds);
            out.put("cashSessionId", sessionId);
            out.put("applied", applied);
            out.put("onAccount", PosSql.js(left));
            return out;
        });
    }

    /** The shift the payment is taken in: the one named, else the caller's single open shift. */
    private String openShift(String orgId, String named) {
        if (named != null && !named.isBlank()) {
            // FOR UPDATE: the shift cannot close between this check and the payment
            String status = jdbc.sql("SELECT status::text FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ?"
                    + " FOR UPDATE").params(named, orgId).query(String.class).optional().orElse(null);
            if (!"open".equals(status)) {
                throw ApiException.badRequest("The selected register session is closed or unavailable");
            }
            return named;
        }
        List<String> open = jdbc.sql("SELECT id FROM \"CashSession\" WHERE \"organizationId\" = ? AND \"userId\" = ?"
                + " AND status = 'open' ORDER BY \"openedAt\" LIMIT 2").params(orgId, TenantContext.userId())
                .query(String.class).list();
        if (open.isEmpty()) {
            throw ApiException.badRequest("Open a register shift before taking a tab payment");
        }
        if (open.size() > 1) {
            throw ApiException.badRequest("You have shifts open on more than one register; choose the shift");
        }
        return open.getFirst();
    }

    private static String plain(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }
}
