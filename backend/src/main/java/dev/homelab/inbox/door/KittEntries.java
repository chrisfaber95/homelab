package dev.homelab.inbox.door;

import dev.homelab.inbox.work.WorkingSessions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** A conversation entry in kitt's own shape; {@code gate} has the merge behind an entry (null while that is not wired). */
record KittEntries(Supplier<WorkGate> gate) {

    private static final Set<String> KINDS =
            Set.of("question", "task", "answer", "notification", "approval_request", "approval");

    /** A conversation entry as kitt shows it: Chris's messages are a question or a task, an unknown client is the box. */
    Map<String, Object> of(Map<String, Object> e) {
        String kind = String.valueOf(e.get("kind"));
        if (kind.equals("message")) {
            String ref = e.get("ref") == null ? "" : e.get("ref").toString();
            kind = ref.startsWith("task:") || ref.startsWith("job:") ? "task" : "question";
        }
        if (!KINDS.contains(kind)) {
            kind = "notification";
        }
        String client = String.valueOf(e.get("client"));
        if (!List.of("discord", "kitt", "page").contains(client)) {
            client = "box";
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", e.get("id"));
        out.put("at", e.get("time"));
        out.put("author", e.get("author"));
        out.put("client", client);
        out.put("kind", kind);
        out.put("text", e.get("text"));
        if (e.get("ref") instanceof String ref && ref.startsWith("merge:") && gate.get() != null && Texts.digits(ref.substring(6))) {
            out.put("merge", gate.get().find(Long.parseLong(ref.substring(6)))); // the confirmation behind this entry and its state (H-041)
        }
        if ("voice".equals(e.get("ref"))) {
            out.put("spoken", true);  // the transcript of a voice turn (H-033)
        }
        if (WorkingSessions.PROGRESS.equals(e.get("ref"))) {
            out.put("progress", true);  // one tool call of a working session (H-041): not the answer, not spoken, not for Discord
        }
        return out;
    }
}
