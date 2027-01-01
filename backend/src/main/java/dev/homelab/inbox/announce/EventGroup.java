package dev.homelab.inbox.announce;

import dev.homelab.inbox.events.BoxEvent;
import dev.homelab.inbox.events.EventKind;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The events that wait for one announcement. The group goes out when its window has passed, or at once with a red health
 * check; test events go out apart from the real ones.
 */
final class EventGroup {

    private static final Logger LOG = LoggerFactory.getLogger(EventGroup.class);

    private final Clock clock;
    private final long windowSeconds;
    private final Consumer<List<BoxEvent>> deliver;
    private final Object lock = new Object();
    private final List<BoxEvent> pending = new ArrayList<>();
    private Instant windowStart;

    EventGroup(Clock clock, long windowSeconds, Consumer<List<BoxEvent>> deliver) {
        this.clock = clock;
        this.windowSeconds = windowSeconds;
        this.deliver = deliver;
    }

    void add(BoxEvent e) {
        synchronized (lock) {
            if (pending.isEmpty()) {
                windowStart = Instant.now(clock);
            }
            if (pending.stream().noneMatch(p -> p.id().equals(e.id()))) {
                pending.add(e);
            }
            if (e.kind() == EventKind.HEALTH_RED) {
                flush();
            } else if (e.test() && Boolean.TRUE.equals(e.payload().get("flush"))) {
                flushTests();  // the post-deploy check does not wait for the window (bin/homelab-voice-check)
            }
        }
    }

    /** Called on a timer: delivers the group when its window has passed. */
    void tick() {
        synchronized (lock) {
            if (!pending.isEmpty() && !Instant.now(clock).isBefore(windowStart.plusSeconds(windowSeconds))) {
                flush();
            }
        }
    }

    /** Delivers the pending test events now and leaves the real ones waiting for their window. */
    private void flushTests() {
        List<BoxEvent> test = pending.stream().filter(BoxEvent::test).toList();
        pending.removeAll(test);
        if (!test.isEmpty()) {
            try {
                deliver.accept(test);
            } catch (RuntimeException ex) {
                LOG.error("announcer: could not deliver {} test events: {}", test.size(), ex.toString());
            }
        }
    }

    private void flush() {
        List<BoxEvent> all = new ArrayList<>(pending);
        pending.clear();
        List<BoxEvent> real = all.stream().filter(e -> !e.test()).toList();
        List<BoxEvent> test = all.stream().filter(BoxEvent::test).toList();
        for (List<BoxEvent> group : List.of(real, test)) {
            if (!group.isEmpty()) {
                try {
                    deliver.accept(group);
                } catch (RuntimeException e) {
                    LOG.error("announcer: could not deliver a group of {}: {}", group.size(), e.toString());
                }
            }
        }
    }
}
