package com.inventoryerp.crm.application;

import com.inventoryerp.crm.application.MarketingSender.Outcome;
import com.inventoryerp.crm.application.MarketingSender.Result;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Requests to the SMS and WhatsApp providers. It tells apart what never left ({@link NotSent}) from what may have arrived
 * without an answer ({@link NoAnswer}); no redirect is followed, so a key never travels to another host.
 */
@Component
class MarketingHttp {

    /** An answer: the status, the body and how long to wait when the provider says so. */
    record Reply(int status, String text, JsonNode json, Long retryAfterSeconds) {

        boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    /** The provider was not reached. */
    static final class NotSent extends Exception {
        private static final long serialVersionUID = 1L;

        NotSent(String message) {
            super(message);
        }
    }

    /** The request left and nothing came back. */
    static final class NoAnswer extends Exception {
        private static final long serialVersionUID = 1L;

        NoAnswer(String message) {
            super(message);
        }
    }

    private final JsonMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    MarketingHttp(JsonMapper mapper) {
        this.mapper = mapper;
    }

    Reply get(String url, Map<String, String> headers) throws NotSent, NoAnswer {
        return send(request(url, headers).GET().build());
    }

    Reply postJson(String url, Map<String, String> headers, Object body) throws NotSent, NoAnswer {
        return send(request(url, headers).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build());
    }

    Reply postForm(String url, Map<String, String> headers, Map<String, String> form) throws NotSent, NoAnswer {
        String body = form.entrySet().stream().map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
                .collect(Collectors.joining("&"));
        return send(request(url, headers).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build());
    }

    static String encode(String v) {
        return URLEncoder.encode(v, StandardCharsets.UTF_8);
    }

    private static HttpRequest.Builder request(String url, Map<String, String> headers) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(25))
                .header("Accept", "application/json");
        headers.forEach(b::header);
        return b;
    }

    private Reply send(HttpRequest request) throws NotSent, NoAnswer {
        HttpResponse<String> r;
        try {
            r = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (HttpConnectTimeoutException | ConnectException | UnresolvedAddressException e) {
            throw new NotSent(request.uri().getHost() + " cannot be reached");
        } catch (IOException e) {
            throw new NoAnswer(request.uri().getHost() + " did not answer (" + e.getClass().getSimpleName() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new NoAnswer("The server is stopping");
        }
        JsonNode json;
        try {
            json = mapper.readTree(r.body() == null || r.body().isBlank() ? "{}" : r.body());
        } catch (RuntimeException e) {
            json = mapper.createObjectNode();
        }
        return new Reply(r.statusCode(), r.body() == null ? "" : r.body(), json, r.headers().firstValue("retry-after")
                .map(MarketingHttp::seconds).orElse(null));
    }

    private static Long seconds(String v) {
        try {
            long s = Long.parseLong(v.trim());
            return s > 0 ? Math.min(s, 86_400) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * What an HTTP status means that says nothing about the message itself; null when the body has to be read. A gateway
     * error leaves open whether the provider took the message.
     */
    static Result byStatus(Reply r, String provider) {
        if (r.status() == 429 || r.status() == 503) {
            return Result.offline(provider + " is busy (" + r.status() + ")", r.retryAfterSeconds());
        }
        if (r.status() >= 500) {
            return Result.of(Outcome.UNKNOWN, provider + " answered with an error (" + r.status() + ")");
        }
        return null;
    }
}
