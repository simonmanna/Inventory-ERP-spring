package com.inventoryerp.sync;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.Application;
import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.sync.application.SyncBranch;
import com.inventoryerp.sync.application.SyncBranchRelay;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/**
 * A branch node for tests: this suite's server is HQ; a second application context on its own database runs with
 * {@code erp.sync.mode=branch} and relays to it. One till of the branch syncs to the branch only.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class SyncBranchNodeSupport extends ApiTestSupport {


    /** The branch's own database; one per suite. */
    abstract String branchDatabase();

    @Autowired
    DataSource appDataSource;

    @Autowired
    Flyway flyway;

    ConfigurableApplicationContext branchCtx;
    SyncBranchRelay relay;
    SyncBranch branchCfg;
    JdbcClient branchDb;
    int branchPort;
    final HttpClient http = HttpClient.newHttpClient();

    String admin;
    String branchId;
    String branchDeviceId;
    String branchToken;
    String tillId;
    String tillToken;
    String register;
    String product;
    String session;
    String sale1Op;
    Map<String, Object> sale1;
    int seq;
    final List<String> devices = new ArrayList<>();

    /** What a suite needs at HQ before the branch downloads for the first time. */
    void beforeFirstCycle() {}

    @BeforeAll
    void startBranch() throws Exception {
        admin = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        branchId = jdbc.sql("SELECT id FROM \"Branch\" WHERE \"organizationId\" = ? ORDER BY code LIMIT 1").param(demoOrg)
                .query(String.class).optional().orElse(null);
        if (branchId == null) {
            branchId = UUID.randomUUID().toString();
            jdbc.sql("INSERT INTO \"Branch\" (id, \"organizationId\", code, name, \"updatedAt\") VALUES (?, ?, 'BR-IT',"
                    + " 'Relay branch', now())").params(branchId, demoOrg).update();
        }
        String suffix = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        JsonNode b = ok(201, "POST", "/sync/devices/register", Map.of("name", "Branch node " + suffix, "platform",
                "branch", "branchId", branchId));
        branchDeviceId = b.get("id").asString();
        branchToken = b.get("deviceToken").asString();
        JsonNode t = ok(201, "POST", "/sync/devices/register", Map.of("name", "Branch till " + suffix, "platform",
                "android", "branchId", branchId));
        tillId = t.get("id").asString();
        tillToken = t.get("deviceToken").asString();
        devices.add(branchDeviceId);
        devices.add(tillId);
        register = ok(201, "POST", "/cash-registers", Map.of("code", "BRL-" + suffix, "name", "Branch till " + suffix))
                .get("id").asString();
        product = ok(201, "POST", "/products", Map.of("code", "BRL-" + suffix, "name", "Branch tea " + suffix,
                "productType", "service", "trackInventory", false, "salesPrice", 60, "costPrice", 10)).get("id")
                .asString();

        // The branch's own database on the same server, migrated by the branch app's Flyway.
        DataSource owner = flyway.getConfiguration().getDataSource();
        String ownerUrl;
        String ownerUser;
        try (Connection c = owner.getConnection(); Statement st = c.createStatement()) {
            ownerUrl = c.getMetaData().getURL();
            ownerUser = c.getMetaData().getUserName();
            st.execute("DROP DATABASE IF EXISTS " + branchDatabase() + " WITH (FORCE)");
            st.execute("CREATE DATABASE " + branchDatabase() + " OWNER \"" + ownerUser + "\"");
        }
        String ownerPassword = firstNonNull(prop(owner, "getPassword"), System.getenv("FLYWAY_PASSWORD"),
                System.getenv("DB_PASSWORD"));
        String appUser = prop(appDataSource, "getUsername");
        String appPassword = prop(appDataSource, "getPassword");
        String branchUrl = withDatabase(ownerUrl, branchDatabase());
        branchCtx = new SpringApplicationBuilder(Application.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + branchUrl, "--spring.datasource.username=" + appUser,
                "--spring.datasource.password=" + appPassword,
                "--spring.flyway.url=" + branchUrl, "--spring.flyway.user=" + ownerUser,
                "--spring.flyway.password=" + ownerPassword,
                "--spring.flyway.placeholders.approle=" + appUser,
                "--spring.flyway.placeholders.apppassword=" + appPassword,
                "--erp.sync.mode=branch", "--erp.sync.server-id=branch-it",
                "--erp.sync.branch.hq-url=http://localhost:" + port + "/api/v1",
                "--erp.sync.branch.token=" + branchToken, "--erp.sync.branch.organization-id=" + demoOrg,
                "--erp.sync.branch.interval=PT1H", "--erp.sync.branch.initial-delay=PT1H",
                "--erp.sync.branch.pull-interval=PT0S", "--app.jobs.enabled=false");
        relay = branchCtx.getBean(SyncBranchRelay.class);
        branchCfg = branchCtx.getBean(SyncBranch.class);
        branchDb = branchCtx.getBean(JdbcClient.class);
        branchPort = Integer.parseInt(branchCtx.getEnvironment().getProperty("local.server.port"));

        jdbc.sql("UPDATE \"CashSession\" SET status = 'closed', \"closedAt\" = now() WHERE \"organizationId\" = ? AND"
                + " status = 'open'").param(demoOrg).update();
        releaseHeldOrders();
        beforeFirstCycle();
        relay.cycle();
    }

    @AfterAll
    void stopBranch() {
        for (String d : devices) {
            jdbc.sql("UPDATE \"SyncOpDeadLetter\" SET status = 'discarded' WHERE \"deviceId\" = ? AND status IN ('open',"
                    + " 'investigating')").param(d).update();
        }
        if (register != null) {
            forceCloseSessions(List.of(register));
        }
        if (branchCtx != null) {
            branchCtx.close();
        }
    }

    // ---------------------------------------------------------------- helpers

    static String prop(Object target, String getter) {
        try {
            Method m = target.getClass().getMethod(getter);
            Object v = m.invoke(target);
            return v == null ? null : v.toString();
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    static String firstNonNull(String... values) {
        for (String v : values) {
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    static String withDatabase(String jdbcUrl, String db) {
        int q = jdbcUrl.indexOf('?');
        String base = q < 0 ? jdbcUrl : jdbcUrl.substring(0, q);
        String params = q < 0 ? "" : jdbcUrl.substring(q);
        return base.substring(0, base.lastIndexOf('/') + 1) + db + params;
    }

    /** A request to the branch node as the till. */
    Res branch(String method, String path, Object body) {
        try {
            HttpRequest.Builder r = HttpRequest.newBuilder(URI.create("http://localhost:" + branchPort + "/api/v1" + path))
                    .header("X-Device-Token", tillToken).header("X-Sync-Protocol", "2.0")
                    .header("Content-Type", "application/json");
            r.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
            HttpResponse<String> res = http.send(r.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode node = res.body() == null || res.body().isBlank() ? null : mapper.readTree(res.body());
            return new Res(res.statusCode(), node, res);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    Map<String, Object> op(String opId, String type, Map<String, Object> payload) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("opId", opId);
        o.put("deviceSeq", ++seq);
        o.put("type", type);
        o.put("actorUserId", admin);
        o.put("occurredAt", Instant.now().toString());
        o.put("payload", payload);
        return o;
    }

    JsonNode pushToBranch(List<Map<String, Object>> ops) {
        Res r = branch("POST", "/sync/push", Map.of("deviceId", tillId, "ops", ops));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body().get("results");
    }

    Map<String, Object> sale(String clientId, String partnerId, int qty) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("clientId", clientId);
        p.put("cashSessionId", session);
        if (partnerId != null) {
            p.put("partnerId", partnerId);
        }
        p.put("expectedTotal", 60 * qty);
        p.put("lines", List.of(Map.of("productId", product, "description", "Branch tea", "quantity", qty, "unitPrice",
                60)));
        p.put("tenders", List.of(Map.of("method", "cash", "amount", 60 * qty)));
        return p;
    }

    String outboxState(String opId) {
        return branchDb.sql("SELECT \"relayState\" FROM \"SyncRelayOutbox\" WHERE \"opId\" = ?").param(opId)
                .query(String.class).single();
    }

    JsonNode status() {
        Res r = branch("GET", "/sync/branch/status", null);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body();
    }
}
