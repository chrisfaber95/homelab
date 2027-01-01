package dev.homelab.inbox.core;

import static dev.homelab.inbox.core.GitHubPoller.text;

import dev.homelab.inbox.core.Effects.Pushes;
import dev.homelab.inbox.core.Effects.Repos;
import dev.homelab.inbox.core.Effects.Result;
import dev.homelab.inbox.core.Effects.TaskCommands;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/** What the inbox does with a task's PR that conflicts with main. */
public final class MainConflicts {

    private static final Logger log = LoggerFactory.getLogger(MainConflicts.class);

    private final TaskStore store;
    private final Repos repos;
    private final TaskCommands commands;
    private final Pushes pushes;
    private final Telling telling;
    private final int rounds;
    private final Map<String, ReentrantLock> repoLocks = new ConcurrentHashMap<>();

    /** {@code rounds}: how often a task gets its conflicts back before they are the user's ({@code CONFLICT_ROUNDS}). */
    public MainConflicts(TaskStore store, Repos repos, TaskCommands commands, Pushes pushes, Telling telling,
                         int rounds) {
        this.store = store;
        this.repos = repos;
        this.commands = commands;
        this.pushes = pushes;
        this.telling = telling;
        this.rounds = rounds;
    }

    /**
     * The PR conflicts with main: merge main into the task's branch. A clean merge is pushed right away; conflicts send
     * the task back to its own session with the conflicted files, at most {@code CONFLICT_ROUNDS} times.
     */
    void handle(Task t, String slug, JsonNode pr) {
        String sha = text(pr.path("head"), "sha");
        if (sha != null && sha.equals(t.str("conflict_sha"))) {
            return; // this head was already handled (or handed to you)
        }
        store.update(t.id(), TaskStore.fields("conflict_sha", sha));
        int number = t.num("pr_number");
        if (t.num("conflicts") >= rounds) {
            telling.log().line("t" + t.id(), "info", "PR #" + number + " still conflicts after " + rounds + " conflict round(s)");
            tellUser(t, "Still conflicting after " + rounds + " automatic round(s): resolve it yourself.");
            return;
        }
        List<String> files;
        try {
            files = mergeMain(t, slug);
        } catch (RuntimeException e) {
            log.warn("task {}: conflict: {}", t.id(), e.toString());
            tellUser(t, "Couldn't merge main into the branch (" + e.getMessage() + "): resolve it yourself.");
            return;
        }
        if (files == null) {
            telling.log().line("t" + t.id(), "info", "PR #" + number + ": merged main into inbox/" + t.id() + ", no conflicts");
            return;
        }
        store.update(t.id(), TaskStore.fields("status", "queued", "ended", null, "conflicts", t.num("conflicts") + 1,
                "review_ok", null, "mem_source", null, "mem_link", null, "pending_input", askToResolve(number, files)));
        telling.log().line("t" + t.id(), "info", "PR #" + number + " conflicts with main in " + files.size()
                + " file(s): back in the queue");
    }

    private void tellUser(Task t, String what) {
        telling.notifier().notify(TaskActions.label(t) + ": PR #" + t.num("pr_number") + " conflicts with main", what,
                t.str("pr_url"));
    }

    /** Merges main into the branch: null when that went clean and is pushed, otherwise the conflicted files. */
    private List<String> mergeMain(Task t, String slug) {
        String cache = repos.refresh(t.repo(), slug);
        ReentrantLock lock = repoLocks.computeIfAbsent(t.repo(), k -> new ReentrantLock());
        Result sync;
        lock.lock();
        try {
            sync = commands.sync(t.id());
        } finally {
            lock.unlock();
        }
        if (sync.code() == 0) {
            pushes.push(t.id(), cache);
            store.update(t.id(), TaskStore.fields("ended", store.now())); // CI runs again on the new head: its wait starts now
            return null;
        }
        if (sync.code() != 4) {
            String out = sync.out().strip();
            throw new IllegalStateException(out.isEmpty() ? "exit " + sync.code()
                    : out.substring(Math.max(0, out.length() - 300)));
        }
        return sync.out().lines().filter(f -> !f.isBlank()).toList();
    }

    private static String askToResolve(int number, List<String> files) {
        return "PR #" + number + " conflicts with main: other work was merged into main after "
                + "you made it. `git merge origin/main` is already in progress in your working copy, with conflicts in:\n\n"
                + String.join("\n", files.stream().map(f -> "- " + f).toList())
                + "\n\nResolve them so that both your change and the one on main keep working, check that it still builds "
                + "and the tests pass, commit the merge on the same branch and end with DONE: again (or "
                + "QUESTION:/REFUSED:).";
    }
}
