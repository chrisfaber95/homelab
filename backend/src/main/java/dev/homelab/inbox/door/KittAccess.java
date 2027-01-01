package dev.homelab.inbox.door;

import dev.homelab.inbox.conversation.Clients;
import dev.homelab.inbox.conversation.ConversationStore;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * What kitt may do (H-018): the {@code kitt} entry in config/clients.json, read on every call, and the kitt switch on the
 * homelab page. Every route asks {@link #need} first.
 */
public class KittAccess {

    static final String CLIENT = "kitt";
    /** What kitt's screens call a capability, and the permissions in clients.json it takes. All of them must be there. */
    private static final Map<String, List<String>> CAPABILITIES = capabilities();

    private static Map<String, List<String>> capabilities() {
        Map<String, List<String>> m = new LinkedHashMap<>();
        m.put("chat", List.of("read", "write", "ask"));
        m.put("jobs", List.of("read", "run_job"));
        m.put("approvals", List.of("approve"));
        m.put("usage", List.of("read"));
        m.put("logs", List.of("read"));
        m.put("sessions", List.of("read", "control_sessions"));
        return m;
    }

    private final ConversationStore conversation;
    private final Clients clients;

    public KittAccess(ConversationStore conversation, Clients clients) {
        this.conversation = conversation;
        this.clients = clients;
    }

    /** kitt's capabilities, from the permission list, and false for all of them while the switch is off. */
    Map<String, Object> permissions() {
        Set<String> have = clients.all().getOrDefault(CLIENT, Set.of());
        boolean on = conversation.switchOn(CLIENT);
        Map<String, Object> out = new LinkedHashMap<>();
        CAPABILITIES.forEach((cap, need) -> out.put(cap, on && have.containsAll(need)));
        return out;
    }

    /** Null when kitt may do this; otherwise the refusal to return (the refusal is logged by {@code allowed}). */
    Result need(String action) {
        if (conversation.allowed(CLIENT, action)) {
            return null;
        }
        String why = conversation.switchedOff(CLIENT, null);
        if (why == null) {
            why = action.equals("approve") ? "approvals from kitt are off" : "kitt may not " + action.replace('_', ' ');
        }
        return Result.error(403, why);
    }

    /** 200 with {@code body} when kitt may do {@code action}; otherwise the refusal, and {@code body} is not asked for. */
    Result with(String action, Supplier<Map<String, Object>> body) {
        Result refused = need(action);
        return refused != null ? refused : new Result(200, body.get());
    }
}
