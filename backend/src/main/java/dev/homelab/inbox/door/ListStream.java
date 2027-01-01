package dev.homelab.inbox.door;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/**
 * {@code /api/sessions/stream} and {@code /api/jobs/stream} (H-040): {@code snapshot} (the whole list, as the matching
 * route) on connect and whenever an item was added or removed; otherwise one {@code update} per item that changed, in the
 * item's own shape.
 */
final class ListStream extends KittStream {

    private final String idKey;
    private final Supplier<Result> list;
    /** What was sent last, by item id, as JSON; the next state is compared with it. */
    private Map<String, String> seen = new LinkedHashMap<>();

    /** {@code kind} is also the name of the list in the answer of {@code list}; {@code idKey} names an item in it. */
    ListStream(Wire wire, String kind, String idKey, Supplier<Result> list) {
        super(kind, wire);
        this.idKey = idKey;
        this.list = list;
    }

    @Override
    void begin(Executor sender) {
        sender.execute(() -> first(() -> state(true)));
    }

    void changed() {
        if (live()) {
            guarded(() -> state(false));
        }
    }

    @SuppressWarnings("unchecked")
    private void state(boolean first) {
        if (closed()) {
            return;
        }
        Result r = list.get();
        if (r.status() != 200) {
            if (first) {
                event("error", null, r.body());
                close();
            }
            return;
        }
        List<Map<String, Object>> items = (List<Map<String, Object>>) r.get(kind());
        Map<String, String> now = new LinkedHashMap<>();
        for (Map<String, Object> item : items) {
            now.put(String.valueOf(item.get(idKey)), text(item));
        }
        if (first || !now.keySet().equals(seen.keySet())) {
            if (!event("snapshot", null, r.body())) {
                return;
            }
        } else {
            for (Map<String, Object> item : items) {
                String id = String.valueOf(item.get(idKey));
                if (!now.get(id).equals(seen.get(id)) && !event("update", null, item)) {
                    return;
                }
            }
        }
        seen = now;
    }
}
