package dev.homelab.inbox.core;

import dev.homelab.inbox.ci.CiState;
import dev.homelab.inbox.ci.CommitChecks;
import dev.homelab.inbox.core.Effects.GitHubHttpException;
import dev.homelab.inbox.core.Effects.GitHubReads;
import dev.homelab.inbox.core.Effects.GitHubWrites;
import dev.homelab.inbox.core.Effects.Notifier;
import dev.homelab.inbox.core.Effects.Repos;
import dev.homelab.inbox.core.Effects.Research;
import dev.homelab.inbox.core.Effects.TaskLog;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * The inbox merging the PR of a build without me: only when the review passed and CI is green. Red CI goes to
 * {@link CiRepair} first; what that can't solve waits for Chris.
 */
public class AutoMerge {

    /** A merge there runs root scripts on the box: always the user. */
    static final Set<String> NEVER_SELF_MERGE = Set.of("homelab");

    private final TaskStore store;
    private final GitHubWrites writes;
    private final CommitChecks checks;
    private final CiRepair repair;
    private final Repos repos;
    private final Research research;
    private final Notifier notifier;
    private final TaskLog taskLog;
    private final Clock clock;

    public AutoMerge(TaskStore store, GitHubReads reads, GitHubWrites writes, CiRepair repair, Repos repos,
                     Research research, Notifier notifier, TaskLog taskLog, Clock clock) {
        this.store = store;
        this.writes = writes;
        this.checks = new CommitChecks(reads);
        this.repair = repair;
        this.repos = repos;
        this.research = research;
        this.notifier = notifier;
        this.taskLog = taskLog;
        this.clock = clock;
    }

    /**
     * Does the inbox merge this PR itself? Only a brief task of a build without me, on a product repo, whose last review
     * passed every criterion.
     */
    boolean mergesItself(Task t) {
        if (t == null || !t.has("brief") || !t.has("parent") || NEVER_SELF_MERGE.contains(t.repo())
                || !repos.list().containsKey(t.repo())) {
            return false;
        }
        Task parent = store.get(t.longOrNull("parent")).orElse(null);
        Integer ok = t.numOrNull("review_ok");
        return parent != null && parent.num("unattended") != 0 && ok != null && (ok == 1 || ok == 2);
    }

    /** Returns true when the PR was merged; the caller closes the task. */
    boolean tryMerge(Task t, String slug, JsonNode pr) {
        String sha = text(pr.path("head"), "sha");
        CiState state = null;
        String unreadable = null;
        try {
            OffsetDateTime since = OffsetDateTime.parse(t.has("ended") ? t.str("ended") : t.str("created"));
            state = checks.of(slug, sha, Duration.between(since, OffsetDateTime.now(clock))).state();
        } catch (GitHubHttpException e) { // e.g. a token without permission to read checks: say so, don't stay silent
            String[] parts = e.url().split("api.github.com", -1);
            unreadable = "GitHub refused to show the CI status (" + e.code() + " on " + cut(parts[parts.length - 1], 80) + ")";
        }
        if (state == CiState.PENDING) {
            return false;
        }
        String prUrl = t.str("pr_url");
        int number = t.num("pr_number");
        if (unreadable != null) { // can pass by itself (a token that gets the permission): try again, say so once
            if (!orEmpty(t.str("review")).contains(unreadable)) {
                store.update(t.id(), TaskStore.fields("review",
                        cut("Not merged yet: " + unreadable + ". " + orEmpty(t.str("review")), 2000))); // first: the cap keeps it
                taskLog.line("t" + t.id(), "info", "build without me: not merged yet: " + unreadable);
                notifier.notify(TaskActions.label(t) + ": PR #" + number + " waits for you",
                        "Build without me: " + unreadable + ". The inbox keeps trying; you can also merge it yourself.", prUrl);
            }
            return false;
        }
        Integer reviewOk = t.numOrNull("review_ok");
        String why = null;
        if (state == CiState.RED || state == CiState.CANCELLED) {
            Optional<String> waits = repair.handle(t, slug, sha, state);
            if (waits.isEmpty()) {
                return false;
            }
            why = waits.get();
        } else {
            why = state == CiState.TIMEOUT ? "CI didn't finish in 30 minutes" : state == CiState.NONE && reviewOk != null && reviewOk == 2
                    ? "a criterion can only be confirmed by CI (🧪) and this repo has none"
                    : pr.path("draft").asBoolean(false) ? "the PR is a draft" : null;
        }
        if (why == null) {
            try {
                writes.merge(slug, number, sha, "Merge PR #" + number + ": " + titleOf(t) + " (build without me)");
            } catch (GitHubHttpException e) {
                why = "GitHub refused the merge (" + e.code() + ": " + cut(e.body(), 150) + ")";
            }
        }
        if (why != null) {
            store.update(t.id(), TaskStore.fields("review_ok", 0, "review", cut(orEmpty(t.str("review")) + ". Not merged: " + why, 2000)));
            taskLog.line("t" + t.id(), "info", "build without me: not merged: " + why);
            notifier.notify(TaskActions.label(t) + ": PR #" + number + " waits for you", "Build without me: " + why + ".", prUrl);
            return false;
        }
        taskLog.line("t" + t.id(), "info", "build without me: merged PR #" + number);
        notifier.notify(TaskActions.label(t) + ": PR #" + number + " merged",
                "Build without me (" + t.str("brief") + "): every criterion met" + (state == CiState.GREEN ? ", CI green" : "")
                        + ". To undo: revert the PR.", prUrl);
        return true;
    }

    private String titleOf(Task t) {
        if (t.has("job")) {
            String instruction = research.jobInstruction(t.str("job"));
            return "job " + t.str("job") + ": " + RoundFinisher.firstLine(instruction == null ? "" : instruction);
        }
        return "inbox " + t.id() + ": " + RoundFinisher.firstLine(t.str("text"));
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static String cut(String s, int n) {
        return s.length() > n ? s.substring(0, n) : s;
    }

    private static String orEmpty(String s) {
        return s == null ? "" : s;
    }
}
