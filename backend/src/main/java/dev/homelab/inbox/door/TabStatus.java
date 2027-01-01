package dev.homelab.inbox.door;

import dev.homelab.inbox.push.ChangeBus.Kind;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * What every tab of kitt shows whatever its screen (R14): {@code client}, the answer of {@code GET /api/clients/kitt}, and
 * {@code approvals}, the items of {@code GET /api/approvals}. They ride on the announcement stream, which every tab holds
 * open. A field that cannot be read is left out, and so is {@code approvals} when kitt may not read.
 * <p>
 * It reads on its own thread: the list of briefs may wait for a fetch of the product repo, and no stream may wait for that.
 */
final class TabStatus {

    /** What may change them: kitt's switches, a brief's status, a task's status, and a new draft brief (a box event). */
    static final Set<Kind> KINDS = Set.of(Kind.SWITCH, Kind.BRIEF, Kind.TASK, Kind.EVENT);

    private static final Logger LOG = LoggerFactory.getLogger(TabStatus.class);

    private final KittDoor door;
    private final JsonMapper json;
    private final Consumer<Map<String, Object>> tell;
    private final AtomicBoolean dirty = new AtomicBoolean();
    /** What the tabs were told last, by field, as JSON; only touched on the reader's thread. */
    private final Map<String, String> told = new LinkedHashMap<>();
    private final ExecutorService reader = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "kitt-tab-status");
        t.setDaemon(true);
        return t;
    });

    /** @param tell gets one {@code {field: value}} for each field that differs from what the tabs were told last */
    TabStatus(KittDoor door, JsonMapper json, Consumer<Map<String, Object>> tell) {
        this.door = door;
        this.json = json;
        this.tell = tell;
    }

    /** Something in {@link #KINDS} changed. A burst of changes is read once. */
    void changed() {
        if (dirty.compareAndSet(false, true)) {
            reader.execute(() -> {
                dirty.set(false); // before reading: a change during the read schedules another round
                readAndTell();
            });
        }
    }

    /** Gives the fields as they are now, for a tab that opens its stream. */
    void read(Consumer<Map<String, Object>> then) {
        reader.execute(() -> then.accept(readAndTell()));
    }

    private Map<String, Object> readAndTell() {
        Map<String, Object> now = new LinkedHashMap<>();
        add(now, "client", "/api/clients/kitt", null);
        add(now, "approvals", "/api/approvals", "items");
        now.forEach((field, value) -> {
            String seen = json.writeValueAsString(comparable(value));
            if (!seen.equals(told.put(field, seen))) {
                tell.accept(Map.of(field, value));
            }
        });
        return now;
    }

    private void add(Map<String, Object> out, String field, String path, String part) {
        try {
            Result r = door.route("GET", path, Map.of(), json.createObjectNode());
            if (r.status() == 200) {
                out.put(field, part == null ? r.body() : r.get(part));
            }
        } catch (RuntimeException e) {
            LOG.warn("kitt tab status: {} could not be read: {}", path, e.toString());
        }
    }

    /**
     * Without what is no news: the count of open streams, and the time of an item, which is "now" on every read for a brief
     * whose draft date is unknown.
     */
    private static Object comparable(Object value) {
        if (value instanceof List<?> items) {
            return items.stream().map(TabStatus::comparable).toList();
        }
        Map<Object, Object> copy = new LinkedHashMap<>((Map<?, ?>) value);
        copy.remove("streams");
        copy.remove("at");
        return copy;
    }

    /** Waits until everything asked so far has been read (for tests). */
    void drain() {
        try {
            reader.submit(() -> { }).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            throw new IllegalStateException("the reader did not finish", e);
        }
    }

    void close() {
        reader.shutdownNow();
    }
}
