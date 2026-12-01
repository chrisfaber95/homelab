package dev.homelab.inbox.home;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the box keeps for the home feature, in one directory (H-019): {@code picked.json} (the picked list, per item a
 * {@code shown} and a {@code card} tick), {@code switches.json} (the runtime switch per client) and {@code actions.jsonl}
 * (the log of every action: time, client, item, result). No client keeps any of it.
 */
public class HomeStore {

    /** The two ticks of one item. */
    public record Pick(boolean shown, boolean card) {}

    private static final Logger LOG = LoggerFactory.getLogger(HomeStore.class);

    private final Path dir;
    private final JsonMapper json;

    public HomeStore(Path dir, JsonMapper json) {
        this.dir = dir;
        this.json = json;
    }

    /** Entity id to its ticks; only items with at least one tick are kept. */
    public synchronized Map<String, Pick> picked() {
        Map<String, Pick> out = new LinkedHashMap<>();
        JsonNode items = read("picked.json").path("items");
        for (var e : items.properties()) {
            boolean shown = e.getValue().path("shown").asBoolean(false);
            if (shown) {
                out.put(e.getKey(), new Pick(true, e.getValue().path("card").asBoolean(false)));
            }
        }
        return out;
    }

    public synchronized void setPick(String id, Pick pick) {
        Map<String, Pick> all = picked();
        if (pick.shown()) {
            all.put(id, pick);
        } else {
            all.remove(id);
        }
        Map<String, Object> items = new LinkedHashMap<>();
        all.forEach((k, v) -> items.put(k, Map.of("shown", v.shown(), "card", v.card())));
        write("picked.json", Map.of("items", items));
    }

    /** False only when the switch of this client was turned off at runtime. */
    public synchronized boolean switchOn(String client) {
        return read("switches.json").path(client).asBoolean(true);
    }

    public synchronized void setSwitch(String client, boolean on) {
        Map<String, Object> all = new LinkedHashMap<>();
        for (var e : read("switches.json").properties()) {
            all.put(e.getKey(), e.getValue().asBoolean(true));
        }
        all.put(client, on);
        write("switches.json", all);
    }

    /** Appends one line to the action log. {@code item} may be blank when the request named none. */
    public synchronized void log(String client, String item, String action, String result) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("time", Instant.now().toString());
        line.put("client", client);
        line.put("item", item);
        line.put("action", action);
        line.put("result", result);
        LOG.info("home action: client={} item={} action={} result={}", client, item, action, result);
        try {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("actions.jsonl"), json.writeValueAsString(line) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            LOG.warn("home: the action log cannot be written ({})", e.toString());
        }
    }

    /** The last lines of the action log, newest last. */
    public synchronized List<String> logTail(int n) {
        try {
            List<String> lines = Files.readAllLines(dir.resolve("actions.jsonl"));
            return lines.subList(Math.max(0, lines.size() - n), lines.size());
        } catch (IOException e) {
            return List.of();
        }
    }

    private JsonNode read(String name) {
        try {
            return json.readTree(Files.readString(dir.resolve(name)));
        } catch (IOException | RuntimeException e) {
            return json.createObjectNode();
        }
    }

    private void write(String name, Object value) {
        try {
            Files.createDirectories(dir);
            Path tmp = dir.resolve(name + ".tmp");
            Files.writeString(tmp, json.writeValueAsString(value), StandardCharsets.UTF_8);
            Files.move(tmp, dir.resolve(name), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new IllegalStateException("home: " + name + " cannot be written", e);
        }
    }
}
