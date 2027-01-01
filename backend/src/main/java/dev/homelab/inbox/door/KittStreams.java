package dev.homelab.inbox.door;

import dev.homelab.inbox.announce.Announcer;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.home.HomeFeed;
import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.push.ChangeBus.Change;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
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
 * Each kind of stream is a {@link KittStream}; this class opens and closes them and says when something changed. Everything
 * is written from one thread. The number of open streams is {@link #open()}.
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
    private static final int MAX_HEARTBEAT_SECONDS = 20;
    private static final Logger LOG = LoggerFactory.getLogger(KittStreams.class);

    private final KittDoor door;
    private final ConversationStore conversation;
    private final HomeFeed home;
    private final JsonMapper json;
    private final AtomicInteger open = new AtomicInteger();
    private final List<KittStream> streams = new CopyOnWriteArrayList<>();
    private final ExecutorService sender = Executors.newSingleThreadExecutor(daemon("kitt-streams"));
    private final ScheduledExecutorService heartbeat;
    /**
     * Session files, run records and processes have no change feed, so while a sessions stream is open they are read
     * once a second; a started or ended session reaches the client within about a second. With no stream open nothing is read.
     */
    private final ScheduledExecutorService sessionsTick =
            Executors.newSingleThreadScheduledExecutor(daemon("kitt-streams-sessions"));
    static final int SESSIONS_EVERY_MS = 1000;
    private volatile Announcer announcer;
    private final TabStatus tabStatus;

    /** @param heartbeatSeconds how often a comment line goes down every stream (cut to 20); 0 for none (tests) */
    public KittStreams(ChangeBus bus, KittDoor door, ConversationStore conversation, HomeFeed home, JsonMapper json,
                       int heartbeatSeconds) {
        this.door = door;
        this.conversation = conversation;
        this.home = home;
        this.json = json;
        door.attach(this);
        tabStatus = new TabStatus(door, json, change -> sender.execute(() -> tellTabs(change)));
        bus.listen(this::changed);
        sessionsTick.scheduleWithFixedDelay(() -> listChanged("sessions"), SESSIONS_EVERY_MS, SESSIONS_EVERY_MS,
                TimeUnit.MILLISECONDS);
        if (heartbeatSeconds > 0) {
            int every = Math.min(heartbeatSeconds, MAX_HEARTBEAT_SECONDS);
            heartbeat = Executors.newSingleThreadScheduledExecutor(daemon("kitt-streams-heartbeat"));
            heartbeat.scheduleWithFixedDelay(
                    () -> sender.execute(() -> streams.forEach(s -> s.write(": keep-alive\n\n"))), every, every,
                    TimeUnit.SECONDS);
        } else {
            heartbeat = null;
        }
    }

    private static ThreadFactory daemon(String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }

    /** The announcer (H-035): the announcement stream is its presence, and its announcements go down that stream. */
    public void attachAnnouncer(Announcer a) {
        this.announcer = a;
        a.listen(d -> sender.execute(() -> each(AnnounceStream.class, s -> s.announce(d.announcement(), d.speaker()))));
    }

    /** How many kitt streams are open now. */
    public int open() {
        return open.get();
    }

    // --- a stream opens and ends --------------------------------------------------------------------------------------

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
        Result r = kind.equals("home") ? null : door.need("read"); // for home the home service decides
        if (r != null) {
            return refused(r);
        }
        KittStream.Wire wire = new KittStream.Wire(out, json, this::ended);
        return switch (kind) {
            case "home" -> ready(new HomeStream(wire, home));
            case "chat" -> ready(new ChatStream(wire, door, conversation, query.get("tab")));
            case "announce" -> announcer == null ? refused(Result.error(404, "announcements are not wired"))
                    : ready(new AnnounceStream(wire, announcer, tabStatus));
            case "sessions" -> door.sessionsOrNull() == null ? refused(Result.error(404, "sessions are not wired"))
                    : ready(new ListStream(wire, kind, "id", door::sessionsList));
            case "jobs" -> ready(new ListStream(wire, kind, "name", door::jobsList));
            default -> log(wire, query.get("log"));
        };
    }

    /** The log that was asked for, or the newest one. */
    private Prepared log(KittStream.Wire wire, String asked) {
        String key = asked;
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
        return ready(new LogStream(wire, door, key));
    }

    private String newestLog() {
        Result list = door.logsList();
        if (list.get("logs") instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof Map<?, ?> first) {
            return String.valueOf(first.get("id"));
        }
        return null;
    }

    private static Prepared refused(Result r) {
        return new Prepared(r, null, null);
    }

    private Prepared ready(KittStream s) {
        return new Prepared(null, () -> start(s), s::close);
    }

    private void start(KittStream s) {
        streams.add(s);
        int n = open.incrementAndGet();
        LOG.info("kitt stream {} opened ({} open)", s.kind(), n);
        sender.execute(() -> s.write("retry: " + RETRY_MS + "\n\n"));
        s.begin(sender);
    }

    private void ended(KittStream s) {
        streams.remove(s);
        s.release();
        int n = open.decrementAndGet();
        LOG.info("kitt stream {} closed ({} open)", s.kind(), n);
    }

    // --- something changed ----------------------------------------------------------------------------------------------

    private <S extends KittStream> void each(Class<S> kind, Consumer<S> send) {
        for (KittStream s : streams) {
            if (kind.isInstance(s)) {
                send.accept(kind.cast(s));
            }
        }
    }

    private void changed(Change c) {
        if (TabStatus.KINDS.contains(c.kind()) && streams.stream().anyMatch(AnnounceStream.class::isInstance)) {
            tabStatus.changed();
        }
        switch (c.kind()) {
            case ENTRY -> each(ChatStream.class, s -> sender.execute(s::entries));
            case RUN, JOB, TASK -> listChanged("jobs");
            case LOG -> each(LogStream.class, s -> {
                if (s.of(c.key())) {
                    sender.execute(s::lines);
                }
            });
            default -> { }
        }
    }

    /** One changed field of {@link TabStatus} to every tab. A tab kitt may no longer read with is told, and then ended. */
    private void tellTabs(Map<String, Object> change) {
        boolean mayRead = door.need("read") == null;
        each(AnnounceStream.class, s -> {
            s.status(change);
            if (!mayRead) {
                s.close();
            }
        });
    }

    private void listChanged(String kind) {
        sender.execute(() -> each(ListStream.class, s -> {
            if (s.kind().equals(kind)) {
                s.changed();
            }
        }));
    }

    /** The working session's state changed (H-041): every open chat stream gets {@code update {working}}. */
    public void workChanged() {
        each(ChatStream.class, s -> sender.execute(s::workChanged));
    }

    /** An idea run started or ended (H-038): every open chat stream gets {@code update {idea}}. */
    public void ideaChanged() {
        each(ChatStream.class, s -> sender.execute(s::ideaChanged));
    }

    /**
     * One progress event of a voice turn (H-033) to every open chat stream, as {@code event: voice}. It goes through
     * the same sender thread as the conversation entries, so kitt sees the transcript, the stages and the answer in the
     * order they happened.
     */
    public void progress(Map<String, Object> event) {
        each(ChatStream.class, s -> sender.execute(() -> s.voice(event)));
    }

    /**
     * One {@code voice} event to the chat stream(s) of one kitt tab ({@code ?tab=<id>} when it opened the stream), for the
     * spoken answer to a question typed in that tab (H-037). No other tab, and no tab without that id, gets it.
     */
    public void progressTo(String tab, Map<String, Object> event) {
        if (tab == null || tab.isBlank()) {
            return;
        }
        each(ChatStream.class, s -> {
            if (s.of(tab)) {
                sender.execute(() -> s.voice(event));
            }
        });
    }

    /** Waits until everything queued so far has been sent (for tests). */
    public void drain() {
        tabStatus.drain();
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
        tabStatus.close();
        sender.shutdownNow();
        new ArrayList<>(streams).forEach(KittStream::close);
    }
}
