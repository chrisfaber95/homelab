package dev.homelab.inbox.conversation;

import dev.homelab.inbox.read.Settings;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.IntSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * The continued conversation (H-037): the box's one shared conversation (H-016) is cut into <em>conversations</em>, each
 * with a start. A conversation ends after a quiet period (the next message from Chris starts a fresh one) or when Chris
 * asks for a new one. Nothing is deleted: an ended conversation is the range of entries it covered and stays readable.
 * <p>
 * What a conversation holds: its entry range (entries above {@code after}), the Claude session of the lookup run that
 * belongs to it, and how far that session has seen the entries. The state is one JSON value in {@code kv}
 * ({@value #STATE_KEY}); this class is its only writer. The clock is injected, so the idle rule is tested without sleeping.
 * <p>
 * An ended conversation is announced to the {@link Listener}s with its full messages; summarising it is theirs to do.
 */
@Service
public class ConversationSessions implements ConversationStore.MessageHook {

    public static final String STATE_KEY = "conversation:sessions";
    /** The setting the homelab page edits: minutes of quiet after which the next message starts a fresh conversation. */
    public static final String IDLE_KEY = "conversation:idle_minutes";
    public static final int DEFAULT_IDLE_MINUTES = 45;
    /** The entries that are said in a conversation; notifications (announcements, progress notes) are not. */
    public static final Set<String> SAID = Set.of("message", "question", "answer", "approval_request", "approval");
    /** The part of {@link #SAID} that Claude is given as the conversation so far. */
    public static final Set<String> TALK = Set.of("message", "question", "answer");

    private static final Logger LOG = LoggerFactory.getLogger(ConversationSessions.class);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** What this class needs of the store: one text value per key, the newest entry id, and the entries. */
    public interface Backing {
        String get(String key);

        void put(String key, String value);

        long lastId();

        List<Map<String, Object>> read(long after, long limit);
    }

    /** Told when a conversation ends, with everything said in it. */
    public interface Listener {
        void ended(Ended conversation);
    }

    /** An ended conversation: why it ended ({@code idle} or {@code manual}) and its messages, oldest first. */
    public record Ended(long id, String started, String ended, String reason, List<Map<String, Object>> messages) {}

    /** The Claude session of the lookup run for this message: its id, whether to resume it, and the entry id it has seen up to. */
    public record LookupSession(String session, boolean resume, long seen, long conversation) {}

    public static final class Conv {
        public long id;
        public String started;
        public long lastMs;
        public long after;
        public int messages;
        public String claude;
        public boolean claudeUsed;
        public long seen;
    }

    public static final class Past {
        public long id;
        public String started;
        public String ended;
        public String reason;
        public long after;
        public long upto;
        public int messages;
    }

    public static final class State {
        public long nextId = 1;
        public Conv current;
        public List<Past> past = new ArrayList<>();
    }

    private final Backing backing;
    private final Clock clock;
    private final IntSupplier fallbackIdle;
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final List<java.util.function.LongConsumer> endHooks = new CopyOnWriteArrayList<>();
    /** Whether a working session is busy (H-041): a busy conversation is not quiet, whatever the clock says. */
    private volatile java.util.function.BooleanSupplier busy = () -> false;
    private State state;

    @Autowired
    public ConversationSessions(ConversationStore store, Clock clock, Settings conf, ObjectProvider<Listener> listeners) {
        this(store, clock, () -> conf.confInt("CONVERSATION_IDLE_MINUTES", DEFAULT_IDLE_MINUTES));
        listeners.orderedStream().forEach(this.listeners::add);
    }

    /** The sessions of {@code store}, hooked into every message it stores. */
    public ConversationSessions(ConversationStore store, Clock clock, IntSupplier fallbackIdle) {
        this(new Backing() {
            @Override
            public String get(String key) {
                return store.kv(key);
            }

            @Override
            public void put(String key, String value) {
                store.setKv(key, value);
            }

            @Override
            public long lastId() {
                return store.lastId();
            }

            @Override
            public List<Map<String, Object>> read(long after, long limit) {
                return store.read(after, limit);
            }
        }, clock, fallbackIdle);
        store.hook(this);
    }

    public ConversationSessions(Backing backing, Clock clock, IntSupplier fallbackIdle) {
        this.backing = backing;
        this.clock = clock;
        this.fallbackIdle = fallbackIdle;
    }

    public void addListener(Listener l) {
        listeners.add(l);
    }

    /** Told with the id of every conversation that ends (also an empty one), for the working session to end its process (H-041). */
    public void onEnd(java.util.function.LongConsumer hook) {
        endHooks.add(hook);
    }

    /** The working sessions' busy check (H-041): while it says true, the quiet rule does not end the conversation. */
    public void busyWhen(java.util.function.BooleanSupplier busy) {
        this.busy = busy;
    }

    /** True when the current conversation has been quiet for the idle period and nothing is working in it. */
    public synchronized boolean quiet() {
        Conv c = state().current;
        return c != null && !busy.getAsBoolean() && clock.millis() - c.lastMs >= idleMinutes() * 60_000L;
    }

    // --- the idle setting -----------------------------------------------------------------------------------------

    /** Minutes of quiet after which the next message starts fresh: the page's setting, else {@code CONVERSATION_IDLE_MINUTES}, else 45. Read on every message. */
    public int idleMinutes() {
        try {
            String v = backing.get(IDLE_KEY);
            if (v != null && !v.isBlank()) {
                int n = Integer.parseInt(v.strip());
                if (n > 0) {
                    return n;
                }
            }
        } catch (NumberFormatException e) {
            LOG.warn("conversation: the idle setting is not a number, using the default");
        }
        int n = fallbackIdle.getAsInt();
        return n > 0 ? n : DEFAULT_IDLE_MINUTES;
    }

    public void setIdleMinutes(int minutes) {
        if (minutes < 1 || minutes > 100_000) {
            throw new ConversationStore.Invalid("idle minutes must be 1 or more");
        }
        backing.put(IDLE_KEY, String.valueOf(minutes));
    }

    // --- the hook of the store ------------------------------------------------------------------------------------

    /** Before a message is stored: a message from Chris after the quiet period starts a fresh conversation. */
    @Override
    public synchronized void before(boolean fromChris) {
        State s = state();
        Conv c = s.current;
        if (c != null && fromChris && !busy.getAsBoolean() && clock.millis() - c.lastMs >= idleMinutes() * 60_000L) {
            rotate("idle");
        } else if (c == null) {
            begin();
        }
    }

    /** After a message is stored: it counts for the quiet period. */
    @Override
    public synchronized void after() {
        Conv c = state().current;
        if (c == null) {
            c = begin();
        }
        c.messages++;
        c.lastMs = clock.millis();
        save();
    }

    // --- conversations --------------------------------------------------------------------------------------------

    /** Ends the current conversation and starts a fresh one (the New conversation control, the Discord command); returns the fresh one. */
    public synchronized Map<String, Object> startNew() {
        state();
        rotate("manual");
        return info(state.current, null);
    }

    /** The current conversation: id, start time, last message time, count of messages. */
    public synchronized Map<String, Object> current() {
        State s = state();
        return info(s.current != null ? s.current : begin(), null);
    }

    /** Past conversations, newest first. */
    public synchronized List<Map<String, Object>> past() {
        List<Map<String, Object>> out = new ArrayList<>();
        List<Past> past = state().past;
        for (int i = past.size() - 1; i >= 0; i--) {
            Past p = past.get(i);
            out.add(info(null, p));
        }
        return out;
    }

    /** The messages of one conversation, current or ended, oldest first; null when there is no such conversation. */
    public synchronized Map<String, Object> conversation(long id) {
        State s = state();
        if (s.current != null && s.current.id == id) {
            Map<String, Object> m = info(s.current, null);
            m.put("entries", said(s.current.after, Long.MAX_VALUE, SAID));
            return m;
        }
        for (Past p : s.past) {
            if (p.id == id) {
                Map<String, Object> m = info(null, p);
                m.put("entries", said(p.after, p.upto, SAID));
                return m;
            }
        }
        return null;
    }

    /**
     * The messages of the current conversation that come after entry {@code since} (0: all of it), oldest first, only
     * what is said (message, question, answer). Nothing is cut: Claude is given the whole conversation.
     */
    public synchronized List<Map<String, Object>> talkSince(long since) {
        Conv c = state().current != null ? state.current : begin();
        return said(Math.max(c.after, since), Long.MAX_VALUE, TALK);
    }

    // --- the lookup run's Claude session --------------------------------------------------------------------------

    /** The session the next lookup of this conversation uses: the first one starts it, every later one resumes it. */
    public synchronized LookupSession lookupSession() {
        Conv c = state().current != null ? state.current : begin();
        return new LookupSession(c.claude, c.claudeUsed, c.claudeUsed ? c.seen : 0, c.id);
    }

    /** The id of the current conversation (the one the next lookup or idea run belongs to). */
    public synchronized long currentId() {
        return (state().current != null ? state.current : begin()).id;
    }

    /** The lookup ran in {@code session} and had been told every entry up to {@code seen}. */
    public synchronized void lookupDone(String session, long seen) {
        Conv c = state().current;
        if (c != null && c.claude.equals(session)) {
            c.claudeUsed = true;
            c.seen = Math.max(c.seen, seen);
            save();
        }
    }

    /** The session could not be resumed (it is gone): the conversation gets a new one, started from the whole transcript. */
    public synchronized LookupSession lookupLost(String session) {
        Conv c = state().current != null ? state.current : begin();
        if (c.claude.equals(session)) {
            c.claude = UUID.randomUUID().toString();
            c.claudeUsed = false;
            c.seen = 0;
            save();
        }
        return new LookupSession(c.claude, false, 0, c.id);
    }

    /** Newest entry id, for the caller that wants to say how far a run was told. */
    public long lastId() {
        return backing.lastId();
    }

    // --- internals ------------------------------------------------------------------------------------------------

    private State state() {
        if (state == null) {
            State loaded = null;
            try {
                String raw = backing.get(STATE_KEY);
                if (raw != null && !raw.isBlank()) {
                    loaded = JSON.readValue(raw, State.class);
                }
            } catch (RuntimeException e) {
                if (e instanceof ConversationDb.Unavailable) {
                    throw e;
                }
                LOG.warn("conversation: the saved conversations could not be read, starting fresh: {}", e.toString());
            }
            state = loaded != null ? loaded : new State();
        }
        return state;
    }

    private void save() {
        backing.put(STATE_KEY, JSON.writeValueAsString(state));
    }

    private String iso(long ms) {
        return Instant.ofEpochMilli(ms).atOffset(ZoneOffset.UTC).format(TIME);
    }

    private Conv begin() {
        Conv c = new Conv();
        c.id = state.nextId++;
        c.lastMs = clock.millis();
        c.started = iso(c.lastMs);
        c.after = backing.lastId();
        c.claude = UUID.randomUUID().toString();
        state.current = c;
        save();
        return c;
    }

    /** Ends the current conversation (kept and announced when anything was said in it) and begins a fresh one. */
    private void rotate(String reason) {
        Conv c = state.current;
        Ended ended = null;
        if (c != null) {
            for (java.util.function.LongConsumer h : endHooks) {
                try {
                    h.accept(c.id);
                } catch (RuntimeException e) {
                    LOG.error("conversation {} ended, but an end hook failed", c.id, e);
                }
            }
        }
        if (c != null && c.messages > 0) {
            Past p = new Past();
            p.id = c.id;
            p.started = c.started;
            p.ended = iso(clock.millis());
            p.reason = reason;
            p.after = c.after;
            p.upto = backing.lastId();
            p.messages = c.messages;
            state.past.add(p);
            ended = new Ended(p.id, p.started, p.ended, reason, said(p.after, p.upto, SAID));
        }
        begin();
        if (ended != null) {
            for (Listener l : listeners) {
                try {
                    l.ended(ended);
                } catch (RuntimeException e) {
                    LOG.warn("conversation {} ended, but a listener failed: {}", ended.id(), e.toString());
                }
            }
        }
    }

    private Map<String, Object> info(Conv c, Past p) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (c != null) {
            m.put("id", c.id);
            m.put("started", c.started);
            m.put("last", iso(c.lastMs));
            m.put("messages", c.messages);
            m.put("current", true);
        } else {
            m.put("id", p.id);
            m.put("started", p.started);
            m.put("ended", p.ended);
            m.put("reason", p.reason);
            m.put("messages", p.messages);
            m.put("current", false);
        }
        return m;
    }

    /** Entries of the kinds in {@code kinds} with {@code after < id <= upto}, oldest first, read in pages. */
    private List<Map<String, Object>> said(long after, long upto, Set<String> kinds) {
        List<Map<String, Object>> out = new ArrayList<>();
        long cursor = after;
        while (true) {
            List<Map<String, Object>> page = backing.read(cursor, 1000);
            if (page.isEmpty()) {
                return out;
            }
            for (Map<String, Object> e : page) {
                long id = ((Number) e.get("id")).longValue();
                if (id > upto) {
                    return out;
                }
                if (kinds.contains(String.valueOf(e.get("kind")))) {
                    out.add(e);
                }
                cursor = id;
            }
        }
    }
}
