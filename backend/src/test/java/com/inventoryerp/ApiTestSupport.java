package com.inventoryerp;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.OrgDates;
import com.inventoryerp.kernel.auth.PasswordService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.Public;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.kernel.seed.SeedRunnerAccess;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Base for module HTTP integration suites on Testcontainers Postgres: seeds DEMO, creates a second
 * organization (for tenant isolation), logs in the DEMO admin, and offers JSON call helpers plus a
 * route-by-route authorization matrix for a module package.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@org.junit.jupiter.api.extension.ExtendWith(com.inventoryerp.accounting.support.LedgerInvariantsCheck.class)
public abstract class ApiTestSupport {

    @LocalServerPort
    protected int port;

    @Autowired
    protected JdbcClient jdbc;

    @Autowired
    protected JsonMapper mapper;

    @Autowired
    protected PasswordService passwords;

    @Autowired
    protected PlatformTransactionManager txm;

    @Autowired
    protected com.inventoryerp.kernel.common.DetachedWrites detachedWrites;

    @Autowired
    protected List<com.inventoryerp.kernel.seed.SeedContributor> seedContributors;

    @Autowired
    protected com.inventoryerp.kernel.events.OutboxWorker outboxWorker;

    @Autowired
    protected com.inventoryerp.kernel.security.PermissionService permissionService;

    @Autowired
    protected com.inventoryerp.kernel.settings.SettingResolverService settingResolver;

    @Autowired
    protected com.inventoryerp.kernel.approvals.ApprovalsService approvalEngine;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    protected RequestMappingHandlerMapping mappings;

    protected final HttpClient http = HttpClient.newHttpClient();
    protected String demoOrg;
    protected String otherOrg;
    protected String otherOrgCode;
    protected String adminToken;
    protected String otherToken;

    public record Res(int status, JsonNode body, HttpResponse<String> raw) {}

    /**
     * Today in the demo company, whose zone is Africa/Kampala. Between 21:00 and 24:00 UTC that is the day after
     * {@code LocalDate.now()} on a server running on UTC, so a test that asks DEMO for "today" takes it from here.
     */
    protected static java.time.LocalDate demoToday() {
        return java.time.LocalDate.now(java.time.ZoneId.of("Africa/Kampala"));
    }

    /**
     * The first day of a report that is to show what the tills of the demo company did in the last hour; its last day is
     * {@link #demoToday()}. The day of a till starts at 06:00 ({@link OrgDates#tradingDate}): until then a sale belongs
     * to the day before, and a report on the calendar day alone does not show it.
     */
    protected static java.time.LocalDate demoSalesFrom() {
        return OrgDates.tradingDate(java.time.Instant.now().minus(java.time.Duration.ofHours(1)),
                java.time.ZoneId.of("Africa/Kampala")).atOffset(java.time.ZoneOffset.UTC).toLocalDate();
    }

    /**
     * Ships every outbox row written so far, however many earlier suites left behind (a demo seed leaves hundreds).
     * The scheduled poller may hold some rows; wait for it instead of returning while they are claimed. Rows that
     * already failed once are left to the poller so a broken handler cannot hang the suite.
     */
    protected void drainOutboxFully() {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            detachedWrites.awaitIdle(java.time.Duration.ofSeconds(10));
            if (outboxWorker.tick() > 0) {
                continue;
            }
            long open = jdbc.sql("SELECT count(*) FROM \"EventOutbox\" WHERE status IN ('pending', 'claimed')"
                    + " AND attempts = 0").query(Long.class).single();
            if (open == 0) {
                detachedWrites.awaitIdle(java.time.Duration.ofSeconds(10));
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    @BeforeAll
    void baseFixtures() {
        synchronized (ApiTestSupport.class) {
            if (jdbc.sql("SELECT count(*) FROM \"Organization\" WHERE code = 'DEMO'").query(Long.class).single() == 0) {
                SeedRunnerAccess.seed(jdbc, passwords, txm, seedContributors);
            }
            demoOrg = jdbc.sql("SELECT id FROM \"Organization\" WHERE code = 'DEMO'").query(String.class).single();
            // A suite that seeded DEMO without the module contributors (e.g. KernelIT) left them out.
            if (jdbc.sql("SELECT count(*) FROM \"Account\" WHERE \"organizationId\" = ?").param(demoOrg)
                    .query(Long.class).single() == 0) {
                new org.springframework.transaction.support.TransactionTemplate(txm).executeWithoutResult(
                        st -> seedContributors.stream()
                                .sorted(java.util.Comparator.comparingInt(com.inventoryerp.kernel.seed.SeedContributor::order))
                                .forEach(c -> c.seed(demoOrg)));
            }
        }
        keepDemoPostingHorizon();
        otherOrgCode = "OTHER-" + UUID.randomUUID().toString().substring(0, 8);
        otherOrg = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Organization\" (id, code, name, \"updatedAt\") VALUES (?, ?, 'Other Org', now())")
                .params(otherOrg, otherOrgCode).update();
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                        + " VALUES (?, ?, 'Administrator', true, ?, now())")
                .params(role, otherOrg, Permissions.ALL.toArray(String[]::new)).update();
        String otherEmail = "boss-" + UUID.randomUUID().toString().substring(0, 8) + "@other.test";
        createUser(otherOrg, otherEmail, "Other@12345", role);
        adminToken = login("DEMO", "admin@demo.test", "Admin@123");
        otherToken = login(otherOrgCode, otherEmail, "Other@12345");
    }

    /**
     * Accounting Wave D (D5, decision S4): a posting date more than 366 days ahead is refused by default. The DEMO
     * suites date payroll and fiscal years several years ahead to stay clear of each other, so the shared company keeps
     * the ten-year horizon they were written under. A company a test creates has the default.
     */
    private void keepDemoPostingHorizon() {
        // a fixed id and ON CONFLICT: written once per database, whatever row-level security lets this session read
        int added = jdbc.sql("INSERT INTO \"Setting\" (id, \"organizationId\", key, value, \"scopeType\", \"updatedAt\")"
                + " VALUES (?, ?, 'accounting.futurePostingLimitDays', '3650'::jsonb, 'organization', now())"
                + " ON CONFLICT (id) DO NOTHING").params("it-posting-horizon-" + demoOrg, demoOrg).update();
        if (added > 0) {
            settingResolver.invalidate(demoOrg);
        }
    }

    /**
     * Files an approval request the way a document does: through the engine, as {@code userId}. There is no route for it.
     * {@code null} when the document needs no approval.
     */
    protected JsonNode fileApproval(String org, String userId, String entityType, java.util.Map<String, Object> snapshot) {
        java.util.Map<String, Object> request = com.inventoryerp.kernel.tenancy.TenantContext.run(
                com.inventoryerp.kernel.tenancy.TenantContext.TenantStore.user(org, userId),
                () -> approvalEngine.requestApproval(entityType, UUID.randomUUID().toString(), snapshot, null));
        return request == null ? null : mapper.valueToTree(request);
    }

    protected String createUser(String org, String email, String password, String roleId) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"User\" (id, \"organizationId\", email, \"passwordHash\", \"firstName\", \"updatedAt\")"
                        + " VALUES (?, ?, ?, ?, 'T', now())")
                .params(id, org, email, passwords.hash(password)).update();
        if (roleId != null) {
            jdbc.sql("INSERT INTO \"_UserRoles\" (\"A\", \"B\") VALUES (?, ?)").params(roleId, id).update();
        }
        return id;
    }

    /**
     * Routes that refuse a request without an {@code Idempotency-Key} (inventory direct stock, count submit, transit
     * receive; since R5a transfer approve / dispatch, adjustment and waste approve, warehouse ship; quotation convert).
     * Test calls get a fresh key automatically unless they pass one, or pass {@link #NO_IDEMPOTENCY_KEY} to send none.
     */
    private static final java.util.regex.Pattern KEY_REQUIRED = java.util.regex.Pattern.compile(
            "^/(inventory/(direct-stock/(in|out)|opening-stock/(import|runs/[^/]+/batches/[^/]+/retry)|counts/[^/]+/submit|transfers/[^/]+/(receive|approve|dispatch)"
                    + "|(waste|adjustments)/[^/]+/approve)|warehouse/pick-orders/[^/]+/ship"
                    + "|procurement/goods-receipts/adhoc|(sales|crm)/quotations/[^/]+/convert|products/import/apply"
                    // sales readiness R2: invoice, credit-note, deposit, sales money, cash-sale, delivery, return routes
                    + "|invoices(/[^/]+/(post|cancel|issue-undelivered))?|credit-notes(/[^/]+/(post|allocate|reverse))?"
                    + "|customer-deposits(/[^/]+/(classify|apply|refund|void|applications/[^/]+/reverse))?"
                    + "|payments/[^/]+/allocations|payments/mobile-money"
                    // POS readiness 2026-12-08: a tab payment is a money route
                    + "|pos/loyalty/tab/settle"
                    // Accounting Wave D4: store credit, points redemption and the payroll payments
                    + "|pos/loyalty/(redeem|credit/(issue|redeem))"
                    + "|hr/(payroll/(remittances/pay|runs/[^/]+/settle)|separations/[^/]+/pay)"
                    + "|sales/(orders/[^/]+/(confirm|approve|invoices|deposits|apply-deposits|deliveries"
                    + "|milestones/[^/]+/invoice)|change-requests/[^/]+/approve|invoices/(batch|[^/]+/write-off)"
                    + "|credit-notes(/[^/]+/(allocate|refund))?"
                    + "|deliveries/[^/]+/(fail|return|approve|issue|pod-correction|confirm|customer-weight|cancel)"
                    + "|returns/[^/]+/(receive|inspect|close)|rebates/accruals/[^/]+/settle)"
                    // ADR-S103: fixed-asset routes that post to the general ledger
                    + "|fixed-assets/(depreciation/run|import(/batches/[^/]+/reverse)?|[^/]+/(acquisition"
                    + "|revaluations(/[^/]+/reverse)?|disposal(/reverse)?|impairments(/reversal)?"
                    + "|depreciation/(run|[^/]+/(post|reverse)))))(\\?.*)?$");

    /** PATCH routes that refuse a request without an Idempotency-Key (purchase readiness: debit-note post / reverse). */
    private static final java.util.regex.Pattern PATCH_KEY_REQUIRED = java.util.regex.Pattern.compile(
            "^/procurement/debit-notes/[^/]+/(post|reverse)(\\?.*)?$");

    /** DELETE routes that refuse a request without an Idempotency-Key (ADR-S103: removing an asset's acquisition). */
    private static final java.util.regex.Pattern DELETE_KEY_REQUIRED = java.util.regex.Pattern.compile(
            "^/fixed-assets/[^/]+/acquisition(\\?.*)?$");

    /** Header name (never sent) that suppresses the automatic Idempotency-Key. */
    protected static final String NO_IDEMPOTENCY_KEY = "X-Test-No-Idempotency-Key";

    protected Res call(String method, String path, Object body, Map<String, String> headers) {
        try {
            var b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + path));
            boolean suppress = headers.containsKey(NO_IDEMPOTENCY_KEY);
            headers.forEach((k, v) -> {
                if (!NO_IDEMPOTENCY_KEY.equals(k)) {
                    b.header(k, v);
                }
            });
            if (!suppress && ("POST".equals(method) && KEY_REQUIRED.matcher(path).matches()
                    || "PATCH".equals(method) && PATCH_KEY_REQUIRED.matcher(path).matches()
                    || "DELETE".equals(method) && DELETE_KEY_REQUIRED.matcher(path).matches())
                    && headers.keySet().stream().noneMatch("Idempotency-Key"::equalsIgnoreCase)) {
                b.header("Idempotency-Key", UUID.randomUUID().toString());
            }
            if (body != null) {
                b.header("Content-Type", "application/json");
                b.method(method, HttpRequest.BodyPublishers.ofString(
                        body instanceof String s ? s : mapper.writeValueAsString(body)));
            } else {
                b.method(method, HttpRequest.BodyPublishers.noBody());
            }
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            // Fire-and-forget event/audit writes made inside a transaction run after it completes (Nest: un-awaited
            // publish/record); wait for them so "call, then read the outbox / audit log" stays deterministic.
            detachedWrites.awaitIdle(java.time.Duration.ofSeconds(10));
            JsonNode json = r.body() == null || r.body().isEmpty() ? null : mapper.readTree(r.body());
            return new Res(r.statusCode(), json, r);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    protected Res call(String method, String path, Object body, String token) {
        Map<String, String> h = new LinkedHashMap<>();
        if (token != null) {
            h.put("Authorization", "Bearer " + token);
        }
        return call(method, path, body, h);
    }

    /** Admin call. */
    protected Res as(String method, String path, Object body) {
        return call(method, path, body, adminToken);
    }

    /** Admin call carrying the given {@code Idempotency-Key}. */
    protected Res sendKeyed(String key, String method, String path, Object body) {
        return call(method, path, body, Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", key));
    }

    /** Admin call that sends no {@code Idempotency-Key}, also on a route the test client keys automatically. */
    protected Res unkeyed(String method, String path, Object body) {
        return call(method, path, body, Map.of("Authorization", "Bearer " + adminToken, NO_IDEMPOTENCY_KEY, "1"));
    }

    /** {@code n} calls released at the same moment, one thread each; the results in call order. */
    protected static List<Res> atOnce(int n, java.util.function.IntFunction<Res> body) {
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        List<java.util.concurrent.CompletableFuture<Res>> calls = new ArrayList<>();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        for (int i = 0; i < n; i++) {
            int idx = i;
            calls.add(java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return body.apply(idx);
            }, pool));
        }
        go.countDown();
        try {
            return calls.stream().map(java.util.concurrent.CompletableFuture::join).toList();
        } finally {
            pool.shutdown();
        }
    }

    /** Admin GET of a binary response (PDF, XLSX…). */
    protected HttpResponse<byte[]> downloadBytes(String path) {
        try {
            return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + path))
                    .header("Authorization", "Bearer " + adminToken).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** ADR-S094 §8.2: the source kind a document was created with (null when the document has none). */
    protected String sourceKind(String documentId) {
        List<String> kinds = jdbc.sql("SELECT \"sourceKind\" FROM \"Document\" WHERE id = ?").param(documentId)
                .query(String.class).list();
        assertThat(kinds).as("document " + documentId).hasSize(1);
        return kinds.getFirst();
    }

    /** Admin call that must answer {@code status}. */
    protected JsonNode ok(int status, String method, String path, Object body) {
        Res r = as(method, path, body);
        assertThat(r.status()).as(method + " " + path + " → " + r.raw().body()).isEqualTo(status);
        return r.body();
    }

    /** A new pricelist of DEMO with one fixed price for this product, given to these customers; returns its id. */
    protected String customerPricelist(String productId, Object price, String... customers) {
        String list = ok(201, "POST", "/sales/pricelists", Map.of("code", "CPL-" + UUID.randomUUID(), "name", "Contract "
                + UUID.randomUUID())).get("id").asString();
        ok(201, "POST", "/sales/pricelists/" + list + "/items", Map.of("scope", "product", "productId", productId,
                "compute", "fixed", "value", price));
        ok(200, "POST", "/sales/pricelists/" + list + "/assign", Map.of("partnerIds", List.of(customers)));
        return list;
    }

    /** The {@code message} array of a 400, in order. */
    protected static List<String> validationMessages(Res r) {
        List<String> out = new ArrayList<>();
        r.body().get("message").forEach(m -> out.add(m.asString()));
        return out;
    }

    protected String login(String org, String email, String password) {
        Res r = call("POST", "/auth/login", Map.of("organizationCode", org, "email", email, "password", password),
                (String) null);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body().get("accessToken").asString();
    }

    /**
     * {@code uncountedAccounts} for every tracked tender method of DEMO, so a shift close does not depend on which
     * tracked methods other suites created in the shared org.
     */
    protected Map<String, Object> uncountedTenders() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String id : jdbc.sql("SELECT DISTINCT \"accountId\" FROM \"PosPaymentMethod\" WHERE \"organizationId\" = ?"
                + " AND \"isActive\" = true AND \"deletedAt\" IS NULL AND \"trackInShift\" = true AND \"accountId\" IS NOT NULL")
                .param(demoOrg).query(String.class).list()) {
            out.put(id, "Not counted in this test");
        }
        return out;
    }

    private String closingManagerId;

    /** Unique per suite: other suites give their managers short PINs, and a shared PIN is ambiguous. */
    private final String closingManagerPin = String.valueOf(10_000_000 + (int) (Math.random() * 89_999_999));

    /**
     * A shift-close body with {@link #uncountedTenders()} added. Marking a tender "not counted" needs a manager who
     * is not the cashier, so when there is any tracked tender a second DEMO administrator with a PIN approves it.
     */
    protected Map<String, Object> withUncountedTenders(Map<String, Object> body) {
        Map<String, Object> out = new LinkedHashMap<>(body);
        Map<String, Object> uncounted = uncountedTenders();
        out.put("uncountedAccounts", uncounted);
        if (!uncounted.isEmpty()) {
            if (closingManagerId == null) {
                String role = jdbc.sql("SELECT r.id FROM \"Role\" r JOIN \"_UserRoles\" ur ON ur.\"A\" = r.id"
                        + " JOIN \"User\" u ON u.id = ur.\"B\" WHERE u.email = 'admin@demo.test' LIMIT 1")
                        .query(String.class).single();
                String email = "closer-" + UUID.randomUUID().toString().substring(0, 8) + "@demo.test";
                closingManagerId = createUser(demoOrg, email, "Closer@12345", role);
                Res pin = call("POST", "/pos/override/pin", Map.of("pin", closingManagerPin),
                        login("DEMO", email, "Closer@12345"));
                assertThat(pin.status()).as(pin.raw().body()).isEqualTo(201);
            }
            out.put("approvedById", closingManagerId);
            out.put("managerPin", closingManagerPin);
        }
        return out;
    }

    /**
     * Pin {@code pos.stockLocationId} to DEMO's first active warehouse: with several warehouses (other suites add
     * some) and no setting, POS has no stock location at all.
     */
    protected String pinPosWarehouse() {
        String id = jdbc.sql("SELECT id FROM \"InventoryLocation\" WHERE \"organizationId\" = ? AND type = 'warehouse'"
                + " AND \"isActive\" = true AND \"deletedAt\" IS NULL ORDER BY code ASC LIMIT 1").param(demoOrg)
                .query(String.class).single();
        Res r = as("PUT", "/settings/pos.stockLocationId", Map.of("value", id));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return id;
    }

    /** Test cleanup: force-close the POS shifts a suite left open on its registers (shared DEMO org). */
    /**
     * A new register with a shift opened by the admin; the register id is added to {@code registers} for
     * {@link #forceCloseSessions}. POS readiness 2026-12-08: a tab payment is taken in a shift.
     */
    protected String openAdminShift(String code, java.util.Collection<String> registers) {
        String register = ok(201, "POST", "/cash-registers", Map.of("code", code, "name", "Till " + code)).get("id")
                .asString();
        registers.add(register);
        Res opened = call("POST", "/cash-sessions/open", Map.of("cashRegisterId", register, "openingFloat", 0),
                Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", UUID.randomUUID().toString()));
        org.assertj.core.api.Assertions.assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        return opened.body().get("id").asString();
    }

    protected void forceCloseSessions(java.util.Collection<String> registerIds) {
        for (String r : registerIds) {
            jdbc.sql("UPDATE \"CashSession\" SET status = 'closed', \"closedAt\" = now() WHERE \"cashRegisterId\" = ?"
                    + " AND status = 'open'").param(r).update();
        }
    }

    /**
     * Test isolation for the shared DEMO org: unbilled held orders left by earlier suites block every shift close
     * (org-wide floor rule), so a suite that closes a shift cancels them first.
     */
    protected void releaseHeldOrders() {
        jdbc.sql("UPDATE \"Order\" SET status = 'cancelled', \"cancelledAt\" = now() WHERE \"organizationId\" = ?"
                + " AND \"invoiceId\" IS NULL AND status::text IN ('draft', 'confirmed', 'in_progress')").param(demoOrg)
                .update();
    }

    /** A DEMO user with no permissions at all. */
    protected String weakToken() {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                        + " VALUES (?, ?, ?, false, ?, now())")
                .params(role, demoOrg, "Nobody-" + role, new String[0]).update();
        String email = "nobody-" + UUID.randomUUID() + "@demo.test";
        createUser(demoOrg, email, "Nobody@12345", role);
        return login("DEMO", email, "Nobody@12345");
    }

    /**
     * Every route of controllers in {@code packagePrefix}: 401 without a token (unless public) and 403 with
     * the Nest message without its permission. Returns the number of checked routes.
     */
    /**
     * Every GET route of controllers under {@code packagePrefix}, called as the DEMO admin with path variables set to
     * an unknown id; returns the routes that answered 5xx (or did not answer). Server-sent-event streams are skipped.
     */
    protected List<String> sweepGetRoutes(String packagePrefix) {
        List<String> failures = new ArrayList<>();
        for (var entry : mappings.getHandlerMethods().entrySet()) {
            HandlerMethod hm = entry.getValue();
            boolean stream = org.springframework.web.servlet.mvc.method.annotation.SseEmitter.class
                    .isAssignableFrom(hm.getMethod().getReturnType())
                    || entry.getKey().getProducesCondition().getProducibleMediaTypes().stream()
                            .anyMatch(t -> t.isCompatibleWith(org.springframework.http.MediaType.TEXT_EVENT_STREAM));
            if (!hm.getBeanType().getPackageName().startsWith(packagePrefix) || stream
                    || !entry.getKey().getMethodsCondition().getMethods()
                            .contains(org.springframework.web.bind.annotation.RequestMethod.GET)) {
                continue;
            }
            for (String pattern : entry.getKey().getPatternValues()) {
                String path = pattern.replace("/api/v1", "").replaceAll("\\{[^}]+}", UUID.randomUUID().toString());
                try {
                    HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                            + "/api/v1" + path)).timeout(java.time.Duration.ofSeconds(60))
                            .header("Authorization", "Bearer " + adminToken).GET().build(),
                            HttpResponse.BodyHandlers.ofString());
                    if (r.statusCode() >= 500) {
                        failures.add("GET " + pattern + " → " + r.statusCode() + " " + r.body());
                    }
                } catch (Exception e) {
                    failures.add("GET " + pattern + " → " + e);
                }
            }
        }
        detachedWrites.awaitIdle(java.time.Duration.ofSeconds(10));
        return failures;
    }

    protected int assertAuthorizationMatrix(String packagePrefix) {
        return assertAuthorizationMatrix(type -> type.getPackageName().startsWith(packagePrefix));
    }

    /** Same as {@link #assertAuthorizationMatrix(String)} for exactly these controller classes. */
    protected int assertAuthorizationMatrix(Class<?>... controllers) {
        Set<Class<?>> only = Set.of(controllers);
        return assertAuthorizationMatrix(only::contains);
    }

    private int assertAuthorizationMatrix(java.util.function.Predicate<Class<?>> controllerFilter) {
        String weak = weakToken();
        List<String> failures = new ArrayList<>();
        int checked = 0;
        for (var entry : mappings.getHandlerMethods().entrySet()) {
            HandlerMethod hm = entry.getValue();
            if (!controllerFilter.test(hm.getBeanType())) {
                continue;
            }
            boolean isPublic = AnnotatedElementUtils.hasAnnotation(hm.getMethod(), Public.class)
                    || AnnotatedElementUtils.hasAnnotation(hm.getBeanType(), Public.class);
            RequirePermissions perms = AnnotatedElementUtils.findMergedAnnotation(hm.getMethod(), RequirePermissions.class);
            if (perms == null) {
                perms = AnnotatedElementUtils.findMergedAnnotation(hm.getBeanType(), RequirePermissions.class);
            }
            for (String pattern : entry.getKey().getPatternValues()) {
                String path = pattern.replace("/api/v1", "").replaceAll("\\{[^}]+}", UUID.randomUUID().toString());
                for (var m : entry.getKey().getMethodsCondition().getMethods()) {
                    checked++;
                    Object body = Set.of("POST", "PUT", "PATCH").contains(m.name()) ? Map.of() : null;
                    if (!isPublic) {
                        Res anon = call(m.name(), path, body, (String) null);
                        if (anon.status() != 401) {
                            failures.add(m + " " + pattern + " anon → " + anon.status());
                        }
                    }
                    if (perms != null) {
                        Res denied = call(m.name(), path, body, weak);
                        String expected = "Missing required permission(s): " + String.join(", ", perms.value());
                        if (denied.status() != 403 || !expected.equals(denied.body().get("message").asString())) {
                            failures.add(m + " " + pattern + " weak → " + denied.status() + " " + denied.raw().body());
                        }
                    }
                }
            }
        }
        assertThat(failures).isEmpty();
        return checked;
    }

    /** A DEMO user whose role holds exactly {@code permissions}; returns the access token. */
    protected String tokenHolding(String... permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                        + " VALUES (?, ?, ?, false, ?, now())")
                .params(role, demoOrg, "Some-" + role, permissions).update();
        String email = "some-" + UUID.randomUUID() + "@demo.test";
        createUser(demoOrg, email, "Some@12345", role);
        return login("DEMO", email, "Some@12345");
    }

    private static final Map<String, String> SUPPLIER_BANK_ACCOUNTS = new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile String bankVerifierToken;

    /**
     * Purchase readiness H7: a verified bank account of a DEMO supplier (registered by the admin, verified by another
     * user, as the dual control requires), so a bank transfer to the supplier may name it. One per supplier.
     */
    protected String verifiedSupplierBankAccount(String partnerId) {
        return SUPPLIER_BANK_ACCOUNTS.computeIfAbsent(partnerId, k -> {
            Res added = as("POST", "/procurement/suppliers/" + k + "/bank-accounts", Map.of("bankName", "Test Bank",
                    "accountName", "Supplier account", "accountNumber", "0001234567"));
            assertThat(added.status()).as(added.raw().body()).isEqualTo(201);
            String id = added.body().get("id").asString();
            if (bankVerifierToken == null) {
                bankVerifierToken = tokenHolding(Permissions.SUPPLIER__VERIFY_BANK);
            }
            Res verified = call("POST", "/procurement/suppliers/bank-accounts/" + id + "/verify", null,
                    bankVerifierToken);
            assertThat(verified.status()).as(verified.raw().body()).isIn(200, 201);
            return id;
        });
    }

    /** {@link #verifiedSupplierBankAccount} of a DEMO purchase order's supplier. */
    protected String poSupplierBankAccount(String purchaseOrderId) {
        Res po = as("GET", "/procurement/purchase-orders/" + purchaseOrderId, null);
        assertThat(po.status()).as(po.raw().body()).isEqualTo(200);
        return verifiedSupplierBankAccount(po.body().get("partnerId").asString());
    }

    /** Every permission of the catalogue except {@code without} (and the customer-portal marker: a staff user). */
    protected static String[] everyPermissionBut(java.util.Collection<String> without) {
        return Permissions.ALL.stream()
                .filter(p -> !without.contains(p) && !Permissions.PORTAL__CUSTOMER.equals(p))
                .toArray(String[]::new);
    }

    /**
     * Finance audit A4 (release gate G3): the wrong-permission matrix. Every write route (POST, PUT, PATCH, DELETE) of
     * controllers in {@code packagePrefix} that declares permissions answers 403, with the Nest message, to a user who
     * holds every permission of the catalogue except the route's own. So no other permission, and no set of them,
     * opens a route (for example {@code journal_entry:create} posting an entry). The request stops at the guard: no
     * handler runs. Returns the number of checked routes.
     */
    protected int assertWrongPermissionMatrix(String packagePrefix) {
        Set<String> writes = Set.of("POST", "PUT", "PATCH", "DELETE");
        // routes by the permissions they declare: one role edit per distinct set, not one user per route
        Map<List<String>, List<String[]>> byPermissions = new LinkedHashMap<>();
        for (var entry : mappings.getHandlerMethods().entrySet()) {
            HandlerMethod hm = entry.getValue();
            if (!hm.getBeanType().getPackageName().startsWith(packagePrefix)) {
                continue;
            }
            RequirePermissions perms = AnnotatedElementUtils.findMergedAnnotation(hm.getMethod(), RequirePermissions.class);
            if (perms == null) {
                perms = AnnotatedElementUtils.findMergedAnnotation(hm.getBeanType(), RequirePermissions.class);
            }
            if (perms == null) {
                continue;
            }
            for (String pattern : entry.getKey().getPatternValues()) {
                for (var m : entry.getKey().getMethodsCondition().getMethods()) {
                    if (writes.contains(m.name())) {
                        byPermissions.computeIfAbsent(List.of(perms.value()), k -> new ArrayList<>())
                                .add(new String[] {m.name(), pattern});
                    }
                }
            }
        }
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                        + " VALUES (?, ?, ?, false, ?, now())")
                .params(role, demoOrg, "AllButOne-" + role, new String[0]).update();
        String email = "all-but-one-" + UUID.randomUUID() + "@demo.test";
        createUser(demoOrg, email, "AllBut@12345", role);
        String token = login("DEMO", email, "AllBut@12345");
        List<String> failures = new ArrayList<>();
        int checked = 0;
        for (var group : byPermissions.entrySet()) {
            jdbc.sql("UPDATE \"Role\" SET permissions = ? WHERE id = ?")
                    .params(everyPermissionBut(group.getKey()), role).update();
            permissionService.evictAll();
            String expected = "Missing required permission(s): " + String.join(", ", group.getKey());
            for (String[] route : group.getValue()) {
                checked++;
                String path = route[1].replace("/api/v1", "").replaceAll("\\{[^}]+}", UUID.randomUUID().toString());
                Res denied = call(route[0], path, "DELETE".equals(route[0]) ? null : Map.of(), token);
                if (denied.status() != 403 || !expected.equals(denied.body().get("message").asString())) {
                    failures.add(route[0] + " " + route[1] + " holding every permission but " + group.getKey() + " → "
                            + denied.status() + " " + denied.raw().body());
                }
            }
        }
        permissionService.evictAll();
        assertThat(failures).isEmpty();
        return checked;
    }

    /**
     * IPR S2 (P15-6): a bootstrapped organisation starts with the stock adjustment, stock write-off and inventory
     * valuation pairs on. A fixture whose one administrator makes and clears documents switches them off.
     */
    protected void inventorySodPairsOff(String token) {
        for (String pair : List.of(com.inventoryerp.kernel.approvals.SegregationOfDutiesService.STOCK_ADJUSTMENT,
                com.inventoryerp.kernel.approvals.SegregationOfDutiesService.STOCK_WRITE_OFF,
                com.inventoryerp.kernel.approvals.SegregationOfDutiesService.INVENTORY_VALUATION)) {
            Res r = call("PUT", "/approval-controls/sod-rules/" + pair, Map.of("isActive", false), token);
            assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        }
    }

    /** A fresh bank account of the demo company with no history, so a test sees only its own rows on it. */
    protected String freshBankAccount() {
        String code = "TB" + java.util.UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        return ok(201, "POST", "/accounts/cash-flow", java.util.Map.of("code", code, "name", "Test bank " + code,
                "accountType", "bank")).get("id").asString();
    }
}
