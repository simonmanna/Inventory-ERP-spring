package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.pos.application.PosPrintJobService;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * POS remediation W2 (ADR-S096): durable, routed kitchen printing. A claimed KOT always has a print job; a printer
 * that is down leaves a visible, retried job; a lost relay ack makes the job {@code uncertain} (never re-sent on its
 * own); relays only see their own branch's printers; a revoked relay is refused; two relays never print one job.
 */
class PosPrintJobIT extends ApiTestSupport {

    @Autowired
    PosPrintJobService jobs;

    String sfx;
    String adminId;
    String registerId;
    String sessionId;
    String branchA;
    String branchB;
    final List<FakePrinter> printers = new ArrayList<>();
    final List<String> orders = Collections.synchronizedList(new ArrayList<>());

    /** A raw TCP "printer" that records what each connection sent. */
    static final class FakePrinter implements AutoCloseable {
        final ServerSocket socket;
        final List<String> received = Collections.synchronizedList(new ArrayList<>());

        FakePrinter() throws IOException {
            socket = new ServerSocket(0);
            Thread t = new Thread(() -> {
                while (!socket.isClosed()) {
                    try (Socket s = socket.accept(); InputStream in = s.getInputStream()) {
                        ByteArrayOutputStream buf = new ByteArrayOutputStream();
                        in.transferTo(buf);
                        received.add(buf.toString(StandardCharsets.US_ASCII));
                    } catch (IOException e) {
                        // closed
                    }
                }
            });
            t.setDaemon(true);
            t.start();
        }

        String connection() {
            return "127.0.0.1:" + socket.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        branchA = branch("A");
        branchB = branch("B");
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "PJ-" + sfx, "name", "Print till " + sfx))
                .get("id").asString();
        Res opened = call("POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0),
                Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        sessionId = opened.body().get("id").asString();
    }

    @AfterAll
    void cleanup() throws IOException {
        for (FakePrinter p : printers) {
            p.close();
        }
        // Leave no open tab behind: other suites close shifts that refuse open orders.
        for (String id : orders) {
            jdbc.sql("UPDATE \"Order\" SET status = 'cancelled' WHERE id = ? AND status NOT IN ('closed', 'cancelled')")
                    .param(id).update();
        }
        forceCloseSessions(List.of(registerId));
    }

    // ------------------------------------------------------------------ helpers

    String branch(String label) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Branch\" (id, \"organizationId\", code, name, \"updatedAt\") VALUES (?, ?, ?, ?, now())")
                .params(id, demoOrg, "PJ" + label + sfx, "Print branch " + label + " " + sfx).update();
        return id;
    }

    FakePrinter fakePrinter() throws IOException {
        FakePrinter p = new FakePrinter();
        printers.add(p);
        return p;
    }

    /** A closed port: a printer that is switched off. */
    static String deadConnection() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return "127.0.0.1:" + s.getLocalPort();
        }
    }

    String printer(String name, String branchId, String deliveryMode, String connection, String relayDeviceId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name + " " + sfx + " " + UUID.randomUUID().toString().substring(0, 4));
        body.put("kind", "kitchen");
        body.put("deliveryMode", deliveryMode);
        if (branchId != null) {
            body.put("branchId", branchId);
        }
        if (connection != null) {
            body.put("connection", connection);
        }
        if (relayDeviceId != null) {
            body.put("relayDeviceId", relayDeviceId);
        }
        return ok(201, "POST", "/pos/printers", body).get("id").asString();
    }

    /** A station routed to {@code printerId} and a product cooked there. */
    String productAt(String printerId) {
        String code = "pj" + UUID.randomUUID().toString().substring(0, 6);
        ok(201, "POST", "/pos/kitchen-stations", Map.of("name", "PJ " + code, "code", code, "printerId", printerId));
        String productId = ok(201, "POST", "/products", Map.of("code", "PJ-" + code, "name", "PJ dish " + code,
                "productType", "service", "salesPrice", 1000)).get("id").asString();
        jdbc.sql("UPDATE \"Product\" SET station = ? WHERE id = ?").params(code, productId).update();
        return productId;
    }

    String order(String branchId, String... productIds) {
        List<Map<String, Object>> lines = new ArrayList<>();
        for (String p : productIds) {
            lines.add(Map.of("productId", p, "description", "Dish " + p.substring(0, 4), "quantity", 1,
                    "unitPrice", 1000));
        }
        String id = ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1, "cashSessionId",
                sessionId, "lines", lines)).get("id").asString();
        orders.add(id);
        if (branchId != null) {
            jdbc.sql("UPDATE \"Order\" SET \"branchId\" = ? WHERE id = ?").params(branchId, id).update();
        }
        return id;
    }

    JsonNode kot(String orderId) {
        return ok(201, "POST", "/pos/receipts/" + orderId + "/print-kot", null);
    }

    List<Map<String, Object>> jobRows(String orderId) {
        return jdbc.sql("SELECT * FROM \"PosPrintJob\" WHERE \"orderId\" = ? ORDER BY \"createdAt\", id").param(orderId)
                .query().listOfRows();
    }

    Map<String, Object> job(String id) {
        return jdbc.sql("SELECT * FROM \"PosPrintJob\" WHERE id = ?").param(id).query().singleRow();
    }

    /** Register a POS device (optionally bound to a branch); returns {id, token}. */
    String[] device(String branchId) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("name", "Relay " + UUID.randomUUID().toString()
                .substring(0, 6), "platform", "android"));
        if (branchId != null) {
            body.put("branchId", branchId);
        }
        JsonNode d = ok(201, "POST", "/sync/devices/register", body);
        return new String[] {d.get("id").asString(), d.get("deviceToken").asString()};
    }

    Res relay(String token, String method, String path, Object body) {
        return call(method, path, body, Map.of("X-Device-Token", token));
    }

    void runWorker() {
        jobs.processDue();
    }

    // ------------------------------------------------------------------ server delivery

    @Test
    @DisplayName("routed KOT: each station's printer gets only its own lines; one printed job per printer")
    void routesByStation() throws IOException {
        FakePrinter grill = fakePrinter();
        FakePrinter bar = fakePrinter();
        String burger = productAt(printer("Grill", null, "server", grill.connection(), null));
        String mojito = productAt(printer("Bar", null, "server", bar.connection(), null));
        String orderId = order(null, burger, mojito);
        JsonNode res = kot(orderId);
        assertThat(res.get("ok").asBoolean()).as(res.toString()).isTrue();
        assertThat(res.get("printStatus").asString()).isEqualTo("printed");
        assertThat(res.get("printJobIds").size()).isEqualTo(2);
        List<Map<String, Object>> rows = jobRows(orderId);
        assertThat(rows).extracting(r -> r.get("status")).containsOnly("printed");
        awaitReceived(grill, 1);
        awaitReceived(bar, 1);
        assertThat(grill.received.getFirst()).contains("Dish " + burger.substring(0, 4))
                .doesNotContain("Dish " + mojito.substring(0, 4));
        assertThat(bar.received.getFirst()).contains("Dish " + mojito.substring(0, 4))
                .doesNotContain("Dish " + burger.substring(0, 4));
    }

    @Test
    @DisplayName("printer down: the claim keeps a queued job with the error; the worker prints it once the printer is back")
    void printerDownIsRetried() throws IOException {
        String dead = deadConnection();
        String printerId = printer("Flaky", null, "server", dead, null);
        String dish = productAt(printerId);
        String orderId = order(null, dish);
        JsonNode res = kot(orderId);
        assertThat(res.get("ok").asBoolean()).isFalse();
        assertThat(res.get("printStatus").asString()).isEqualTo("queued");
        Map<String, Object> row = jobRows(orderId).getFirst();
        assertThat(row.get("status")).isEqualTo("queued");
        assertThat(((Number) row.get("attempts")).intValue()).isEqualTo(1);
        assertThat((String) row.get("lastError")).isNotBlank();
        JsonNode health = ok(200, "GET", "/pos/print-jobs/health", null);
        assertThat(health.toString()).contains((String) row.get("id"));
        // The kitchen claim stays: pressing KOT again prints nothing new (the job is the one to deliver).
        assertThat(kot(orderId).get("printedCount").asInt()).isZero();

        FakePrinter back = fakePrinter();
        ok(200, "PATCH", "/pos/printers/" + printerId, Map.of("connection", back.connection()));
        jdbc.sql("UPDATE \"PosPrintJob\" SET \"nextRetryAt\" = now() WHERE id = ?").param(row.get("id")).update();
        runWorker();
        runWorker(); // a second pass sends nothing again
        assertThat(job((String) row.get("id")).get("status")).isEqualTo("printed");
        awaitReceived(back, 1);
        assertThat(back.received).hasSize(1);
    }

    @Test
    @DisplayName("attempt budget spent: the job stops at failed; a manual retry queues the same job again")
    void exhaustedThenManualRetry() throws IOException {
        String printerId = printer("Dead", null, "server", deadConnection(), null);
        String orderId = order(null, productAt(printerId));
        kot(orderId);
        String jobId = (String) jobRows(orderId).getFirst().get("id");
        for (int i = 0; i < 6; i++) {
            jdbc.sql("UPDATE \"PosPrintJob\" SET \"nextRetryAt\" = now() WHERE id = ?").param(jobId).update();
            runWorker();
        }
        Map<String, Object> failed = job(jobId);
        assertThat(failed.get("status")).isEqualTo("failed");
        assertThat(((Number) failed.get("attempts")).intValue()).isEqualTo(5);
        JsonNode retried = ok(201, "POST", "/pos/print-jobs/" + jobId + "/retry", null);
        assertThat(retried.get("id").asString()).isEqualTo(jobId);
        assertThat(retried.get("status").asString()).isEqualTo("queued");
        assertThat(jobRows(orderId)).hasSize(1);
    }

    @Test
    @DisplayName("no printer anywhere: the KOT still answers ok/console (compatible) and the job is recorded unrouted")
    void unroutedIsRecorded() {
        String productId = ok(201, "POST", "/products", Map.of("code", "PJU-" + UUID.randomUUID().toString()
                .substring(0, 6), "name", "Unrouted dish", "productType", "service", "salesPrice", 1000))
                .get("id").asString();
        String orderId = order(null, productId);
        JsonNode res = kot(orderId);
        assertThat(res.get("ok").asBoolean()).isTrue();
        assertThat(res.get("backend").asString()).isEqualTo("console");
        assertThat(res.get("printStatus").asString()).isEqualTo("unrouted");
        assertThat(jobRows(orderId)).extracting(r -> r.get("status")).containsExactly("unrouted");
    }

    // ------------------------------------------------------------------ relay delivery

    @Test
    @DisplayName("relay: pull leases the job, ack marks it printed; a lost ack makes it uncertain, never re-sent")
    void relayLostAck() {
        String[] dev = device(branchA);
        String printerId = printer("Relay kitchen", branchA, "relay", "192.168.1.50:9100", dev[0]);
        String orderId = order(branchA, productAt(printerId));
        JsonNode res = kot(orderId);
        assertThat(res.get("printStatus").asString()).isEqualTo("queued");
        JsonNode pulled = relay(dev[1], "GET", "/pos/print-jobs/relay", null).body();
        assertThat(pulled.size()).isEqualTo(1);
        String jobId = pulled.get(0).get("id").asString();
        assertThat(pulled.get(0).get("payload").asString()).contains("KITCHEN ORDER TICKET");
        assertThat(pulled.get(0).get("printer").get("connection").asString()).isEqualTo("192.168.1.50:9100");
        assertThat(job(jobId).get("status")).isEqualTo("printing");
        // The ack never arrives; the lease runs out.
        jdbc.sql("UPDATE \"PosPrintJob\" SET \"leaseExpiresAt\" = now() - interval '1 second' WHERE id = ?")
                .param(jobId).update();
        runWorker();
        assertThat(job(jobId).get("status")).isEqualTo("uncertain");
        assertThat(relay(dev[1], "GET", "/pos/print-jobs/relay", null).body().size())
                .as("an uncertain job is never handed out again").isZero();
        // The relay's late ack (it did print) settles it.
        Res late = relay(dev[1], "POST", "/pos/print-jobs/relay/" + jobId + "/ack", Map.of());
        assertThat(late.status()).as(late.raw().body()).isEqualTo(200);
        assertThat(job(jobId).get("status")).isEqualTo("printed");
        Res again = relay(dev[1], "POST", "/pos/print-jobs/relay/" + jobId + "/ack", Map.of());
        assertThat(again.status()).as("acks are idempotent").isEqualTo(200);
    }

    @Test
    @DisplayName("uncertain: confirm-printed settles it; reprint makes one COPY job and supersedes the original")
    void uncertainConfirmOrReprint() {
        String[] dev = device(branchA);
        String printerId = printer("Relay pass", branchA, "relay", "pass", dev[0]);
        String dish = productAt(printerId);
        String first = order(branchA, dish);
        kot(first);
        String jobA = relay(dev[1], "GET", "/pos/print-jobs/relay", null).body().get(0).get("id").asString();
        jdbc.sql("UPDATE \"PosPrintJob\" SET \"leaseExpiresAt\" = now() - interval '1 second' WHERE id = ?")
                .param(jobA).update();
        runWorker();
        assertThat(ok(201, "POST", "/pos/print-jobs/" + jobA + "/confirm-printed", null).get("status").asString())
                .isEqualTo("printed");

        String second = order(branchA, dish);
        kot(second);
        String jobB = relay(dev[1], "GET", "/pos/print-jobs/relay", null).body().get(0).get("id").asString();
        jdbc.sql("UPDATE \"PosPrintJob\" SET \"leaseExpiresAt\" = now() - interval '1 second' WHERE id = ?")
                .param(jobB).update();
        runWorker();
        Res noReason = as("POST", "/pos/print-jobs/" + jobB + "/reprint", Map.of());
        assertThat(noReason.status()).isEqualTo(400);
        JsonNode copy = ok(201, "POST", "/pos/print-jobs/" + jobB + "/reprint", Map.of("reason", "Kitchen lost it"));
        assertThat(copy.get("copyOf").asString()).isEqualTo(jobB);
        assertThat(copy.get("copyNumber").asInt()).isEqualTo(1);
        assertThat(job(jobB).get("status")).isEqualTo("superseded");
        JsonNode pulled = relay(dev[1], "GET", "/pos/print-jobs/relay", null).body();
        assertThat(pulled.size()).isEqualTo(1);
        assertThat(pulled.get(0).get("payload").asString()).contains("COPY 1");
        Res forbidden = call("POST", "/pos/print-jobs/" + jobB + "/reprint", Map.of("reason", "x"),
                tokenHolding("pos:checkout"));
        assertThat(forbidden.status()).as("a reprint needs pos:override").isEqualTo(403);
    }

    @Test
    @DisplayName("branch scope: a relay of branch A never sees or acks branch B's jobs")
    void relayBranchScope() {
        String[] devA = device(branchA);
        String[] devB = device(branchB);
        String printerB = printer("Relay B", branchB, "relay", "b", null); // any device of branch B
        String orderB = order(branchB, productAt(printerB));
        kot(orderB);
        assertThat(relay(devA[1], "GET", "/pos/print-jobs/relay", null).body().size()).isZero();
        String jobB = (String) jobRows(orderB).getFirst().get("id");
        Res foreignAck = relay(devA[1], "POST", "/pos/print-jobs/relay/" + jobB + "/ack", Map.of());
        assertThat(foreignAck.status()).isEqualTo(404);
        JsonNode pulled = relay(devB[1], "GET", "/pos/print-jobs/relay", null).body();
        assertThat(pulled.size()).isEqualTo(1);
        assertThat(pulled.get(0).get("id").asString()).isEqualTo(jobB);
        Res stolenAck = relay(devA[1], "POST", "/pos/print-jobs/relay/" + jobB + "/ack", Map.of());
        assertThat(stolenAck.status()).as("only the leaseholder acks").isEqualTo(404);
        Res bad = call("POST", "/pos/printers", Map.of("name", "Cross " + sfx, "deliveryMode", "relay",
                "branchId", branchB, "relayDeviceId", devA[0]), adminToken);
        assertThat(bad.status()).as("a printer's relay device must belong to its branch").isEqualTo(400);
    }

    @Test
    @DisplayName("a revoked relay is refused; without a device token the relay route is 401")
    void revokedRelayRefused() {
        String[] dev = device(branchA);
        ok(201, "POST", "/sync/devices/" + dev[0] + "/revoke", null);
        assertThat(relay(dev[1], "GET", "/pos/print-jobs/relay", null).status()).isEqualTo(401);
        assertThat(call("GET", "/pos/print-jobs/relay", null, Map.of()).status()).isEqualTo(401);
    }

    @Test
    @DisplayName("two relays of one branch pulling at once never lease the same job")
    void concurrentRelaysShareJobs() {
        String[] r1 = device(branchB);
        String[] r2 = device(branchB);
        String printerId = printer("Shared", branchB, "relay", "shared", null);
        String dish = productAt(printerId);
        for (int i = 0; i < 6; i++) {
            kot(order(branchB, dish));
        }
        CountDownLatch go = new CountDownLatch(1);
        List<CompletableFuture<JsonNode>> pulls = new ArrayList<>();
        for (String[] r : List.of(r1, r2)) {
            pulls.add(CompletableFuture.supplyAsync(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return relay(r[1], "GET", "/pos/print-jobs/relay?limit=10", null).body();
            }));
        }
        go.countDown();
        List<String> ids = new ArrayList<>();
        for (CompletableFuture<JsonNode> f : pulls) {
            f.join().forEach(j -> ids.add(j.get("id").asString()));
        }
        assertThat(ids).doesNotHaveDuplicates();
        assertThat(ids).hasSizeGreaterThanOrEqualTo(6);
    }

    @Test
    @DisplayName("print routes need pos permissions; the order's print status is listed")
    void listAndPermissions() throws IOException {
        FakePrinter p = fakePrinter();
        String orderId = order(null, productAt(printer("Listed", null, "server", p.connection(), null)));
        kot(orderId);
        JsonNode list = ok(200, "GET", "/pos/print-jobs?orderId=" + orderId, null);
        assertThat(list.size()).isEqualTo(1);
        assertThat(list.get(0).get("status").asString()).isEqualTo("printed");
        assertThat(call("GET", "/pos/print-jobs?orderId=" + orderId, null, weakToken()).status()).isEqualTo(403);
        assertThat(call("POST", "/pos/printers", Map.of("name", "x"), tokenHolding("pos:read")).status())
                .isEqualTo(403);
    }

    // ------------------------------------------------------------------ review #109

    /** Point the station that cooks {@code productId} at another printer (the operator's fix). */
    void repoint(String productId, String printerId) {
        jdbc.sql("UPDATE \"KitchenStation\" SET \"printerId\" = ? WHERE \"organizationId\" = ? AND code ="
                + " (SELECT station FROM \"Product\" WHERE id = ?)").params(printerId, demoOrg, productId).update();
    }

    long kotLogs() {
        return jdbc.sql("SELECT count(*) FROM \"DocumentPrintLog\" WHERE \"organizationId\" = ? AND type = 'KOT'")
                .param(demoOrg).query(Long.class).single();
    }

    @Test
    @DisplayName("review #109: a job queued for a printer that was disabled shows as undeliverable; retry re-routes it"
            + " to the station's current printer and prints once")
    void stuckQueuedJobIsRetriedAndRerouted() throws IOException {
        String[] dev = device(branchA);
        String relayPrinter = printer("Relay gone", branchA, "relay", "10.0.0.9:9100", dev[0]);
        String dish = productAt(relayPrinter);
        String orderId = order(branchA, dish);
        kot(orderId);
        String jobId = (String) jobRows(orderId).getFirst().get("id");
        ok(200, "PATCH", "/pos/printers/" + relayPrinter, Map.of("enabled", false));
        JsonNode health = ok(200, "GET", "/pos/print-jobs/health", null);
        JsonNode stuck = null;
        for (JsonNode j : health.get("attention")) {
            if (j.get("id").asString().equals(jobId)) {
                stuck = j;
            }
        }
        assertThat(stuck).as("the stuck job needs attention at once").isNotNull();
        assertThat(stuck.get("undeliverable").asBoolean()).isTrue();

        FakePrinter fresh = fakePrinter();
        repoint(dish, printer("Fresh", null, "server", fresh.connection(), null));
        JsonNode retried = ok(201, "POST", "/pos/print-jobs/" + jobId + "/retry", null);
        assertThat(retried.get("id").asString()).as("the same job, re-routed").isEqualTo(jobId);
        assertThat(retried.get("deliveryMode").asString()).isEqualTo("server");
        assertThat(retried.get("status").asString()).isEqualTo("printed");
        awaitReceived(fresh, 1);
        assertThat(fresh.received).hasSize(1);
        assertThat(jobRows(orderId)).hasSize(1);
    }

    @Test
    @DisplayName("review #109: a reprint goes to the station's current printer, not the dead one it first used")
    void reprintReroutes() throws IOException {
        String dead = printer("Dead grill", null, "server", deadConnection(), null);
        String dish = productAt(dead);
        String orderId = order(null, dish);
        kot(orderId);
        String jobId = (String) jobRows(orderId).getFirst().get("id");
        jdbc.sql("UPDATE \"PosPrintJob\" SET status = 'failed' WHERE id = ?").param(jobId).update();
        FakePrinter fresh = fakePrinter();
        String freshId = printer("New grill", null, "server", fresh.connection(), null);
        repoint(dish, freshId);
        ok(200, "DELETE", "/pos/printers/" + dead, null);
        JsonNode copy = ok(201, "POST", "/pos/print-jobs/" + jobId + "/reprint", Map.of("reason", "Printer replaced"));
        assertThat(copy.get("printerId").asString()).isEqualTo(freshId);
        assertThat(copy.get("status").asString()).isEqualTo("printed");
        awaitReceived(fresh, 1);
        assertThat(fresh.received.getFirst()).contains("COPY 1").contains("STATION: New grill")
                .doesNotContain("Dead grill");
    }

    @Test
    @DisplayName("review #109: a printer nothing can deliver to is refused when saved (browser; relay with no branch"
            + " and no device)")
    void undeliverablePrintersAreRefused() {
        Map<String, Object> browser = new LinkedHashMap<>(Map.of("name", "Browser " + sfx, "kind", "kitchen",
                "deliveryMode", "browser"));
        Res b = as("POST", "/pos/printers", browser);
        assertThat(b.status()).as(b.raw().body()).isEqualTo(400);
        Map<String, Object> relayAnywhere = new LinkedHashMap<>(Map.of("name", "Relay any " + sfx, "kind", "kitchen",
                "deliveryMode", "relay"));
        Res r = as("POST", "/pos/printers", relayAnywhere);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
        assertThat(r.body().get("message").asString()).isEqualTo("A relay printer needs a branch or a relay device");
    }

    @Test
    @DisplayName("review #109: a KOT printed later (relay ack) is written to the print log once; a queued relay KOT"
            + " answers ok")
    void printLogWhenPrinted() {
        String[] dev = device(branchA);
        String printerId = printer("Relay log", branchA, "relay", "pass", dev[0]);
        String orderId = order(branchA, productAt(printerId));
        long before = kotLogs();
        JsonNode res = kot(orderId);
        assertThat(res.get("ok").asBoolean()).as("queued for its relay is the normal outcome").isTrue();
        assertThat(res.get("printStatus").asString()).isEqualTo("queued");
        assertThat(kotLogs()).as("not printed yet").isEqualTo(before);
        String jobId = relay(dev[1], "GET", "/pos/print-jobs/relay", null).body().get(0).get("id").asString();
        relay(dev[1], "POST", "/pos/print-jobs/relay/" + jobId + "/ack", Map.of());
        relay(dev[1], "POST", "/pos/print-jobs/relay/" + jobId + "/ack", Map.of());
        assertThat(kotLogs()).as("one log row when it printed, none for the repeated ack").isEqualTo(before + 1);
    }

    @Test
    @DisplayName("review #109: a job in flight on its first attempt is not an attention item")
    void inFlightIsNotAttention() {
        String[] dev = device(branchA);
        String printerId = printer("Relay busy", branchA, "relay", "pass", dev[0]);
        String orderId = order(branchA, productAt(printerId));
        kot(orderId);
        String jobId = relay(dev[1], "GET", "/pos/print-jobs/relay", null).body().get(0).get("id").asString();
        JsonNode health = ok(200, "GET", "/pos/print-jobs/health", null);
        for (JsonNode j : health.get("attention")) {
            assertThat(j.get("id").asString()).isNotEqualTo(jobId);
        }
    }

    static void awaitReceived(FakePrinter p, int n) {
        long until = System.currentTimeMillis() + 5000;
        while (p.received.size() < n && System.currentTimeMillis() < until) {
            Thread.onSpinWait();
        }
        assertThat(p.received).hasSizeGreaterThanOrEqualTo(n);
    }
}
