package dev.homelab.inbox.core;

import dev.homelab.inbox.core.Effects.MemorySteps;
import dev.homelab.inbox.core.Effects.Repos;
import dev.homelab.inbox.core.Effects.Result;
import dev.homelab.inbox.core.Effects.Sessions;
import dev.homelab.inbox.core.Effects.TaskCommands;
import dev.homelab.inbox.core.Effects.WorkingCopies;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One round of a task from the queue's side ({@code queue.run_round}, H-026 K2): make or refresh the working copy,
 * merge main in for a task that continues without a PR, write the prompt, run Claude, and hand the result to
 * {@link RoundFinisher}. The router and the brief planner (K3, K4) are behind {@link Sessions}.
 */
public class RoundFlow {

    private static final Logger log = LoggerFactory.getLogger(RoundFlow.class);

    /** The effects a round uses. */
    public record Outside(Repos repos, TaskCommands commands, WorkingCopies copies, Sessions sessions, MemorySteps memory) {}

    private final TaskStore store;
    private final Repos repos;
    private final TaskCommands commands;
    private final WorkingCopies copies;
    private final Sessions sessions;
    private final MemorySteps memory;
    private final CatchUp catchUp;
    private final RoundFinisher finisher;
    private final Telling telling;

    public RoundFlow(TaskStore store, Outside outside, CatchUp catchUp, RoundFinisher finisher, Telling telling) {
        this.store = store;
        this.repos = outside.repos();
        this.commands = outside.commands();
        this.copies = outside.copies();
        this.sessions = outside.sessions();
        this.memory = outside.memory();
        this.catchUp = catchUp;
        this.finisher = finisher;
        this.telling = telling;
    }

    /** The rule a task gets when it waits for another task (H-042); a task that waits for none doesn't get it. */
    static final String READ_MAIN_FIRST = "Before you start, read the code the earlier tasks merged on main. Where main "
            + "differs from the brief, follow main and say so in the PR description.";

    /** The first prompt of a task: its text, plus the read-main-first rule when it has an {@code after} link. */
    static String taskPrompt(Task t) {
        Long after = t.longOrNull("after_task");
        String prompt = "Task for the repo " + t.repo() + ":\n\n" + t.str("text");
        return after == null || after == 0 ? prompt : prompt + "\n\n" + READ_MAIN_FIRST;
    }

    public void run(long taskId) {
        Task t = store.get(taskId).orElseThrow();
        Map<String, String> list = repos.list();
        if (CoreSettings.AUTO.equals(t.repo())) {
            sessions.route(taskId);
            return;
        }
        if (CoreSettings.BRIEF.equals(t.repo())) {
            sessions.plan(taskId);
            return;
        }
        if (!list.containsKey(t.repo())) {
            store.update(taskId, TaskStore.fields("status", "failed", "ended", store.now(),
                    "note", "the repo isn't (or is no longer) in the list"));
            return;
        }
        String cache;
        Sessions.Outcome outcome;
        try {
            cache = repos.refresh(t.repo(), list.get(t.repo()));
            if (!t.repo().equals("homelab")) {
                repos.refresh("homelab", list.get("homelab")); // the skills come from main of homelab
            }
            memory.load(); // what the user just deleted or changed applies to this round already
            outcome = runClaude(t);
        } catch (RuntimeException e) {
            failed(t, e);
            return;
        }
        store.update(taskId, TaskStore.fields("restarts", 0));
        MemorySteps.MemorySplit split = memory.split(outcome.result() == null ? "" : outcome.result());
        try {
            finisher.finish(taskId, cache, split.text(), outcome.permissionDenials(), outcome.capped());
        } finally {
            memory.afterRound(taskId, outcome.capped() == null ? split.blocks() : List.of());
        }
    }

    /** Makes the working copy where needed, writes the prompt and runs Claude in a new session or the task's own. */
    private Sessions.Outcome runClaude(Task t) {
        boolean first = t.num("rounds") == 0;
        if (first || t.num("reprepare") != 0) {
            prepare(t);
        }
        String prompt = first ? taskPrompt(t) : nextPrompt(t);
        String mode = first ? "new" : "resume";
        if (!first && commands.session(t.id(), t.str("session")).code() != 0) {
            // No transcript to resume: an earlier round was cut off before Claude made its session (a restart of
            // the inbox, inbox 235). Resuming it would end at once with 0 turns, so start it afresh.
            mode = "new";
            prompt = taskPrompt(t) + "\n\n"
                    + "(An earlier round of this task never got going, so this is a fresh session.)\n\n"
                    + (prompt == null ? "" : prompt);
        }
        sessions.writePrompt(t, prompt);
        store.update(t.id(), TaskStore.fields("status", "running", "started",
                t.has("started") ? t.str("started") : store.now(), "rounds", t.num("rounds") + 1,
                "pending_input", null, "reprepare", 0));
        telling.log().line("t" + t.id(), "info", "round " + (t.num("rounds") + 1) + " started"
                + (first ? "" : ": " + RoundFinisher.firstLine(prompt)));
        return sessions.stream(t.id(), mode);
    }

    private void prepare(Task t) {
        Result r = commands.prepare(t.id(), t.repo());
        if (r.code() != 0) {
            String out = r.out();
            throw new IllegalStateException("making the working copy failed: "
                    + out.substring(Math.max(0, out.length() - 300)));
        }
    }

    /** What a continued task is told: what waited for it, and what merging main in did. */
    private String nextPrompt(Task t) {
        String prompt = t.str("pending_input");
        String extra = catchUp.catchUp(t);
        return extra.isEmpty() ? prompt : (prompt == null ? "" : prompt) + extra;
    }

    private void failed(Task t, RuntimeException e) {
        log.warn("task {}: {}", t.id(), e.toString());
        String why = String.valueOf(e.getMessage());
        store.update(t.id(), TaskStore.fields("status", "failed", "ended", store.now(),
                "note", why.length() > 500 ? why.substring(0, 500) : why));
        if (!t.has("pr_number")) {
            copies.cleanup(t.id());
        }
        telling.notifier().notify(TaskActions.label(t) + " failed", why, telling.taskUrl(t.id()));
        memory.afterRound(t.id(), List.of());
    }
}
