package com.inventoryerp.sales.application;

import com.inventoryerp.kernel.tenancy.TenantContext;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * SF-18: every 5 minutes, re-run the sales projections that failed on an event (logged {@code failed} in
 * {@code SalesProcessedEvent} by the billing, outcome and fulfilment subscribers). Each projection is an absolute
 * recompute, so a retry is safe. A row is tried up to {@link #MAX_ATTEMPTS} times within 7 days; after that it stays
 * {@code failed} for the nightly reconciliation and the operator.
 */
@Component
public class SalesEventRetryService {

    private static final Logger log = LoggerFactory.getLogger(SalesEventRetryService.class);
    static final int MAX_ATTEMPTS = 8;
    private static final String DUE = "status = 'failed' AND attempts < " + MAX_ATTEMPTS
            + " AND \"processedAt\" > now() - interval '7 days'";

    private final JdbcClient jdbc;
    private final JsonMapper mapper;
    private final SalesBillingSubscriber billing;
    private final SalesOutcomeSubscriber outcome;
    private final SalesFulfilmentSubscriber fulfilment;
    private final TransactionTemplate tx;

    public SalesEventRetryService(JdbcClient jdbc, JsonMapper mapper, SalesBillingSubscriber billing,
            SalesOutcomeSubscriber outcome, SalesFulfilmentSubscriber fulfilment, PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.billing = billing;
        this.outcome = outcome;
        this.fulfilment = fulfilment;
        this.tx = new TransactionTemplate(txm);
    }

    /** Retry the due rows of every organization. */
    public void retryAll() {
        List<String> orgs = jdbc.sql("SELECT DISTINCT \"organizationId\" FROM \"SalesProcessedEvent\" WHERE " + DUE)
                .query(String.class).list();
        for (String orgId : orgs) {
            try {
                int n = TenantContext.run(TenantContext.TenantStore.organization(orgId), () -> retryOrg(orgId));
                if (n > 0) {
                    log.info("Sales projections retried for {}: {} repaired", orgId, n);
                }
            } catch (RuntimeException e) {
                log.warn("Sales projection retry failed for {}: {}", orgId, e.toString());
            }
        }
    }

    /** Retry the due failed rows of the current organization; returns how many succeeded. */
    public int retryOrg(String orgId) {
        List<Map<String, Object>> rows = jdbc.sql("SELECT id, \"eventName\", \"orderId\", payload::text AS payload,"
                + " attempts FROM \"SalesProcessedEvent\" WHERE \"organizationId\" = ? AND " + DUE
                + " ORDER BY \"processedAt\" LIMIT 200").param(orgId).query().listOfRows();
        int ok = 0;
        for (Map<String, Object> r : rows) {
            String id = (String) r.get("id");
            String name = (String) r.get("eventName");
            try {
                JsonNode p = mapper.readTree((String) r.get("payload"));
                tx.executeWithoutResult(s -> dispatch(name, p, (String) r.get("orderId")));
                jdbc.sql("UPDATE \"SalesProcessedEvent\" SET status = 'applied', error = NULL, attempts = attempts + 1,"
                        + " \"retriedAt\" = now() WHERE id = ?").param(id).update();
                ok++;
            } catch (RuntimeException e) {
                int attempts = ((Number) r.get("attempts")).intValue() + 1;
                String msg = e.toString();
                jdbc.sql("UPDATE \"SalesProcessedEvent\" SET attempts = ?, error = ?, \"retriedAt\" = now() WHERE id = ?")
                        .params(attempts, msg.length() > 500 ? msg.substring(0, 500) : msg, id).update();
                if (attempts >= MAX_ATTEMPTS) {
                    log.error("Sales projection for {} ({}) still fails after {} retries: {}", name, id, attempts, msg);
                }
            }
        }
        return ok;
    }

    private void dispatch(String name, JsonNode p, String orderId) {
        switch (name) {
            case "invoice.posted", "invoice.cancelled" -> billing.apply(name, p);
            case "payment.allocated", "payment.voided", "creditnote.issued", "creditnote.reversed" ->
                outcome.apply(name, p);
            default -> {
                if (!SalesFulfilmentSubscriber.EVENTS.contains(name) || orderId == null) {
                    throw new IllegalStateException("No sales projection retries " + name);
                }
                fulfilment.apply(name, p, orderId);
            }
        }
    }
}
