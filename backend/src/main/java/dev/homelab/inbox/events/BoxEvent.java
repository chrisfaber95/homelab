package dev.homelab.inbox.events;

import java.util.Map;

/**
 * One thing that happened on the box. {@code id} is stable and unique (the same happening always gets the same id, so a
 * consumer can de-duplicate); {@code at} is UTC ISO seconds; {@code test} marks an event from the fake feed.
 */
public record BoxEvent(String id, EventKind kind, String at, boolean test, Map<String, Object> payload) {

    public BoxEvent {
        payload = payload == null ? Map.of() : Map.copyOf(payload);
    }

    public Map<String, Object> toMap() {
        return Map.of("id", id, "kind", kind.wire(), "at", at, "test", test, "payload", payload);
    }
}
