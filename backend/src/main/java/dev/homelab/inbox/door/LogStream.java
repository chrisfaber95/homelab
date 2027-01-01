package dev.homelab.inbox.door;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

/** {@code /api/logs/stream}: the lines of one log as they are written. */
final class LogStream extends KittStream {

    private final KittDoor door;
    /** Null when there is no log yet: an empty snapshot and nothing after it. */
    private final String key;
    private int next;

    LogStream(Wire wire, KittDoor door, String key) {
        super("logs", wire);
        this.door = door;
        this.key = key;
    }

    @Override
    void begin(Executor sender) {
        sender.execute(() -> first(this::snapshot));
    }

    boolean of(String aKey) {
        return aKey.equals(key);
    }

    private void snapshot() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("log", key);
        if (key == null) {
            body.put("lines", List.of());
            body.put("next", 0);
            body.put("state", "finished");
        } else {
            Result r = door.readLogChunk(key, 0);
            List<?> lines = (List<?>) r.get("lines");
            body.put("lines", lines.subList(Math.max(0, lines.size() - RECENT), lines.size()));
            body.put("next", r.get("next"));
            body.put("state", r.get("state"));
            next = ((Number) r.get("next")).intValue();
        }
        event("snapshot", null, body);
    }

    void lines() {
        if (!live() || door.need("read") != null) {
            return;
        }
        guarded(() -> {
            Result r = door.readLogChunk(key, next);
            if (r.status() != 200) {
                return;
            }
            for (Object line : (List<?>) r.get("lines")) {
                if (!event("update", null, Map.of("log", key, "line", line))) {
                    return;
                }
            }
            next = ((Number) r.get("next")).intValue();
        });
    }
}
