package dev.homelab.inbox.work;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/** What a working session puts in the conversation: one progress line per tool call, and the answers. */
final class WorkTalk {

    private static final Logger LOG = LoggerFactory.getLogger(WorkingSessions.class);
    private static final int PROGRESS_MAX = 240;
    private static final String[] WORKS_ON = {"command", "file_path", "pattern", "url", "query", "description", "path", "prompt"};

    private final ConversationNotes notes;

    WorkTalk(ConversationNotes notes) {
        this.notes = notes;
    }

    /** The tool calls of an {@code assistant} event. */
    void progress(long conv, JsonNode event) {
        for (JsonNode block : event.path("message").path("content")) {
            if ("tool_use".equals(block.path("type").asString(""))) {
                String line = describe(block.path("name").asString("tool"), block.path("input"));
                try {
                    notes.note("box", "kitt", "notification", ConversationStore.scrub(line), null, WorkingSessions.PROGRESS);
                } catch (RuntimeException e) {
                    LOG.error("kitt work {}: a progress line could not be stored", conv, e);
                }
            }
        }
    }

    /** One line for a tool call: the command, file or pattern it works on, short. */
    private static String describe(String tool, JsonNode input) {
        String what = "";
        for (String key : WORKS_ON) {
            String v = input.path(key).asString("");
            if (!v.isBlank()) {
                what = v;
                break;
            }
        }
        if (what.isEmpty() && !input.isMissingNode()) {
            what = input.toString();
        }
        what = what.strip().replaceAll("\\s+", " ");
        String line = what.isEmpty() ? tool : tool + ": " + what;
        return line.length() > PROGRESS_MAX ? line.substring(0, PROGRESS_MAX) + "…" : line;
    }

    void say(long conv, String text) {
        try {
            notes.note("box", "kitt", "answer", text, null, WorkingSessions.ANSWER_REF);
        } catch (RuntimeException e) {
            LOG.error("kitt work {}: the answer could not be stored", conv, e);
        }
    }
}
