package dev.homelab.inbox.core;

import dev.homelab.inbox.core.Effects.Followups;
import dev.homelab.inbox.core.Effects.RoundRunner;
import dev.homelab.inbox.core.Effects.WorkingCopies;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * What the user (or a chat client) does to a task: answer, cancel, retry or continue. Ports {@code answer_task},
 * {@code cancel_task} and {@code retry_task} of {@code queue.py}. The side effects go through {@link Effects}.
 */
public class TaskActions {

    static final String LEARN_HINT = "If any of this is a correction that holds for later tasks too, save it as a "
            + "preference (MEMORY: preference ...).";
    static final Map<String, String> STATUS_NL = Map.ofEntries(Map.entry("queued", "queued"),
            Map.entry("running", "running"), Map.entry("waiting", "waiting for you"), Map.entry("pr_open", "PR open"),
            Map.entry("answered", "answered"), Map.entry("capped", "stopped at a limit"),
            Map.entry("cancelled", "cancelled"), Map.entry("failed", "failed"), Map.entry("refused", "refused"),
            Map.entry("merged", "merged"), Map.entry("closed", "PR closed"), Map.entry("routed", "routed"));
    private static final int TEXT_LIMIT = 8000;

    private final TaskStore store;
    private final RoundRunner runner;
    private final WorkingCopies copies;
    private final Followups followups;
    private final Telling telling;
    private final Cancellations cancellations;
    private final Executor background;

    public TaskActions(TaskStore store, RoundRunner runner, WorkingCopies copies, Followups followups, Telling telling,
                       Cancellations cancellations, Executor background) {
        this.store = store;
        this.runner = runner;
        this.copies = copies;
        this.followups = followups;
        this.telling = telling;
        this.cancellations = cancellations;
        this.background = background;
    }

    static String label(Task t) {
        return t.has("job") ? "Job " + t.str("job") : "Inbox " + t.id();
    }

    /** Continue a task with the user's reply: an answer to a question (waiting) or a reaction to an answer (answered). */
    public boolean answer(Task t, String text, String source) {
        text = text == null ? "" : text.strip();
        if (text.isEmpty() || !(t.status().equals("waiting") || t.status().equals("answered"))
                || (t.status().equals("answered") && t.has("job"))) {
            return false;
        }
        String reply = text.length() > TEXT_LIMIT ? text.substring(0, TEXT_LIMIT) : text;
        telling.notes().note("chris", source == null ? "page" : source, "message", text, telling.taskUrl(t.id()), "task:" + t.id());
        if (t.status().equals("waiting")) {
            store.update(t.id(), TaskStore.fields("status", "queued", "answer", null, "pending_input",
                    "The user's answer to your question:\n\n" + reply + "\n\nGo on with the task. Don't ask another "
                            + "question; where needed, make a reasonable assumption and name it. " + LEARN_HINT,
                    "mem_source", "your answer in " + label(t).toLowerCase(), "mem_link", telling.taskUrl(t.id())));
        } else {
            // A follow-up on an answer: same session, new working copy.
            store.update(t.id(), TaskStore.fields("status", "queued", "question", t.str("answer"), "answer", null,
                    "ended", null, "reprepare", 1, "pending_input",
                    "The user's reply to your answer:\n\n" + reply + "\n\nGo on with the task. Where needed, make a "
                            + "reasonable assumption and name it. " + LEARN_HINT,
                    "mem_source", "your reply in " + label(t).toLowerCase(), "mem_link", telling.taskUrl(t.id())));
        }
        return true;
    }

    /** A running task is stopped (its round ends as "cancelled"); any other task is cancelled right away. */
    public synchronized void cancel(Task t) {
        if (t.status().equals("running")) {
            cancellations.request(t.id());
            background.execute(() -> runner.stop(t.id()));
        } else {
            store.update(t.id(), TaskStore.fields("status", "cancelled", "ended", store.now()));
            if (t.status().equals("waiting") && !t.has("pr_number")) {
                background.execute(() -> copies.cleanup(t.id()));
            }
        }
    }

    /** Retry on the page ("Continue" for a capped task): the task goes back in the queue. */
    public void retry(Task t, String note) {
        note = note == null ? "" : note.strip();
        note = note.length() > TEXT_LIMIT ? note.substring(0, TEXT_LIMIT) : note;
        String extra = note.isEmpty() ? "" : "\n\nNote from the user with this retry:\n\n" + note;
        if (t.status().equals("refused")) {
            extra = "\n\nYou refused it earlier with this reason:\n\n" + (t.has("summary") ? t.str("summary") : "(none given)")
                    + "\n\nDon't refuse again for the same reason unless the user's note or the task gives you a new one."
                    + extra;
        }
        if (t.num("rounds") > 0) {
            boolean fresh = !copies.has(t.id());
            String why = t.has("note") ? t.str("note") : STATUS_NL.get(t.status());
            String hint;
            if (!fresh) {
                hint = Recovery.CONTINUE_HINT;
            } else if (copies.pushed(t)) {
                hint = "Your working copy was cleaned up and rebuilt from your commits on inbox/" + t.id()
                        + ": uncommitted work is gone. " + Recovery.CONTINUE_HINT;
            } else {
                hint = "Your working copy was cleaned up: this is a fresh copy of main on inbox/" + t.id() + ", so work "
                        + "from earlier rounds that isn't on main is gone. Do the task again and end with DONE: (or "
                        + "QUESTION:/REFUSED:).";
            }
            store.update(t.id(), TaskStore.fields("status", "queued", "ended", null, "note", null, "restarts", 0,
                    "accepted", 0, "reprepare", fresh ? 1 : 0,
                    "summary", t.status().equals("refused") ? null : t.str("summary"),
                    "pending_input", "This task stopped before it was finished (" + why + ") and the user asked to "
                            + (t.status().equals("capped") ? "continue" : "retry") + " it. " + hint + extra));
        } else {
            // never started: its first round reads the task text, not pending_input
            store.update(t.id(), TaskStore.fields("status", "queued", "ended", null, "note", null, "accepted", 0,
                    "text", t.str("text") + extra));
        }
        telling.log().line("t" + t.id(), "info", "retried on the page: back in the queue");
        followups.revive(t);
    }
}
