package dev.homelab.inbox.voice;

import dev.homelab.inbox.conversation.ConversationSessions;
import dev.homelab.inbox.conversation.ConversationStore;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The one conversation as text for a prompt; always empty without {@link ConversationSessions} (each question is then a fresh one). */
final class TalkSoFar {

    private static final Logger LOG = LoggerFactory.getLogger(TalkSoFar.class);

    private final ConversationSessions sessions;

    TalkSoFar(ConversationSessions sessions) {
        this.sessions = sessions;
    }

    /** Everything said before the question {@code asking}. */
    String before(String asking) {
        return since(0, asking);
    }

    /** What was said after entry {@code since} and before the question {@code asking}. */
    String since(long since, String asking) {
        return sessions == null ? "" : lines(talk(since), asking);
    }

    /** The last few messages before {@code asking}, each cut short: enough to tell what "that" refers to. */
    String justBefore(String asking) {
        return sessions == null ? "" : lines(recent(talk(0)), asking);
    }

    /** The id of the conversation an idea run belongs to, for its record; null without conversation sessions. */
    String conversationId() {
        return sessions == null ? null : String.valueOf(sessions.currentId());
    }

    /** The conversation's messages after entry {@code since}; none when the store cannot be read (the question is answered without them). */
    private List<Map<String, Object>> talk(long since) {
        try {
            return sessions.talkSince(since);
        } catch (RuntimeException e) {
            LOG.warn("kitt: the conversation so far could not be read: {}", e.toString());
            return List.of();
        }
    }

    private static List<Map<String, Object>> recent(List<Map<String, Object>> all) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> e : all.subList(Math.max(0, all.size() - 12), all.size())) {
            Map<String, Object> c = new HashMap<>(e);
            String t = String.valueOf(e.get("text"));
            c.put("text", t.length() > 400 ? t.substring(0, 400) + "\u2026" : t);
            out.add(c);
        }
        return out;
    }

    /**
     * The messages as lines, oldest first and none cut, without the question being asked now (the last entry when it
     * is Chris's and says the same). Empty when nothing was said before it.
     */
    private static String lines(List<Map<String, Object>> entries, String asking) {
        List<Map<String, Object>> said = new ArrayList<>(entries);
        if (!said.isEmpty()) {
            Map<String, Object> last = said.get(said.size() - 1);
            if ("chris".equals(last.get("author"))
                    && ConversationStore.scrub(asking).strip().equals(String.valueOf(last.get("text")).strip())) {
                said.remove(said.size() - 1);
            }
        }
        StringBuilder b = new StringBuilder();
        for (Map<String, Object> e : said) {
            String who = "chris".equals(e.get("author")) ? "Chris (" + e.get("client") + ")" : "Kitt";
            if (isIdeaResult(e)) {
                who = "Kitt (idea run result)";
            }
            b.append(who).append(": ").append(String.valueOf(e.get("text")).strip()).append('\n');
        }
        return b.toString();
    }

    /** The entry {@code IdeaDelivery} wrote: the full result of an idea run. */
    private static boolean isIdeaResult(Map<String, Object> e) {
        return String.valueOf(e.get("ref")).startsWith("idea:");
    }
}
