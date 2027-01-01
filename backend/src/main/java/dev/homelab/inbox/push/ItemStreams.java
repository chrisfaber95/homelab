package dev.homelab.inbox.push;

import dev.homelab.inbox.push.ChangeBus.Change;
import dev.homelab.inbox.push.ChangeBus.Kind;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

/**
 * One state stream per item: a job, a draft, a run. {@link PushStreams} has the pages that exist once; here a topic lives
 * only while somebody has that item open. Events: {@code state} (at once, then whenever the data differs from what was
 * sent last) and {@code gone} when the item no longer exists, after which the stream is closed.
 * <p>
 * As in {@link PushStreams} everything is sent from one thread, and the only timer is the keep-alive comment.
 */
public class ItemStreams {

    /** A kind of item: the changes that make its streams read it again, and how to read one by its key. */
    public record View(Set<Kind> kinds, Function<String, Optional<Map<String, Object>>> data) {}

    private static final Logger LOG = LoggerFactory.getLogger(ItemStreams.class);

    private static final class Topic {
        final String name;
        final String key;
        final View view;
        final List<SseEmitter> open = new CopyOnWriteArrayList<>();
        final AtomicBoolean dirty = new AtomicBoolean();
        String last;

        Topic(String name, String key, View view) {
            this.name = name;
            this.key = key;
            this.view = view;
        }
    }

    private final Map<String, View> views;
    private final JsonMapper json;
    private final Map<String, Topic> topics = new ConcurrentHashMap<>();
    private final ExecutorService sender = Executors.newSingleThreadExecutor(r -> daemon(r, "item-streams"));
    private final ScheduledExecutorService keepAlive =
            Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "item-keep-alive"));

    /** @param keepAliveSeconds how often a {@code :keep-alive} comment goes down every stream; 0 for none (tests) */
    public ItemStreams(ChangeBus bus, Map<String, View> views, JsonMapper json, int keepAliveSeconds) {
        this.views = Map.copyOf(views);
        this.json = json;
        bus.listen(this::changed);
        if (keepAliveSeconds > 0) {
            keepAlive.scheduleWithFixedDelay(this::keepAlive, keepAliveSeconds, keepAliveSeconds, TimeUnit.SECONDS);
        }
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    /** The stream of one item, or empty when there is no such item. */
    public Optional<SseEmitter> open(String view, String key) {
        View v = views.get(view);
        if (v.data().apply(key).isEmpty()) {
            return Optional.empty();
        }
        String name = view + "/" + key;
        SseEmitter emitter = new SseEmitter(0L);
        emitter.onCompletion(() -> left(name, emitter));
        emitter.onTimeout(() -> left(name, emitter));
        emitter.onError(e -> left(name, emitter));
        // Listening before the first read: a change in between is sent again rather than lost.
        Topic topic = topics.compute(name, (n, t) -> {
            Topic joined = t == null ? new Topic(name, key, v) : t;
            joined.open.add(emitter);
            return joined;
        });
        sender.execute(() -> push(topic, emitter));
        return Optional.of(emitter);
    }

    private void left(String name, SseEmitter emitter) {
        topics.computeIfPresent(name, (n, t) -> {
            t.open.remove(emitter);
            return t.open.isEmpty() ? null : t;
        });
    }

    private void changed(Change c) {
        for (Topic t : topics.values()) {
            if (t.view.kinds().contains(c.kind()) && t.dirty.compareAndSet(false, true)) {
                sender.execute(() -> {
                    t.dirty.set(false); // before reading: a change during the read schedules another round
                    push(t, null);
                });
            }
        }
    }

    private void push(Topic t, SseEmitter newcomer) {
        Optional<String> now;
        try {
            now = t.view.data().apply(t.key).map(json::writeValueAsString);
        } catch (RuntimeException e) {
            LOG.warn("push: {} could not be read ({})", t.name, e.toString());
            if (newcomer != null) {
                newcomer.complete(); // it has no state yet: the client connects again and gets it then
            }
            return;
        }
        if (now.isEmpty()) {
            t.open.forEach(s -> {
                send(t, s, SseEmitter.event().name("gone").data("{}"));
                s.complete();
            });
            return;
        }
        boolean differs = !now.get().equals(t.last);
        t.last = now.get();
        for (SseEmitter s : t.open) {
            if (differs || s == newcomer) {
                send(t, s, SseEmitter.event().name("state").data(t.last));
            }
        }
    }

    private void send(Topic t, SseEmitter s, SseEmitter.SseEventBuilder event) {
        try {
            s.send(event);
        } catch (IOException | IllegalStateException e) {
            left(t.name, s); // the client is gone
        }
    }

    void keepAlive() {
        sender.execute(() -> topics.values()
                .forEach(t -> t.open.forEach(s -> send(t, s, SseEmitter.event().comment("keep-alive")))));
    }

    /** How many items somebody has open (for tests). */
    int openItems() {
        return topics.size();
    }

    /** Waits until everything queued so far has been sent (for tests). */
    void drain() {
        try {
            sender.submit(() -> { }).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            throw new IllegalStateException("the sender did not finish", e);
        }
    }

    public void close() {
        keepAlive.shutdownNow();
        sender.shutdownNow();
    }
}
