package dev.homelab.inbox.door;

import dev.homelab.inbox.conversation.ConversationStore;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * {@code /api/chat/stream}: the conversation's entries, the working session's state (H-041), the idea run's state
 * (H-038) and the steps of a voice turn.
 */
final class ChatStream extends KittStream {

    private final KittDoor door;
    private final ConversationStore conversation;
    /** The kitt tab that opened it ({@code ?tab=}, H-037): typed answers are spoken in that tab only. */
    private final String tab;
    private long next;
    /** The states last sent ({@code working}, {@code idea}), as JSON: an update goes out only when one changed. */
    private final Map<String, String> sent = new HashMap<>();

    ChatStream(Wire wire, KittDoor door, ConversationStore conversation, String tab) {
        super("chat", wire);
        this.door = door;
        this.conversation = conversation;
        this.tab = tab == null || tab.isBlank() ? null : tab.strip();
        this.next = Math.max(0, conversation.lastId() - RECENT);
    }

    @Override
    void begin(Executor sender) {
        sender.execute(() -> first(this::snapshot));
    }

    boolean of(String aTab) {
        return aTab.equals(tab);
    }

    private void snapshot() {
        Result r = door.readConversation(next);
        if (r.status() == 200) {  // a reconnect gets the states again here
            addState(r.body(), "working", door.working());
            addState(r.body(), "idea", door.idea());
        }
        event("snapshot", null, r.body());
        if (r.get("cursor") instanceof Number n) {
            next = n.longValue();
        }
    }

    /** {@code state} is null when that part is not wired: then there is no field. */
    private void addState(Map<String, Object> snapshot, String field, Map<String, Object> state) {
        if (state != null) {
            snapshot.put(field, state);
            sent.put(field, text(state));
        }
    }

    /** Switched off: the entries wait in the store; the next entry after the switch is on brings them. */
    private boolean mayRead() {
        return live() && door.need("read") == null;
    }

    void entries() {
        if (!mayRead()) {
            return;
        }
        guarded(() -> {
            if (sendEntries()) {
                // an entry often comes with a new state ("Paused ...", the answer): check it, in order
                sendState("working", door.working());
                sendState("idea", door.idea());
            }
        });
    }

    /** False when the client is gone. */
    private boolean sendEntries() {
        while (true) {
            List<Map<String, Object>> entries = conversation.read(next, RECENT);
            for (Map<String, Object> e : entries) {
                long id = ((Number) e.get("id")).longValue();
                if (!event("update", String.valueOf(id), door.entry(e))) {
                    return false;
                }
                next = id;
            }
            if (entries.size() < RECENT) {
                return true;
            }
        }
    }

    void workChanged() {
        if (mayRead()) {
            guarded(() -> sendState("working", door.working()));
        }
    }

    void ideaChanged() {
        if (mayRead()) {
            guarded(() -> sendState("idea", door.idea()));
        }
    }

    private void sendState(String field, Map<String, Object> state) {
        if (state == null) {
            return;
        }
        String now = text(state);
        if (!now.equals(sent.get(field)) && event("update", null, Map.of(field, state))) {
            sent.put(field, now);
        }
    }

    /** One step of a voice turn (H-033); a stream without its snapshot misses it and reads the outcome in the conversation. */
    void voice(Map<String, Object> step) {
        if (live()) {
            event("voice", null, step);
        }
    }
}
