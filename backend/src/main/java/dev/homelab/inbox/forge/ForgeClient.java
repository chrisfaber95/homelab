package dev.homelab.inbox.forge;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiConsumer;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * What forge (H-015) says, over HTTP. Its {@code GET /api/stream} sends {@code state} (everything, once per connection),
 * {@code change} (only the fields that are different) and {@code log} ({@code lines}, {@code from}, {@code next}); the contract
 * is in forge's {@code docs/deploy.md}. An older forge has no stream: {@link #poll} gives the same events from its plain reads.
 */
class ForgeClient {

    /** This forge has no {@code /api/stream} yet. */
    static final class NoStream extends IOException {
        NoStream() {
            super("forge has no /api/stream");
        }
    }

    private static final int CONNECT_MILLIS = 2000;
    private static final int READ_MILLIS = 5000;

    private final String url;
    private final JsonMapper json;
    private final Duration silence;
    private volatile boolean stopped;

    /** @param silence how long an open stream may say nothing, also no keep-alive, before it counts as dead */
    ForgeClient(String url, JsonMapper json, Duration silence) {
        this.url = url;
        this.json = json;
        this.silence = silence;
    }

    /** Reads the stream until it ends, with the log from line {@code from} on. */
    void follow(long from, BiConsumer<String, Map<String, Object>> event) throws IOException {
        HttpURLConnection connection = connect("/api/stream?from=" + from, (int) silence.toMillis());
        try (BufferedReader in = body(connection)) {
            String name = "";
            for (String line = in.readLine(); line != null && !stopped; line = in.readLine()) {
                if (line.startsWith("event: ")) {
                    name = line.substring(7);
                } else if (line.startsWith("data: ")) {
                    event.accept(name, object(line.substring(6)));
                }
            }
        } finally {
            connection.disconnect();
        }
    }

    /** The state and the log from line {@code from} on, once. */
    void poll(long from, BiConsumer<String, Map<String, Object>> event) throws IOException {
        event.accept("state", get("/api/state"));
        event.accept("log", get("/api/log?from=" + from));
    }

    /** Ends {@link #follow} at the next thing forge says, at the latest its next keep-alive. */
    void stop() {
        stopped = true;
    }

    private Map<String, Object> get(String path) throws IOException {
        HttpURLConnection connection = connect(path, READ_MILLIS);
        try (BufferedReader in = body(connection)) {
            StringBuilder text = new StringBuilder();
            in.lines().forEach(text::append);
            return object(text.toString());
        } finally {
            connection.disconnect();
        }
    }

    private HttpURLConnection connect(String path, int readMillis) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) URI.create(url + path).toURL().openConnection();
        connection.setConnectTimeout(CONNECT_MILLIS);
        connection.setReadTimeout(readMillis);
        return connection;
    }

    private static BufferedReader body(HttpURLConnection connection) throws IOException {
        int status = connection.getResponseCode();
        if (status == 404) {
            throw new NoStream();
        }
        if (status != 200) {
            throw new IOException("forge answered " + status);
        }
        return new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8));
    }

    private Map<String, Object> object(String text) throws IOException {
        try {
            if (json.readValue(text, Object.class) instanceof Map<?, ?> read) {
                Map<String, Object> out = new LinkedHashMap<>();
                read.forEach((k, v) -> out.put(String.valueOf(k), v));
                return out;
            }
        } catch (JacksonException e) {
            throw new IOException("forge sent something that is no JSON", e);
        }
        throw new IOException("forge sent something else than an object");
    }
}
