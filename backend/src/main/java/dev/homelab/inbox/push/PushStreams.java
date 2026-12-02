package dev.homelab.inbox.push;

import dev.homelab.inbox.home.HomeFeed;
import dev.homelab.inbox.push.ChangeBus.Change;
import dev.homelab.inbox.push.ChangeBus.Kind;
import java.io.IOException;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

/**
 * The push streams of the homelab pages (H-031): the log of one task or run, and one state stream per page (overview, tasks,
 * jobs, briefs). A tab opens only the stream of the page it shows.
 * <p>
 * Nothing here looks for changes on a timer. The code that writes a change calls {@link ChangeBus#publish}; this class
 * listens, and a page stream then recomputes the page's data (once for all its listeners, and only sent when it differs from
 * what the listeners already have) while a log stream reads the lines after its cursor. The only timer is the keep-alive
 * comment, which reads nothing.
 * <p>
 * Everything is sent from one thread, so an event never overtakes an earlier one on the same stream. A listener is
 * registered before its first state is read: a change in between is sent again rather than lost.
 */
public class PushStreams {

    /** The log source: {@code LogReader.read} and the final state of a finished task or run. */
    public interface Logs {
        /** {@code {lines, next, done}} from line {@code start} of the log of task ({@code t}) or run ({@code r}) {@code id}. */
        Map<String, Object> read(char kind, String id, long start);

        /** The final page data of a finished task or run, if it exists. */
        Optional<Map<String, Object>> detail(char kind, String id);
    }

    /** A page stream: its path name, the changes that make it recompute, and how it reads its data. */
    public record Page(String name, Set<Kind> kinds, Supplier<Object> data) {}

    /** The stream that carries the Home card's state, and the client whose home permission it follows. */
    static final String HOME_PAGE = "overview";
    static final String HOME_CLIENT = "homelab";

    private static final Logger LOG = LoggerFactory.getLogger(PushStreams.class);

    private static final class Sub {
        final SseEmitter emitter = new SseEmitter(0L);
        // log streams only
        char kind;
        String id;
        long next;
        boolean finished;
        // overview streams: leaves the home feed
        volatile Runnable leaveHome = () -> { };
    }

    private static final class Topic {
        final Page page;
        final List<Sub> subs = new CopyOnWriteArrayList<>();
        final AtomicBoolean dirty = new AtomicBoolean();
        String last;

        Topic(Page page) {
            this.page = page;
        }
    }

    private final Map<String, Topic> topics = new LinkedHashMap<>();
    private final List<Sub> logSubs = new CopyOnWriteArrayList<>();
    private final Logs logs;
    private final HomeFeed home;
    private final JsonMapper json;
    private final ExecutorService sender = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "push-streams");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService keepAlive;

    /**
     * @param keepAliveSeconds how often a {@code : keep-alive} comment goes down every stream; 0 for none (tests)
     */
    public PushStreams(ChangeBus bus, Logs logs, List<Page> pages, JsonMapper json, int keepAliveSeconds) {
        this(bus, logs, pages, null, json, keepAliveSeconds);
    }

    /** @param home the home state: sent on the {@code overview} stream as {@code home} events (null: none) */
    public PushStreams(ChangeBus bus, Logs logs, List<Page> pages, HomeFeed home, JsonMapper json, int keepAliveSeconds) {
        this.logs = logs;
        this.home = home;
        this.json = json;
        pages.forEach(p -> topics.put(p.name(), new Topic(p)));
        bus.listen(this::changed);
        if (keepAliveSeconds > 0) {
            keepAlive = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "push-keep-alive");
                t.setDaemon(true);
                return t;
            });
            keepAlive.scheduleWithFixedDelay(this::keepAlive, keepAliveSeconds, keepAliveSeconds, TimeUnit.SECONDS);
        } else {
            keepAlive = null;
        }
    }

    public boolean hasPage(String name) {
        return topics.containsKey(name);
    }

    // ---- opening ----------------------------------------------------------------------------------------------------

    /** A page stream: the current state at once, then one {@code state} event whenever the data changed. */
    public SseEmitter openPage(String name) {
        Topic topic = topics.get(name);
        Sub sub = new Sub();
        sub.emitter.onCompletion(() -> left(topic, sub));
        sub.emitter.onTimeout(() -> left(topic, sub));
        sub.emitter.onError(e -> left(topic, sub));
        topic.subs.add(sub);
        if (home != null && name.equals(HOME_PAGE)) {
            // An open overview stream is a listener of the home state: the first event goes out at once, the next ones
            // whenever HomeController pushes a change. Events go through the sender, so they never overtake each other.
            sub.leaveHome = home.listen(HOME_CLIENT, r -> sender.execute(() ->
                    send(sub, SseEmitter.event().name("home").data(json.writeValueAsString(r.body())), topic.subs)));
        }
        sender.execute(() -> recompute(topic, sub));
        return sub.emitter;
    }

    /**
     * The log of task ({@code t}) or run ({@code r}) {@code id} from line {@code from} (0 on a first connect, the id of the last
     * event received on a reconnect). Every line is sent once, in order; {@code done} ends the stream.
     */
    public SseEmitter openLog(char kind, String id, long from) {
        Sub sub = new Sub();
        sub.kind = kind;
        sub.id = id;
        sub.next = Math.max(0, from);
        sub.emitter.onCompletion(() -> logSubs.remove(sub));
        sub.emitter.onTimeout(() -> logSubs.remove(sub));
        sub.emitter.onError(e -> logSubs.remove(sub));
        logSubs.add(sub);
        sender.execute(() -> pump(sub));
        return sub.emitter;
    }

    private static void left(Topic topic, Sub sub) {
        topic.subs.remove(sub);
        sub.leaveHome.run();
    }

    // ---- changes ----------------------------------------------------------------------------------------------------

    private void changed(Change c) {
        for (Topic t : topics.values()) {
            if (t.page.kinds().contains(c.kind()) && !t.subs.isEmpty() && t.dirty.compareAndSet(false, true)) {
                sender.execute(() -> {
                    t.dirty.set(false);  // before reading: a change during the read schedules another round
                    recompute(t, null);
                });
            }
        }
        for (Sub s : logSubs) {
            if (matches(s, c)) {
                sender.execute(() -> pump(s));
            }
        }
    }

    private static boolean matches(Sub s, Change c) {
        String key = s.kind + s.id;
        return switch (c.kind()) {
            case LOG -> c.key().equals(key);
            case TASK -> s.kind == 't' && c.key().equals(s.id);
            case RUN -> s.kind == 'r' && c.key().equals(s.id);
            default -> false;
        };
    }

    // ---- sending (always on the sender thread) -------------------------------------------------------------------------

    private void recompute(Topic t, Sub newcomer) {
        String now;
        try {
            now = json.writeValueAsString(t.page.data().get());
        } catch (RuntimeException e) {
            LOG.warn("push: the {} data could not be read ({})", t.page.name(), e.toString());
            if (newcomer != null) {
                fail(newcomer, "the data could not be read; see the inbox journal");
            }
            return;
        }
        boolean differs = !now.equals(t.last);
        t.last = now;
        for (Sub s : t.subs) {
            if (differs || s == newcomer) {
                send(s, SseEmitter.event().name("state").data(now), t.subs);
            }
        }
    }

    private void pump(Sub s) {
        try {
            while (!s.finished) {
                Map<String, Object> chunk = logs.read(s.kind, s.id, s.next);
                List<?> lines = (List<?>) chunk.get("lines");
                if (!lines.isEmpty()) {
                    s.next = ((Number) chunk.get("next")).longValue();
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("lines", lines);
                    data.put("next", s.next);
                    if (!send(s, SseEmitter.event().name("lines").id(String.valueOf(s.next))
                            .data(json.writeValueAsString(data)), logSubs)) {
                        return;
                    }
                } else if (Boolean.TRUE.equals(chunk.get("done"))) {
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("next", s.next);
                    data.put("done", true);
                    data.put("detail", logs.detail(s.kind, s.id).orElse(null));
                    s.finished = true;
                    if (send(s, SseEmitter.event().name("done").id(String.valueOf(s.next))
                            .data(json.writeValueAsString(data)), logSubs)) {
                        logSubs.remove(s);
                        s.emitter.complete();
                    }
                    return;
                } else {
                    return;
                }
            }
        } catch (RuntimeException e) {
            LOG.warn("push: the log {}{} could not be read ({})", s.kind, s.id, e.toString());
            fail(s, "the log could not be read; see the inbox journal");
        }
    }

    private boolean send(Sub s, SseEmitter.SseEventBuilder event, List<Sub> from) {
        try {
            s.emitter.send(event);
            return true;
        } catch (IOException | IllegalStateException e) {
            from.remove(s);  // the client is gone
            return false;
        }
    }

    private void fail(Sub s, String message) {
        try {
            s.emitter.send(SseEmitter.event().name("error").data(json.writeValueAsString(Map.of("error", message))));
            s.emitter.complete();
        } catch (IOException | IllegalStateException e) {
            // gone already
        }
        logSubs.remove(s);
        topics.values().forEach(t -> t.subs.remove(s));
        s.leaveHome.run();
    }

    /** A comment line down every stream: it reads nothing, and a client that stops seeing it knows the connection is dead. */
    void keepAlive() {
        sender.execute(() -> {
            for (Topic t : topics.values()) {
                t.subs.forEach(s -> send(s, SseEmitter.event().comment("keep-alive"), t.subs));
            }
            logSubs.forEach(s -> send(s, SseEmitter.event().comment("keep-alive"), logSubs));
        });
    }

    /** Waits until everything queued so far has been sent (for tests). */
    public void drain() {
        try {
            sender.submit(() -> { }).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            throw new IllegalStateException("the push sender did not finish", e);
        }
    }

    public void close() {
        if (keepAlive != null) {
            keepAlive.shutdownNow();
        }
        sender.shutdownNow();
    }

    static Set<Kind> kinds(Kind first, Kind... rest) {
        return EnumSet.of(first, rest);
    }
}
