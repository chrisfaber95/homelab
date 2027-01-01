package dev.homelab.inbox.door;

import dev.homelab.inbox.announce.Announcer;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * {@code /api/announcements/stream} (H-035): the announcements, and what every tab shows of kitt itself ({@link TabStatus}).
 * An open one is kitt's presence for the announcer.
 */
final class AnnounceStream extends KittStream {

    private final Announcer announcer;
    private final TabStatus tabStatus;
    private volatile String token;

    AnnounceStream(Wire wire, Announcer announcer, TabStatus tabStatus) {
        super("announce", wire);
        this.announcer = announcer;
        this.tabStatus = tabStatus;
    }

    @Override
    void begin(Executor sender) {
        token = announcer.streamOpened();  // before the snapshot: an announcement in between is sent again, not lost
        tabStatus.read(status -> sender.execute(() -> first(() -> {
            Map<String, Object> snapshot = new LinkedHashMap<>(announcer.snapshot());
            snapshot.putAll(status);
            event("snapshot", null, snapshot);
        })));
    }

    @Override
    void release() {
        if (token != null) {
            announcer.streamClosed(token);
        }
    }

    /** One changed field of {@link TabStatus}. */
    void status(Map<String, Object> change) {
        if (live()) {
            event("update", null, change);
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
