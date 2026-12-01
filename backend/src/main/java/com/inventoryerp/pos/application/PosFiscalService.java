package com.inventoryerp.pos.application;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.shared.web.ApiException;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * R-series (docs/spec/pos-retail.md "EFRIS"): fiscal status and recovery of POS invoices — the operations of one
 * invoice, retry, manual reconciliation of an unknown outcome, and the organisation's open / failed queue.
 */
@Service
public class PosFiscalService {

    private final ObjectProvider<PosFiscalPort> port;
    private final PosDb db;

    public PosFiscalService(ObjectProvider<PosFiscalPort> port, PosDb db) {
        this.port = port;
        this.db = db;
    }

    private PosFiscalPort port() {
        PosFiscalPort p = port.getIfAvailable();
        if (p == null) {
            throw ApiException.badRequest("Fiscal registration is not available");
        }
        return p;
    }

    private void requireInvoice(String invoiceId) {
        long n = db.jdbc().sql("SELECT count(*) FROM \"Invoice\" WHERE id = ? AND \"organizationId\" = ?")
                .params(invoiceId, PosSql.org()).query(Long.class).single();
        if (n == 0) {
            throw ApiException.notFound("Invoice not found");
        }
    }

    /** {@code GET /pos/invoices/:id/fiscal}. */
    public List<Map<String, Object>> operations(String invoiceId) {
        requireInvoice(invoiceId);
        return port().posOperations(invoiceId);
    }

    /** {@code POST /pos/invoices/:id/fiscal/retry}. */
    public List<Map<String, Object>> retry(String invoiceId) {
        requireInvoice(invoiceId);
        return port().posRetry(invoiceId);
    }

    /** {@code POST /pos/invoices/:id/fiscal/:fiscalId/resolve}. */
    public Map<String, Object> resolve(String invoiceId, String fiscalId, Map<String, Object> in) {
        requireInvoice(invoiceId);
        return port().posResolve(invoiceId, fiscalId, in);
    }

    /** {@code GET /pos/fiscal/queue?status=open|failed|all}. */
    public Map<String, Object> queue(String status) {
        if (status != null && !List.of("open", "failed", "all").contains(status)) {
            throw ApiException.badRequest("status must be one of the following values: open, failed, all");
        }
        return Obj.of("data", port().posQueue(status == null ? "open" : status));
    }
}
