package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.Effects.Result;
import org.junit.jupiter.api.Test;

/** A round of a task around its finish: main merged in first, the session, the prompt, and what fails before Claude runs. */
class RoundRunTest extends RoundFixture {

    // ---- conflict rounds: tests/test_inbox_catch_up.py, class CatchUpMain

    /** test_a_pr_is_left_to_the_github_poller */
    @Test
    void aPrIsLeftToTheGithubPoller() throws Exception {
        running(119, "pr_number", "7");
        assertThat(catchUp.catchUp(task(119))).isEmpty();
        assertThat(fx.calls()).noneMatch(c -> c.startsWith("behind") || c.startsWith("sync"));
    }

    /** test_a_branch_that_already_has_main_is_not_touched */
    @Test
    void aBranchThatAlreadyHasMainIsNotTouched() throws Exception {
        running(119);
        fx.answers.put("behind", new Result(1, ""));
        assertThat(catchUp.catchUp(task(119))).isEmpty();
        assertThat(fx.calls()).containsExactly("behind 119");
    }

    /** test_no_working_copy_is_not_touched */
    @Test
    void noWorkingCopyIsNotTouched() throws Exception {
        running(119);
        fx.answers.put("behind", new Result(2, "geen werkkopie"));
        assertThat(catchUp.catchUp(task(119))).isEmpty();
        assertThat(fx.calls()).containsExactly("behind 119");
    }

    /** test_a_clean_merge_is_told_to_the_task */
    @Test
    void aCleanMergeIsToldToTheTask() throws Exception {
        running(119);
        fx.answers.put("behind", new Result(0, ""));
        assertThat(catchUp.catchUp(task(119))).contains("merged into your branch");
        assertThat(fx.calls()).containsExactly("behind 119", "sync 119",
                "log t119 info merged main into inbox/119 before this round");
    }

    /** test_conflicts_name_the_files */
    @Test
    void conflictsNameTheFiles() throws Exception {
        running(119);
        fx.answers.put("behind", new Result(0, ""));
        fx.answers.put("sync", new Result(4, "package.json\nclient/src/main.ts\n"));
        String out = catchUp.catchUp(task(119));
        assertThat(out).contains("- package.json", "- client/src/main.ts", "commit the merge");
        assertThat(fx.calls()).contains("log t119 info main conflicts with inbox/119 in 2 file(s)");
    }

    /** test_a_failed_merge_hands_over_the_command */
    @Test
    void aFailedMergeHandsOverTheCommand() throws Exception {
        running(119);
        fx.answers.put("behind", new Result(0, ""));
        fx.answers.put("sync", new Result(1, "git merge origin/main failed without conflicts (uncommitted changes?)"));
        String out = catchUp.catchUp(task(119));
        assertThat(out).contains("uncommitted changes", "safe.directory");
        assertThat(fx.calls()).anyMatch(c -> c.startsWith("log t119 error could not merge main into inbox/119: "));
    }

    // ---- conflict rounds: tests/test_inbox_catch_up.py, class RoundGetsMain

    private void retried() throws Exception {
        CoreFixture.insert(db, 119, "homelab", "queued", "rounds", "1", "pending_input", "Retried by the user.");
        store.update(119, TaskStore.fields("text", "scaffold it"));
        fx.answers.put("behind", new Result(0, ""));
    }

    /** test_retried_round_merges_main_and_keeps_the_users_note */
    @Test
    void aRetriedRoundMergesMainAndKeepsTheUsersNote() throws Exception {
        retried();
        flow.run(119);
        assertThat(fx.calls()).contains("behind 119", "sync 119").noneMatch(c -> c.startsWith("prepare"));
        assertThat(fx.prompts).hasSize(1);
        assertThat(fx.prompts.get(0)).startsWith("Retried by the user.").contains("merged into your branch");
    }

    /** test_first_round_does_not_sync */
    @Test
    void theFirstRoundDoesNotSync() throws Exception {
        retried();
        store.update(119, TaskStore.fields("rounds", 0));
        flow.run(119);
        assertThat(fx.calls()).contains("prepare 119 homelab").noneMatch(c -> c.startsWith("behind") || c.startsWith("sync"));
        assertThat(fx.prompts.get(0)).contains("scaffold it").startsWith("Task for the repo homelab:");
    }

    // ---- run_round around it (no separate Python test; the paths finish_round depends on)

    @Test
    void aRoundCountsUpClearsItsInputAndHandsTheResultToFinish() throws Exception {
        retried();
        fx.outcome = new Effects.Sessions.Outcome("ANTWOORD: fine\nGEHEUGEN: voorkeur x", 1, null);
        flow.run(119);
        Task t = task(119);
        assertThat(t.status()).isEqualTo("answered");
        assertThat(t.num("rounds")).isEqualTo(2);
        assertThat(t.has("pending_input")).isFalse();
        assertThat(t.num("restarts")).isZero();
        assertThat(t.str("note")).isEqualTo("1 action(s) refused by auto mode");
        assertThat(afterRounds).containsExactly("119:[block]");
        assertThat(fx.calls()).contains("stream 119 resume");
    }

    /** test_inbox_dead_session.RoundMode.test_existing_session_is_resumed */
    @Test
    void anExistingSessionIsResumed() throws Exception {
        retried();
        fx.outcome = new Effects.Sessions.Outcome("KLAAR: x", 0, null);
        flow.run(119);
        assertThat(fx.calls()).contains("session 119", "stream 119 resume");
        assertThat(fx.prompts.get(0)).startsWith("Retried by the user.");
    }

    /** test_inbox_dead_session.RoundMode.test_missing_session_starts_a_new_one_with_the_task_text */
    @Test
    void aMissingSessionStartsANewOneWithTheTaskText() throws Exception {
        retried();
        fx.answers.put("session", new Result(1, ""));
        fx.outcome = new Effects.Sessions.Outcome("KLAAR: x", 0, null);
        flow.run(119);
        assertThat(fx.calls()).contains("stream 119 new").doesNotContain("stream 119 resume");
        assertThat(fx.prompts.get(0)).contains("scaffold it").contains("Retried by the user.")
                .contains("fresh session");
    }

    @Test
    void aCappedRoundHandsNoMemoryBlocksOn() throws Exception {
        retried();
        fx.outcome = new Effects.Sessions.Outcome("", 0, "80 turns");
        flow.run(119);
        assertThat(afterRounds).containsExactly("119:[]");
    }

    @Test
    void aFailedPrepareFailsTheTaskAndCleansUp() throws Exception {
        retried();
        store.update(119, TaskStore.fields("reprepare", 1));
        fx.answers.put("prepare", new Result(1, "no space"));
        flow.run(119);
        assertThat(task(119).status()).isEqualTo("failed");
        assertThat(task(119).str("note")).isEqualTo("making the working copy failed: no space");
        assertThat(fx.calls()).contains("cleanup 119").doesNotContain("stream 119 resume");
        assertThat(afterRounds).containsExactly("119:[]");
    }

    @Test
    void anUnknownRepoFailsAndTheRouterAndPlannerAreNotMine() throws Exception {
        CoreFixture.insert(db, 30, "gone", "queued");
        CoreFixture.insert(db, 31, "auto", "queued");
        CoreFixture.insert(db, 32, "brief", "queued");
        flow.run(30);
        flow.run(31);
        flow.run(32);
        assertThat(task(30).str("note")).isEqualTo("the repo isn't (or is no longer) in the list");
        assertThat(fx.calls()).contains("route 31", "plan 32");
    }

    @Test
    void withTheShadowEffectsNothingRealHappens() throws Exception {
        // The default wiring: a plain ShadowEffects does no push, no PR, no merge, no notification of its own.
        running(40);
        ShadowEffects shadow = new ShadowEffects();
        new RoundFinisher(store, shadow, shadow, shadow, shadow, shadow, shadow, shadow, shadow, Runnable::run, clock, "")
                .finish(40, "/c", "KLAAR: x", 0, null);
        assertThat(task(40).status()).isEqualTo("failed"); // the shadow push finds no commits
        assertThat(shadow.calls()).noneMatch(c -> c.startsWith("merge") || c.startsWith("open pr"));
    }
}
