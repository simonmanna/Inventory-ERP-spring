package com.inventoryerp.kernel.audit;

import com.inventoryerp.kernel.common.DetachedWrites;
import com.inventoryerp.kernel.domain.AuditAction;
import com.inventoryerp.kernel.domain.AuditLog;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.persistence.DbEnum;
import com.inventoryerp.shared.web.EntityJson;
import jakarta.persistence.EntityManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.UUID;

/**
 * Audit trail (port of {@code audit.service.ts}, ADR-006).
 *
 * <ul>
 *   <li>{@link #recordInTx} writes inside the caller's business transaction; a failure rolls it back.
 *       Use it from every mutation path that touches money.
 *   <li>{@link #record} is fire-and-forget in its own transaction; only for non-financial events (login).
 * </ul>
 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    /** One audit row. {@code action} is an {@code AuditAction} value ({@code create}, {@code update}, ...). */
    public record AuditInput(String entity, String entityId, String action, Object oldValues, Object newValues,
            String ipAddress, String userAgent) {

        public static AuditInput of(String entity, String entityId, String action) {
            return new AuditInput(entity, entityId, action, null, null, null, null);
        }

        public static AuditInput of(String entity, String entityId, String action, Object oldValues, Object newValues) {
            return new AuditInput(entity, entityId, action, oldValues, newValues, null, null);
        }
    }

    private final EntityManager em;
    private final JdbcClient jdbc;
    private final DetachedWrites detached;
    private final TransactionTemplate newTx;

    public AuditService(EntityManager em, DetachedWrites detached, PlatformTransactionManager txm, JdbcClient jdbc) {
        this.em = em;
        this.jdbc = jdbc;
        this.detached = detached;
        // REQUIRED: a detached write never runs inside the caller's transaction (DetachedWrites), but joins a batch flush.
        this.newTx = new TransactionTemplate(txm);
    }

    /** Write the audit row inside the current business transaction. Throws on failure. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordInTx(AuditInput input) {
        String organizationId = TenantContext.optionalOrganizationId();
        if (organizationId == null) {
            throw new IllegalStateException("recordInTx called without a tenant context");
        }
        em.persist(row(organizationId, TenantContext.userId(), input));
    }

    /**
     * SF-19: the audit row of a business command. Inside a read-write transaction it is inserted on that transaction's
     * connection (a plain statement, not a JPA persist), so it commits with the command, disappears with it on
     * rollback (including a rolled-back savepoint), and a failure fails the command. Outside a transaction, or without
     * a tenant, it falls back to {@link #record}.
     */
    public void recordWithCommand(AuditInput input) {
        String organizationId = TenantContext.optionalOrganizationId();
        if (organizationId == null || !TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            record(input);
            return;
        }
        AuditLog row = row(organizationId, TenantContext.userId(), input);
        jdbc.sql("INSERT INTO \"AuditLog\" (id, \"organizationId\", entity, \"entityId\", action, \"oldValues\","
                + " \"newValues\", \"actorId\", \"ipAddress\", \"userAgent\", \"createdAt\") VALUES (?, ?, ?, ?,"
                + " ?::\"AuditAction\", ?::jsonb, ?::jsonb, ?, ?, ?, date_trunc('milliseconds', clock_timestamp())::timestamp(3))")
                .params(UUID.randomUUID().toString(), organizationId, row.getEntity(), row.getEntityId(),
                        row.getAction().value(), row.getOldValues(), row.getNewValues(), row.getActorId(),
                        row.getIpAddress(), row.getUserAgent())
                .update();
    }

    /**
     * Fire-and-forget audit write; silently skipped without a tenant, failures only logged. Inside a transaction
     * the write runs after it completes ({@link DetachedWrites}), never holding two pooled connections.
     */
    public void record(AuditInput input) {
        String organizationId = TenantContext.optionalOrganizationId();
        if (organizationId == null) {
            return;
        }
        AuditLog row = row(organizationId, TenantContext.userId(), input);
        // A fresh copy per run: a batched flush that rolls back retries each write on its own.
        detached.submit(() -> {
            try {
                newTx.executeWithoutResult(s -> {
                    // Login-type events only (never money): skip the WAL flush wait, see docs/OPERATIONS.md §7b.
                    em.createNativeQuery("SET LOCAL synchronous_commit = off").executeUpdate();
                    em.persist(copy(row));
                });
            } catch (RuntimeException err) {
                log.warn("Fire-and-forget audit failed (non-critical): {}", err.toString());
            }
        });
    }

    private static AuditLog copy(AuditLog src) {
        AuditLog row = new AuditLog();
        row.setOrganizationId(src.getOrganizationId());
        row.setEntity(src.getEntity());
        row.setEntityId(src.getEntityId());
        row.setAction(src.getAction());
        row.setOldValues(src.getOldValues());
        row.setNewValues(src.getNewValues());
        row.setActorId(src.getActorId());
        row.setIpAddress(src.getIpAddress());
        row.setUserAgent(src.getUserAgent());
        return row;
    }

    private static AuditLog row(String organizationId, String actorId, AuditInput input) {
        AuditLog row = new AuditLog();
        row.setOrganizationId(organizationId);
        row.setEntity(input.entity());
        row.setEntityId(input.entityId());
        row.setAction(DbEnum.fromValue(AuditAction.class, input.action()));
        row.setOldValues(EntityJson.toJson(input.oldValues()));
        row.setNewValues(EntityJson.toJson(input.newValues()));
        row.setActorId(actorId);
        row.setIpAddress(input.ipAddress());
        row.setUserAgent(input.userAgent());
        return row;
    }
}
