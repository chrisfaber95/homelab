package dev.homelab.inbox.door;

import dev.homelab.inbox.announce.Announcer;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executor;

/** {@code /api/announcements/stream} (H-035): the announcements; an open one is kitt's presence for the announcer. */
final class AnnounceStream extends KittStream {

    private final Announcer announcer;
    private volatile String token;

    AnnounceStream(Wire wire, Announcer announcer) {
        super("announce", wire);
        this.announcer = announcer;
    }

    @Override
    void begin(Executor sender) {
        token = announcer.streamOpened();  // before the snapshot: an announcement in between is sent again, not lost
        sender.execute(() -> first(() -> event("snapshot", null, announcer.snapshot())));
    }

    @Override
    void release() {
        if (token != null) {
            announcer.streamClosed(token);
        }
    }

    /** {@code speaker}: the token of the one stream that says it aloud. */
    void announce(Map<String, Object> announcement, String speaker) {
        if (live()) {
            Map<String, Object> copy = new LinkedHashMap<>(announcement);
            copy.put("spoken", token != null && token.equals(speaker));
            event("update", String.valueOf(copy.get("id")), copy);
        }
    }
}
