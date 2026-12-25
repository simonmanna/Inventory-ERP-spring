package com.inventoryerp.decision.application;

import com.inventoryerp.shared.web.ApiException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * DC-JOB-1..4: the Decision Center's job queue. A worker takes the oldest queued job with a lease (a new token and an
 * expiry); a recovery pass puts jobs whose lease expired back in the queue (failed after {@link #MAX_ATTEMPTS}); every
 * write of a result first locks the job row by its token, so a worker whose lease was taken over cannot write.
 */
@Component
public class DcJobs {

    /** How long a worker may hold a job before the recovery pass takes it back. */
    public static final int LEASE_SECONDS = 600;
    public static final int MAX_ATTEMPTS = 3;

    /** The lease of the job was taken over: the caller must not write its result. */
    public static class LeaseLost extends RuntimeException {
        LeaseLost(String jobId) {
            super("lease lost for decision job " + jobId);
        }
    }

    /** A job a worker holds. */
    public record Claimed(String id, String organizationId, String kind, String params, String token,
            String createdBy) {}

    public record Job(String id, String kind, String status, Object params, int attempts, Object result, String error,
            Instant createdAt, Instant startedAt, Instant finishedAt) {}

    private final DcDb db;

    DcJobs(DcDb db) {
        this.db = db;
    }

    /** Queues a job of the caller's company. */
    @Transactional
    public String enqueue(String kind, Map<String, Object> params) {
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("kind", kind);
        row.put("params", DcDb.jsonb(DcHash.canonical(params)));
        row.put("createdBy", DcDb.user());
        return db.insert("DcJob", row);
    }

    /** True when the caller's company has a job of this kind queued or running. */
    @Transactional(readOnly = true)
    public boolean active(String kind) {
        return db.count("SELECT count(*) FROM \"DcJob\" WHERE \"organizationId\" = ? AND kind = ? AND status IN"
                + " ('queued', 'running')", DcDb.org(), kind) > 0;
    }

    /** Takes the oldest queued job of any company with a new lease; empty when there is none. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<Claimed> claim() {
        String token = UUID.randomUUID().toString();
        List<Map<String, Object>> rows = db.rows("""
                UPDATE "DcJob" SET status = 'running', "leaseToken" = ?,
                       "leaseExpiresAt" = CURRENT_TIMESTAMP + make_interval(secs => ?), attempts = attempts + 1,
                       "startedAt" = CURRENT_TIMESTAMP, error = NULL
                 WHERE id = (SELECT id FROM "DcJob" WHERE status = 'queued' ORDER BY "createdAt", id
                              FOR UPDATE SKIP LOCKED LIMIT 1)
                RETURNING id, "organizationId", kind, params::text AS params, "createdBy"\
                """, token, LEASE_SECONDS);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> r = rows.getFirst();
        return Optional.of(new Claimed((String) r.get("id"), (String) r.get("organizationId"), (String) r.get("kind"),
                (String) r.get("params"), token, DcDb.str(r.get("createdBy"))));
    }

    /** Locks the job for the result's transaction; throws {@link LeaseLost} when the token no longer holds it. */
    void lock(String jobId, String token) {
        if (db.rows("SELECT id FROM \"DcJob\" WHERE id = ? AND \"leaseToken\" = ? AND status = 'running' FOR UPDATE",
                jobId, token).isEmpty()) {
            throw new LeaseLost(jobId);
        }
    }

    /** Marks the job done; call inside the transaction that wrote its result, after {@link #lock}. */
    void finish(String jobId, String token, Map<String, Object> result) {
        int n = db.update("UPDATE \"DcJob\" SET status = 'done', result = ?, \"leaseToken\" = NULL, \"leaseExpiresAt\""
                + " = NULL, \"finishedAt\" = CURRENT_TIMESTAMP WHERE id = ? AND \"leaseToken\" = ?",
                DcDb.jsonb(DcHash.canonical(result)), jobId, token);
        if (n != 1) {
            throw new LeaseLost(jobId);
        }
    }

    /** Marks the job failed when the token still holds it; a lost lease changes nothing. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void fail(String jobId, String token, String error) {
        db.update("UPDATE \"DcJob\" SET status = 'failed', error = ?, \"leaseToken\" = NULL, \"leaseExpiresAt\" = NULL,"
                + " \"finishedAt\" = CURRENT_TIMESTAMP WHERE id = ? AND \"leaseToken\" = ?",
                error == null ? "failed" : error.length() > 500 ? error.substring(0, 500) : error, jobId, token);
    }

    /** DC-JOB-3: expired leases back to the queue, or failed after {@link #MAX_ATTEMPTS}; returns how many. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int recover() {
        return db.update("""
                UPDATE "DcJob"
                   SET status = CASE WHEN attempts >= ? THEN 'failed' ELSE 'queued' END,
                       error = CASE WHEN attempts >= ? THEN 'The job did not finish in time' ELSE NULL END,
                       "finishedAt" = CASE WHEN attempts >= ? THEN CURRENT_TIMESTAMP ELSE NULL END,
                       "leaseToken" = NULL, "leaseExpiresAt" = NULL
                 WHERE status = 'running' AND "leaseExpiresAt" < CURRENT_TIMESTAMP\
                """, MAX_ATTEMPTS, MAX_ATTEMPTS, MAX_ATTEMPTS);
    }

    /** A job of the caller's company. */
    @Transactional(readOnly = true)
    public Job get(String id) {
        Map<String, Object> r = db.row("SELECT id, kind, status, params::text AS params, attempts, result::text AS"
                + " result, error, \"createdAt\", \"startedAt\", \"finishedAt\" FROM \"DcJob\" WHERE id = ? AND"
                + " \"organizationId\" = ?", id, DcDb.org());
        if (r == null) {
            throw ApiException.notFound("Job not found");
        }
        return new Job(id, (String) r.get("kind"), (String) r.get("status"), json(r.get("params")),
                ((Number) r.get("attempts")).intValue(), json(r.get("result")), DcDb.str(r.get("error")),
                instant(r.get("createdAt")), instant(r.get("startedAt")), instant(r.get("finishedAt")));
    }

    /** The newest job of a kind of the caller's company, or null. */
    @Transactional(readOnly = true)
    public Job latest(String kind) {
        Map<String, Object> r = db.row("SELECT id FROM \"DcJob\" WHERE \"organizationId\" = ? AND kind = ? ORDER BY"
                + " \"createdAt\" DESC, id DESC LIMIT 1", DcDb.org(), kind);
        return r == null ? null : get((String) r.get("id"));
    }

    /** The newest finished job of a kind of the caller's company, or null. */
    @Transactional(readOnly = true)
    public Job latestDone(String kind) {
        Map<String, Object> r = db.row("SELECT id FROM \"DcJob\" WHERE \"organizationId\" = ? AND kind = ? AND status ="
                + " 'done' ORDER BY \"finishedAt\" DESC, id DESC LIMIT 1", DcDb.org(), kind);
        return r == null ? null : get((String) r.get("id"));
    }

    private static Object json(Object v) {
        return v == null ? null : DcHash.read(v.toString(), Object.class);
    }

    private static Instant instant(Object v) {
        return switch (v) {
            case null -> null;
            case java.sql.Timestamp t -> t.toInstant();
            case java.time.LocalDateTime t -> t.toInstant(java.time.ZoneOffset.UTC);
            default -> Instant.parse(v.toString());
        };
    }
}
