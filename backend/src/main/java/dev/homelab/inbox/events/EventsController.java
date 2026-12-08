package dev.homelab.inbox.events;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Box events (H-035), for the other parts of the backend and for tests and deploy checks. Like every {@code /internal/*}
 * route they need the facade secret and are not reachable from the tailnet pages.
 *
 * <ul>
 *   <li>{@code GET /internal/events?limit=50}: the newest events, test events included ({@code test: true}).
 *   <li>{@code POST /internal/events/fake} with {@code {"kind": "deploy_failed", "id": "optional", "payload": {...}}}:
 *       inject a fake event; 200 with the event, 409 when the {@code id} was used before, 400 for an unknown kind.
 * </ul>
 */
@RestController
public class EventsController {

    private final BoxEvents events;
    private final FakeEventFeed feed;

    public EventsController(BoxEvents events, FakeEventFeed feed) {
        this.events = events;
        this.feed = feed;
    }

    @GetMapping("/internal/events")
    public Map<String, Object> list(@RequestParam(name = "limit", defaultValue = "50") int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        events.recent(Math.max(1, Math.min(limit, 500))).forEach(e -> out.add(e.toMap()));
        return Map.of("events", out);
    }

    @PostMapping("/internal/events/fake")
    public ResponseEntity<Object> fake(@RequestBody Map<String, Object> body) {
        EventKind kind = EventKind.fromWire(String.valueOf(body.get("kind"))).orElse(null);
        if (kind == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "unknown kind; one of "
                    + java.util.Arrays.stream(EventKind.values()).map(EventKind::wire).toList()));
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = body.get("payload") instanceof Map<?, ?> m ? new LinkedHashMap<>((Map<String, Object>) m) : null;
        BoxEvent e = feed.inject(kind, body.get("id") == null ? null : body.get("id").toString(), payload);
        return e == null ? ResponseEntity.status(409).body(Map.of("error", "an event with this id exists"))
                : ResponseEntity.ok(e.toMap());
    }
}
