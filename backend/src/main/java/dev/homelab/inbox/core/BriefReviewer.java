package dev.homelab.inbox.core;

import dev.homelab.inbox.core.Effects.BriefClaude;
import dev.homelab.inbox.core.Effects.BriefGitHub;
import dev.homelab.inbox.core.Effects.ClaudeAnswer;
import dev.homelab.inbox.core.Effects.Diffs;
import dev.homelab.inbox.core.Effects.Repos;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

/** The reviewer checks a brief task's PR against its criteria and sends it back once ({@code review_pr}, H-026 K4). */
final class BriefReviewer {

    private static final Logger log = LoggerFactory.getLogger(BriefReviewer.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final TaskStore store;
    private final Briefs briefs;
    private final Repos repos;
    private final Diffs diffs;
    private final BriefClaude claude;
    private final BriefGitHub github;
    private final Telling telling;

    BriefReviewer(TaskStore store, Briefs briefs, Repos repos, Diffs diffs, BriefClaude claude, BriefGitHub github,
                  Telling telling) {
        this.store = store;
        this.briefs = briefs;
        this.repos = repos;
        this.diffs = diffs;
        this.claude = claude;
        this.github = github;
        this.telling = telling;
    }

    /** Check a brief task's PR against its criteria; on a miss send it back once, otherwise notify. Never throws. */
    void reviewPr(long taskId, String cache) {
        Task t = store.get(taskId).orElseThrow();
        String slug = repos.list().get(t.repo());
        String verdict;
        try {
            String prompt = prompt(t, cache);
            telling.log().line("t" + taskId, "info", "brief review of PR #" + t.num("pr_number") + " started");
            ClaudeAnswer answer = claude.review(taskId, BriefReview.SYSTEM, prompt);
            if (!answer.ok()) {
                throw new IllegalStateException(answer.failure());
            }
            BriefReview review = BriefReview.parse(answer.text());
            int round = t.num("reviews");
            github.comment(slug, t.num("pr_number"), review.comment(t.str("brief"), round + 1));
            verdict = review.verdict();
            telling.log().line("t" + taskId, "info", "brief review: " + verdict);
            List<BriefReview.Row> misses = review.with("miss");
            if (!misses.isEmpty() && round < briefs.settings().reviewReworkRounds()) {
                sendBack(taskId, round, verdict, misses);
                return;
            }
            // review_ok: 1 = every criterion passed, 2 = passed except criteria only CI can confirm, 0 = not
            boolean passed = review.met() == review.rows().size();
            boolean needsCi = !review.with("ci").isEmpty();
            store.update(taskId, TaskStore.fields("review", BriefParsing.cut(verdict, 2000), "review_ok",
                    passed ? (needsCi ? 2 : 1) : 0));
            if (passed && briefs.mergesItself(store.get(taskId).orElseThrow())) {
                return; // the inbox merges it (check_pr, K5) and notifies then
            }
        } catch (RuntimeException e) {
            log.warn("task {}: brief review: {}", taskId, e.toString());
            verdict = BriefParsing.cut("brief review failed: " + e.getMessage(), 300);
            store.update(taskId, TaskStore.fields("review", verdict, "review_ok", 0));
        }
        Task parent = t.has("parent") ? store.get(t.longOrNull("parent")).orElse(null) : null;
        if (parent != null && parent.num("unattended") != 0) {
            verdict += ". Build without me: this PR waits for you" + (t.repo().equals("homelab") ? " (homelab)" : "");
        }
        telling.notifier().notify(TaskActions.label(t) + ": PR #" + t.num("pr_number"),
                (t.has("summary") ? t.str("summary") : "") + "\n" + verdict, t.str("pr_url"));
    }

    private void sendBack(long taskId, int round, String verdict, List<BriefReview.Row> misses) {
        store.update(taskId, TaskStore.fields("status", "queued", "ended", null, "reviews", round + 1,
                "review", BriefParsing.cut(verdict, 2000), "review_ok", null, "pending_input",
                "The brief reviewer found these acceptance criteria not met:\n\n"
                        + misses.stream().map(r -> "- " + r.criterion() + ": " + r.note()).collect(Collectors.joining("\n"))
                        + "\n\nFix them on the same branch and end with DONE: again (or QUESTION:/REFUSED:). "
                        + "If you think the reviewer is wrong, say why in your DONE: message.",
                "mem_source", null, "mem_link", null));
    }

    private String prompt(Task t, String cache) {
        List<String> criteria = new ArrayList<>();
        JSON.readTree(t.has("criteria") ? t.str("criteria") : "[]").forEach(c -> criteria.add(c.asString()));
        return "Acceptance criteria of this task:\n" + criteria.stream().map(c -> "- " + c)
                .collect(Collectors.joining("\n")) + "\n\nThe task as given:\n\n" + BriefParsing.cut(t.str("text"), 16000)
                + "\n\nThe diff of PR #" + t.num("pr_number") + ":\n\n" + diff(t.id(), cache);
    }

    /** The PR's diff: code first, docs last, cut at the setting's length, and which files were left out. */
    private String diff(long taskId, String cache) {
        ReviewFiles files = ReviewFiles.select(diffs.changedFiles(cache, taskId));
        StringBuilder out = new StringBuilder();
        files.groups().forEach(g -> out.append(diffs.diff(cache, taskId, g)));
        String diff = out.toString();
        int cap = briefs.settings().reviewMaxDiff();
        if (diff.length() > cap) {
            diff = diff.substring(0, cap) + "\n[diff cut off at " + cap + " characters]";
        }
        if (!files.skipped().isEmpty()) {
            diff += "\n\nLeft out of this diff (lockfiles and generated files): "
                    + String.join(", ", files.skipped().subList(0, Math.min(50, files.skipped().size())));
        }
        return diff;
    }
}
