package dev.homelab.inbox.door;

import dev.homelab.inbox.core.CoreSettings;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.core.Task;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** The tasks of a chat client: start one, retry one, answer its question, and what runs, waits and is queued. */
class ClientTasks {

    private final ClientAccess access;
    private final DailyCap cap;
    private final ConversationNotes notes;
    private final ChatBox box;
    private final DoorSettings settings;
    private final Object startLock = new Object();
    private volatile WorkGate gate;

    ClientTasks(ClientAccess access, DailyCap cap, ConversationNotes notes, ChatBox box, DoorSettings settings) {
        this.access = access;
        this.cap = cap;
        this.notes = notes;
        this.box = box;
        this.settings = settings;
    }

    void attach(WorkGate g) {
        this.gate = g;
    }

    /** A task from a client: the same row, queue, limits and PR as a task from the page, marked with where it came from. */
    Result start(String client, String repo, String text) {
        Result refused = access.refused(client, "start_task");
        if (refused != null) {
            return refused;
        }
        repo = Texts.strip(repo);
        text = Texts.strip(text);
        if ((!box.repos().get().contains(repo) && !repo.equals(CoreSettings.AUTO)) || text.isEmpty()) {
            return Result.error(400, "give a repo from the list (or 'auto') and a task text");
        }
        long tid;
        synchronized (startLock) { // check and insert together, so two commands cannot both slip under the cap
            String why = cap.reason(client);
            if (why != null) {
                notes.note("system", "inbox", "notification", why, null, null);
                return Result.error(429, why);
            }
            tid = box.tasks().newTask(repo, text, client);
        }
        notes.note("chris", client, "message", "[" + repo + "] " + text, settings.pageUrl(tid), "task:" + tid);
        WorkGate g = gate;
        if (g != null && ChatActions.KITT_ASSIST.equals(client)) {
            g.linkTask(tid); // the conversation this task came from, so its result can be posted back there (H-041)
        }
        return Result.of(200, "task", tid, "url", settings.pageUrl(tid));
    }

    /** An offer of an announcement (H-035): a task that failed, capped or was refused goes back in the queue, as Retry on the page. */
    Result retry(String client, long taskId) {
        Result refused = access.refused(client, "start_task");
        if (refused != null) {
            return refused;
        }
        Task t = box.tasks().get(taskId).orElse(null);
        if (t == null) {
            return Result.error(404, "no such task");
        }
        if (!Set.of("failed", "capped", "refused").contains(t.status())) {
            return Result.error(409, "task " + t.id() + " is " + t.status() + ", not failed");
        }
        box.taskActions().retry(t, "");
        notes.note("chris", client, "message", "Retry task " + t.id(), settings.pageUrl(t.id()), "task:" + t.id());
        return Result.of(200, "task", t.id(), "url", settings.pageUrl(t.id()));
    }

    /** A reply to a question from Claude (or a reaction to its answer): continues the task as the page does. */
    Result answer(String client, String taskId, String text) {
        Result refused = access.refused(client, "answer");
        if (refused != null) {
            return refused;
        }
        Task t = null;
        if (Texts.digits(taskId) && taskId.length() < 18) {
            t = box.tasks().get(Long.parseLong(taskId)).orElse(null);
        }
        if (t == null) {
            return Result.error(404, "no such task");
        }
        if (!box.taskActions().answer(t, text, client)) {
            return Result.error(409, "task " + t.id() + " is not waiting for an answer");
        }
        return Result.of(200, "task", t.id(), "url", settings.pageUrl(t.id()));
    }

    /** What is running, waiting for Chris and queued, oldest first. */
    Result state(String client) {
        Result refused = access.refused(client, "read");
        if (refused != null) {
            return refused;
        }
        List<Object> ordered = new ArrayList<>();
        for (Task t : box.tasks().withStatus("queued", "running", "waiting")) {
            ordered.add(Result.of(0, "id", t.id(), "status", t.status(), "repo", t.repo(), "what",
                    Texts.firstLine(t.str("text")), "source", t.str("source"), "url", settings.pageUrl(t.id())).body());
        }
        return Result.of(200, "tasks", ordered);
    }
}
