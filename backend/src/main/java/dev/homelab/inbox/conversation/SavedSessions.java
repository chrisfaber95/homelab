package dev.homelab.inbox.conversation;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

/** The conversations as they are saved: one JSON value in {@code kv} ({@value ConversationSessions#STATE_KEY}). */
final class SavedSessions {

    private static final Logger LOG = LoggerFactory.getLogger(SavedSessions.class);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public static final class Conv {
        public long id;
        public String started;
        public long lastMs;
        public long after;
        public int messages;
        public String claude;
        public boolean claudeUsed;
        public long seen;

        Map<String, Object> info() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("started", started);
            m.put("last", iso(lastMs));
            m.put("messages", messages);
            m.put("current", true);
            return m;
        }
    }

    public static final class Past {
        public long id;
        public String started;
        public String ended;
        public String reason;
        public long after;
        public long upto;
        public int messages;

        Map<String, Object> info() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("started", started);
            m.put("ended", ended);
            m.put("reason", reason);
            m.put("messages", messages);
            m.put("current", false);
            return m;
        }
    }

    public static final class State {
        public long nextId = 1;
        public Conv current;
        public List<Past> past = new ArrayList<>();
    }

    private final ConversationSessions.Backing backing;

    SavedSessions(ConversationSessions.Backing backing) {
        this.backing = backing;
    }

    /** What was saved; a value that cannot be read starts fresh, a database that is down is the caller's problem. */
    State load() {
        try {
            String raw = backing.get(ConversationSessions.STATE_KEY);
            State loaded = raw == null || raw.isBlank() ? null : JSON.readValue(raw, State.class);
            return loaded != null ? loaded : new State();
        } catch (ConversationDb.Unavailable e) {
            throw e;
        } catch (RuntimeException e) {
            LOG.warn("conversation: the saved conversations could not be read, starting fresh: {}", e.toString());
            return new State();
        }
    }

    void save(State state) {
        backing.put(ConversationSessions.STATE_KEY, JSON.writeValueAsString(state));
    }

    static String iso(long ms) {
        return Instant.ofEpochMilli(ms).atOffset(ZoneOffset.UTC).format(TIME);
    }
}
