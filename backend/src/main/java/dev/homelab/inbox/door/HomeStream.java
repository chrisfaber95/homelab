package dev.homelab.inbox.door;

import dev.homelab.inbox.home.HomeFeed;
import dev.homelab.inbox.home.HomeService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

/** {@code /api/home/stream}: the home state, from Home Assistant's own change feed ({@link HomeFeed}). */
final class HomeStream extends KittStream {

    private final HomeFeed home;
    private volatile Runnable leave;
    /** What was sent last, as JSON: the items by id, and the rest of the state. */
    private Map<String, String> items;
    private String header;

    HomeStream(Wire wire, HomeFeed home) {
        super("home", wire);
        this.home = home;
    }

    @Override
    void begin(Executor sender) {
        // registered before the first state is read: a change in between is sent again, not lost
        leave = home.listen("kitt", r -> sender.execute(() -> state(r)));
        if (closed()) {
            leave.run();
        }
    }

    @Override
    void release() {
        if (leave != null) {
            leave.run();
        }
    }

    private void state(HomeService.Result r) {
        if (closed()) {
            return;
        }
        guarded(() -> {
            if (r.status() != 200) {
                event("error", null, r.body());
                close();
            } else {
                changed(r);
            }
        });
    }

    @SuppressWarnings("unchecked")
    private void changed(HomeService.Result r) {
        Map<String, Object> body = new LinkedHashMap<>(r.body());
        List<Map<String, Object>> list = (List<Map<String, Object>>) body.remove("items");
        Map<String, String> now = new LinkedHashMap<>();
        for (Map<String, Object> item : list == null ? List.<Map<String, Object>>of() : list) {
            now.put(String.valueOf(item.get("id")), text(item));
        }
        String rest = text(body);
        boolean same = items != null && rest.equals(header)
                && new ArrayList<>(now.keySet()).equals(new ArrayList<>(items.keySet()));
        if (!same) {
            // the first state, or something that is not one item (reachable, home control, an item added or
            // removed): the full state again; a client replaces what it has
            if (!event("snapshot", null, r.body())) {
                return;
            }
        } else {
            for (Map<String, Object> item : list) {
                String id = String.valueOf(item.get("id"));
                if (!now.get(id).equals(items.get(id)) && !event("update", null, item)) {
                    return;
                }
            }
        }
        items = now;
        header = rest;
    }
}
