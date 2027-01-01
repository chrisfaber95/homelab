package dev.homelab.inbox.core;

import dev.homelab.inbox.core.Effects.BriefClaude;
import dev.homelab.inbox.core.Effects.BriefGitHub;
import dev.homelab.inbox.core.Effects.Diffs;
import dev.homelab.inbox.core.Effects.PullRequests;
import dev.homelab.inbox.core.Effects.RepoProfiles;
import dev.homelab.inbox.core.Effects.Repos;

/**
 * What Claude and GitHub do for a brief (H-026 K4): the planner splits an approved brief into tasks or asks a question
 * ({@link BriefPlanner}), the reviewer checks a task's PR against its criteria and sends it back once
 * ({@link BriefReviewer}), the handoff PR marks the brief done ({@link BriefHandoff}). Every outside call goes through
 * {@link Effects}: with the shadow effects no Claude run, comment, PR, merge or notification happens.
 */
public class BriefRounds {

    /** The effects these rounds use. */
    public record Outside(Repos repos, RepoProfiles profiles, BriefClaude claude, Diffs diffs, BriefGitHub github,
                          PullRequests pullRequests) {}

    private final BriefPlanner planner;
    private final BriefReviewer reviewer;
    private final BriefHandoff handoff;

    public BriefRounds(TaskStore store, Briefs briefs, Outside outside, Telling telling, Cancellations cancellations) {
        this.planner = new BriefPlanner(store, briefs, outside.repos(), outside.profiles(), outside.claude(), cancellations,
                telling);
        this.reviewer = new BriefReviewer(store, briefs, outside.repos(), outside.diffs(), outside.claude(), outside.github(),
                telling);
        this.handoff = new BriefHandoff(store, briefs, outside.github(), outside.pullRequests(), telling);
    }

    /** The planner splits an approved brief; the child tasks then run as normal tasks. */
    public void planTask(long taskId) {
        planner.planTask(taskId);
    }

    /** Check a brief task's PR against its criteria; on a miss send it back once, otherwise notify. Never throws. */
    public void reviewPr(long taskId, String cache) {
        reviewer.reviewPr(taskId, cache);
    }

    /** All tasks of a build are merged: a PR in the product repo that marks the brief handed-off. */
    public void handoff(Task parent) {
        handoff.handoff(parent);
    }

    /** Builds whose tasks are all merged (or answered) get their handoff PR, once. */
    public void settle() {
        handoff.settle();
    }
}
