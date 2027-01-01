package dev.homelab.inbox.door;

import dev.homelab.inbox.conversation.ConversationStore;

/** What a chat client may do (H-016): its permissions in clients.json and its switch, asked on every call. */
record ClientAccess(ConversationStore conversation) {

    /** Null when the client may do this; otherwise the refusal to return (it is logged by {@code allowed}). */
    Result refused(String client, String action) {
        if (conversation.allowed(client, action)) {
            return null;
        }
        String why = conversation.switchedOff(client, action);
        return Result.error(403, "refused: " + (why != null ? why : client + " may not " + action.replace('_', ' ')));
    }
}
