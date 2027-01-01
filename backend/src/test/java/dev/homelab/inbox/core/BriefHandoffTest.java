package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The handoff of a finished build to the product repo, and the whole flow with the shadow effects. */
class BriefHandoffTest extends BriefsFixture {

    // ---- handoff (new)

    private long merged(long parent, String repo, int pr) throws Exception {
        long id = store.newChild(repo, "task", parent, null, "planned", BID, "[\"c\"]");
        store.update(id, TaskStore.fields("status", "merged", "pr_number", pr));
        return id;
    }

    /** new: the handoff pushes the brief as handed-off and the roadmap with the PRs, opens the PR and notifies */
    @Test
    void theHandoffOpensAPrInTheProductRepo() throws Exception {
        fx.product.put(ROADMAP, "# Roadmap\n- [" + BID + "] First playable.\n- [H-015] Other. Built: x#1.\n");
        long parent = build("routed", T);
        merged(parent, "homelab", 3);
        merged(parent, "other", 4);
        rounds.handoff(task(parent));
        Map<String, String> files = fx.branches.get("handoff/" + BID);
        assertThat(files.get(PATH)).contains("status: handed-off\n").doesNotContain("# draft | approved");
        assertThat(files.get(ROADMAP)).isEqualTo("# Roadmap\n- [" + BID + "] First playable. Built: homelab#3, other#4.\n"
                + "- [H-015] Other. Built: x#1.\n");
        assertThat(fx.commits).containsExactly(BID + ": handed off (build #" + parent + ": homelab#3, other#4)");
        assertThat(task(parent).str("handoff")).isEqualTo("https://github.com/chrisfaber95/product/pull/9");
        assertThat(fx.notifications).containsExactly(BID + " built|All 2 task(s) merged; handoff PR in the product repo.|"
                + "https://github.com/chrisfaber95/product/pull/9|true");
        assertThat(fx.calls()).contains("open pr chrisfaber95/product handoff/" + BID).noneMatch(c -> c.startsWith("mergeHandoff"));
    }

    /** new: a build without me merges the handoff PR too, unless it has criteria only the user can check or GitHub refuses */
    @Test
    void aBuildWithoutMeMergesTheHandoffToo() throws Exception {
        long parent = build("routed", T);
        store.update(parent, TaskStore.fields("unattended", 1));
        merged(parent, "homelab", 3);
        rounds.handoff(task(parent));
        assertThat(fx.merged).containsExactly("handoff chrisfaber95/product#9");
        assertThat(fx.notifications.get(0)).startsWith(BID + " built and handed off|All 1 task(s) merged: homelab#3. Build without me");
        fx.notifications.clear();
        fx.handoffMergeFails = new IllegalStateException("405");
        rounds.handoff(task(parent));
        assertThat(fx.notifications).containsExactly(BID + " built|All 1 task(s) merged; handoff PR in the product repo.|"
                + "https://github.com/chrisfaber95/product/pull/9|true");
        fx.notifications.clear();
        fx.handoffMergeFails = null;
        fx.merged.clear();
        store.update(parent, TaskStore.fields("note", "Needs you (no task covers it): hardware"));
        rounds.handoff(task(parent));
        assertThat(fx.merged).isEmpty();
        assertThat(fx.notifications.get(0)).contains("It has criteria only you can check (see the build).");
    }

    /** new: settle_briefs hands off a finished build once, and only when every task merged (or was answered) and one merged */
    @Test
    void settleHandsOffOnlyFinishedBuilds() throws Exception {
        long waiting = build("routed", T);
        merged(waiting, "homelab", 3);
        child(waiting, "pr_open", null);
        long onlyAnswered = build("routed", T);
        child(onlyAnswered, "answered", T);
        long noTasks = build("routed", T);
        long done = build("routed", T);
        merged(done, "homelab", 5);
        child(done, "answered", T);
        long running = build("routed", null);
        merged(running, "homelab", 6);
        rounds.settle();
        assertThat(task(done).has("handoff")).isTrue();
        for (long id : List.of(waiting, onlyAnswered, noTasks, running)) {
            assertThat(task(id).has("handoff")).as("build " + id).isFalse();
        }
        int notified = fx.notifications.size();
        rounds.settle();
        assertThat(fx.notifications).hasSize(notified);
    }

    /** new: a handoff that fails is recorded on the build and the user is told */
    @Test
    void aFailedHandoffIsRecordedAndNotified() throws Exception {
        long parent = build("routed", T);
        merged(parent, "homelab", 3);
        fx.product.remove(PATH);
        rounds.settle();
        assertThat(task(parent).str("handoff")).isEqualTo("failed: " + BID + " is no longer in the product repo");
        assertThat(fx.notifications).containsExactly("Inbox " + parent + ": handoff failed|" + BID
                + " is no longer in the product repo|" + BASE + "/task/" + parent + "|true");
    }

    // ---- shadow: the acceptance criterion

    /** With the shadow effects nothing leaves the core: no Claude, merge, comment, commit, PR or notification. */
    @Test
    void withTheShadowEffectsNothingLeavesTheCore() throws Exception {
        ShadowEffects shadow = new ShadowEffects();
        TaskStore s = new TaskStore(db, clock);
        Briefs b = new Briefs(s, shadow, shadow, shadow, shadow, shadow, Briefs.Settings.defaults(), clock);
        BriefRounds r = new BriefRounds(s, b, shadow, shadow, shadow, shadow, shadow, shadow, shadow, shadow, shadow,
                new Cancellations(), BASE);
        long build = planTask();
        CoreFixture.insert(db, 41, "homelab", "pr_open", "brief", BID, "criteria", "[\"c\"]", "pr_number", "3", "parent", "" + build);
        r.planTask(build);
        r.reviewPr(41, "cache");
        r.settle();
        assertThat(task(build).status()).isEqualTo("failed"); // the shadow product repo has no briefs
        assertThat(task(41).num("review_ok")).isZero();
        assertThat(shadow.calls()).noneMatch(c -> c.startsWith("merge") || c.startsWith("mergeSetupPr")
                || c.startsWith("mergeHandoff") || c.startsWith("comment") || c.startsWith("commitToMain")
                || c.startsWith("pushBranch") || c.startsWith("open pr") || c.startsWith("runRound")
                || c.startsWith("claude plan"));
        assertThat(shadow.calls()).contains("claude review 41");
    }
}
