package com.inventoryerp.crm.application;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * A mail server on this computer for tests: it keeps what it is given and answers a command the way a test wants
 * ({@link #answer}: the command line to a reply, {@code null} for the usual one, {@code "HANG UP"} to close the line).
 */
public final class FakeMailServer implements AutoCloseable {

    /** One accepted e-mail. */
    public record Mail(String from, String to, String data) {

        /** A header of the message, unfolded; null when it has none of that name. */
        public String header(String name) {
            String head = data.substring(0, data.indexOf("\n\n")).replaceAll("\n[ \t]+", " ");
            return head.lines().filter(l -> l.toLowerCase().startsWith(name.toLowerCase() + ":")).map(l -> l.substring(
                    name.length() + 1).trim()).findFirst().orElse(null);
        }
    }

    public final List<Mail> mails = new CopyOnWriteArrayList<>();
    public final AtomicInteger connections = new AtomicInteger();
    public volatile Function<String, String> answer = c -> null;

    private final ServerSocket server;

    public FakeMailServer() {
        try {
            server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Thread.ofVirtual().start(() -> {
            while (!server.isClosed()) {
                try {
                    Socket s = server.accept();
                    connections.incrementAndGet();
                    Thread.ofVirtual().start(() -> talk(s));
                } catch (IOException e) {
                    return; // closed
                }
            }
        });
    }

    public int port() {
        return server.getLocalPort();
    }

    private void talk(Socket s) {
        try (s) {
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            OutputStream out = s.getOutputStream();
            say(out, "220 fake");
            String from = null;
            String to = null;
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                String wanted = answer.apply(line);
                if ("HANG UP".equals(wanted)) {
                    return;
                }
                if (wanted != null) {
                    say(out, wanted);
                    continue;
                }
                String c = line.toUpperCase();
                if (c.startsWith("MAIL FROM")) {
                    from = line.replaceAll(".*<(.*)>.*", "$1");
                } else if (c.startsWith("RCPT TO")) {
                    to = line.replaceAll(".*<(.*)>.*", "$1");
                } else if (c.equals("DATA")) {
                    say(out, "354 go on");
                    StringBuilder data = new StringBuilder();
                    for (String l = in.readLine(); l != null && !".".equals(l); l = in.readLine()) {
                        data.append(l.startsWith("..") ? l.substring(1) : l).append('\n');
                    }
                    String after = answer.apply("END OF DATA");
                    if ("HANG UP".equals(after)) {
                        return;
                    }
                    if (after != null) {
                        say(out, after);
                        continue;
                    }
                    mails.add(new Mail(from, to, data.toString()));
                } else if (c.equals("QUIT")) {
                    say(out, "221 bye");
                    return;
                }
                say(out, "250 ok");
            }
        } catch (IOException e) {
            // the other side hung up
        }
    }

    private static void say(OutputStream out, String line) throws IOException {
        out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    @Override
    public void close() {
        try {
            server.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
