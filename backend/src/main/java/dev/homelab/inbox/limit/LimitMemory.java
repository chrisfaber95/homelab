package dev.homelab.inbox.limit;

import dev.homelab.inbox.limit.LimitState.Kind;
import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.stock.Stock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * Remembers the last thing any Claude run said about the usage limit, also over a restart. What it says wears off:
 * <ul>
 *   <li>a reached limit lasts until its reset time, or {@link #HOLD} when Claude gave none, and is unknown after that;</li>
 *   <li>an answer proves "not reached" for {@link #FRESH}, and is unknown after that.</li>
 * </ul>
 * Every change of the state goes out as {@link ChangeBus.Kind#LIMIT}, also when what was said wears off.
 */
public class LimitMemory implements ClaudeLimit, LimitReports {

    /** Runs {@code task} once after {@code delay}. */
    public interface Timer {
        void after(Duration delay, Runnable task);
    }

    /** The {@code kv} key of the stored state. */
    static final String KEY = "claude:limit";
    static final Duration HOLD = Duration.ofMinutes(60);
    static final Duration FRESH = Duration.ofMinutes(30);

    private static final Logger LOG = LoggerFactory.getLogger(LimitMemory.class);

    /** {@code since}: when this state began; {@code seen}: the last run that confirmed it. ISO times, as stored. */
    record Seen(boolean reached, String resetsAt, String since, String seen, String source) {}

    private final Stock.Persist store;
    private final Clock clock;
    private final JsonMapper json;
    private final ChangeBus changes;
    private final Timer timer;
    private final Runnable probe;
    private Seen last;
    private boolean loaded;

    /** @param probe makes one tiny Claude call; its outcome comes back as a report */
    public LimitMemory(Stock.Persist store, Clock clock, JsonMapper json, ChangeBus changes, Timer timer, Runnable probe) {
        this.store = store;
        this.clock = clock;
        this.json = json;
        this.changes = changes;
        this.timer = timer;
        this.probe = probe;
    }

    @Override
    public synchronized LimitState now() {
        Seen s = last();
        if (s == null || !clock.instant().isBefore(wearsOff(s))) {
            return LimitState.UNKNOWN;
        }
        return new LimitState(s.reached() ? Kind.REACHED : Kind.NOT_REACHED, time(s.resetsAt()), time(s.since()), s.source());
    }

    @Override
    public LimitState check() {
        if (now().kind() != Kind.NOT_REACHED) {
            probe.run(); // without the lock: the call reports back here
        }
        return now();
    }

    @Override
    public void answered(String source) {
        record(false, null, source);
    }

    @Override
    public boolean failed(String source, String text) {
        Optional<LimitMessage.Hit> hit = LimitMessage.read(text, clock.instant());
        hit.ifPresent(h -> reached(source, h.resetsAt()));
        return hit.isPresent();
    }

    @Override
    public void reached(String source, Instant resetsAt) {
        record(true, resetsAt, source);
    }

    /** After a restart: what still holds then announces its end too. */
    public void start() {
        if (now().kind() != Kind.UNKNOWN) {
            announceEnd();
        }
    }

    private void record(boolean reached, Instant resetsAt, String source) {
        boolean changed;
        synchronized (this) {
            LimitState before = now();
            Instant at = clock.instant();
            boolean same = before.kind() != Kind.UNKNOWN && before.reached() == reached;
            // a second refusal without a time does not wipe the time that an earlier one gave
            Instant resets = resetsAt == null && same ? before.resetsAt() : resetsAt;
            last = new Seen(reached, resets == null ? null : resets.toString(), (same ? before.since() : at).toString(),
                    at.toString(), source);
            save();
            changed = !same || !Objects.equals(resets, before.resetsAt());
        }
        if (changed) {
            LOG.info("claude usage limit: {} ({}{})", reached ? "reached" : "not reached", source,
                    resetsAt == null ? "" : ", resets at " + resetsAt);
            changes.publish(ChangeBus.Kind.LIMIT, reached ? "reached" : "not_reached");
        }
        announceEnd();
    }

    private void announceEnd() {
        Duration left;
        synchronized (this) {
            left = Duration.between(clock.instant(), wearsOff(last));
        }
        timer.after(left.isNegative() ? Duration.ZERO : left, () -> {
            if (now().kind() == Kind.UNKNOWN) {
                changes.publish(ChangeBus.Kind.LIMIT, "unknown");
            }
        });
    }

    private static Instant wearsOff(Seen s) {
        if (s.resetsAt() != null) {
            return time(s.resetsAt());
        }
        return time(s.seen()).plus(s.reached() ? HOLD : FRESH);
    }

    private static Instant time(String iso) {
        return iso == null ? null : Instant.parse(iso);
    }

    private Seen last() {
        if (!loaded) {
            try {
                last = store.load().map(v -> json.readValue(v, Seen.class)).orElse(null);
                loaded = true;
            } catch (RuntimeException e) {
                LOG.error("claude usage limit: the stored state could not be read", e);
                return null; // unknown for now; the next question tries again
            }
        }
        return last;
    }

    private void save() {
        loaded = true;
        try {
            store.save(json.writeValueAsString(last));
        } catch (RuntimeException e) {
            // the run that reports must not fail on this; the state is still right until a restart
            LOG.error("claude usage limit: the state could not be stored", e);
        }
    }
}
