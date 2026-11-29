package com.inventoryerp.invoicing.application;

import com.inventoryerp.accounting.application.DocumentReversalService;
import com.inventoryerp.kernel.approvals.ApprovalsService;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Approval gates on giving a customer deposit back (owner request 2026-11-29). Both are inactive until the tenant
 * configures an approval workflow for the type, so an organization without one behaves as before.
 * <ul>
 *   <li>{@code deposit_refund}: single use, like the supplier-payment gate (purchase readiness H6). An approval covers
 *       one refund of up to the approved functional amount; the refund consumes it in its own transaction.</li>
 *   <li>{@code deposit_void}: a deposit is voided once, so the approval is not consumed. The {@code document_reversal}
 *       separation-of-duties pair applies as for a payment void.</li>
 * </ul>
 */
@Component
public class DepositApprovalGate {

    /** Approval entity type of a deposit refund. */
    public static final String REFUND = "deposit_refund";
    /** Approval entity type of a deposit void. */
    public static final String VOID = "deposit_void";

    private final ApprovalsService approvals;
    private final DocumentReversalService reversals;
    private final TransactionTemplate newTx;

    public DepositApprovalGate(ApprovalsService approvals, DocumentReversalService reversals,
            PlatformTransactionManager txm) {
        this.approvals = approvals;
        this.reversals = reversals;
        this.newTx = new TransactionTemplate(txm);
        this.newTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Refused (403, with the request id) while no approval covers a refund of {@code functionalAmount}; returns the
     * approved request the refund must {@link #consume}, or null when no workflow applies. The request is written in its
     * own transaction so it survives the refusal.
     */
    public String requireRefundApproval(String depositId, String number, String partnerId, BigDecimal functionalAmount,
            String method) {
        Map<String, Object> snapshot = Obj.of("amount", JsNumbers.js(functionalAmount), "partnerId", partnerId,
                "paymentMethod", method, "document", "deposit " + number);
        Map<String, Object> approval = newTx.execute(s -> approvals.checkOrRequestApproval(REFUND, depositId, snapshot));
        if (approval == null) {
            return null;
        }
        if (Boolean.TRUE.equals(approval.get("needsApproval"))) {
            throw ApiException.forbidden("Deposit refund requires approval. Request ID: " + approval.get("requestId")
                    + ". Please have an authorized person approve it via the approvals endpoint.");
        }
        return (String) approval.get("requestId");
    }

    /** Use up the refund approval in the refund's transaction (refused when another refund already used it). */
    public void consume(String approvalRequestId, String refundRef) {
        if (approvalRequestId != null) {
            approvals.consumeApproval(approvalRequestId, refundRef);
        }
    }

    /** The void gate: approval when configured, then separation of duties from whoever recorded the deposit. */
    public void requireVoidApproval(String depositId, String number, BigDecimal functionalAmount, String createdBy) {
        reversals.requireApproval(VOID, depositId, "deposit " + number, functionalAmount);
        reversals.assertSeparated("CustomerDeposit", depositId, createdBy == null ? List.of() : List.of(createdBy));
    }
}
