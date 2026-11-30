package com.inventoryerp.pos.application;

import com.inventoryerp.kernel.tenancy.TenantContext;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * ADR-S097 — POS live updates across API replicas.
 *
 * <p>{@link #signal} announces a change with Postgres {@code pg_notify} on channel {@value #CHANNEL}. The payload is a
 * <em>signal only</em> ({@code organizationId, branchId, kind, id, at} plus a few display fields): clients refetch the
 * record, so the database stays the single source of truth and a lost signal costs only latency. {@code NOTIFY} is
 * transactional — a signal sent inside a transaction that rolls back is never delivered.
 *
 * <p>Every replica keeps one dedicated connection that {@code LISTEN}s and hands each signal to (a) local handlers such
 * as the tables snapshot hub and (b) the SSE clients of {@code GET /pos/events/stream}, filtered by organisation and,
 * when the client asked, by branch. After the listening connection is re-established, clients get a {@code resync}
 * signal, since signals sent during the gap are lost.
 */
@Component
public class PosRealtime implements SmartLifecycle {

    public static final String CHANNEL = "pos_realtime";
    private static final Logger log = LoggerFactory.getLogger(PosRealtime.class);
    private static final int MAX_PAYLOAD = 7000;
    private static final long HEARTBEAT_SECONDS = 25;
    /** How often the listening connection is probed with a round trip. */
    static final long PROBE_SECONDS = 30;
    /** Socket read timeout of the listening connection (must exceed the 5 s notification wait). */
    static final int SOCKET_TIMEOUT_SECONDS = 30;
    static final long STREAM_TIMEOUT_MS = 30 * 60_000L;

    /** One {@code /pos/events/stream} client; {@code branchId} null = every branch. */
    record Client(String organizationId, String branchId, SseEmitter emitter) {}

    private final JdbcClient jdbc;
    private final DataSource dataSource;
    private final JsonMapper mapper;
    private final boolean listen;
    private final List<Consumer<JsonNode>> handlers = new CopyOnWriteArrayList<>();
    private final Set<Client> clients = ConcurrentHashMap.newKeySet();
    private final ExecutorService writers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "pos-realtime-beat");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running;
    private volatile Connection listening;
    private Thread listener;

    public PosRealtime(JdbcClient jdbc, DataSource dataSource, JsonMapper mapper,
            @Value("${app.realtime.listen:true}") boolean listen) {
        this.jdbc = jdbc;
        this.dataSource = dataSource;
        this.mapper = mapper;
        this.listen = listen;
        heartbeat.scheduleAtFixedRate(this::beat, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
    }

    // ─────────────────────────── publish ───────────────────────────

    /**
     * Announce a change (delivered on commit when called inside a transaction). {@code extra} carries small display
     * fields only (status, label, orderId) — never state a client should trust over a refetch.
     */
    public void signal(String organizationId, String branchId, String kind, String id, Map<String, Object> extra) {
        if (organizationId == null || kind == null) {
            return;
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("organizationId", organizationId);
        p.put("kind", kind);
        p.put("id", id);
        if (branchId != null) {
            p.put("branchId", branchId);
        }
        p.put("at", System.currentTimeMillis());
        if (extra != null) {
            extra.forEach((k, v) -> {
                if (v != null && !p.containsKey(k)) {
                    p.put(k, v);
                }
            });
        }
        String json = mapper.writeValueAsString(p);
        // pg_notify's 8000 limit counts bytes, not characters (#110 review: multi-byte labels).
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD) {
            p.keySet().retainAll(List.of("organizationId", "kind", "id", "branchId", "at"));
            json = mapper.writeValueAsString(p);
        }
        jdbc.sql("SELECT pg_notify(?, ?)").params(CHANNEL, json).query().listOfRows();
    }

    /** Run {@code handler} on every signal received by this replica (from any replica, this one included). */
    public void onSignal(Consumer<JsonNode> handler) {
        handlers.add(handler);
    }

    // ─────────────────────────── SSE clients ───────────────────────────

    /** {@code GET /pos/events/stream}: {@code retry: 5000}, a {@code hello}, then every matching signal. */
    public SseEmitter connect(String branchId) {
        String orgId = TenantContext.organizationId();
        SseEmitter emitter = new SseEmitter(STREAM_TIMEOUT_MS);
        Client client = new Client(orgId, branchId == null || branchId.isBlank() ? null : branchId, emitter);
        clients.add(client);
        emitter.onCompletion(() -> clients.remove(client));
        emitter.onTimeout(() -> {
            clients.remove(client);
            emitter.complete();
        });
        emitter.onError(e -> clients.remove(client));
        try {
            emitter.send(SseEmitter.event().reconnectTime(5000));
        } catch (IOException e) {
            clients.remove(client);
            return emitter;
        }
        Map<String, Object> hello = new LinkedHashMap<>();
        hello.put("type", "hello");
        hello.put("kind", "hello");
        hello.put("branchId", client.branchId());
        hello.put("listening", listening != null);
        write(client, mapper.writeValueAsString(hello));
        return emitter;
    }

    public int clientCount() {
        return clients.size();
    }

    /** True while this replica holds a live {@code LISTEN} connection (signals reach its clients). */
    public boolean isListening() {
        return listening != null;
    }

    void dispatch(String payload) {
        JsonNode node;
        try {
            node = mapper.readTree(payload);
        } catch (RuntimeException e) {
            log.warn("Ignoring malformed POS realtime payload");
            return;
        }
        for (Consumer<JsonNode> h : handlers) {
            try {
                h.accept(node);
            } catch (RuntimeException e) {
                log.warn("POS realtime handler failed: {}", e.toString());
            }
        }
        String org = node.path("organizationId").asString("");
        if (org.isEmpty() || clients.isEmpty()) {
            return;
        }
        String branch = node.path("branchId").asString("");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "signal");
        node.properties().forEach(e -> {
            if (!"organizationId".equals(e.getKey())) {
                out.put(e.getKey(), e.getValue());
            }
        });
        String json = mapper.writeValueAsString(out);
        for (Client c : clients) {
            if (!org.equals(c.organizationId())) {
                continue;
            }
            if (c.branchId() != null && !branch.isEmpty() && !branch.equals(c.branchId())) {
                continue;
            }
            writers.execute(() -> write(c, json));
        }
    }

    /** The listener (re)connected: local handlers and every client refetch, since signals in the gap were lost. */
    private void resyncAll() {
        JsonNode node = mapper.readTree("{\"kind\":\"resync\"}");
        for (Consumer<JsonNode> h : handlers) {
            try {
                h.accept(node);
            } catch (RuntimeException e) {
                log.warn("POS realtime handler failed: {}", e.toString());
            }
        }
        // One task per client writes both in order (separate tasks could deliver "listening" before "resync").
        broadcast("{\"type\":\"signal\",\"kind\":\"resync\"}",
                "{\"type\":\"status\",\"kind\":\"status\",\"listening\":true}");
    }

    /** #110 review: tell clients this replica lost its LISTEN connection, so they poll at the fast rate meanwhile. */
    private void announceLost() {
        broadcast("{\"type\":\"status\",\"kind\":\"status\",\"listening\":false}");
    }

    private void broadcast(String... payloads) {
        for (Client c : clients) {
            writers.execute(() -> {
                for (String json : payloads) {
                    write(c, json);
                }
            });
        }
    }

    private void write(Client c, String payload) {
        try {
            synchronized (c.emitter()) {
                c.emitter().send(SseEmitter.event().data(payload, MediaType.TEXT_PLAIN));
            }
        } catch (IOException | IllegalStateException e) {
            clients.remove(c);
        }
    }

    private void beat() {
        for (Client c : clients) {
            writers.execute(() -> {
                try {
                    synchronized (c.emitter()) {
                        c.emitter().send(SseEmitter.event().comment("heartbeat"));
                    }
                } catch (IOException | IllegalStateException e) {
                    clients.remove(c);
                }
            });
        }
    }

    // ─────────────────────────── LISTEN loop ───────────────────────────

    @Override
    public void start() {
        running = true;
        if (!listen) {
            return;
        }
        listener = Thread.ofPlatform().daemon(true).name("pos-realtime-listen").start(this::loop);
    }

    @Override
    public void stop() {
        running = false;
        Connection c = listening;
        if (c != null) {
            try {
                c.close();
            } catch (SQLException ignored) {
                // closing anyway
            }
        }
        if (listener != null) {
            listener.interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void loop() {
        boolean reconnect = false;
        while (running) {
            try (Connection c = open()) {
                try (Statement s = c.createStatement()) {
                    s.execute("LISTEN " + CHANNEL);
                }
                listening = c;
                if (reconnect) {
                    resyncAll();
                }
                PGConnection pg = c.unwrap(PGConnection.class);
                long nextProbe = System.nanoTime() + TimeUnit.SECONDS.toNanos(PROBE_SECONDS);
                while (running) {
                    PGNotification[] ns = pg.getNotifications(5000);
                    if (ns != null) {
                        for (PGNotification n : ns) {
                            dispatch(n.getParameter());
                        }
                    }
                    if (System.nanoTime() >= nextProbe) {
                        // #110 review: a half-open socket only times out on a round trip; the socket timeout bounds it.
                        probe(c);
                        nextProbe = System.nanoTime() + TimeUnit.SECONDS.toNanos(PROBE_SECONDS);
                    }
                }
            } catch (SQLException | RuntimeException e) {
                if (running) {
                    log.warn("POS realtime LISTEN connection lost: {}", e.toString());
                }
            } finally {
                if (listening != null) {
                    listening = null;
                    announceLost();
                }
            }
            reconnect = true;
            if (running) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /** A round trip on the listening connection; throws when the connection is dead. */
    static void probe(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("SELECT 1");
        }
    }

    /**
     * A dedicated connection outside the pool (it is held for the life of the process). It keeps the pool's driver
     * properties (sslmode, sslrootcert, options …) and init SQL, and adds TCP keepalive plus a socket timeout so a
     * silently dropped connection fails the next probe instead of hanging forever.
     */
    private Connection open() throws SQLException {
        HikariDataSource h = dataSource instanceof HikariDataSource d ? d
                : dataSource.isWrapperFor(HikariDataSource.class) ? dataSource.unwrap(HikariDataSource.class) : null;
        if (h != null && h.getJdbcUrl() != null) {
            Connection c = DriverManager.getConnection(h.getJdbcUrl(), listenerProperties(h));
            String init = h.getConnectionInitSql();
            if (init != null && !init.isBlank()) {
                try (Statement s = c.createStatement()) {
                    s.execute(init);
                } catch (SQLException e) {
                    c.close();
                    throw e;
                }
            }
            return c;
        }
        return dataSource.getConnection();
    }

    /** Driver properties of the listening connection: the pool's, its credentials, keepalive and a socket timeout. */
    public static Properties listenerProperties(HikariDataSource h) {
        Properties p = new Properties();
        p.putAll(h.getDataSourceProperties());
        if (h.getUsername() != null) {
            p.setProperty("user", h.getUsername());
        }
        if (h.getPassword() != null) {
            p.setProperty("password", h.getPassword());
        }
        p.setProperty("tcpKeepAlive", "true");
        p.putIfAbsent("socketTimeout", String.valueOf(SOCKET_TIMEOUT_SECONDS));
        p.setProperty("ApplicationName", "pos-realtime-listen");
        return p;
    }

    @PreDestroy
    public void close() {
        stop();
        heartbeat.shutdownNow();
        writers.shutdownNow();
        for (Client c : clients) {
            try {
                c.emitter().complete();
            } catch (RuntimeException ignored) {
                // closing anyway
            }
        }
        clients.clear();
    }
}
