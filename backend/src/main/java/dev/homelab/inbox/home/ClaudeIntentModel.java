package dev.homelab.inbox.home;

import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.core.Effects.RouteClaude;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Claude (ANSWER_MODEL, Haiku) reading a chat message for a home command, while "Kitt uses Claude" is on
 * (docs/kitt.md, "Which model answers"). Claude runs without tools, like the router; it gets the same prompt the local
 * model gets (the ticked items and the message) and its answer goes through the same validation in {@link HomeIntent},
 * so it can choose only a ticked item and an allowed action, never an entity id or rgb value of its own.
 * <p>
 * The runner reads its prompt from {@code share/r<id>}; these ids count up from {@link #FIRST_ID}, far above the task
 * numbers and below the voice turns' ids, so they do not meet another run's folder.
 */
public class ClaudeIntentModel implements LocalModel {

    static final int FIRST_ID = 800_000;
    private static final int ID_SPAN = 99_999;
    static final String JSON_ONLY = "\n\nReply with the JSON object only: no other text, no code fence.";

    private final RouteClaude claude;
    private final AtomicInteger next = new AtomicInteger();

    public ClaudeIntentModel(RouteClaude claude) {
        this.claude = claude;
    }

    @Override
    public String completeJson(String system, String user) throws IOException {
        long id = FIRST_ID + Math.floorMod(next.getAndIncrement(), ID_SPAN);
        RouteAnswer a = claude.answer(id, system + JSON_ONLY, user);
        if (a == null || a.error() || a.text() == null || a.text().isBlank()) {
            throw new IOException("Claude gave no answer" + (a == null ? "" : ": " + a.stderr()));
        }
        return jsonObject(a.text());
    }

    /** The JSON object in Claude's text: from the first '{' to the last '}', so a code fence around it does not matter. */
    static String jsonObject(String text) {
        int from = text.indexOf('{');
        int to = text.lastIndexOf('}');
        return from >= 0 && to > from ? text.substring(from, to + 1) : text.strip();
    }
}
