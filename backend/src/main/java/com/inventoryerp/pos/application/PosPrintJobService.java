package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.org;
import static com.inventoryerp.pos.application.PosSql.user;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.shared.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ADR-S096 print-job outbox: printers, routing, server delivery with retry, relay leases, lost-ack handling
 * ({@code uncertain}), reprints as COPY jobs. A job is never re-sent automatically once its lease expired.
 */
@Service
public class PosPrintJobService {

    private static final Logger log = LoggerFactory.getLogger(PosPrintJobService.class);
    static final int LEASE_SECONDS = 60;
    static final List<String> DELIVERY_MODES = List.of("server", "relay", "browser");
    static final List<String> KINDS = List.of("kitchen", "bar", "receipt");

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final AuditService audit;
    private final ObjectProvider<PosReceiptsService> receipts;
    private final PosRealtime realtime;
    private final ObjectProvider<PosPrintLifecycleService> printLog;

    public PosPrintJobService(PosDb db, PlatformTransactionManager txm, AuditService audit,
            ObjectProvider<PosReceiptsService> receipts, PosRealtime realtime,
            ObjectProvider<PosPrintLifecycleService> printLog) {
        this.realtime = realtime;
        this.jdbc = db.jdbc();
        this.tx = new TransactionTemplate(txm);
        this.audit = audit;
        this.receipts = receipts;
        this.printLog = printLog;
    }

    /** Where a station's tickets go: a printer row, the legacy organisation printer, or nowhere. */
    public record Route(String printerId, String deliveryMode, String name) {}

    // ─────────────────────────── printers ───────────────────────────

    public List<Map<String, Object>> listPrinters() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("SELECT * FROM \"PosPrinter\" WHERE \"organizationId\" = ? AND"
                + " \"deletedAt\" IS NULL ORDER BY name").param(org()).query().listOfRows()) {
            out.add(serialize(r));
        }
        return out;
    }

    public Map<String, Object> createPrinter(Map<String, Object> dto) {
        String orgId = org();
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("name", str(dto.get("name")).trim());
        p.put("kind", dto.get("kind") == null ? "kitchen" : dto.get("kind"));
        p.put("branchId", blank(dto.get("branchId")));
        p.put("connection", blank(dto.get("connection")));
        p.put("deliveryMode", dto.get("deliveryMode") == null ? "server" : dto.get("deliveryMode"));
        p.put("relayDeviceId", blank(dto.get("relayDeviceId")));
        p.put("enabled", dto.get("enabled") == null || Boolean.TRUE.equals(dto.get("enabled")));
        validatePrinter(orgId, p);
        String id = UUID.randomUUID().toString();
        try {
            jdbc.sql("INSERT INTO \"PosPrinter\" (id, \"organizationId\", \"branchId\", name, kind, connection,"
                    + " \"deliveryMode\", \"relayDeviceId\", enabled) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")
                    .params(id, orgId, p.get("branchId"), p.get("name"), p.get("kind"), p.get("connection"),
                            p.get("deliveryMode"), p.get("relayDeviceId"), p.get("enabled"))
                    .update();
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw ApiException.conflict("A printer with this name already exists");
        }
        return printer(id);
    }

    public Map<String, Object> updatePrinter(String id, Map<String, Object> dto) {
        String orgId = org();
        Map<String, Object> current = printerRow(id);
        Map<String, Object> p = new LinkedHashMap<>(current);
        for (String k : List.of("name", "kind", "branchId", "connection", "deliveryMode", "relayDeviceId", "enabled")) {
            if (dto.containsKey(k)) {
                Object v = dto.get(k);
                p.put(k, v instanceof String s && !"name".equals(k) ? blank(s) : v);
            }
        }
        validatePrinter(orgId, p);
        jdbc.sql("UPDATE \"PosPrinter\" SET name = ?, kind = ?, \"branchId\" = ?, connection = ?, \"deliveryMode\" = ?,"
                + " \"relayDeviceId\" = ?, enabled = ?, \"updatedAt\" = now() WHERE id = ? AND \"organizationId\" = ?")
                .params(str(p.get("name")).trim(), p.get("kind"), p.get("branchId"), p.get("connection"),
                        p.get("deliveryMode"), p.get("relayDeviceId"), Boolean.TRUE.equals(p.get("enabled")), id, orgId)
                .update();
        return printer(id);
    }

    public Map<String, Object> deletePrinter(String id) {
        printerRow(id);
        jdbc.sql("UPDATE \"PosPrinter\" SET \"deletedAt\" = now(), \"updatedAt\" = now() WHERE id = ? AND"
                + " \"organizationId\" = ?").params(id, org()).update();
        return Obj.of("id", id, "deleted", true);
    }

    private void validatePrinter(String orgId, Map<String, Object> p) {
        if (str(p.get("name")).isBlank()) {
            throw ApiException.badRequest("Printer name is required");
        }
        if (!DELIVERY_MODES.contains(str(p.get("deliveryMode")))) {
            throw ApiException.badRequest("deliveryMode must be one of: server, relay, browser");
        }
        // Review #109: nothing delivers browser jobs yet, so a browser printer would queue tickets forever.
        if ("browser".equals(p.get("deliveryMode"))) {
            throw ApiException.badRequest("Browser printing is not available yet; choose server or relay delivery");
        }
        // Review #109: an unbound relay printer is pulled only by devices of its branch, so it needs one of the two.
        if ("relay".equals(p.get("deliveryMode")) && p.get("branchId") == null && p.get("relayDeviceId") == null) {
            throw ApiException.badRequest("A relay printer needs a branch or a relay device");
        }
        if (!KINDS.contains(str(p.get("kind")))) {
            throw ApiException.badRequest("kind must be one of: kitchen, bar, receipt");
        }
        if ("server".equals(p.get("deliveryMode")) && p.get("connection") == null) {
            throw ApiException.badRequest("A server printer needs a connection (host:port)");
        }
        if ("server".equals(p.get("deliveryMode"))) {
            parseConnection(str(p.get("connection")));
        }
        if (p.get("branchId") != null && jdbc.sql("SELECT count(*) FROM \"Branch\" WHERE id = ? AND \"organizationId\""
                + " = ? AND \"deletedAt\" IS NULL").params(p.get("branchId"), orgId).query(Long.class).single() == 0) {
            throw ApiException.badRequest("Branch not found");
        }
        if (p.get("relayDeviceId") != null) {
            Map<String, Object> d = jdbc.sql("SELECT \"branchId\", \"revokedAt\" FROM \"PosDevice\" WHERE id = ? AND"
                    + " \"organizationId\" = ?").params(p.get("relayDeviceId"), orgId).query().listOfRows().stream()
                    .findFirst().orElse(null);
            if (d == null || d.get("revokedAt") != null) {
                throw ApiException.badRequest("Relay device not found or revoked");
            }
            if (d.get("branchId") != null && p.get("branchId") != null && !d.get("branchId").equals(p.get("branchId"))) {
                throw ApiException.badRequest("The relay device belongs to another branch");
            }
        }
    }

    private Map<String, Object> printerRow(String id) {
        return jdbc.sql("SELECT * FROM \"PosPrinter\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL")
                .params(id, org()).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Printer not found"));
    }

    private Map<String, Object> printer(String id) {
        return serialize(printerRow(id));
    }

    // ─────────────────────────── routing / enqueue ───────────────────────────

    /** The printer of a kitchen station; {@code null} printer = the legacy organisation printer (or none). */
    Route routeForStation(String stationCode, Map<String, Route> cache) {
        String key = stationCode == null ? "" : stationCode;
        Route cached = cache.get(key);
        if (cached != null) {
            return cached;
        }
        Route route = null;
        if (stationCode != null) {
            Map<String, Object> p = jdbc.sql("SELECT p.id, p.\"deliveryMode\", p.name FROM \"KitchenStation\" s JOIN"
                    + " \"PosPrinter\" p ON p.id = s.\"printerId\" AND p.\"organizationId\" = s.\"organizationId\""
                    + " WHERE s.\"organizationId\" = ? AND s.code = ? AND s.\"deletedAt\" IS NULL"
                    + " AND p.\"deletedAt\" IS NULL AND p.enabled LIMIT 1").params(org(), stationCode).query()
                    .listOfRows().stream().findFirst().orElse(null);
            if (p != null) {
                route = new Route((String) p.get("id"), (String) p.get("deliveryMode"), (String) p.get("name"));
            }
        }
        if (route == null) {
            PosReceiptsService.Target legacy = receipts.getObject().resolvePrintTarget();
            route = new Route(null, "none".equals(legacy.kind()) ? "none" : "server", null);
        }
        cache.put(key, route);
        return route;
    }

    /** Insert one job inside the caller's claim transaction. */
    String enqueue(String orderId, String branchId, String stationCode, Route route, String kind, int kotNumber,
            String payload, String userId) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"PosPrintJob\" (id, \"organizationId\", \"branchId\", \"orderId\", \"stationCode\","
                + " \"printerId\", \"deliveryMode\", kind, \"kotNumber\", payload, status, \"createdById\")"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                .params(id, org(), branchId, orderId, stationCode, route.printerId(), route.deliveryMode(), kind,
                        kotNumber, payload, "none".equals(route.deliveryMode()) ? "unrouted" : "queued", userId)
                .update();
        return id;
    }

    // ─────────────────────────── server delivery ───────────────────────────

    /** Deliver server jobs now (after the claim committed); returns every job's row. */
    List<Map<String, Object>> deliverNow(List<String> jobIds) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String id : jobIds) {
            deliverServer(id);
            out.add(row(id));
        }
        return out;
    }

    /** Lease a due server job, send it, record the outcome fenced by the lease owner. */
    void deliverServer(String jobId) {
        String owner = "server:" + UUID.randomUUID();
        Map<String, Object> job = jdbc.sql("UPDATE \"PosPrintJob\" SET status = 'printing', \"leaseOwner\" = ?,"
                + " \"leaseExpiresAt\" = now() + make_interval(secs => ?), attempts = attempts + 1, \"updatedAt\" = now()"
                + " WHERE id = ? AND status = 'queued' AND \"deliveryMode\" = 'server' AND \"nextRetryAt\" <= now()"
                + " RETURNING *").params(owner, LEASE_SECONDS, jobId).query().listOfRows().stream().findFirst()
                .orElse(null);
        if (job == null) {
            return;
        }
        PosReceiptsService r = receipts.getObject();
        try {
            PosReceiptsService.Target target;
            if (job.get("printerId") == null) {
                target = r.resolvePrintTarget();
            } else {
                String connection = jdbc.sql("SELECT connection FROM \"PosPrinter\" WHERE id = ? AND"
                        + " \"organizationId\" = ? AND \"deletedAt\" IS NULL AND enabled").params(job.get("printerId"),
                        job.get("organizationId")).query(String.class).optional().orElseThrow(() ->
                                new IllegalStateException("The printer was removed or disabled; retry to re-route"));
                target = targetFor(connection);
            }
            r.sendRaw(target, r.ticketBytes((String) job.get("payload")));
            int printed = jdbc.sql("UPDATE \"PosPrintJob\" SET status = 'printed', \"printedAt\" = now(),"
                    + " \"lastError\" = NULL, \"leaseExpiresAt\" = NULL, \"updatedAt\" = now() WHERE id = ?"
                    + " AND \"leaseOwner\" = ? AND status IN ('printing', 'uncertain')").params(jobId, owner).update();
            if (printed > 0) {
                logPrinted(job, (String) job.get("createdById"));
            }
            if (job.get("printerId") != null) {
                jdbc.sql("UPDATE \"PosPrinter\" SET \"lastSeenAt\" = now() WHERE id = ? AND \"organizationId\" = ?")
                        .params(job.get("printerId"), job.get("organizationId")).update();
            }
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            log.warn("[print] job {} failed (attempt {}): {}", jobId, job.get("attempts"), msg);
            recordFailure(jobId, owner, msg);
        }
    }

    private void recordFailure(String jobId, String owner, String message) {
        jdbc.sql("UPDATE \"PosPrintJob\" SET status = CASE WHEN attempts >= \"maxAttempts\" THEN 'failed' ELSE 'queued'"
                + " END, \"nextRetryAt\" = now() + make_interval(secs => least(10 * attempts, 300)), \"lastError\" = ?,"
                + " \"leaseOwner\" = NULL, \"leaseExpiresAt\" = NULL, \"updatedAt\" = now()"
                + " WHERE id = ? AND \"leaseOwner\" = ? AND status = 'printing'")
                .params(message.length() > 500 ? message.substring(0, 500) : message, jobId, owner).update();
        printSignal(jobId);
    }

    /** ADR-S097: a job changed in a way people must see (failed, uncertain, retried) — print health refetches. */
    private void printSignal(String jobId) {
        jdbc.sql("SELECT \"organizationId\", \"branchId\", status FROM \"PosPrintJob\" WHERE id = ?").param(jobId)
                .query((rs, n) -> new String[] {rs.getString(1), rs.getString(2), rs.getString(3)}).optional()
                .ifPresent(r -> realtime.signal(r[0], r[1], "print", jobId, Map.of("status", r[2])));
    }

    static PosReceiptsService.Target targetFor(String connection) {
        String[] hp = parseConnection(connection);
        return new PosReceiptsService.Target("tcp", hp[0], Integer.parseInt(hp[1]), null, "escpos");
    }

    static String[] parseConnection(String connection) {
        if (connection == null || connection.isBlank()) {
            throw ApiException.badRequest("A server printer needs a connection (host:port)");
        }
        String c = connection.trim();
        int colon = c.lastIndexOf(':');
        String host = colon > 0 ? c.substring(0, colon) : c;
        String port = colon > 0 ? c.substring(colon + 1) : "9100";
        try {
            int n = Integer.parseInt(port);
            if (n < 1 || n > 65535) {
                throw new NumberFormatException();
            }
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("Printer connection must be host or host:port");
        }
        return new String[] {host, port};
    }

    /** Worker pass: lost leases become uncertain; due server jobs are sent. Runs per organisation. */
    public void processDue() {
        List<String> orgs = jdbc.sql("SELECT DISTINCT \"organizationId\" FROM \"PosPrintJob\" WHERE (status = 'queued'"
                + " AND \"deliveryMode\" = 'server' AND \"nextRetryAt\" <= now()) OR (status = 'printing'"
                + " AND \"leaseExpiresAt\" < now())").query(String.class).list();
        for (String orgId : orgs) {
            TenantContext.run(TenantStore.organization(orgId), () -> {
                int lost = jdbc.sql("UPDATE \"PosPrintJob\" SET status = 'uncertain', \"updatedAt\" = now()"
                        + " WHERE \"organizationId\" = ? AND status = 'printing' AND \"leaseExpiresAt\" < now()")
                        .param(orgId).update();
                if (lost > 0) {
                    realtime.signal(orgId, null, "print", null, Map.of("status", "uncertain"));
                    log.warn("[print] {} job(s) lost their lease without an ack; marked uncertain (org {})", lost, orgId);
                }
                for (String id : jdbc.sql("SELECT id FROM \"PosPrintJob\" WHERE \"organizationId\" = ? AND status ="
                        + " 'queued' AND \"deliveryMode\" = 'server' AND \"nextRetryAt\" <= now() ORDER BY \"createdAt\""
                        + " LIMIT 50").param(orgId).query(String.class).list()) {
                    deliverServer(id);
                }
            });
        }
    }

    // ─────────────────────────── relay delivery ───────────────────────────

    /** An authenticated relay device. */
    public record Device(String id, String organizationId, String branchId) {}

    public List<Map<String, Object>> relayPull(Device device, int limit) {
        int n = Math.max(1, Math.min(limit, 50));
        List<Map<String, Object>> leased = tx.execute(st -> jdbc.sql("UPDATE \"PosPrintJob\" j SET status = 'printing',"
                + " \"leaseOwner\" = ?, \"leaseExpiresAt\" = now() + make_interval(secs => ?), attempts = attempts + 1,"
                + " \"updatedAt\" = now() WHERE j.id IN (SELECT j2.id FROM \"PosPrintJob\" j2 JOIN \"PosPrinter\" p"
                + " ON p.id = j2.\"printerId\" WHERE j2.\"organizationId\" = ? AND j2.status = 'queued'"
                + " AND j2.\"deliveryMode\" = 'relay' AND j2.\"nextRetryAt\" <= now() AND p.\"deletedAt\" IS NULL"
                // A printer named for this device, or an unassigned printer of the device's own branch (an unbound
                // device only serves unassigned printers without a branch); a branch-bound device never takes another
                // branch's job.
                + " AND p.enabled AND (p.\"relayDeviceId\" = ? OR (p.\"relayDeviceId\" IS NULL AND p.\"branchId\""
                + " IS NOT DISTINCT FROM ?::text)) AND (?::text IS NULL OR j2.\"branchId\" IS NULL"
                + " OR j2.\"branchId\" = ?) ORDER BY j2.\"createdAt\" LIMIT ? FOR UPDATE OF j2 SKIP LOCKED) RETURNING j.*")
                .params(device.id(), LEASE_SECONDS, device.organizationId(), device.id(), device.branchId(),
                        device.branchId(), device.branchId(), n)
                .query().listOfRows());
        PosReceiptsService r = receipts.getObject();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> j : leased) {
            Map<String, Object> p = jdbc.sql("SELECT id, name, connection, kind FROM \"PosPrinter\" WHERE id = ? AND"
                    + " \"organizationId\" = ?").params(j.get("printerId"), device.organizationId()).query().singleRow();
            jdbc.sql("UPDATE \"PosPrinter\" SET \"lastSeenAt\" = now() WHERE id = ? AND \"organizationId\" = ?")
                    .params(p.get("id"), device.organizationId()).update();
            Map<String, Object> m = serialize(j);
            m.put("printer", p);
            m.put("escposBase64", Base64.getEncoder().encodeToString(r.ticketBytes((String) j.get("payload"))));
            out.add(m);
        }
        return out;
    }

    public Map<String, Object> relayAck(Device device, String jobId) {
        int changed = jdbc.sql("UPDATE \"PosPrintJob\" SET status = 'printed', \"printedAt\" = now(), \"lastError\" ="
                + " NULL, \"leaseExpiresAt\" = NULL, \"updatedAt\" = now() WHERE id = ? AND \"organizationId\" = ?"
                + " AND \"leaseOwner\" = ? AND status IN ('printing', 'uncertain')")
                .params(jobId, device.organizationId(), device.id()).update();
        Map<String, Object> job = ownedBy(device, jobId);
        if (changed == 0 && !"printed".equals(job.get("status"))) {
            throw ApiException.notFound("Print job not found");
        }
        if (changed > 0) {
            logPrinted(job, (String) job.get("createdById"));
        }
        return serialize(job);
    }

    public Map<String, Object> relayFail(Device device, String jobId, String error) {
        ownedBy(device, jobId);
        int changed = jdbc.sql("UPDATE \"PosPrintJob\" SET status = CASE WHEN attempts >= \"maxAttempts\" THEN 'failed'"
                + " ELSE 'queued' END, \"nextRetryAt\" = now() + make_interval(secs => least(10 * attempts, 300)),"
                + " \"lastError\" = ?, \"leaseExpiresAt\" = NULL, \"updatedAt\" = now() WHERE id = ? AND \"leaseOwner\" = ?"
                + " AND status = 'printing'").params(error == null || error.isBlank() ? "Relay reported a failure"
                        : error.length() > 500 ? error.substring(0, 500) : error, jobId, device.id()).update();
        if (changed == 0) {
            throw ApiException.conflict("This print job is no longer leased to this device");
        }
        printSignal(jobId);
        return serialize(row(jobId));
    }

    private Map<String, Object> ownedBy(Device device, String jobId) {
        return jdbc.sql("SELECT * FROM \"PosPrintJob\" WHERE id = ? AND \"organizationId\" = ? AND \"leaseOwner\" = ?")
                .params(jobId, device.organizationId(), device.id()).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Print job not found"));
    }

    // ─────────────────────────── people ───────────────────────────

    public List<Map<String, Object>> list(String orderId) {
        List<Map<String, Object>> rows = orderId == null || orderId.isBlank()
                ? jdbc.sql("SELECT * FROM \"PosPrintJob\" WHERE \"organizationId\" = ? ORDER BY \"createdAt\" DESC"
                        + " LIMIT 100").param(org()).query().listOfRows()
                : jdbc.sql("SELECT * FROM \"PosPrintJob\" WHERE \"organizationId\" = ? AND \"orderId\" = ?"
                        + " ORDER BY \"createdAt\", id").params(org(), orderId).query().listOfRows();
        return rows.stream().map(PosPrintJobService::serialize).toList();
    }

    /**
     * What needs a person: failed, uncertain, a queued job that already failed once or waited over a minute, a job
     * still printing after a retry, and at once a queued job nothing can deliver ({@code undeliverable}: its printer
     * was removed or disabled, or its relay device revoked; retry re-routes it). Unrouted in the last day is a warning.
     */
    public Map<String, Object> health() {
        String orgId = org();
        String undeliverable = "(j.status = 'queued' AND j.\"printerId\" IS NOT NULL AND (p.id IS NULL OR p.\"deletedAt\""
                + " IS NOT NULL OR NOT p.enabled OR j.\"deliveryMode\" = 'browser' OR (j.\"deliveryMode\" = 'relay'"
                + " AND p.\"relayDeviceId\" IS NOT NULL AND EXISTS (SELECT 1 FROM \"PosDevice\" d WHERE d.id ="
                + " p.\"relayDeviceId\" AND d.\"revokedAt\" IS NOT NULL))))";
        List<Map<String, Object>> attention = jdbc.sql("SELECT j.*, p.name AS \"printerName\", " + undeliverable
                + " AS undeliverable FROM \"PosPrintJob\" j LEFT JOIN \"PosPrinter\" p ON p.id = j.\"printerId\""
                + " WHERE j.\"organizationId\" = ? AND (j.status IN ('failed', 'uncertain') OR " + undeliverable
                + " OR (j.status = 'queued' AND (j.attempts > 0 OR j.\"createdAt\" < now() - interval '60 seconds'))"
                + " OR (j.status = 'printing' AND j.attempts > 1)) ORDER BY j.\"createdAt\" LIMIT 200").param(orgId)
                .query().listOfRows().stream().map(PosPrintJobService::serialize).toList();
        Map<String, Object> counts = new LinkedHashMap<>();
        for (String s : List.of("queued", "printing", "failed", "uncertain")) {
            counts.put(s, jdbc.sql("SELECT count(*) FROM \"PosPrintJob\" WHERE \"organizationId\" = ? AND status = ?")
                    .params(orgId, s).query(Long.class).single());
        }
        counts.put("unroutedLast24h", jdbc.sql("SELECT count(*) FROM \"PosPrintJob\" WHERE \"organizationId\" = ? AND"
                + " status = 'unrouted' AND \"createdAt\" > now() - interval '24 hours'").param(orgId).query(Long.class)
                .single());
        boolean healthy = attention.isEmpty();
        return Obj.of("status", healthy ? "ok" : "attention", "counts", counts, "attention", attention,
                "printers", listPrinters());
    }

    public Map<String, Object> retry(String jobId) {
        Map<String, Object> job = row(jobId);
        if ("uncertain".equals(job.get("status"))) {
            throw ApiException.conflict("This ticket may already have printed — confirm it or reprint it as a copy");
        }
        Object status = job.get("status");
        if (!"failed".equals(status) && !"queued".equals(status)) {
            throw ApiException.conflict("Only a failed or waiting print job can be retried");
        }
        // Review #109: a retry goes to the station's current printer, so pointing the station at a working printer
        // fixes a ticket stuck on a removed, disabled or undeliverable one. The job id (and its ticket) stays the same.
        Route route = currentRoute(job);
        int changed = jdbc.sql("UPDATE \"PosPrintJob\" SET status = ?, \"printerId\" = ?, \"deliveryMode\" = ?,"
                + " attempts = 0, \"nextRetryAt\" = now(), \"lastError\" = NULL, \"updatedAt\" = now()"
                + " WHERE id = ? AND \"organizationId\" = ? AND status = ?")
                .params("none".equals(route.deliveryMode()) ? "unrouted" : "queued", route.printerId(),
                        route.deliveryMode(), jobId, org(), status).update();
        if (changed == 0) {
            throw ApiException.conflict("This print job changed while retrying; refresh and try again");
        }
        audit.record(AuditInput.of("PosPrintJob", jobId, "update", null, Obj.of("kind", "print_retry",
                "printerId", route.printerId(), "deliveryMode", route.deliveryMode())));
        if ("server".equals(route.deliveryMode())) {
            deliverServer(jobId);
        }
        return serialize(row(jobId));
    }

    public Map<String, Object> confirmPrinted(String jobId) {
        Map<String, Object> job = row(jobId);
        if ("printed".equals(job.get("status"))) {
            return serialize(job);
        }
        if (!"uncertain".equals(job.get("status"))) {
            throw ApiException.conflict("Only an uncertain print job can be confirmed");
        }
        int changed = jdbc.sql("UPDATE \"PosPrintJob\" SET status = 'printed', \"printedAt\" = now(),"
                + " \"resolvedById\" = ?, \"updatedAt\" = now() WHERE id = ? AND \"organizationId\" = ?"
                + " AND status = 'uncertain'").params(user(), jobId, org()).update();
        if (changed > 0) {
            logPrinted(job, user());
        }
        audit.record(AuditInput.of("PosPrintJob", jobId, "update", null, Obj.of("kind", "print_confirmed")));
        return serialize(row(jobId));
    }

    /** A COPY of the ticket as a new job; an uncertain or failed original is superseded by it. */
    public Map<String, Object> reprint(String jobId, String reason) {
        if (reason == null || reason.isBlank()) {
            throw ApiException.badRequest("A reason is required to reprint a kitchen ticket");
        }
        String orgId = org();
        String copyId = tx.execute(st -> {
            jdbc.sql("SELECT id FROM \"PosPrintJob\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                    .params(jobId, orgId).query().listOfRows();
            Map<String, Object> job = row(jobId);
            if (List.of("queued", "printing", "unrouted").contains(job.get("status"))) {
                throw ApiException.conflict("This ticket has not been delivered yet — wait for it or retry it");
            }
            String root = job.get("copyOf") != null ? (String) job.get("copyOf") : jobId;
            // Review #109: copies of one ticket are numbered under the root's lock, so two reprints never share a
            // number.
            jdbc.sql("SELECT id FROM \"PosPrintJob\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                    .params(root, orgId).query().listOfRows();
            int copy = jdbc.sql("SELECT coalesce(max(\"copyNumber\"), 0) + 1 FROM \"PosPrintJob\" WHERE"
                    + " \"organizationId\" = ? AND (id = ? OR \"copyOf\" = ?)").params(orgId, root, root)
                    .query(Integer.class).single();
            String originalText = jdbc.sql("SELECT payload FROM \"PosPrintJob\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(root, orgId).query(String.class).single();
            String original = originalText;
            Route route = currentRoute(job);
            // The copy names the printer it now goes to (the original's STATION header may name a replaced one).
            if (original.startsWith("STATION: ")) {
                int nl = original.indexOf('\n');
                original = nl < 0 ? "" : original.substring(nl + 1);
            }
            if (route.printerId() != null && route.name() != null) {
                original = "STATION: " + route.name() + "\n" + original;
            }
            String payload = "*** COPY " + copy + " — REPRINT " + root.substring(0, 8) + " ***\n" + original;
            String id = UUID.randomUUID().toString();
            jdbc.sql("INSERT INTO \"PosPrintJob\" (id, \"organizationId\", \"branchId\", \"orderId\", \"stationCode\","
                    + " \"printerId\", \"deliveryMode\", kind, \"kotNumber\", payload, status, \"copyOf\", \"copyNumber\","
                    + " \"createdById\") SELECT ?, \"organizationId\", \"branchId\", \"orderId\", \"stationCode\","
                    + " ?, ?, kind, \"kotNumber\", ?, ?, ?, ?, ? FROM \"PosPrintJob\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(id, route.printerId(), route.deliveryMode(), payload,
                            "none".equals(route.deliveryMode()) ? "unrouted" : "queued", root, copy, user(), jobId, orgId)
                    .update();
            jdbc.sql("UPDATE \"PosPrintJob\" SET status = 'superseded', \"resolvedById\" = ?, \"updatedAt\" = now()"
                    + " WHERE id = ? AND \"organizationId\" = ? AND status IN ('uncertain', 'failed')")
                    .params(user(), jobId, orgId).update();
            audit.recordInTx(AuditInput.of("PosPrintJob", id, "create", null, Obj.of("kind", "kot_reprint",
                    "copyOf", root, "copyNumber", copy, "reason", reason, "orderId", job.get("orderId"))));
            return id;
        });
        if ("server".equals(row(copyId).get("deliveryMode"))) {
            deliverServer(copyId);
        }
        return serialize(row(copyId));
    }

    /** The station's printer now (re-resolved on retry / reprint); the job's own printer when it has no station. */
    private Route currentRoute(Map<String, Object> job) {
        String station = (String) job.get("stationCode");
        if (station == null) {
            return new Route((String) job.get("printerId"), (String) job.get("deliveryMode"), null);
        }
        return routeForStation(station, new java.util.HashMap<>());
    }

    /** Review #109: the print log row is written when a job reaches {@code printed}, however late. */
    private void logPrinted(Map<String, Object> job, String userId) {
        if (job.get("orderId") == null) {
            return;
        }
        try {
            printLog.getObject().recordPrintLog((String) job.get("organizationId"), (String) job.get("orderId"),
                    "kot_cancel".equals(job.get("kind")) ? "CANCEL" : "KOT", userId);
        } catch (RuntimeException e) {
            log.warn("[print] print log for job {} not written: {}", job.get("id"), e.toString());
        }
    }

    Map<String, Object> row(String jobId) {
        return jdbc.sql("SELECT * FROM \"PosPrintJob\" WHERE id = ? AND \"organizationId\" = ?").params(jobId, org())
                .query().listOfRows().stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Print job not found"));
    }

    /** Rows in API shape: timestamps as ISO instants, payload kept. */
    static Map<String, Object> serialize(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        row.forEach((k, v) -> out.put(k, v instanceof Timestamp t ? t.toInstant().toString() : v));
        return out;
    }

    static String str(Object v) {
        return v == null ? "" : v.toString();
    }

    static String blank(Object v) {
        return v == null || v.toString().isBlank() ? null : v.toString().trim();
    }

    /** {@code ApiException} with 401 for relay authentication. */
    static ApiException unauthorized(String message) {
        return new ApiException(HttpStatus.UNAUTHORIZED, message);
    }

    static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    static Instant now() {
        return Instant.now();
    }
}
