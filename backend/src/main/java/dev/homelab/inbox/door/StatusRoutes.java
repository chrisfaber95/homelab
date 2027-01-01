package dev.homelab.inbox.door;

import dev.homelab.inbox.conversation.ConversationSessions;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.voice.VoiceSettings;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** What kitt reads first: whether it is switched on and what it may do; and the box's health checks. */
class StatusRoutes implements DoorArea {

    private static final Map<String, String> WORD = Map.of("OK", "ok", "WARN", "warn", "FAIL", "fail");
    private static final Logger LOG = LoggerFactory.getLogger(KittDoor.class);

    private final KittAccess access;
    private final ConversationStore conversation;
    private final Ports.Health health;
    private volatile KittStreams streams;
    private volatile ConversationSessions sessions;
    private volatile VoiceSettings voice;

    StatusRoutes(KittAccess access, ConversationStore conversation, Ports.Health health) {
        this.access = access;
        this.conversation = conversation;
        this.health = health;
    }

    void attach(KittStreams s) {
        this.streams = s;
    }

    void attach(ConversationSessions s) {
        this.sessions = s;
    }

    void attach(VoiceSettings v) {
        this.voice = v;
    }

    @Override
    public List<Route<Call.Handler>> routes() {
        return List.of(Route.get("/api/clients/kitt", c -> client()), Route.get("/api/health", c -> checks()));
    }

    /** Needs no permission: it says which ones there are. */
    Result client() {
        Result r = Result.of(200, "enabled", conversation.switchOn(KittAccess.CLIENT), "permissions", access.permissions());
        if (streams != null) {
            r.body().put("streams", streams.open());  // open event streams of kitt, for the box's own check
        }
        if (sessions != null) {
            try {
                r.body().put("conversation", sessions.current());  // id and start time of the current conversation
            } catch (RuntimeException e) {
                LOG.warn("kitt door: the current conversation could not be read: {}", e.toString());
            }
        }
        if (voice != null) {
            r.body().put("voice", voice.state());  // enabled and the chosen voice: kitt hides the mic when it is off
        }
        return r;
    }

    private Result checks() {
        return access.with("read", () -> {
            List<Object> out = new ArrayList<>();
            new TreeMap<>(health.checks()).forEach((n, c) -> out.add(Result.of(0, "name", n, "status",
                    WORD.getOrDefault(String.valueOf(c.get("status")), "warn"), "text",
                    c.get("text") == null ? "" : c.get("text").toString()).body()));
            return Result.of(200, "checks", out).body();
        });
    }
}
