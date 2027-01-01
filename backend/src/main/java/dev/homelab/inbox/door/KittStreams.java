package dev.homelab.inbox.door;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.home.HomeFeed;
import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.push.ChangeBus.Kind;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * The server-sent event streams of kitt's door (H-032): {@code /api/home/stream}, {@code /api/chat/stream} and
 * {@code /api/logs/stream}, each {@code GET}. {@link KittDoorFilter} lets a request in only after {@link KittDoor#identify}
 * (the gate's owner identity, kitt's service account), so the streams are behind the same check as every kitt route.
 * <p>
 * Events: {@code snapshot} first on every connect, with the full state in the shape of the matching route
 * ({@code /api/home/state}, {@code /api/conversation}, a chunk of {@code /api/logs/<key>}); then {@code update} events, each
 * one item of that route. A comment line goes down every stream every few seconds (at most 25) and the first frame is
 * {@code retry:}. Nothing reads a store on a timer: Home Assistant's own change feed ({@link HomeFeed}) and the
 * {@link ChangeBus} say when something changed.
 * <p>
 * Everything is written from one thread. The number of open streams is {@link #open()}.
 */
public class KittStreams {

    /** Where a stream's frames go: the servlet response in production. A failed write means the client is gone. */
    public interface Out {
        void write(String frame) throws IOException;

        /** Ends the response. */
        void end();
    }

    /** An open stream; {@link #close} frees it. */
    public interface Handle {
        void close();
    }

    /** The streams of kitt's door and the path of each. */
    public static final Map<String, String> PATHS =
            Map.of("/api/home/stream", "home", "/api/chat/stream", "chat", "/api/logs/stream", "logs",
                    "/api/announcements/stream", "announce", "/api/sessions/stream", "sessions",
                    "/api/jobs/stream", "jobs");

    static final int RETRY_MS = 3000;
    private static final int RECENT = 200;
    private static final int MAX_HEARTBEAT_SECONDS = 20;
    private static final Logger LOG = LoggerFactory.getLogger(KittStreams.class);

    private abstract static class Sub {
        final String kind;
        final Out out;
        final AtomicBoolean closed = new AtomicBoolean();
        /** Set once the snapshot was sent: an update before it is skipped, the snapshot already holds it. */
        volatile boolean ready;

        Sub(String kind, Out out) {
            this.kind = kind;
            this.out = out;
        }
    }

    private static final class HomeSub extends Sub {
        volatile Runnable leave;
        Map<String, String> items;
        String header;

        HomeSub(Out out) {
            super("home", out);
        }
    }

    private static final class ChatSub extends Sub {
        long next;
        /** The kitt tab that opened it ({@code ?tab=}, H-037): typed answers are spoken in that tab only. */
        String tab;
        /** The run state last sent as {@code working} (H-041), as JSON: an update goes out only when it changed. */
        String working;

        ChatSub(Out out) {
            super("chat", out);
        }
    }

    /** The announcement stream (H-035): its open count is kitt's presence for the announcer. */
    private static final class AnnounceSub extends Sub {
        String token;

        AnnounceSub(Out out) {
            super("announce", out);
        }
    }

    /** The sessions and jobs streams (H-040): what each sub last saw, by item id, as JSON; the next state is diffed against it. */
    private static final class ListSub extends Sub {
        Map<String, String> seen = new LinkedHashMap<>();

        ListSub(String kind, Out out) {
            super(kind, out);
        }
    }

    private static final class LogSub extends Sub {
        String key;
        int next;

        LogSub(Out out) {
            super("logs", out);
        }
    }

    private final KittDoor door;
    private final ConversationStore conversation;
    private final HomeFeed home;
    private final JsonMapper json;
    private final AtomicInteger open = new AtomicInteger();
    private final List<Sub> subs = new CopyOnWriteArrayList<>();
    private final ExecutorService sender = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "kitt-streams");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService heartbeat;
    /**
     * Session files, run records and processes have no change feed, so while a sessions stream is open they are read
     * once a second; a started or ended session reaches the client within about a second. With no stream open nothing is read.
     */
    private final ScheduledExecutorService sessionsTick;
    static final int SESSIONS_EVERY_MS = 1000;
    private volatile dev.homelab.inbox.announce.Announcer announcer;

    /** @param heartbeatSeconds how often a comment line goes down every stream (cut to 20); 0 for none (tests) */
    public KittStreams(ChangeBus bus, KittDoor door, ConversationStore conversation, HomeFeed home, JsonMapper json,
                       int heartbeatSeconds) {
        this.door = door;
        this.conversation = conversation;
        this.home = home;
        this.json = json;
        door.attach(this);
        bus.listen(c -> {
            if (c.kind() == Kind.ENTRY) {
                for (Sub s : subs) {
                    if (s instanceof ChatSub chat) {
                        sender.execute(() -> deliverEntries(chat));
                    }
                }
            } else if (c.kind() == Kind.RUN || c.kind() == Kind.JOB || c.kind() == Kind.TASK) {
                sender.execute(() -> deliverList("jobs"));
            } else if (c.kind() == Kind.LOG) {
                for (Sub s : subs) {
                    if (s instanceof LogSub log && c.key().equals(log.key)) {
                        sender.execute(() -> deliverLines(log));
                    }
                }
            }
        });
        sessionsTick = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "kitt-streams-sessions");
            t.setDaemon(true);
            return t;
        });
        sessionsTick.scheduleWithFixedDelay(() -> sender.execute(() -> deliverList("sessions")), SESSIONS_EVERY_MS,
                SESSIONS_EVERY_MS, TimeUnit.MILLISECONDS);
        if (heartbeatSeconds > 0) {
            int every = Math.min(heartbeatSeconds, MAX_HEARTBEAT_SECONDS);
            heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "kitt-streams-heartbeat");
                t.setDaemon(true);
                return t;
            });
            heartbeat.scheduleWithFixedDelay(
                    () -> sender.execute(() -> subs.forEach(s -> write(s, ": keep-alive\n\n"))), every, every,
                    TimeUnit.SECONDS);
        } else {
            heartbeat = null;
        }
    }

    /** The announcer (H-035): the announcement stream is its presence, and its announcements go down that stream. */
    public void attachAnnouncer(dev.homelab.inbox.announce.Announcer a) {
        this.announcer = a;
        a.listen(d -> sender.execute(() -> {
            for (Sub s : subs) {
                if (s instanceof AnnounceSub sub && sub.ready) {
                    Map<String, Object> copy = new LinkedHashMap<>(d.announcement());
                    copy.put("spoken", sub.token != null && sub.token.equals(d.speaker()));
                    event(sub, "update", String.valueOf(copy.get("id")), copy);
                }
            }
        }));
    }

    /** How many kitt streams are open now. */
    public int open() {
        return open.get();
    }

    /** A stream that passed its checks and is not yet registered: {@link #start} opens it. */
    public record Prepared(Result refusal, Runnable start, Handle handle) {}

    /**
     * Checks a stream for {@code path} (kitt may read, the log exists) without opening anything. A {@code refusal}
     * means no stream: the caller sends it as the answer. Otherwise {@code start} registers the stream, and from then
     * frames go to {@code out} until the handle is closed or a write fails.
     */
    public Prepared prepare(String path, Map<String, String> query, Out out) {
        String kind = PATHS.get(path);
        if (kind == null) {
            return refused(Result.error(404, "not a call kitt may make"));
        }
        Sub sub;
        switch (kind) {
            case "home" -> sub = new HomeSub(out);
            case "chat" -> {
                Result r = door.need("read");
                if (r != null) {
                    return refused(r);
                }
                ChatSub s = new ChatSub(out);
                String tab = query.get("tab");
                s.tab = tab == null || tab.isBlank() ? null : tab.strip();
                s.next = Math.max(0, conversation.lastId() - RECENT);
                sub = s;
            }
            case "announce" -> {
                Result r = door.need("read");
                if (r != null) {
                    return refused(r);
                }
                if (announcer == null) {
                    return refused(Result.error(404, "announcements are not wired"));
                }
                sub = new AnnounceSub(out);
            }
            case "sessions", "jobs" -> {
                Result r = door.need("read");
                if (r != null) {
                    return refused(r);
                }
                if (kind.equals("sessions") && door.sessionsOrNull() == null) {
                    return refused(Result.error(404, "sessions are not wired"));
                }
                sub = new ListSub(kind, out);
            }
            default -> {
                Result r = door.need("read");
                if (r != null) {
                    return refused(r);
                }
                LogSub s = new LogSub(out);
                String key = query.get("log");
                if (key == null || key.isEmpty()) {
                    key = newestLog();
                } else if (!LogRoutes.LOG_ID.matcher(key).matches()) {
                    return refused(Result.error(404, "no such log"));
                }
                if (key != null) {
                    Result check = door.readLogChunk(key, 0);
                    if (check.status() != 200) {
                        return refused(check);
                    }
                }
                s.key = key;
                sub = s;
            }
        }
        Sub opened = sub;
        return new Prepared(null, () -> start(opened), () -> close(opened));
    }

    private static Prepared refused(Result r) {
        return new Prepared(r, null, null);
    }

    private void start(Sub sub) {
        subs.add(sub);
        int n = open.incrementAndGet();
        LOG.info("kitt stream {} opened ({} open)", sub.kind, n);
        sender.execute(() -> write(sub, "retry: " + RETRY_MS + "\n\n"));
        if (sub instanceof AnnounceSub a) {
            a.token = announcer.streamOpened();  // before the snapshot: an announcement in between is sent again, not lost
            sender.execute(() -> snapshot(sub));
        } else if (sub instanceof HomeSub h) {
            // registered before the first state is read: a change in between is sent again, not lost
            Runnable leave = home.listen("kitt", r -> sender.execute(() -> homeState(h, r)));
            h.leave = leave;
            if (h.closed.get()) {
                leave.run();
            }
        } else {
            sender.execute(() -> snapshot(sub));
        }
    }

    private String newestLog() {
        Result list = door.logsList();
        if (list.get("logs") instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof Map<?, ?> first) {
            return String.valueOf(first.get("id"));
        }
        return null;
    }

    private void close(Sub s) {
        if (s.closed.compareAndSet(false, true)) {
            subs.remove(s);
            if (s instanceof HomeSub h && h.leave != null) {
                h.leave.run();
            }
            if (s instanceof AnnounceSub a && a.token != null) {
                announcer.streamClosed(a.token);
            }
            int n = open.decrementAndGet();
            LOG.info("kitt stream {} closed ({} open)", s.kind, n);
            s.out.end();
        }
    }

    // --- frames -----------------------------------------------------------------------------------------------------

    private boolean write(Sub s, String frame) {
        if (s.closed.get()) {
            return false;
        }
        try {
            s.out.write(frame);
            return true;
        } catch (IOException | RuntimeException e) {
            close(s);  // the client is gone
            return false;
        }
    }

    private boolean event(Sub s, String name, String id, Object data) {
        StringBuilder b = new StringBuilder("event: ").append(name).append('\n');
        if (id != null) {
            b.append("id: ").append(id).append('\n');
        }
        b.append("data: ").append(json.writeValueAsString(data)).append("\n\n");
        return write(s, b.toString());
    }

    private void fail(Sub s, RuntimeException e) {
        LOG.warn("kitt {} stream: {}", s.kind, e.toString());
        event(s, "error", null, Map.of("error", "the stream could not be read; see the inbox journal"));
        close(s);
    }

    private void snapshot(Sub s) {
        try {
            if (s instanceof ChatSub chat) {
                Result r = door.readConversation(chat.next);
                Map<String, Object> w = door.working();
                if (w != null && r.status() == 200) {
                    r.body().put("working", w);  // the working session's state (H-041); a reconnect gets it again here
                    chat.working = json.writeValueAsString(w);
                }
                event(chat, "snapshot", null, r.body());
                if (r.get("cursor") instanceof Number n) {
                    chat.next = n.longValue();
                }
            } else if (s instanceof AnnounceSub) {
                event(s, "snapshot", null, announcer.snapshot());
            } else if (s instanceof ListSub list) {
                listState(list, true);
            } else if (s instanceof LogSub log) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("log", log.key);
                if (log.key == null) {
                    body.put("lines", List.of());
                    body.put("next", 0);
                    body.put("state", "finished");
                } else {
                    Result r = door.readLogChunk(log.key, 0);
                    List<?> lines = (List<?>) r.get("lines");
                    body.put("lines", lines.subList(Math.max(0, lines.size() - RECENT), lines.size()));
                    body.put("next", r.get("next"));
                    body.put("state", r.get("state"));
                    log.next = ((Number) r.get("next")).intValue();
                }
                event(log, "snapshot", null, body);
            }
            s.ready = true;
        } catch (RuntimeException e) {
            fail(s, e);
        }
    }

    // --- home -------------------------------------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private void homeState(HomeSub s, dev.homelab.inbox.home.HomeService.Result r) {
        if (s.closed.get()) {
            return;
        }
        try {
            if (r.status() != 200) {
                event(s, "error", null, r.body());
                close(s);
                return;
            }
            Map<String, Object> body = new LinkedHashMap<>(r.body());
            List<Map<String, Object>> items = (List<Map<String, Object>>) body.remove("items");
            Map<String, String> now = new LinkedHashMap<>();
            for (Map<String, Object> item : items == null ? List.<Map<String, Object>>of() : items) {
                now.put(String.valueOf(item.get("id")), json.writeValueAsString(item));
            }
            String header = json.writeValueAsString(body);
            boolean same = s.items != null && header.equals(s.header)
                    && new ArrayList<>(now.keySet()).equals(new ArrayList<>(s.items.keySet()));
            if (!same) {
                // the first state, or something that is not one item (reachable, home control, an item added or
                // removed): the full state again; a client replaces what it has
                if (!event(s, "snapshot", null, r.body())) {
                    return;
                }
            } else {
                for (Map<String, Object> item : items) {
                    String id = String.valueOf(item.get("id"));
                    if (!now.get(id).equals(s.items.get(id)) && !event(s, "update", null, item)) {
                        return;
                    }
                }
            }
            s.items = now;
            s.header = header;
        } catch (RuntimeException e) {
            fail(s, e);
        }
    }

    // --- sessions and jobs ------------------------------------------------------------------------------------------

    private void deliverList(String kind) {
        for (Sub s : subs) {
            if (s instanceof ListSub list && list.kind.equals(kind) && list.ready) {
                listState(list, false);
            }
        }
    }

    /**
     * The state of a sessions or jobs stream: {@code snapshot} (the whole list, {@code {"sessions": [...]}} or
     * {@code {"jobs": [...]}}, as the matching route) on connect and whenever an item was added or removed; otherwise one
     * {@code update} per item that changed, in the item's own shape.
     */
    @SuppressWarnings("unchecked")
    private void listState(ListSub s, boolean first) {
        if (s.closed.get()) {
            return;
        }
        try {
            boolean sessions = s.kind.equals("sessions");
            Result r = sessions ? door.sessionsList() : door.jobsList();
            if (r.status() != 200) {
                if (first) {
                    event(s, "error", null, r.body());
                    close(s);
                }
                return;
            }
            List<Map<String, Object>> items = (List<Map<String, Object>>) r.get(sessions ? "sessions" : "jobs");
            Map<String, String> now = new LinkedHashMap<>();
            for (Map<String, Object> item : items) {
                now.put(String.valueOf(item.get(sessions ? "id" : "name")), json.writeValueAsString(item));
            }
            if (first || !now.keySet().equals(s.seen.keySet())) {
                if (!event(s, "snapshot", null, r.body())) {
                    return;
                }
            } else {
                for (Map<String, Object> item : items) {
                    String id = String.valueOf(item.get(sessions ? "id" : "name"));
                    if (!now.get(id).equals(s.seen.get(id)) && !event(s, "update", null, item)) {
                        return;
                    }
                }
            }
            s.seen = now;
        } catch (RuntimeException e) {
            fail(s, e);
        }
    }

    // --- chat and logs ----------------------------------------------------------------------------------------------

    private void deliverEntries(ChatSub s) {
        if (s.closed.get() || !s.ready || door.need("read") != null) {
            return;  // switched off: the entries wait in the store; the next entry after the switch is on brings them
        }
        try {
            while (true) {
                List<Map<String, Object>> entries = conversation.read(s.next, RECENT);
                for (Map<String, Object> e : entries) {
                    long id = ((Number) e.get("id")).longValue();
                    if (!event(s, "update", String.valueOf(id), door.entry(e))) {
                        return;
                    }
                    s.next = id;
                }
                if (entries.size() < RECENT) {
                    break;
                }
            }
        } catch (RuntimeException e) {
            fail(s, e);
            return;
        }
        deliverWorking(s);  // an entry often comes with a new state ("Paused ...", the answer): check it, in order
    }

    /** The working session's state changed (H-041): every open chat stream gets {@code update {working}}. */
    public void workChanged() {
        for (Sub s : subs) {
            if (s instanceof ChatSub chat) {
                sender.execute(() -> deliverWorking(chat));
            }
        }
    }

    private void deliverWorking(ChatSub s) {
        if (s.closed.get() || !s.ready || door.need("read") != null) {
            return;
        }
        try {
            Map<String, Object> w = door.working();
            if (w == null) {
                return;
            }
            String now = json.writeValueAsString(w);
            if (!now.equals(s.working) && event(s, "update", null, Map.of("working", w))) {
                s.working = now;
            }
        } catch (RuntimeException e) {
            fail(s, e);
        }
    }

    private void deliverLines(LogSub s) {
        if (s.closed.get() || !s.ready || door.need("read") != null) {
            return;
        }
        try {
            Result r = door.readLogChunk(s.key, s.next);
            if (r.status() != 200) {
                return;
            }
            for (Object line : (List<?>) r.get("lines")) {
                if (!event(s, "update", null, Map.of("log", s.key, "line", line))) {
                    return;
                }
            }
            s.next = ((Number) r.get("next")).intValue();
        } catch (RuntimeException e) {
            fail(s, e);
        }
    }

    /**
     * One progress event of a voice turn (H-033) to every open chat stream, as {@code event: voice}. It goes through
     * the same sender thread as the conversation entries, so kitt sees the transcript, the stages and the answer in the
     * order they happened. A stream that is not ready (its snapshot is not sent yet) misses it; kitt reads the turn's
     * outcome from the conversation then.
     */
    public void progress(Map<String, Object> event) {
        for (Sub s : subs) {
            if (s instanceof ChatSub chat) {
                sender.execute(() -> {
                    if (!chat.closed.get() && chat.ready) {
                        event(chat, "voice", null, event);
                    }
                });
            }
        }
    }

    /**
     * One {@code voice} event to the chat stream(s) of one kitt tab ({@code ?tab=<id>} when it opened the stream), for the
     * spoken answer to a question typed in that tab (H-037). No other tab, and no tab without that id, gets it.
     */
    public void progressTo(String tab, Map<String, Object> event) {
        if (tab == null || tab.isBlank()) {
            return;
        }
        for (Sub s : subs) {
            if (s instanceof ChatSub chat && tab.equals(chat.tab)) {
                sender.execute(() -> {
                    if (!chat.closed.get() && chat.ready) {
                        event(chat, "voice", null, event);
                    }
                });
            }
        }
    }

    /** Waits until everything queued so far has been sent (for tests). */
    public void drain() {
        try {
            sender.submit(() -> { }).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            throw new IllegalStateException("the kitt sender did not finish", e);
        }
    }

    public void close() {
        if (heartbeat != null) {
            heartbeat.shutdownNow();
        }
        sessionsTick.shutdownNow();
        sender.shutdownNow();
        new ArrayList<>(subs).forEach(this::close);
    }
}
