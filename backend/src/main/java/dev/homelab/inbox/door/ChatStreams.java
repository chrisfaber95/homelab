package dev.homelab.inbox.door;

import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.push.ChangeBus.Kind;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

/**
 * The push stream of conversation entries for a chat client, the Discord bot first (H-031). It replaces the bot's relay polling
 * of {@code GET /api/chat/entries}.
 * <p>
 * Events: {@code state} (no id) is {@code {discord, discord_approvals, delivering, last}}: on connect, and again whenever it
 * changes; {@code entry} carries the entry as its data and its conversation id as the SSE id, so a client resumes with
 * {@code Last-Event-ID} (or {@code ?after=}) and gets every entry above it exactly once. A connect without a cursor replays no
 * history: it starts after {@code last}, the newest entry at that moment.
 * <p>
 * Nothing reads the store on a timer: {@link ChangeBus} says when an entry was appended or a switch set. The only timer is the
 * keep-alive comment, which reads nothing. While the client's switch is off ({@code delivering} false) no entry goes down an open
 * stream, as {@code GET /api/chat/entries} refuses the client; the entries stay in the store and follow from the stream's cursor
 * once the switch is on again. The cursor moves only after an entry was written to the connection.
 * <p>
 * Everything is sent from one thread. A stream is registered before its first state is read: a change in between is
 * served again rather than lost.
 */
public class ChatStreams {

    /** What the stream needs from the conversation store. */
    public interface Source {
        List<Map<String, Object>> read(long after, long limit);

        long lastId();

        /** The switch state clients may know ({@code discord}, {@code discord_approvals}). */
        Map<String, Object> state();

        /** Why a switch blocks this client, or null. */
        String switchedOff(String client);
    }

    private static final int BATCH = 200;
    private static final Logger LOG = LoggerFactory.getLogger(ChatStreams.class);

    private static final class Sub {
        final SseEmitter emitter = new SseEmitter(0L);
        final String client;
        final Long after;
        long next;
        String lastState;

        Sub(String client, Long after) {
            this.client = client;
            this.after = after;
        }
    }

    private final Source source;
    private final JsonMapper json;
    private final List<Sub> subs = new CopyOnWriteArrayList<>();
    private final ExecutorService sender = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "chat-streams");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService keepAlive;

    /** @param keepAliveSeconds how often a {@code : keep-alive} comment goes down every stream; 0 for none (tests) */
    public ChatStreams(ChangeBus bus, Source source, JsonMapper json, int keepAliveSeconds) {
        this.source = source;
        this.json = json;
        bus.listen(c -> {
            if (c.kind() == Kind.ENTRY || c.kind() == Kind.SWITCH) {
                for (Sub s : subs) {
                    sender.execute(() -> serve(s));
                }
            }
        });
        if (keepAliveSeconds > 0) {
            keepAlive = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "chat-streams-keep-alive");
                t.setDaemon(true);
                return t;
            });
            keepAlive.scheduleWithFixedDelay(this::keepAlive, keepAliveSeconds, keepAliveSeconds, TimeUnit.SECONDS);
        } else {
            keepAlive = null;
        }
    }

    /** @param after the id of the last entry the client relayed, or null for a first connect */
    public SseEmitter open(String client, Long after) {
        Sub sub = new Sub(client, after);
        sub.next = after == null ? -1 : Math.max(0, after);
        sub.emitter.onCompletion(() -> subs.remove(sub));
        sub.emitter.onTimeout(() -> subs.remove(sub));
        sub.emitter.onError(e -> subs.remove(sub));
        subs.add(sub);
        sender.execute(() -> serve(sub));
        return sub.emitter;
    }

    private void serve(Sub s) {
        try {
            if (s.next < 0) {
                s.next = source.lastId();  // a first connect starts after what is there; history is not replayed
            }
            String off = source.switchedOff(s.client);
            Map<String, Object> state = new LinkedHashMap<>(source.state());
            state.put("delivering", off == null);
            state.put("last", s.after == null ? s.next : source.lastId());
            String now = json.writeValueAsString(state);
            if (!stateSame(s.lastState, now)) {
                s.lastState = now;
                if (!send(s, SseEmitter.event().name("state").data(now))) {
                    return;
                }
            }
            while (off == null) {
                List<Map<String, Object>> entries = source.read(s.next, BATCH);
                for (Map<String, Object> e : entries) {
                    long id = ((Number) e.get("id")).longValue();
                    if (!send(s, SseEmitter.event().name("entry").id(String.valueOf(id)).data(json.writeValueAsString(e)))) {
                        return;
                    }
                    s.next = id;
                }
                if (entries.size() < BATCH) {
                    break;
                }
            }
        } catch (RuntimeException e) {
            LOG.warn("chat stream for {}: {}", s.client, e.toString());
            try {
                s.emitter.send(SseEmitter.event().name("error")
                        .data(json.writeValueAsString(Map.of("error", "the conversation could not be read; see the inbox journal"))));
                s.emitter.complete();
            } catch (IOException | IllegalStateException gone) {
                // gone already
            }
            subs.remove(s);
        }
    }

    /** The state without {@code last}: that moves with every entry, and entries carry their own ids. */
    private boolean stateSame(String before, String now) {
        return before != null && strip(before).equals(strip(now));
    }

    private String strip(String state) {
        var node = (tools.jackson.databind.node.ObjectNode) json.readTree(state);
        node.remove("last");
        return node.toString();
    }

    private boolean send(Sub s, SseEmitter.SseEventBuilder event) {
        try {
            s.emitter.send(event);
            return true;
        } catch (IOException | IllegalStateException e) {
            subs.remove(s);  // the client is gone
            return false;
        }
    }

    void keepAlive() {
        sender.execute(() -> subs.forEach(s -> send(s, SseEmitter.event().comment("keep-alive"))));
    }

    /** Waits until everything queued so far has been sent (for tests). */
    public void drain() {
        try {
            sender.submit(() -> { }).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            throw new IllegalStateException("the chat sender did not finish", e);
        }
    }

    public void close() {
        if (keepAlive != null) {
            keepAlive.shutdownNow();
        }
        sender.shutdownNow();
    }
}
