package com.inventoryerp.lossprevention.application.assistant;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** Outbound HTTPS for the assistant's providers; an interface so tests pass a fake and never touch the network. */
public interface AiHttp {

    record Response(int status, String body) {}

    Response postJson(String url, Map<String, String> headers, String body) throws Exception;

    /** The JDK client: 10 s to connect, 120 s for an answer. */
    static AiHttp jdk() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        return (url, headers, body) -> {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(120))
                    .POST(HttpRequest.BodyPublishers.ofString(body));
            b.header("content-type", "application/json");
            headers.forEach(b::header);
            HttpResponse<String> r = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
            return new Response(r.statusCode(), r.body());
        };
    }
}
