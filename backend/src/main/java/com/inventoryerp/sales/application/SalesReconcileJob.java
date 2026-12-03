package com.inventoryerp.sales.application;

import com.inventoryerp.kernel.tenancy.TenantContext;
import java.util.List;
import java.util.Map;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Nightly 03:10: rebuild sales fulfilment projections from fleet records and record drift (ADR-S011 S5). */
@Component
@ConditionalOnProperty(name = "app.jobs.enabled", havingValue = "true", matchIfMissing = true)
public class SalesReconcileJob {

    private static final Logger log = LoggerFactory.getLogger(SalesReconcileJob.class);

    private final JdbcClient jdbc;
    private final SalesFulfilmentService fulfilment;
    private final SalesBillingService billing;

    private final SalesOrderService orders;
    private final SalesRevenueDeferralService deferrals;
    private final org.springframework.transaction.support.TransactionTemplate perOrder;

    public SalesReconcileJob(JdbcClient jdbc, SalesFulfilmentService fulfilment, SalesBillingService billing,
            SalesOrderService orders, SalesRevenueDeferralService deferrals,
            org.springframework.transaction.PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.fulfilment = fulfilment;
        this.billing = billing;
        this.orders = orders;
        this.deferrals = deferrals;
        this.perOrder = new org.springframework.transaction.support.TransactionTemplate(txm);
    }

    @Scheduled(cron = "0 10 3 * * *")
    @SchedulerLock(name = "sales-fulfilment-reconcile", lockAtMostFor = "PT1H")
    public void tick() {
        List<String> orgs = jdbc.sql("SELECT DISTINCT \"organizationId\" FROM \"SalesOrder\" WHERE status IN ('confirmed'"
                + ")").query(String.class).list();
        for (String orgId : orgs) {
            try {
                Map<String, Object> r = TenantContext.run(TenantContext.TenantStore.organization(orgId),
                        fulfilment::reconcile);
                if (((Number) r.get("linesDrifted")).intValue() > 0) {
                    log.warn("Sales fulfilment drift repaired for {}: {} lines", orgId, r.get("linesDrifted"));
                }
                Map<String, Object> f = TenantContext.run(TenantContext.TenantStore.organization(orgId),
                        billing::financialReconcile);
                if (!((List<?>) f.get("findings")).isEmpty()) {
                    log.warn("Sales financial reconciliation for {}: {} findings", orgId, ((List<?>) f.get("findings"))
                            .size());
                }
            } catch (RuntimeException e) {
                log.warn("Sales reconciliation failed for {}: {}", orgId, e.toString());
            }
        }
        resyncDeferrals();
        refreshOutcomes();
        refollowReservations();
    }

    /** IIP R1 (P3-7): re-plan the reservations a fulfilment rebuild could not re-plan after it committed. */
    public void refollowReservations() {
        List<String> orgs = jdbc.sql("SELECT DISTINCT \"organizationId\" FROM \"SalesOrder\" WHERE"
                + " \"reservationFollowPending\"").query(String.class).list();
        for (String orgId : orgs) {
            try {
                int n = TenantContext.run(TenantContext.TenantStore.organization(orgId), fulfilment::refollowPending);
                log.info("Sales reservations re-planned for {}: {} order(s)", orgId, n);
            } catch (RuntimeException e) {
                log.warn("Sales reservation re-plan failed for {}: {}", orgId, e.toString());
            }
        }
    }

    /**
     * ADR-S094 C2b: bring the revenue deferral of every open sale with posted invoices, and of every sale still holding
     * deferred revenue, to its figures, one transaction per sale (repairs anything an event path missed).
     */
    void resyncDeferrals() {
        String scope = " FROM \"SalesOrder\" o WHERE o.\"deletedAt\" IS NULL AND ((o.status = 'confirmed' AND EXISTS (SELECT 1"
                + " FROM \"SalesInvoiceLink\" k JOIN \"Document\" d ON d.id = k.\"documentId\" WHERE k.\"orderId\" = o.id AND"
                + " k.kind = 'regular' AND d.status::text IN ('posted', 'paid'))) OR EXISTS (SELECT 1 FROM"
                + " \"SalesRevenueDeferral\" r WHERE r.\"orderId\" = o.id AND (r.quantity > 0 OR r.amount > 0)))";
        List<String> orgs = jdbc.sql("SELECT DISTINCT o.\"organizationId\"" + scope).query(String.class).list();
        for (String orgId : orgs) {
            try {
                TenantContext.run(TenantContext.TenantStore.organization(orgId), () -> {
                    List<String> ids = jdbc.sql("SELECT o.id" + scope + " AND o.\"organizationId\" = ?").param(orgId)
                            .query(String.class).list();
                    for (String id : ids) {
                        try {
                            perOrder.executeWithoutResult(t -> deferrals.resync(id, "nightly"));
                        } catch (RuntimeException e) {
                            // one sale that cannot be brought up to date must not hold back the others
                            log.warn("Sales revenue deferral resync failed for order {}: {}", id, e.toString());
                        }
                    }
                    return ids.size();
                });
            } catch (RuntimeException e) {
                log.warn("Sales revenue deferral resync failed for {}: {}", orgId, e.toString());
            }
        }
    }

    /**
     * The sales whose stored outcome may be stale (alias {@code o}): not settled, never computed, or (SF-06) settled but
     * one of their invoices or credit notes changed after the outcome was stored (a receipt voided, a credit reversed,
     * an invoice cancelled).
     */
    static final String STALE = "o.status <> 'draft' AND o.\"deletedAt\" IS NULL AND (o.\"outcomeAt\" IS NULL OR"
            + " o.\"settlementStatus\" = 'open' OR EXISTS (SELECT 1 FROM \"SalesInvoiceLink\" k JOIN \"Document\" d ON"
            + " d.id = k.\"documentId\" WHERE k.\"orderId\" = o.id AND d.\"updatedAt\" > o.\"outcomeAt\"))";

    /**
     * ADR-S094 §4.4: recompute the stored outcome of every sale not settled yet (or never computed), one transaction
     * per sale, so a receipt, allocation or credit that raised no event (or whose event was lost) is caught up.
     */
    void refreshOutcomes() {
        List<String> orgs = jdbc.sql("SELECT DISTINCT \"organizationId\" FROM \"SalesOrder\" o WHERE " + STALE)
                .query(String.class).list();
        for (String orgId : orgs) {
            try {
                int n = TenantContext.run(TenantContext.TenantStore.organization(orgId), () -> {
                    List<String> ids = jdbc.sql("SELECT id FROM \"SalesOrder\" o WHERE o.\"organizationId\" = ? AND "
                            + STALE).param(orgId).query(String.class).list();
                    int done = 0;
                    for (String id : ids) {
                        try {
                            // SF-06 / SF-18: invoiced quantities first (a lost invoice or credit event), then status
                            perOrder.executeWithoutResult(t -> billing.recomputeInvoiced(id));
                            done++;
                        } catch (RuntimeException e) {
                            // one sale that cannot be recomputed must not hold back the others
                            log.warn("Sales outcome refresh failed for order {}: {}", id, e.toString());
                        }
                    }
                    return done;
                });
                log.debug("Sales outcomes refreshed for {}: {}", orgId, n);
            } catch (RuntimeException e) {
                log.warn("Sales outcome refresh failed for {}: {}", orgId, e.toString());
            }
        }
    }
}
