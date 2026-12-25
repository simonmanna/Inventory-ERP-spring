package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.core.application.RoleTemplates;
import com.inventoryerp.sales.web.SalesFieldDeviceController;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** ADR-S111 step 2: phones of field operators: sign-in, blocking, recovering and wiping. */
class SalesFieldDeviceIT extends ApiTestSupport {

    static final String BASE = "/sales/field-devices";
    static final String SHEETS = "/sales/measurements";
    static final String PASSWORD = "Measure@12345";

    /** A phone and the person signed in on it. */
    class Phone {
        final String id = UUID.randomUUID().toString();
        final String secret = UUID.randomUUID().toString() + UUID.randomUUID();
        String email;
        String userId;
        String access;
        String refresh;

        Map<String, String> headers() {
            return new LinkedHashMap<>(Map.of("X-Field-Device", id, "X-Field-Device-Secret", secret, "X-Device-Label",
                    "Test phone", "X-App-Version", "0.1.0"));
        }

        Res signIn(String mail) {
            Res r = call("POST", "/auth/login", Map.of("organizationCode", "DEMO", "email", mail, "password", PASSWORD),
                    headers());
            if (r.status() < 300) {
                access = r.body().get("accessToken").asString();
                refresh = r.body().get("refreshToken").asString();
            }
            return r;
        }

        Res refresh() {
            Res r = call("POST", "/auth/refresh", Map.of("refreshToken", refresh), Map.of());
            if (r.status() < 300) {
                access = r.body().get("accessToken").asString();
                refresh = r.body().get("refreshToken").asString();
            }
            return r;
        }

        Res get(String path) {
            return call("GET", path, null, access);
        }

        Res self(String method, String path, Object body) {
            return call(method, BASE + "/self" + path, body, headers());
        }

        JsonNode checkIn(int unsent) {
            Res r = self("POST", "/check-in", Map.of("unsentJobs", unsent));
            assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
            return r.body();
        }

        Res photo(String jobId, byte[] bytes) throws IOException, InterruptedException {
            String b = "b" + UUID.randomUUID();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.writeBytes(("--" + b + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"p.jpg\"\r\n"
                    + "Content-Type: image/jpeg\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.writeBytes(bytes);
            out.writeBytes(("\r\n--" + b + "--\r\n").getBytes(StandardCharsets.UTF_8));
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + BASE
                    + "/self/recovery/" + jobId + "/photos")).header("X-Field-Device", id).header("X-Field-Device-Secret", secret)
                    .header("Content-Type", "multipart/form-data; boundary=" + b).POST(HttpRequest.BodyPublishers.ofByteArray(
                            out.toByteArray())).build(), HttpResponse.BodyHandlers.ofString());
            return new Res(r.statusCode(), mapper.readTree(r.body()), r);
        }
    }

    String person(String... permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, permissions, \"updatedAt\") VALUES (?, ?, ?, ?, now())")
                .params(role, demoOrg, "phone " + role, permissions).update();
        String email = "phone-" + role.substring(0, 8) + "@demo.test";
        createUser(demoOrg, email, PASSWORD, role);
        return email;
    }

    String operator() {
        return person(RoleTemplates.FIELD.getFirst().permissions().toArray(String[]::new));
    }

    Phone phone() {
        Phone p = new Phone();
        p.email = operator();
        Res r = p.signIn(p.email);
        assertThat(r.status()).as(r.raw().body()).isBetween(200, 201);
        p.userId = r.body().get("user").get("id").asString();
        return p;
    }

    JsonNode device(Phone p) {
        for (JsonNode d : ok(200, "GET", BASE, null)) {
            if (p.id.equals(d.get("id").asString())) {
                return d;
            }
        }
        throw new AssertionError("not listed");
    }

    void block(Phone p) {
        ok(200, "POST", BASE + "/" + p.id + "/revoke", Map.of("reason", "lost on site"));
    }

    static void refused(Res r, int status, String words) {
        assertThat(r.status()).as(r.raw().body()).isEqualTo(status);
        assertThat(r.body().get("message").asString()).contains(words);
    }

    static final Map<String, Object> JOB = Map.of("prospectName", "Mrs example", "stone", "Royal Red", "unit", "m", "groups",
            List.of(Map.of("id", "g1", "name", "Steps", "rows", List.of(Map.of("id", "r1", "sideA", 1.87, "sideB", 0.44,
                    "pieces", 5, "piecesSource", "stated"), Map.of("id", "r2", "sideA", 2.2, "sideB", 0.44)))));

    @Test
    @DisplayName("a phone's session opens site measurements and nothing else, also after a refresh")
    void scope() {
        Phone p = phone();
        assertThat(p.get(SHEETS).status()).isEqualTo(200);
        assertThat(p.get("/auth/me").status()).isEqualTo(200);
        assertThat(p.refresh().status()).isBetween(200, 201);
        assertThat(p.get(SHEETS).status()).isEqualTo(200);

        Phone boss = new Phone();
        assertThat(boss.signIn(person("sales:measurement:read", "sales:measurement:write", "sales:quotation:read")).status())
                .isBetween(200, 201);
        for (String path : List.of("/sales/quotations", "/partners", "/auth/sessions", SHEETS + "/../quotations",
                SHEETS + "/%2e%2e/quotations", BASE)) {
            assertThat(boss.get(path).status()).as(path).isIn(400, 401, 403, 404);
        }
        refused(boss.get("/sales/quotations"), 403, "only use site measurements");
        assertThat(boss.refresh().status()).isBetween(200, 201);
        assertThat(boss.get("/sales/quotations").status()).isEqualTo(403);
    }

    @Test
    @DisplayName("sign-in: the right is needed, a phone has one person and one secret")
    void signIn() {
        refused(new Phone().signIn(person("sales:quotation:read")), 403, "cannot record site measurements");
        Phone p = phone();
        assertThat(p.signIn(p.email).status()).as("the same person again").isBetween(200, 201);
        refused(p.signIn(operator()), 409, "another person");
        Phone copy = new Phone();
        Res r = call("POST", "/auth/login", Map.of("organizationCode", "DEMO", "email", p.email, "password", PASSWORD), Map.of(
                "X-Field-Device", p.id, "X-Field-Device-Secret", copy.secret));
        refused(r, 409, "registered elsewhere");
        r = call("POST", "/auth/login", Map.of("organizationCode", "DEMO", "email", p.email, "password", PASSWORD), Map.of(
                "X-Field-Device", UUID.randomUUID().toString(), "X-Field-Device-Secret", "short"));
        assertThat(r.status()).isEqualTo(400);
    }

    @Test
    @DisplayName("blocking refuses every call and refresh at once, and only this phone")
    void blocking() {
        Phone p = phone();
        Phone second = new Phone();
        assertThat(second.signIn(p.email).status()).isBetween(200, 201);
        assertThat(as("POST", BASE + "/" + p.id + "/revoke", Map.of()).status()).as("a reason is needed").isEqualTo(400);
        block(p);
        Res r = p.get(SHEETS);
        refused(r, 401, "blocked by the office");
        assertThat(r.body().get("code").asString()).isEqualTo("FIELD_DEVICE_BLOCKED");
        assertThat(p.refresh().status()).isEqualTo(401);
        refused(p.signIn(p.email), 401, "blocked by the office");
        assertThat(second.get(SHEETS).status()).isEqualTo(200);
        assertThat(second.refresh().status()).isBetween(200, 201);
        assertThat(p.checkIn(2).get("state").asString()).isEqualTo("blocked");
        assertThat(second.checkIn(0).get("state").asString()).isEqualTo("active");
    }

    @Test
    @DisplayName("a check-in gives the offline days and the server's time; wrong secrets are refused alike")
    void checkIn() {
        Phone p = phone();
        JsonNode r = p.checkIn(3);
        assertThat(r.get("offlineDays").asInt()).isEqualTo(14);
        assertThat(r.get("serverTime").asString()).endsWith("Z");
        assertThat(r.get("action").isNull()).isTrue();
        assertThat(device(p).get("unsentJobs").asInt()).isEqualTo(3);
        Phone wrong = new Phone();
        Res a = call("POST", BASE + "/self/check-in", Map.of("unsentJobs", 0), Map.of("X-Field-Device", p.id,
                "X-Field-Device-Secret", wrong.secret));
        Res b = wrong.self("POST", "/check-in", Map.of("unsentJobs", 0));
        assertThat(a.status()).isEqualTo(401);
        assertThat(b.status()).isEqualTo(401);
        assertThat(a.body().get("message")).isEqualTo(b.body().get("message"));
        assertThat(call("POST", BASE + "/self/check-in", Map.of("unsentJobs", 0), Map.of()).status()).isEqualTo(401);
    }

    @Test
    @DisplayName("a blocked phone waits for the office; recovered work is reviewed, then the phone is wiped")
    void recover() throws Exception {
        Phone p = phone();
        p.checkIn(1);
        String job = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("content", JOB, "sheetNumber", "MS-2026-99999");
        assertThat(p.self("PUT", "/recovery/" + job, body).status()).as("not blocked").isEqualTo(409);
        assertThat(as("POST", BASE + "/" + p.id + "/decide", Map.of("decision", "recover")).status()).isEqualTo(409);
        block(p);
        assertThat(p.checkIn(1).get("action").isNull()).as("nobody decided yet").isTrue();
        assertThat(p.self("PUT", "/recovery/" + job, body).status()).as("not asked for").isEqualTo(409);
        assertThat(p.self("POST", "/wiped", null).status()).isEqualTo(409);
        ok(200, "POST", BASE + "/" + p.id + "/decide", Map.of("decision", "recover"));
        assertThat(p.checkIn(1).get("action").asString()).isEqualTo("recover");

        byte[] jpeg = new byte[64];
        jpeg[0] = (byte) 0xFF;
        jpeg[1] = (byte) 0xD8;
        jpeg[2] = (byte) 0xFF;
        assertThat(p.photo(job, jpeg).status()).as("job first").isEqualTo(404);
        assertThat(p.self("PUT", "/recovery/" + job, body).status()).isEqualTo(200);
        assertThat(p.self("PUT", "/recovery/" + job, body).status()).as("again").isEqualTo(200);
        assertThat(p.photo(job, jpeg).status()).isEqualTo(200);
        assertThat(p.photo(job, jpeg).status()).isEqualTo(200);
        assertThat(p.photo(job, "<html>".getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(400);
        refused(p.self("POST", "/recovery-done", Map.of("jobs", 2)), 409, "Not every job arrived");
        assertThat(p.self("POST", "/recovery-done", Map.of("jobs", 1)).body().get("action").asString()).isEqualTo("wipe");
        assertThat(p.self("PUT", "/recovery/" + UUID.randomUUID(), body).status()).as("one time only").isEqualTo(409);
        assertThat(p.self("POST", "/wiped", null).status()).isEqualTo(200);
        assertThat(device(p).get("wipedAt").isNull()).isFalse();
        assertThat(device(p).get("toReview").asInt()).isEqualTo(1);

        JsonNode mine = null;
        for (JsonNode r : ok(200, "GET", BASE + "/recovered", null)) {
            if (p.id.equals(r.get("deviceId").asString())) {
                assertThat(mine).as("sent twice, kept once").isNull();
                mine = r;
            }
        }
        assertThat(mine).isNotNull();
        assertThat(mine.get("photos").size()).isEqualTo(1);
        assertThat(mine.get("content").get("prospectName").asString()).isEqualTo("Mrs example");
        String id = mine.get("id").asString();
        assertThat(call("POST", BASE + "/recovered/" + id + "/accept", Map.of(), otherToken).status()).isEqualTo(404);
        List<Res> both = atOnce(2, i -> as("POST", BASE + "/recovered/" + id + "/accept", Map.of()));
        assertThat(both.stream().map(Res::status).sorted().toList()).as(both.getFirst().raw().body())
                .isEqualTo(List.of(200, 409));
        JsonNode sheet = ok(200, "GET", SHEETS + "/" + id, null);
        assertThat(sheet.get("status").asString()).isEqualTo("draft");
        assertThat(sheet.get("technicianId").asString()).isEqualTo(p.userId);
        assertThat(sheet.get("instructions").asString()).contains("MS-2026-99999");
        assertThat(sheet.get("version").get("totals").get("inferred").asInt()).as("the row without a count").isEqualTo(1);
        assertThat(sheet.get("photos").size()).isEqualTo(1);
    }

    @Test
    @DisplayName("wiping unsent work is confirmed and counted; a phone with nothing unsent is wiped without asking")
    void wipe() {
        Phone p = phone();
        p.checkIn(4);
        block(p);
        refused(as("POST", BASE + "/" + p.id + "/decide", Map.of("decision", "wipe")), 400, "4 unsent job(s)");
        ok(200, "POST", BASE + "/" + p.id + "/decide", Map.of("decision", "wipe", "confirm", true));
        assertThat(p.checkIn(4).get("action").asString()).isEqualTo("wipe");
        assertThat(p.self("POST", "/wiped", null).status()).isEqualTo(200);
        assertThat(as("POST", BASE + "/" + p.id + "/decide", Map.of("decision", "recover")).status()).isEqualTo(409);
        assertThat(jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE \"entityId\" = ? AND \"newValues\"::text LIKE"
                + " '%\"lostJobs\": 4%'").param(p.id).query(Long.class).single()).isEqualTo(1);

        Phone empty = phone();
        block(empty);
        assertThat(empty.checkIn(0).get("action").asString()).isEqualTo("wipe");
    }

    @Test
    @DisplayName("signing out ends the phone; the same person may start again on a new one")
    void signOut() {
        Phone p = phone();
        assertThat(p.self("POST", "/signed-out", Map.of("lostJobs", 0)).status()).isEqualTo(200);
        assertThat(p.get(SHEETS).status()).isEqualTo(401);
        assertThat(p.refresh().status()).isEqualTo(401);
        assertThat(new Phone().signIn(p.email).status()).isBetween(200, 201);
    }

    @Test
    @DisplayName("every office route needs its permission, and another company sees no phone")
    void access() {
        assertAuthorizationMatrix(SalesFieldDeviceController.class);
        Phone p = phone();
        assertThat(call("GET", BASE, null, otherToken).raw().body()).doesNotContain(p.id);
        assertThat(call("POST", BASE + "/" + p.id + "/revoke", Map.of("reason", "x"), otherToken).status()).isEqualTo(404);
        assertThat(p.get(SHEETS).status()).isEqualTo(200);
        assertThat(call("GET", BASE, null, login("DEMO", p.email, PASSWORD)).status()).isEqualTo(403);
    }
}
