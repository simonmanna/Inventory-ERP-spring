package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.blank;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;
import static com.inventoryerp.sales.application.SalesDb.user;

import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.auth.FieldDevices;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.files.FilesService;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The phones of field operators (ADR-S111, C4): which there are, blocking one, and what happens to the work a blocked phone
 * still holds. A blocked phone locks itself and keeps its work encrypted until the office decides: recover it into a list
 * for review, or wipe it. A phone that holds nothing is wiped without asking.
 */
@Service
public class SalesFieldDeviceService {

    static final String FILE_OWNER = "field_recovered_job";
    private static final int MAX_JOBS = 500;
    private static final int MAX_CONTENT = 1_000_000;
    private static final int MAX_PHOTOS = 30;

    private static final String SELECT = "SELECT d.id, d.label, d.\"appVersion\", d.\"userId\", " + SalesMeasurementService.name(
            "u") + " AS \"userName\", u.\"isActive\" AS \"userActive\", d.\"unsentJobs\", d.\"lastSeenAt\", d.\"createdAt\","
            + " d.\"revokedAt\", d.\"revokeReason\", d.\"blockSeenAt\", d.decision, d.\"decidedAt\", d.\"recoveredAt\","
            + " d.\"wipedAt\", (SELECT count(*) FROM \"FieldRecoveredJob\" r WHERE r.\"deviceId\" = d.id AND r.status ="
            + " 'pending') AS \"toReview\" FROM \"FieldDevice\" d LEFT JOIN \"User\" u ON u.id = d.\"userId\"";

    private final SalesDb db;
    private final FieldDevices devices;
    private final SalesMeasurementService measurements;
    private final FilesService files;
    private final AuditService audit;
    private final TransactionTemplate tx;

    public SalesFieldDeviceService(SalesDb db, FieldDevices devices, SalesMeasurementService measurements, FilesService files,
            AuditService audit, PlatformTransactionManager txm) {
        this.db = db;
        this.devices = devices;
        this.measurements = measurements;
        this.files = files;
        this.audit = audit;
        this.tx = new TransactionTemplate(txm);
    }

    private void record(String id, String action, Object before, Object after) {
        audit.recordWithCommand(AuditInput.of("FieldDevice", id, action, before, after));
    }

    // ------------------------------------------------------------------ the office

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        return db.rows(SELECT + " WHERE d.\"organizationId\" = ? ORDER BY d.\"wipedAt\" IS NOT NULL, d.\"revokedAt\" IS NOT"
                + " NULL, d.\"lastSeenAt\" DESC, d.id", org());
    }

    private Map<String, Object> get(String id) {
        return db.row(SELECT + " WHERE d.id = ? AND d.\"organizationId\" = ?", id, org());
    }

    private Map<String, Object> lock(String id) {
        Map<String, Object> d = db.row("SELECT * FROM \"FieldDevice\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE", id,
                org());
        if (d == null) {
            throw ApiException.notFound("Phone not found");
        }
        return d;
    }

    /** Block a phone. Its sessions end now; what it still holds stays on it, locked, until {@link #decide}. */
    @Transactional
    public Map<String, Object> revoke(String id, Map<String, Object> in) {
        Map<String, Object> d = lock(id);
        if (d.get("revokedAt") != null) {
            return get(id);
        }
        String reason = str(in.get("reason"));
        if (blank(reason) || reason.length() > 500) {
            throw ApiException.badRequest("Write why the phone is blocked");
        }
        db.patch("FieldDevice", id, Obj.of("revokedAt", Instant.now(), "revokedById", user(), "revokeReason", reason.trim()),
                false);
        devices.endSessions(id, org());
        record(id, "update", Obj.of("blocked", false), Obj.of("blocked", true, "reason", reason.trim(), "unsentJobs", d.get(
                "unsentJobs")));
        return get(id);
    }

    /** {@code decision}: recover or wipe. Wiping work that was never sent needs {@code confirm}. */
    @Transactional
    public Map<String, Object> decide(String id, Map<String, Object> in) {
        Map<String, Object> d = lock(id);
        String decision = str(in.get("decision"));
        if (!"recover".equals(decision) && !"wipe".equals(decision)) {
            throw ApiException.badRequest("decision must be one of: recover, wipe");
        }
        if (d.get("revokedAt") == null) {
            throw ApiException.conflict("Block the phone first");
        }
        if (d.get("wipedAt") != null) {
            throw ApiException.conflict("This phone is wiped already");
        }
        if ("recover".equals(decision) && d.get("recoveredAt") != null) {
            throw ApiException.conflict("The work of this phone is recovered already");
        }
        long unsent = ((Number) d.get("unsentJobs")).longValue();
        if ("wipe".equals(decision) && d.get("recoveredAt") == null && !Boolean.TRUE.equals(in.get("confirm"))) {
            throw ApiException.badRequest("Wiping deletes " + unsent + " unsent job(s) for good. Confirm it");
        }
        db.patch("FieldDevice", id, Obj.of("decision", decision, "decidedAt", Instant.now(), "decidedById", user()), false);
        record(id, "update", Obj.of("decision", d.get("decision")), Obj.of("decision", decision, "unsentJobs", unsent));
        return get(id);
    }

    /** What blocked phones handed in, newest first; the pending ones unless {@code all}. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> recovered(boolean all) {
        List<Map<String, Object>> rows = db.rows("SELECT r.id, r.\"deviceId\", d.label, " + SalesMeasurementService.name("u")
                + " AS \"userName\", r.\"sheetNumber\", r.content, r.status, r.\"sheetId\", s.number AS \"madeNumber\","
                + " r.\"createdAt\" FROM \"FieldRecoveredJob\" r JOIN \"FieldDevice\" d ON d.id = r.\"deviceId\" LEFT JOIN"
                + " \"User\" u ON u.id = d.\"userId\" LEFT JOIN \"SalesMeasurementSheet\" s ON s.id = r.\"sheetId\" WHERE"
                + " r.\"organizationId\" = ?" + (all ? "" : " AND r.status = 'pending'") + " ORDER BY r.\"createdAt\" DESC, r.id"
                + " LIMIT 200", org());
        for (Map<String, Object> r : rows) {
            r.put("content", SalesDb.fromJson(r.get("content")));
            r.put("photos", photos(str(r.get("id"))).stream().map(p -> files.signDownload(str(p.get("fileId"))).get("url"))
                    .toList());
        }
        return rows;
    }

    private List<Map<String, Object>> photos(String recoveredId) {
        return db.rows("SELECT \"fileId\" FROM \"FieldRecoveredPhoto\" WHERE \"recoveredId\" = ? AND \"organizationId\" = ?"
                + " ORDER BY \"createdAt\", id", recoveredId, org());
    }

    private Map<String, Object> lockRecovered(String id) {
        Map<String, Object> r = db.row("SELECT * FROM \"FieldRecoveredJob\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE",
                id, org());
        if (r == null) {
            throw ApiException.notFound("Recovered job not found");
        }
        if (!"pending".equals(r.get("status"))) {
            throw ApiException.conflict("Somebody already decided about this job");
        }
        return r;
    }

    /** Make a new draft sheet of a recovered job. Always a new one: nothing the office has is overwritten. */
    @Transactional
    public Map<String, Object> accept(String id) {
        Map<String, Object> r = lockRecovered(id);
        Map<String, Object> d = db.row("SELECT * FROM \"FieldDevice\" WHERE id = ? AND \"organizationId\" = ?", r.get(
                "deviceId"), org());
        Map<String, Object> was = SalesDb.fromJson(r.get("content"));
        Map<String, Object> in = new LinkedHashMap<>();
        for (String k : List.of("prospectName", "prospectPhone", "siteText", "stone", "stoneProductId", "thickness", "notes",
                "unit", "groups")) {
            if (was.get(k) != null) {
                in.put(k, was.get(k));
            }
        }
        if (blank(str(in.get("prospectName")))) {
            in.put("prospectName", "Recovered job");
        }
        in.put("instructions", "Recovered from the blocked phone \"" + d.get("label") + "\"" + (r.get("sheetNumber") == null ? ""
                : ", measured for " + r.get("sheetNumber")));
        in.put("id", id);
        in.put("technicianId", measurements.canMeasure(str(d.get("userId"))) ? d.get("userId") : null);
        Map<String, Object> sheet = measurements.create(in);
        for (Map<String, Object> p : photos(id)) {
            FilesService.FileMeta meta = files.meta(str(p.get("fileId")));
            if (meta != null) {
                try (InputStream bytes = files.open(meta)) {
                    measurements.addPhoto(id, meta.filename(), bytes.readAllBytes(), null);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
        db.patch("FieldRecoveredJob", id, Obj.of("status", "accepted", "sheetId", id, "decidedAt", Instant.now(), "decidedById",
                user()), false);
        record(str(r.get("deviceId")), "update", null, Obj.of("recoveredJobAccepted", id, "sheet", sheet.get("number")));
        return measurements.get(id);
    }

    @Transactional
    public Map<String, Object> dismiss(String id) {
        Map<String, Object> r = lockRecovered(id);
        db.patch("FieldRecoveredJob", id, Obj.of("status", "dismissed", "decidedAt", Instant.now(), "decidedById", user()),
                false);
        record(str(r.get("deviceId")), "update", null, Obj.of("recoveredJobDismissed", id, "content", SalesDb.fromJson(r.get(
                "content"))));
        return Obj.of("ok", true);
    }

    // ------------------------------------------------------------------ the phone itself (id and secret, no session)

    /** Runs as the phone's person in its company. A wrong id or secret says nothing about which was wrong. */
    private <T> T phone(String id, String secret, Function<FieldDevices.Known, T> body) {
        FieldDevices.Known known = devices.known(id, secret);
        if (known == null) {
            throw ApiException.unauthorized("Unknown phone");
        }
        return TenantContext.run(TenantStore.user(known.organizationId(), known.userId()), () -> tx.execute(s -> body.apply(
                known)));
    }

    private Map<String, Object> blocked(String id, String... needed) {
        Map<String, Object> d = lock(id);
        String decision = str(d.get("decision"));
        if (d.get("revokedAt") == null || decision == null || !List.of(needed).contains(decision)) {
            throw ApiException.conflict("The office has not asked for this");
        }
        return d;
    }

    /** The phone reports what it still holds and hears whether it may go on, how long offline, and the server's time. */
    public Map<String, Object> checkIn(String id, String secret, Map<String, Object> in) {
        if (!(in.get("unsentJobs") instanceof Integer unsent) || unsent < 0) {
            throw ApiException.badRequest("unsentJobs must be a whole number");
        }
        return phone(id, secret, known -> {
            Map<String, Object> d = lock(id);
            Map<String, Object> seen = new LinkedHashMap<>(Map.of("lastSeenAt", Instant.now()));
            String decision = str(d.get("decision"));
            boolean revoked = d.get("revokedAt") != null;
            if (d.get("wipedAt") == null) {
                seen.put("unsentJobs", unsent);
            }
            if (revoked && d.get("blockSeenAt") == null) {
                seen.put("blockSeenAt", Instant.now());
            }
            if (revoked && decision == null && unsent == 0) {
                decision = "wipe";
                seen.put("decision", decision);
                seen.put("decidedAt", Instant.now());
                record(id, "update", null, Obj.of("decision", "wipe", "unsentJobs", 0, "automatic", true));
            }
            db.patch("FieldDevice", id, seen, false);
            Map<String, Object> days = db.row("SELECT \"measurementOfflineDays\" AS days FROM \"SalesSettings\" WHERE"
                    + " \"organizationId\" = ?", org());
            return Obj.of("state", revoked ? "blocked" : "active", "action", decision, "offlineDays", days == null ? 14
                    : days.get("days"), "serverTime", Instant.now());
        });
    }

    /** One job of a phone whose work is recovered. The same job again changes nothing. */
    public Map<String, Object> recoverJob(String id, String secret, String jobId, Map<String, Object> in) {
        try {
            UUID.fromString(jobId);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("The job's id must be a UUID");
        }
        Map<String, Object> content = object(in.get("content"));
        if (SalesDb.toJson(content).length() > MAX_CONTENT) {
            throw ApiException.badRequest("This job is too large");
        }
        String number = str(in.get("sheetNumber"));
        return phone(id, secret, known -> {
            blocked(id, "recover");
            if (db.count("SELECT count(*) FROM \"FieldRecoveredJob\" WHERE \"deviceId\" = ?", List.of(id)) >= MAX_JOBS) {
                throw ApiException.badRequest("Too many jobs");
            }
            db.update("INSERT INTO \"FieldRecoveredJob\" (id, \"organizationId\", \"deviceId\", \"jobId\", \"sheetNumber\","
                    + " content) VALUES (?, ?, ?, ?, ?, ?::jsonb) ON CONFLICT (\"deviceId\", \"jobId\") DO NOTHING", SalesDb
                            .newId(), org(), id, jobId, number == null || number.length() > 40 ? null : number, SalesDb.toJson(
                                    content));
            return Obj.of("ok", true);
        });
    }

    public Map<String, Object> recoverPhoto(String id, String secret, String jobId, byte[] bytes) {
        return phone(id, secret, known -> {
            blocked(id, "recover");
            Map<String, Object> job = db.row("SELECT id FROM \"FieldRecoveredJob\" WHERE \"deviceId\" = ? AND \"jobId\" = ? AND"
                    + " \"organizationId\" = ?", id, jobId, org());
            if (job == null) {
                throw ApiException.notFound("Send the job before its photos");
            }
            String type = SalesMeasurementService.pictureType(bytes);
            String hash = SalesMeasurementService.sha256(bytes);
            String recovered = str(job.get("id"));
            if (db.row("SELECT id FROM \"FieldRecoveredPhoto\" WHERE \"recoveredId\" = ? AND sha256 = ?", recovered, hash)
                    == null) {
                if (photos(recovered).size() >= MAX_PHOTOS) {
                    throw ApiException.badRequest("Too many photos");
                }
                String file = str(files.upload("photo", type, bytes, FILE_OWNER, recovered).get("id"));
                db.insert("FieldRecoveredPhoto", Obj.of("recoveredId", recovered, "fileId", file, "sha256", hash));
            }
            return Obj.of("ok", true);
        });
    }

    /** Everything is handed in: from now on the phone may be wiped. {@code jobs} is how many it sent. */
    public Map<String, Object> recoveryDone(String id, String secret, Map<String, Object> in) {
        return phone(id, secret, known -> {
            Map<String, Object> d = blocked(id, "recover", "wipe");
            if (d.get("recoveredAt") == null) {
                long here = db.count("SELECT count(*) FROM \"FieldRecoveredJob\" WHERE \"deviceId\" = ?", List.of(id));
                if (!(in.get("jobs") instanceof Integer sent) || sent != here) {
                    throw ApiException.conflict("Not every job arrived. Send them again");
                }
                db.patch("FieldDevice", id, Obj.of("recoveredAt", Instant.now(), "decision", "wipe", "unsentJobs", 0), false);
                record(id, "update", Obj.of("decision", "recover"), Obj.of("recovered", here, "decision", "wipe"));
            }
            return Obj.of("action", "wipe");
        });
    }

    /** The phone deleted everything it had. */
    public Map<String, Object> wiped(String id, String secret) {
        return phone(id, secret, known -> {
            Map<String, Object> d = blocked(id, "wipe");
            if (d.get("wipedAt") == null) {
                db.patch("FieldDevice", id, Obj.of("wipedAt", Instant.now(), "unsentJobs", 0), false);
                record(id, "update", null, Obj.of("wiped", true, "lostJobs", d.get("unsentJobs")));
            }
            return Obj.of("ok", true);
        });
    }

    /** The person signed out on a phone that holds nothing unsent, or gave up what it held. */
    public Map<String, Object> signedOut(String id, String secret, Map<String, Object> in) {
        return phone(id, secret, known -> {
            Map<String, Object> d = lock(id);
            if (d.get("revokedAt") == null) {
                Object lost = in.get("lostJobs") instanceof Integer n && n > 0 ? n : 0;
                db.patch("FieldDevice", id, Obj.of("revokedAt", Instant.now(), "revokedById", user(), "revokeReason",
                        "Signed out on the phone", "decision", "wipe", "decidedAt", Instant.now(), "decidedById", user(),
                        "wipedAt", Instant.now(), "unsentJobs", 0), false);
                devices.endSessions(id, org());
                record(id, "update", null, Obj.of("signedOut", true, "lostJobs", lost));
            }
            return Obj.of("ok", true);
        });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object v) {
        if (v instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        throw ApiException.badRequest("content must be an object");
    }
}
