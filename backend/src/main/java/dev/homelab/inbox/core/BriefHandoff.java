package dev.homelab.inbox.core;

import dev.homelab.inbox.core.BriefParsing.Brief;
import dev.homelab.inbox.core.Effects.BriefGitHub;
import dev.homelab.inbox.core.Effects.PullRequests;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The end of a build: the PR that marks its brief done ({@code handoff}, {@code settle_briefs}; H-026 K4). */
final class BriefHandoff {

    private static final Logger log = LoggerFactory.getLogger(BriefHandoff.class);

    private final TaskStore store;
    private final Briefs briefs;
    private final BriefGitHub github;
    private final PullRequests pullRequests;
    private final Telling telling;

    BriefHandoff(TaskStore store, Briefs briefs, BriefGitHub github, PullRequests pullRequests, Telling telling) {
        this.store = store;
        this.briefs = briefs;
        this.github = github;
        this.pullRequests = pullRequests;
        this.telling = telling;
    }

    /** All tasks of a build are merged: a PR in the product repo that marks the brief handed-off. */
    void handoff(Task parent) {
        List<Task> kids = store.children(parent.id());
        String prs = kids.stream().filter(k -> k.status().equals("merged"))
                .map(k -> k.repo() + "#" + k.num("pr_number")).collect(Collectors.joining(", "));
        String slug = briefs.settings().productRepo();
        String branch = "handoff/" + parent.str("brief");
        Brief b = briefs.byId(parent.str("brief"), Duration.ZERO).orElseThrow(
                () -> new IllegalStateException(parent.str("brief") + " is no longer in the product repo"));
        Map<String, String> files = new LinkedHashMap<>();
        files.put(b.path(), BriefParsing.handedOff(b.text()));
        String roadmap = briefs.product().read(b.project() + "/ROADMAP.md");
        if (roadmap != null) {
            files.put(b.project() + "/ROADMAP.md", BriefParsing.roadmapBuilt(roadmap, b.id(), prs));
        }
        briefs.product().pushBranch(branch, files, b.id() + ": handed off (build #" + parent.id() + ": " + prs + ")");
        PullRequests.Opened pr = pullRequests.open(slug, b.id() + ": handed off", branch, "main",
                "All tasks of build #" + parent.id() + " (" + telling.taskUrl(parent.id()) + ") are merged: " + prs + ".\n\n"
                        + "Merging this marks " + b.id() + " `handed-off` and notes the PRs on the roadmap.\n\n"
                        + "<!-- homelab-inbox build=" + parent.id() + " -->");
        store.update(parent.id(), TaskStore.fields("handoff", pr.url()));
        briefs.forget();
        boolean unattended = parent.num("unattended") != 0;
        boolean hasNote = parent.has("note") && !parent.str("note").isEmpty();
        if (unattended && !hasNote) {
            try {
                github.mergeHandoff(slug, pr.number(), b.id() + ": handed off (build without me)");
                telling.notifier().notify(b.id() + " built and handed off", "All " + kids.size() + " task(s) merged: " + prs
                        + ". Build without me: the handoff PR is merged too.", pr.url());
                return;
            } catch (IllegalStateException e) {
                log.warn("task {}: handoff merge: {}", parent.id(), e.getMessage());
            }
        }
        String wait = unattended && hasNote ? " It has criteria only you can check (see the build)." : "";
        telling.notifier().notify(b.id() + " built", "All " + kids.size() + " task(s) merged; handoff PR in the product repo." + wait,
                pr.url());
    }

    /** Builds whose tasks are all merged (or answered) get their handoff PR, once. */
    void settle() {
        for (Task p : store.buildsToHandOff()) {
            List<Task> kids = store.children(p.id());
            if (kids.isEmpty() || kids.stream().anyMatch(k -> !Set.of("merged", "answered").contains(k.status()))
                    || kids.stream().noneMatch(k -> k.status().equals("merged"))) {
                continue;
            }
            try {
                handoff(p);
            } catch (RuntimeException e) {
                log.warn("task {}: handoff: {}", p.id(), e.toString());
                store.update(p.id(), TaskStore.fields("handoff", BriefParsing.cut("failed: " + e.getMessage(), 300)));
                telling.notifier().notify(TaskActions.label(p) + ": handoff failed", String.valueOf(e.getMessage()), telling.taskUrl(p.id()));
            }
        }
    }
}
