package dev.homelab.inbox.forge;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/** A forge on loopback: the same answers as the real one, with a stream that a test can write to, cut and take away. */
class FakeForge implements AutoCloseable {

    final List<String> asked = new CopyOnWriteArrayList<>();
    volatile String state = "{\"status\":\"stopped\",\"step\":null}";
    volatile String log = "";
    volatile boolean hasStream = true;
    private final List<HttpExchange> open = new CopyOnWriteArrayList<>();
    private HttpServer server;

    FakeForge() throws IOException {
        start(0);
    }

    final void start(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "fake-forge");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/", this::answer);
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    String url() {
        return "http://127.0.0.1:" + port();
    }

    private void answer(HttpExchange x) throws IOException {
        String path = x.getRequestURI().toString();
        asked.add(path);
        if (path.startsWith("/api/stream") && hasStream) {
            x.getResponseHeaders().add("Content-Type", "text/event-stream");
            x.sendResponseHeaders(200, 0);
            synchronized (open) {  // a push right after the state must find this connection
                write(x, "retry: 3000\n\n" + event("state", state) + log);
                open.add(x);
            }
            return;
        }
        String body = path.equals("/api/state") ? state : path.startsWith("/api/log")
                ? "{\"lines\":[\"2027-01-01T10:00:00+00:00 started\"],\"from\":0,\"next\":1}" : null;
        byte[] bytes = (body == null ? "{}" : body).getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(body == null ? 404 : 200, bytes.length);
        x.getResponseBody().write(bytes);
        x.close();
    }

    static String event(String name, String data) {
        return "event: " + name + "\ndata: " + data + "\n\n";
    }

    /** A {@code log} event of {@code lines} that begin at number {@code from}. */
    static String lines(long from, String... lines) {
        String all = String.join(",", List.of(lines).stream().map(l -> "\"2027-01-01T10:00:00+00:00 " + l + "\"").toList());
        long next = from + lines.length;
        return "id: " + next + "\n" + event("log", "{\"lines\":[" + all + "],\"from\":" + from + ",\"next\":" + next + "}");
    }

    void push(String text) throws IOException {
        synchronized (open) {
            for (HttpExchange x : open) {
                write(x, text);
            }
        }
    }

    private static void write(HttpExchange x, String text) throws IOException {
        OutputStream out = x.getResponseBody();
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    int connections() {
        return (int) asked.stream().filter(p -> p.startsWith("/api/stream")).count();
    }

    /** Forge goes away, as at a deploy. {@link #start} with the same port brings it back. */
    void down() {
        server.stop(0);
        open.clear();
    }

    @Override
    public void close() {
        down();
    }
}
