package dev.homelab.inbox.core;

import dev.homelab.inbox.ci.CiState;
import dev.homelab.inbox.ci.CommitChecks;
import dev.homelab.inbox.core.Effects.GitHubHttpException;
import dev.homelab.inbox.core.Effects.GitHubReads;
import dev.homelab.inbox.core.Effects.GitHubWrites;
import dev.homelab.inbox.core.Effects.Repos;
import dev.homelab.inbox.core.Effects.Research;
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

    /** GitHub for a merge: the CI state is read, the merge is the only write. */
    public record GitHub(GitHubReads reads, GitHubWrites writes) {}

    private final TaskStore store;
    private final GitHubWrites writes;
    private final CommitChecks checks;
    private final CiRepair repair;
    private final Repos repos;
    private final Research research;
    private final Telling telling;
    private final Clock clock;

    public AutoMerge(TaskStore store, GitHub github, CiRepair repair, Repos repos, Research research, Telling telling,
                     Clock clock) {
        this.store = store;
        this.writes = github.writes();
        this.checks = new CommitChecks(github.reads());
        this.repair = repair;
        this.repos = repos;
        this.research = research;
        this.telling = telling;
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
        CiState state;
        try {
            OffsetDateTime since = OffsetDateTime.parse(t.has("ended") ? t.str("ended") : t.str("created"));
            state = checks.of(slug, sha, Duration.between(since, OffsetDateTime.now(clock))).state();
        } catch (GitHubHttpException e) { // e.g. a token without permission to read checks: say so, don't stay silent
            String[] parts = e.url().split("api.github.com", -1);
            unreadable(t, "GitHub refused to show the CI status (" + e.code() + " on " + cut(parts[parts.length - 1], 80) + ")");
            return false;
        }
        if (state == CiState.PENDING) {
            return false;
        }
        String why;
        if (state == CiState.RED || state == CiState.CANCELLED) {
            Optional<String> waits = repair.handle(t, slug, sha, state);
            if (waits.isEmpty()) {
                return false;
            }
            why = waits.get();
        } else {
            why = blocker(t, pr, state);
        }
        if (why == null) {
            why = merge(t, slug, sha);
        }
        if (why != null) {
            store.update(t.id(), TaskStore.fields("review_ok", 0, "review", cut(orEmpty(t.str("review")) + ". Not merged: " + why, 2000)));
            telling.log().line("t" + t.id(), "info", "build without me: not merged: " + why);
            tell(t, "waits for you", "Build without me: " + why + ".");
            return false;
        }
        telling.log().line("t" + t.id(), "info", "build without me: merged PR #" + t.num("pr_number"));
        tell(t, "merged", "Build without me (" + t.str("brief") + "): every criterion met"
                + (state == CiState.GREEN ? ", CI green" : "") + ". To undo: revert the PR.");
        return true;
    }

    /** The CI state can't be read. That can pass by itself (a token that gets the permission): try again, say so once. */
    private void unreadable(Task t, String why) {
        if (orEmpty(t.str("review")).contains(why)) {
            return;
        }
        store.update(t.id(), TaskStore.fields("review",
                cut("Not merged yet: " + why + ". " + orEmpty(t.str("review")), 2000))); // first: the cap keeps it
        telling.log().line("t" + t.id(), "info", "build without me: not merged yet: " + why);
        tell(t, "waits for you",
                "Build without me: " + why + ". The inbox keeps trying; you can also merge it yourself.");
    }

    /** Why a PR without red CI still isn't merged, or null. */
    private static String blocker(Task t, JsonNode pr, CiState state) {
        if (state == CiState.TIMEOUT) {
            return "CI didn't finish in 30 minutes";
        }
        Integer reviewOk = t.numOrNull("review_ok");
        if (state == CiState.NONE && reviewOk != null && reviewOk == 2) {
            return "a criterion can only be confirmed by CI (🧪) and this repo has none";
        }
        return pr.path("draft").asBoolean(false) ? "the PR is a draft" : null;
    }

    /** Merges the PR; why GitHub refused, or null when it is merged. */
    private String merge(Task t, String slug, String sha) {
        int number = t.num("pr_number");
        try {
            writes.merge(slug, number, sha,
                    "Merge PR #" + number + ": " + TaskPr.title(t, research) + " (build without me)");
            return null;
        } catch (GitHubHttpException e) {
            return "GitHub refused the merge (" + e.code() + ": " + cut(e.body(), 150) + ")";
        }
    }

    private void tell(Task t, String what, String body) {
        telling.notifier().notify(TaskActions.label(t) + ": PR #" + t.num("pr_number") + " " + what, body, t.str("pr_url"));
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
