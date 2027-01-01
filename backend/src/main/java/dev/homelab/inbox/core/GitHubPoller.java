package dev.homelab.inbox.core;

import dev.homelab.inbox.core.Effects.GitHubReads;
import dev.homelab.inbox.core.Effects.PrState;
import dev.homelab.inbox.core.Effects.Repos;
import dev.homelab.inbox.core.Effects.TaskHistory;
import dev.homelab.inbox.core.Effects.WorkingCopies;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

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

    /** The effects the poller uses itself. */
    public record Outside(GitHubReads reads, Repos repos, WorkingCopies copies, TaskHistory history) {}

    private final TaskStore store;
    private final CoreSettings settings;
    private final GitHubReads reads;
    private final Repos repos;
    private final WorkingCopies copies;
    private final TaskHistory history;
    private final FollowupChain followups;
    private final ReviewComments comments;
    private final MainConflicts conflicts;
    private final AutoMerge autoMerge;

    /** {@code owner}: {@code OWNER_GITHUB} (or {@code OWNER_LOGIN}), only this account's comments count. */
    public GitHubPoller(TaskStore store, CoreSettings settings, String owner, Outside outside, FollowupChain followups,
                        MainConflicts conflicts, AutoMerge autoMerge) {
        this.store = store;
        this.settings = settings;
        this.reads = outside.reads();
        this.repos = outside.repos();
        this.copies = outside.copies();
        this.history = outside.history();
        this.followups = followups;
        this.comments = new ReviewComments(store, reads, owner);
        this.conflicts = conflicts;
        this.autoMerge = autoMerge;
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

    /** A field as text; null when it is missing or null. */
    static String text(JsonNode node, String field) {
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
            return pr == null || !pr.isObject() ? Optional.<PrState>empty()
                    : Optional.of(new PrState(text(pr, "state"), pr.path("merged").asBoolean(false)));
        });
    }

    // ---- one PR ----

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
        if (comments.sendBack(t, slug)) {
            return;
        }
        if (isPr && pr.path("mergeable").isBoolean() && !pr.get("mergeable").asBoolean()) {
            conflicts.handle(t, slug, pr);
        } else if (isPr && autoMerge.mergesItself(t) && !merged.contains(t.repo())
                && pr.has("mergeable") && !pr.get("mergeable").isNull()) { // mergeable null: GitHub is still checking
            if (autoMerge.tryMerge(t, slug, pr)) {
                prClosed(t, true);
                merged.add(t.repo());
            }
        }
    }
}
