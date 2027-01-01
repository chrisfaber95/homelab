package dev.homelab.inbox.core;

import java.util.Set;

/** What the form and the buttons of the task pages do. An action that does not apply now does nothing. */
final class TaskPageActions {

    private static final Set<String> RETRYABLE = Set.of("failed", "cancelled", "capped", "refused");

    private final TaskStore store;
    private final TaskActions actions;
    private final FollowupChain chain;
    private final Telling telling;

    TaskPageActions(TaskStore store, TaskActions actions, FollowupChain chain, Telling telling) {
        this.store = store;
        this.actions = actions;
        this.chain = chain;
        this.telling = telling;
    }

    /** A new task from the page form, noted in the conversation; its id. */
    long create(String repo, String text) {
        long id = store.newTask(repo, text, null);
        telling.notes().note("chris", "page", "message", "[" + repo + "] " + text, telling.taskUrl(id), "task:" + id);
        return id;
    }

    void answer(Task t, String text) {
        actions.answer(t, text, null);
    }

    void accept(Task t) {
        chain.acceptTask(t);
    }

    void retry(Task t, String note) {
        if (RETRYABLE.contains(t.status()) && !t.repo().equals(CoreSettings.AUTO) && !t.repo().equals(CoreSettings.BRIEF)
                && chain.blockedBy(t).isEmpty()) {
            actions.retry(t, note);
        }
    }

    /** A build without me becomes an ordinary one: the user merges the rest. */
    void attended(Task t, String who) {
        if (t.repo().equals(CoreSettings.BRIEF) && t.num("unattended") != 0) {
            store.update(t.id(), TaskStore.fields("unattended", 0));
            telling.log().line("t" + t.id(), "info", "build without me stopped by " + who + ": you merge the rest");
        }
    }

    void cancel(Task t) {
        if (isLive(t)) {
            actions.cancel(t);
        } else if (t.status().equals("routed") && !t.has("ended")) { // the whole message: every child that is not done yet
            store.children(t.id()).stream().filter(TaskPageActions::isLive).forEach(actions::cancel);
            store.update(t.id(), TaskStore.fields("status", "cancelled", "ended", store.now()));
        }
    }

    private static boolean isLive(Task t) {
        return Scheduler.ACTIVE.contains(t.status()) || t.status().equals("waiting");
    }
}
