package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** KPI-5: what stands beside a typed-in figure, its file and the person who typed it. */
class PerfEntryIT extends PerfTestSupport {

    String units;
    /** First day of last month. */
    LocalDate month;

    @BeforeAll
    void library() {
        units = kpi("Units sold", "sum", "number");
        month = today.minusMonths(1).withDayOfMonth(1);
        for (P p : List.of(alice, brian, lena)) {
            jdbc.sql("UPDATE \"User\" SET \"firstName\" = ? WHERE id = ?").params(p.name(), p.userId()).update();
        }
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------

    Res upload(P who, String path, String name, String contentType, String content) throws IOException, InterruptedException {
        String part = "--perf\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + name + "\"\r\nContent-Type: "
                + contentType + "\r\n\r\n" + content + "\r\n--perf--\r\n";
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + path))
                .header("Content-Type", "multipart/form-data; boundary=perf").header("Authorization", "Bearer " + who.token())
                .POST(HttpRequest.BodyPublishers.ofString(part)).build(), HttpResponse.BodyHandlers.ofString());
        return new Res(r.statusCode(), mapper.readTree(r.body()), r);
    }

    JsonNode attached(P who, String path, String name, String content) throws IOException, InterruptedException {
        Res r = upload(who, path, name, "text/plain", content);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body();
    }

    /** What the link of the file opens, without signing in. */
    HttpResponse<String> open(String link) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + link)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    static String entryId(JsonNode list, int index) {
        return list.get("entries").get(index).get("id").asString();
    }

    List<String> liveFiles() {
        return jdbc.sql("SELECT filename FROM \"File\" WHERE \"organizationId\" = ? AND \"ownerType\" = 'performance_entry'"
                + " AND \"deletedAt\" IS NULL ORDER BY filename").param(otherOrg).query(String.class).list();
    }

    static List<String> typedBy(JsonNode card, int evaluation) {
        return card.get("evaluations").get(evaluation).get("goals").get(0).get("typedBy").valueStream().map(JsonNode::asString)
                .toList();
    }

    // ---- tests -----------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("KPI-5: a file proves a figure; who reads the goal opens it, and after the evaluation nobody changes it")
    void file() throws Exception {
        JsonNode card = active("month", month, List.of(goal(units, 1000)));
        String entries = "/performance/goals/" + goalId(card, 0) + "/entries";
        String entry = entryId(enter(alice, goalId(card, 0), month.plusDays(3), 1000), 0);
        String path = entries + "/" + entry + "/file";
        refused(alice, 404, "File not found", "GET", path, null);
        refused(alice, 404, "File not found", "DELETE", path, null);

        JsonNode list = attached(alice, path, "count-sheet.txt", "1000 counted");
        assertThat(list.get("entries").get(0).get("fileName").asString()).isEqualTo("count-sheet.txt");
        num(list.get("goal").get("actual"), "1000");
        String link = req(samuel, 200, "GET", path, null).get("url").asString();
        assertThat(open(link).body()).isEqualTo("1000 counted");

        refused(brian, 404, "Goal not found", "GET", path, null);
        assertThat(upload(brian, path, "mine.txt", "text/plain", "x").status()).isEqualTo(404);
        Res script = upload(alice, path, "run.sh", "text/x-sh", "x");
        assertThat(script.status()).isEqualTo(400);
        assertThat(script.body().get("message").asString()).isEqualTo("File type not allowed");
        assertThat(req(alice, 200, "GET", entries, null).get("entries").get(0).get("fileName").asString()).isEqualTo(
                "count-sheet.txt");

        // another file takes its place, and the old link is dead
        attached(lena, path, "signed-sheet.txt", "signed");
        assertThat(open(link).statusCode()).isGreaterThanOrEqualTo(400);
        assertThat(liveFiles()).containsExactly("signed-sheet.txt");

        // a figure that is deleted takes its file with it
        String second = entryId(enter(alice, goalId(card, 0), month.plusDays(9), 5), 0);
        attached(alice, entries + "/" + second + "/file", "typing-error.txt", "x");
        assertThat(liveFiles()).containsExactly("signed-sheet.txt", "typing-error.txt");
        req(alice, 200, "DELETE", entries + "/" + second, null);
        assertThat(liveFiles()).containsExactly("signed-sheet.txt");

        assertThat(jdbc.sql("SELECT (\"oldValues\" ->> 'file') || ' > ' || (\"newValues\" ->> 'file') FROM \"AuditLog\" WHERE entity ="
                + " 'PerfEntry' AND \"entityId\" = ? AND \"oldValues\" ->> 'file' IS NOT NULL").param(entry).query(String.class)
                .list()).containsExactly("count-sheet.txt > signed-sheet.txt");

        night();
        close(card);
        refused(alice, 400, "Figures can be typed while the scorecard is active or in review", "DELETE", path, null);
        assertThat(upload(lena, path, "late.txt", "text/plain", "x").status()).isEqualTo(400);
        assertThat(open(req(alice, 200, "GET", path, null).get("url").asString()).body()).isEqualTo("signed");
    }

    @Test
    @DisplayName("KPI-5, LIF-6: an evaluation names who typed its figures, also after another one corrected them")
    void typedBy() {
        JsonNode card = active(brian, "month", month, List.of(goal(units, 1000)));
        String id = card.get("id").asString();
        String goal = goalId(card, 0);
        String first = entryId(enter(brian, goal, month.plusDays(3), 600), 0);
        JsonNode list = enter(lena, goal, month.plusDays(9), 400);
        assertThat(texts(list.get("entries"), "enteredBy")).containsExactly("Lena T", "Brian T");
        night();
        assertThat(typedBy(close(card), 0)).containsExactly("Brian T", "Lena T");

        act(boss, id, "reopen", "reason", "Fifty more were found");
        JsonNode corrected = req(lena, 200, "PATCH", "/performance/goals/" + goal + "/entries/" + first, body("date",
                month.plusDays(3).toString(), "part", 650));
        assertThat(texts(corrected.get("entries"), "enteredBy")).as("the figure is hers now").containsExactly("Lena T",
                "Lena T");
        JsonNode again = close(card);
        assertThat(typedBy(again, 0)).containsExactly("Lena T");
        assertThat(typedBy(again, 1)).containsExactly("Brian T", "Lena T");
    }
}
