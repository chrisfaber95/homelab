package dev.homelab.inbox.door;

import dev.homelab.inbox.conversation.ConversationSessions;
import dev.homelab.inbox.conversation.ConversationStore;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The conversation in kitt: reading and sending (H-018), and the continued conversations (H-037). */
class ConversationRoutes implements DoorArea {

    private final KittAccess access;
    private final DoorTalk talk;
    private final ConversationStore conversation;
    private final KittEntries entries;
    private final KittQuestions questions;
    private volatile ConversationSessions sessions;

    ConversationRoutes(KittAccess access, DoorTalk talk, KittEntries entries, KittQuestions questions) {
        this.access = access;
        this.talk = talk;
        this.conversation = talk.conversation();
        this.entries = entries;
        this.questions = questions;
    }

    void attach(ConversationSessions s) {
        this.sessions = s;
    }

    @Override
    public List<Route<Call.Handler>> routes() {
        return List.of(
                Route.get("/api/conversation", c -> read(c.number("after"))),
                Route.post("/api/conversation", c -> send(c.text("kind"), c.text("text"), c.text("tab"))),
                Route.post("/api/work/message", c -> send("question", c.text("text"), c.text("tab"))),
                Route.get("/api/conversations", c -> list()),
                Route.post("/api/conversations/new", c -> startNew()),
                Route.get("/api/conversations/{id}", c -> one(Long.parseLong(c.part(0))), "[0-9]{1,18}"));
    }

    Result read(long after) {
        Result r = access.need("read");
        if (r != null) {
            return r;
        }
        List<Map<String, Object>> read = conversation.read(after, 200);
        List<Object> shown = new ArrayList<>();
        read.forEach(e -> shown.add(entries.of(e)));
        Object cursor = read.isEmpty() ? (Object) after : read.get(read.size() - 1).get("id");
        return Result.of(200, "entries", shown, "cursor", cursor);
    }

    /**
     * A question or task typed in kitt. A question is stored and answered in the background; a task is queued exactly as a
     * task from Discord (same queue, cap and PR), with source kitt. {@code tab}: the kitt tab that typed it, the same as
     * {@code ?tab=} of its chat stream.
     */
    Result send(String kind, String text, String tab) {
        text = Texts.strip(text);
        if (kind == null || !(kind.equals("question") || kind.equals("task")) || text.isEmpty()) {
            return Result.error(400, "send a question or a task with a text");
        }
        if (kind.equals("task")) {
            Result r = talk.chat().startTask(KittAccess.CLIENT, "auto", text);
            if (r.status() != 200) {
                return r;
            }
            List<Map<String, Object>> all = conversation.read(0, 1000);
            Map<String, Object> found = null;
            for (Map<String, Object> e : all.subList(Math.max(0, all.size() - 50), all.size())) {
                if (("task:" + r.get("task")).equals(e.get("ref"))) {
                    found = e;
                }
            }
            return found != null ? Result.of(200, "entry", entries.of(found))
                    : Result.error(502, "the task started but is not in the thread");
        }
        Result r = access.need("ask");
        if (r != null) {
            return r;
        }
        Map<String, Object> e = conversation.append("chris", KittAccess.CLIENT, "question", text, null, null);
        String question = text;
        talk.background().execute(() -> questions.answer(question, tab));
        return Result.of(200, "entry", entries.of(e));
    }

    /** The current conversation with its start time, the ended ones newest first, and the idle setting. */
    private Result list() {
        ConversationSessions s = sessions;
        return s == null ? null : access.with("read", () -> Result.of(200, "current", s.current(),
                "past", new ArrayList<Object>(s.past()), "idle_minutes", s.idleMinutes()).body());
    }

    /** The New conversation control: the next message has no earlier context. */
    private Result startNew() {
        ConversationSessions s = sessions;
        return s == null ? null : access.with("write", () -> Result.of(200, "current", s.startNew()).body());
    }

    /** One conversation's messages, ended or current. */
    private Result one(long id) {
        if (sessions == null) {
            return null;
        }
        Result r = access.need("read");
        if (r != null) {
            return r;
        }
        Map<String, Object> found = sessions.conversation(id);
        return found == null ? Result.error(404, "no such conversation") : new Result(200, new LinkedHashMap<>(found));
    }
}
