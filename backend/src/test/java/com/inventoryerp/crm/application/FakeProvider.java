package com.inventoryerp.crm.application;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Function;

/** An SMS or WhatsApp provider on this computer for tests: it keeps the requests and answers as a test wants. */
public final class FakeProvider implements AutoCloseable {

    public record Request(String method, String path, Map<String, String> headers, String body) {

        /** The fields of a form. */
        public Map<String, String> form() {
            Map<String, String> out = new LinkedHashMap<>();
            for (String p : body.split("&")) {
                out.put(URLDecoder.decode(p.substring(0, p.indexOf('=')), StandardCharsets.UTF_8), URLDecoder.decode(
                        p.substring(p.indexOf('=') + 1), StandardCharsets.UTF_8));
            }
            return out;
        }
    }

    /** {@code status} 0 closes the line without an answer. */
    public record Answer(int status, String body) {}

    public final List<Request> requests = new CopyOnWriteArrayList<>();
    public volatile Function<Request, Answer> answer = r -> new Answer(200, "{}");

    private final HttpServer server;

    public FakeProvider() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", x -> {
            Map<String, String> headers = new LinkedHashMap<>();
            x.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(), v.getFirst()));
            Request r = new Request(x.getRequestMethod(), x.getRequestURI().toString(), headers, new String(x.getRequestBody()
                    .readAllBytes(), StandardCharsets.UTF_8));
            requests.add(r);
            Answer a = answer.apply(r);
            if (a.status() == 0) {
                x.close();
                return;
            }
            byte[] body = a.body().getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(a.status(), body.length == 0 ? -1 : body.length);
            x.getResponseBody().write(body);
            x.close();
        });
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
