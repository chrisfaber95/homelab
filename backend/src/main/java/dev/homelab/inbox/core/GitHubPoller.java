package dev.homelab.inbox.core;

import tools.jackson.databind.JsonNode;
import dev.homelab.inbox.core.Effects.GitHubReads;
import dev.homelab.inbox.core.Effects.PrState;
import dev.homelab.inbox.core.Effects.TaskHistory;
import dev.homelab.inbox.core.Effects.Notifier;
import dev.homelab.inbox.core.Effects.Pushes;
import dev.homelab.inbox.core.Effects.Repos;
import dev.homelab.inbox.core.Effects.Result;
import dev.homelab.inbox.core.Effects.TaskCommands;
import dev.homelab.inbox.core.Effects.TaskLog;
import dev.homelab.inbox.core.Effects.WorkingCopies;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * GitHub polling and the inbox merging its own PRs ({@code bin/homelab_inbox/github.py}, H-026 K5): one pass of
 * {@link #poll()} looks at every open PR of a task (closed or merged, review comments of the owner, a conflict with
 * main, or, for a brief task of a build without me, the CI state and the merge) and at the PR of a task that ended badly
 * but may have been merged anyway.
 *
 * <p>GitHub is read through {@link GitHubReads} (no write method exists there) and written only by
 * {@link AutoMerge}. With the scheduler off {@link #poll()} does nothing: no read, no write, no notification.
 * The Dutch review text and the English reasons are those of Python: the page shows them.
 */
public class GitHubPoller {

    private static final Logger log = LoggerFactory.getLogger(GitHubPoller.class);
    /** A merged PR of these still counts: see {@link #checkBlockingPr}. */
    static final Set<String> MERGE_WATCHED = Set.of("refused", "failed", "capped", "cancelled");
    private static final int WINDOW = 200;

    /** {@code OWNER_GITHUB} (or {@code OWNER_LOGIN}): only this account's comments count; {@code CONFLICT_ROUNDS}. */
    public record GitHubSettings(String owner, int conflictRounds) {}

    private final TaskStore store;
    private final CoreSettings settings;
    private final GitHubSettings github;
    private final GitHubReads reads;
    private final Notifier notifier;
    private final TaskLog taskLog;
    private final WorkingCopies copies;
    private final TaskHistory history;
    private final FollowupChain followups;
    private final Repos repos;
    private final TaskCommands commands;
    private final Pushes pushes;
    private final AutoMerge autoMerge;
    private final String pageBase;
    private final Map<String, ReentrantLock> repoLocks = new ConcurrentHashMap<>();

    public GitHubPoller(TaskStore store, CoreSettings settings, GitHubSettings github, GitHubReads reads,
                        Notifier notifier, TaskLog taskLog, WorkingCopies copies,
                        TaskHistory history, FollowupChain followups, Repos repos, TaskCommands commands, Pushes pushes,
                        AutoMerge autoMerge, String pageBase) {
        this.store = store;
        this.settings = settings;
        this.github = github;
        this.reads = reads;
        this.notifier = notifier;
        this.taskLog = taskLog;
        this.copies = copies;
        this.history = history;
        this.followups = followups;
        this.repos = repos;
        this.commands = commands;
        this.pushes = pushes;
        this.autoMerge = autoMerge;
        this.pageBase = pageBase;
    }

    /** One cycle of {@code poll_github}. Does nothing at all with the scheduler off. */
    public synchronized void poll() {
        if (!settings.schedulerEnabled()) {
            return;
        }
        Set<String> merged = new HashSet<>(); // one merge per repo per cycle, so GitHub rechecks the other PRs against main
        for (Task t : store.tasks(WINDOW)) {
            if ("pr_open".equals(t.status()) && t.has("pr_number")) {
                try {
                    checkPr(t, merged);
                } catch (RuntimeException e) {
                    log.error("PR of task {}: {}", t.id(), e.toString());
                }
            }
        }
        for (Task t : store.tasks(WINDOW)) {
            if (MERGE_WATCHED.contains(t.status()) && t.has("pr_number") && !followups.blockedFollowups(t, true).isEmpty()) {
                try {
                    checkBlockingPr(t);
                } catch (RuntimeException e) {
                    log.error("PR of task {}: {}", t.id(), e.toString());
                }
            }
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    // ---- closed PRs ----

    private void prClosed(Task t, boolean merged) {
        store.update(t.id(), TaskStore.fields("status", merged ? "merged" : "closed", "ended", store.now()));
        copies.cleanup(t.id());
        history.remember(t.id());
    }

    /** A task that ended badly but whose PR the user merged anyway is fine: {@link FollowupChain#checkBlockingPr}. */
    void checkBlockingPr(Task t) {
        followups.checkBlockingPr(t, repos, (slug, number) -> {
            JsonNode pr = reads.get("/repos/" + slug + "/pulls/" + number);
            return pr == null || !pr.isObject() ? java.util.Optional.<PrState>empty()
                    : java.util.Optional.of(new PrState(text(pr, "state"), pr.path("merged").asBoolean(false)));
        });
    }

    private static String orEmpty(String s) {
        return s == null ? "" : s;
    }

    // ---- one PR ----

    private record Comment(String when, String body, String link) {}

    void checkPr(Task t, Set<String> merged) {
        String slug = repos.list().get(t.repo());
        if (slug == null) {
            return;
        }
        int number = t.num("pr_number");
        JsonNode pr = reads.get("/repos/" + slug + "/pulls/" + number);
        boolean isPr = pr != null && pr.isObject();
        if (isPr && "closed".equals(text(pr, "state"))) {
            prClosed(t, pr.path("merged").asBoolean(false));
            return;
        }
        String since = t.has("last_comment_at") ? t.str("last_comment_at") : t.has("ended") ? t.str("ended") : t.str("created");
        List<Comment> comments = new ArrayList<>();
        for (String path : List.of("/repos/" + slug + "/issues/" + number + "/comments",
                "/repos/" + slug + "/pulls/" + number + "/comments", "/repos/" + slug + "/pulls/" + number + "/reviews")) {
            JsonNode all = reads.get(path + "?per_page=100");
            if (all == null || !all.isArray()) {
                continue;
            }
            for (JsonNode c : all) {
                String when = orEmpty(text(c, "created_at") != null ? text(c, "created_at") : text(c, "submitted_at"))
                        .replace("Z", "+00:00");
                String body = orEmpty(text(c, "body")).strip();
                // Only your comments count; other accounts are ignored.
                if (github.owner().equals(text(c.path("user"), "login")) && when.compareTo(since) > 0 && !body.isEmpty()
                        && !body.contains("<!-- homelab-inbox")) {
                    String line = text(c, "line") != null ? text(c, "line") : text(c, "original_line");
                    String where = text(c, "path") != null ? " (at " + text(c, "path") + ":" + line + ")" : "";
                    String link = text(c, "html_url") != null ? text(c, "html_url") : t.str("pr_url");
                    comments.add(new Comment(when, body + where, link));
                }
            }
        }
        if (!comments.isEmpty()) {
            comments.sort(Comparator.comparing(Comment::when).thenComparing(Comment::body).thenComparing(Comment::link));
            StringBuilder b = new StringBuilder("Review comments on the PR:\n\n");
            for (int i = 0; i < comments.size(); i++) {
                b.append(i == 0 ? "" : "\n\n").append("- ").append(comments.get(i).body());
            }
            b.append("\n\nWork them in on the same branch and end with DONE: again (or QUESTION:/REFUSED:). ")
                    .append(TaskActions.LEARN_HINT);
            store.update(t.id(), TaskStore.fields("status", "queued", "pending_input", b.toString(),
                    "last_comment_at", comments.get(comments.size() - 1).when(), "ended", null,
                    "mem_source", "your PR comment on PR #" + number + " (" + TaskActions.label(t).toLowerCase() + ")",
                    "mem_link", comments.get(0).link(), "review_ok", null));
            log.info("task {}: {} review comment(s), back in the queue", t.id(), comments.size());
        } else if (isPr && pr.path("mergeable").isBoolean() && !pr.get("mergeable").asBoolean()) {
            onConflict(t, slug, pr);
        } else if (isPr && autoMerge.mergesItself(t) && !merged.contains(t.repo())
                && pr.has("mergeable") && !pr.get("mergeable").isNull()) { // mergeable null: GitHub is still checking
            if (autoMerge.tryMerge(t, slug, pr)) {
                prClosed(t, true);
                merged.add(t.repo());
            }
        }
    }

    /**
     * The PR conflicts with main: merge main into the task's branch. A clean merge is pushed right away; conflicts send
     * the task back to its own session with the conflicted files, at most {@code CONFLICT_ROUNDS} times.
     */
    void onConflict(Task t, String slug, JsonNode pr) {
        String sha = text(pr.path("head"), "sha");
        if (sha != null && sha.equals(t.str("conflict_sha"))) {
            return; // this head was already handled (or handed to you)
        }
        store.update(t.id(), TaskStore.fields("conflict_sha", sha));
        int limit = github.conflictRounds();
        int number = t.num("pr_number");
        long id = t.id();
        if (t.num("conflicts") >= limit) {
            taskLog.line("t" + id, "info", "PR #" + number + " still conflicts after " + limit + " conflict round(s)");
            notifier.notify(TaskActions.label(t) + ": PR #" + number + " conflicts with main",
                    "Still conflicting after " + limit + " automatic round(s): resolve it yourself.", t.str("pr_url"));
            return;
        }
        Result sync;
        try {
            String cache = repos.refresh(t.repo(), slug);
            ReentrantLock lock = repoLocks.computeIfAbsent(t.repo(), k -> new ReentrantLock());
            lock.lock();
            try {
                sync = commands.sync(id);
            } finally {
                lock.unlock();
            }
            if (sync.code() == 0) {
                pushes.push(id, cache);
                store.update(id, TaskStore.fields("ended", store.now())); // CI runs again on the new head: its wait starts now
                taskLog.line("t" + id, "info", "PR #" + number + ": merged main into inbox/" + id + ", no conflicts");
                return;
            }
            if (sync.code() != 4) {
                String out = sync.out().strip();
                throw new IllegalStateException(out.isEmpty() ? "exit " + sync.code()
                        : out.substring(Math.max(0, out.length() - 300)));
            }
        } catch (RuntimeException e) {
            log.warn("task {}: conflict: {}", id, e.toString());
            notifier.notify(TaskActions.label(t) + ": PR #" + number + " conflicts with main",
                    "Couldn't merge main into the branch (" + e.getMessage() + "): resolve it yourself.", t.str("pr_url"));
            return;
        }
        List<String> files = sync.out().lines().filter(f -> !f.isBlank()).toList();
        StringBuilder text = new StringBuilder("PR #" + number + " conflicts with main: other work was merged into main after "
                + "you made it. `git merge origin/main` is already in progress in your working copy, with conflicts in:\n\n");
        text.append(String.join("\n", files.stream().map(f -> "- " + f).toList()));
        text.append("\n\nResolve them so that both your change and the one on main keep working, check that it still builds "
                + "and the tests pass, commit the merge on the same branch and end with DONE: again (or "
                + "QUESTION:/REFUSED:).");
        java.util.Map<String, Object> fields = TaskStore.fields("status", "queued", "ended", null,
                "conflicts", t.num("conflicts") + 1, "review_ok", null, "mem_source", null, "mem_link", null,
                "pending_input", text.toString());
        store.update(id, fields);
        taskLog.line("t" + id, "info", "PR #" + number + " conflicts with main in " + files.size()
                + " file(s): back in the queue");
    }
}
