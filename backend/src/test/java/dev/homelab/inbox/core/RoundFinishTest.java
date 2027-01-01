package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.Effects.ResearchRun;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * finish_round, the round flow and catch-up of main, ported from the Python tests (H-026 K2). Every test names the
 * Python test it covers. The effects are fakes: nothing is pushed, opened, merged, notified or started.
 */
class RoundFinishTest extends RoundFixture {

    // ---- finish_round: tests/test_inbox_events.py

    /** test_questions_of_a_task_are_stored_in_full (and the VRAAG branch: waiting, question, not stored twice) */
    @Test
    void aQuestionIsKeptInFullInTheConversationAndNotNotifiedTwice() throws Exception {
        running(5);
        String longText = "q ".repeat(3000);
        finish(5, "VRAAG: " + longText, null);
        assertThat(task(5).status()).isEqualTo("waiting");
        assertThat(task(5).str("question")).isEqualTo(longText.strip());
        assertThat(fx.notes).containsExactly("question|" + longText.strip() + "|http://homelab:8105/task/5|task:5");
        assertThat(fx.notifications).containsExactly("Inbox 5: question|" + longText.strip() + "|false");
        assertThat(fx.calls()).doesNotContain("push 5", "cleanup 5");
    }

    /** new (2026-11-29): the English markers work like the Dutch ones, which a running session may still use */
    @Test
    void theEnglishMarkersWorkLikeTheDutchOnes() throws Exception {
        running(60);
        finish(60, "QUESTION: which port?", null);
        assertThat(task(60).status()).isEqualTo("waiting");
        assertThat(task(60).str("question")).isEqualTo("which port?");
        running(61);
        finish(61, "ANSWER: it is 8105", null);
        assertThat(task(61).status()).isEqualTo("answered");
        assertThat(task(61).str("answer")).isEqualTo("it is 8105");
        running(62);
        finish(62, "REFUSED: not allowed", null);
        assertThat(task(62).status()).isEqualTo("refused");
        running(63);
        fx.commits = List.of("abc1234 one");
        finish(63, "DONE: made it\n\nSKILL-PROPOSAL: my-skill\ndescription: does a thing\nsteps here", null);
        assertThat(task(63).str("summary")).isEqualTo("made it");
        assertThat(fx.calls()).contains("proposeSkill 63 my-skill");
        assertThat(RoundFinisher.splitSkill("DONE: x\n\nSKILL-PROPOSAL: n\ndescription: d\nbody").proposal())
                .containsExactly("n", "d", "body");
    }

    // ---- finish_round: tests/test_inbox_followups.py

    /** test_capped_round_keeps_its_working_copy_for_continue */
    @Test
    void aCappedRoundKeepsItsWorkingCopyAndContinueCarriesOn() throws Exception {
        running(74, "rounds", "1");
        finish(74, "", "80 turns");
        assertThat(task(74).status()).isEqualTo("capped");
        assertThat(task(74).str("note")).isEqualTo("stopped at 80 turns");
        assertThat(fx.calls()).doesNotContain("cleanup 74");
        assertThat(fx.notifications).containsExactly("Inbox 74: stopped at 80 turns|no commits|true");
        new TaskActions(store, CoreSettings.shadowDefaults(), new Cancellations(), fx, fx, fx, fx, fx, Runnable::run,
                clock, "http://homelab:8105").retry(task(74), "");
        assertThat(task(74).num("reprepare")).isZero();
        assertThat(task(74).str("pending_input")).contains("asked to continue it. Your working copy is as you left it");
    }

    @Test
    void aCappedRoundThatPushedSaysSo() throws Exception {
        running(8);
        fx.commits = List.of("abc1234 first");
        finish(8, "KLAAR: x", "30 minutes");
        assertThat(task(8).str("note")).isEqualTo("stopped at 30 minutes; branch inbox/8 pushed");
        assertThat(fx.notifications).containsExactly("Inbox 8: stopped at 30 minutes|1 commit(s) on inbox/8|true");
    }

    // ---- finish_round: tests/test_inbox_research.py, class Finish

    private void research(long id, String created) throws Exception {
        running(id, "job", "research", "run_id", "3", "started", created);
        fx.run = Optional.of(new ResearchRun(3, "deep", "2026-11-18T09:58:00+00:00"));
    }

    /** test_report_has_mode_and_time_and_sources_and_stays_on_the_page */
    @Test
    void aResearchReportGetsModeAndTimeAndNothingIsPushed() throws Exception {
        research(9, "2026-11-18T09:58:00+00:00");
        finish(9, REPORT, null);
        Task t = task(9);
        assertThat(t.status()).isEqualTo("answered");
        assertThat(t.str("answer")).startsWith("Research report | mode: deep | time taken: 2 min 0 s\n\n");
        assertThat(t.str("answer")).contains("https://example.org/a");
        assertThat(fx.calls()).contains("cleanup 9").doesNotContain("push 9").noneMatch(c -> c.startsWith("open pr"));
        assertThat(fx.delivered).hasSize(1).first().isEqualTo(t.str("answer"));
        assertThat(fx.notes).isEmpty(); // a job writes no conversation note itself
    }

    /** test_page_question_delivers_nothing_extra / test_discord_question_gets_its_report: delivery is one call */
    @Test
    void theReportIsHandedToDeliveryOnceAndWithTheTaskLink() throws Exception {
        research(9, "2026-11-18T09:59:30+00:00");
        finish(9, REPORT, null);
        assertThat(fx.calls().stream().filter(c -> c.equals("deliver 9"))).hasSize(1);
        assertThat(task(9).str("answer")).contains("time taken: 30 s");
    }

    /** test_nothing_found_is_delivered_as_the_report */
    @Test
    void nothingFoundIsAValidReportWithoutANote() throws Exception {
        research(9, "2026-11-18T09:59:00+00:00");
        finish(9, "ANTWOORD: NIETS GEVONDEN\nNo source covers this.\n\n## Doorzocht\n- private: x\n- web: y", null);
        assertThat(task(9).str("answer")).contains("NIETS GEVONDEN").contains("## Doorzocht");
        assertThat(task(9).has("note")).isFalse();
    }

    /** test_report_without_sources_is_flagged (with the auto mode denials kept in the note) */
    @Test
    void aReportWithoutSourcesIsFlaggedInTheNote() throws Exception {
        research(9, "2026-11-18T09:59:00+00:00");
        finisher.finish(9, "/c", "ANTWOORD: ## Antwoord\nA claim.\n\n## Doorzocht\n- x", 2, null);
        assertThat(task(9).str("note")).isEqualTo("2 action(s) refused by auto mode; report check: no sources");
    }

    /** test_no_report_is_a_failure_not_a_pr */
    @Test
    void aResearchRunWithoutAReportFailsAndOpensNoPr() throws Exception {
        research(9, "2026-11-18T09:59:00+00:00");
        finish(9, "KLAAR: I changed things", null);
        assertThat(task(9).status()).isEqualTo("failed");
        assertThat(task(9).has("pr_number")).isFalse();
        assertThat(fx.notifications).hasSize(1);
        assertThat(fx.calls()).doesNotContain("push 9");
    }

    /** test_a_run_that_hits_its_limit_pushes_nothing */
    @Test
    void aResearchRunAtItsLimitPushesNothing() throws Exception {
        research(9, "2026-11-18T09:59:00+00:00");
        finish(9, "KLAAR: half", "6 minutes");
        assertThat(task(9).status()).isEqualTo("capped");
        assertThat(task(9).has("pr_number")).isFalse();
        assertThat(fx.notifications.get(0)).startsWith("Job research: stopped at 6 minutes|deep research not finished");
        assertThat(fx.calls()).contains("cleanup 9").doesNotContain("push 9");
    }

    // ---- finish_round: behaviour without its own Python test (the branches of queue.finish_round)

    @Test
    void anAnswerEndsTheTaskCleansUpAndNotesTheConversation() throws Exception {
        running(11);
        finish(11, "ANTWOORD: forty-two", null);
        assertThat(task(11).status()).isEqualTo("answered");
        assertThat(task(11).str("answer")).isEqualTo("forty-two");
        assertThat(fx.notes).containsExactly("answer|forty-two|http://homelab:8105/task/11|task:11");
        assertThat(fx.calls()).contains("cleanup 11").doesNotContain("push 11");
        assertThat(fx.notifications).containsExactly("Inbox 11: answer|forty-two|false");
    }

    @Test
    void theAnswerOfAJobIsDeliveredAndNotNotified() throws Exception {
        running(11, "job", "weekly");
        finish(11, "ANTWOORD: all quiet", null);
        assertThat(fx.delivered).containsExactly("all quiet");
        assertThat(fx.notifications).isEmpty();
        assertThat(fx.notes).isEmpty();
    }

    @Test
    void aRefusalKeepsTheReasonAndCleansUp() throws Exception {
        running(12);
        finish(12, "GEWEIGERD: F-019 forbids it", null);
        assertThat(task(12).status()).isEqualTo("refused");
        assertThat(task(12).str("summary")).isEqualTo("F-019 forbids it");
        assertThat(fx.calls()).contains("cleanup 12");
        assertThat(fx.notifications).containsExactly("Inbox 12: refused|F-019 forbids it|true");
    }

    @Test
    void aCancelledRoundEndsCancelledAndKeepsAPrWorkingCopy() throws Exception {
        running(13);
        running(14, "pr_number", "3");
        finish(13, "KLAAR: x", "cancelled");
        finish(14, "KLAAR: x", "cancelled");
        assertThat(task(13).status()).isEqualTo("cancelled");
        assertThat(task(14).status()).isEqualTo("cancelled");
        assertThat(fx.calls()).contains("cleanup 13").doesNotContain("cleanup 14");
    }

    @Test
    void noCommitsAndNoKindIsAFailureWithTheWholeTextAsSummary() throws Exception {
        running(15);
        finish(15, "I am not sure what to do", null);
        assertThat(task(15).status()).isEqualTo("failed");
        assertThat(task(15).str("summary")).isEqualTo("I am not sure what to do");
        assertThat(task(15).str("note")).isEqualTo("Claude gave no DONE/ANSWER/QUESTION and made no commits");
        assertThat(fx.calls()).contains("cleanup 15");
    }

    @Test
    void commitsOpenAPrWithTheTaskAndTheCommitsInItsBody() throws Exception {
        running(16);
        fx.commits = List.of("abc1234 one", "def5678 two");
        finish(16, "KLAAR: made it", null);
        Task t = task(16);
        assertThat(t.status()).isEqualTo("pr_open");
        assertThat(t.num("pr_number")).isEqualTo(77);
        assertThat(t.str("pr_url")).endsWith("/pull/77");
        assertThat(t.str("summary")).isEqualTo("made it");
        assertThat(fx.lastBody).contains("made it", "**Task** (via the homelab inbox, #16):", "- abc1234 one",
                "- def5678 two", "<!-- homelab-inbox task=16 -->");
        assertThat(fx.calls()).contains("open pr chrisfaber95/homelab inbox/16");
        assertThat(fx.notifications).containsExactly("Inbox 16: PR #77|made it|true");
        assertThat(fx.calls()).doesNotContain("merge chrisfaber95/homelab#77");
    }

    @Test
    void aTaskWithAPrGetsItsPrUpdatedNotANewOne() throws Exception {
        running(17, "pr_number", "5", "pr_url", "https://github.com/x/pull/5", "review", "old");
        fx.commits = List.of("abc1234 fix");
        finish(17, "KLAAR: fixed", null);
        assertThat(fx.opened).isZero();
        assertThat(task(17).status()).isEqualTo("pr_open");
        assertThat(task(17).has("review")).isFalse();
        assertThat(fx.notifications).containsExactly("Inbox 17: PR #5 updated|fixed|true");
    }

    @Test
    void aBriefTaskIsReviewedInsteadOfNotified() throws Exception {
        running(18, "brief", "H-026");
        fx.commits = List.of("abc1234 one");
        finish(18, "KLAAR: done", null);
        assertThat(fx.calls()).contains("reviewPr 18");
        assertThat(fx.notifications).isEmpty();
        running(19, "brief", "H-026", "pr_number", "6", "pr_url", "u");
        finish(19, "KLAAR: done", null);
        assertThat(fx.calls()).contains("reviewPr 19");
    }

    @Test
    void aBriefTaskPrBodyHidesTheBrief() throws Exception {
        CoreFixture.insert(db, 20, "homelab", "running", "brief", "H-026");
        store.update(20, TaskStore.fields("text", "Do K2.\n\nThis task is part of brief H-026: secret"));
        fx.commits = List.of("abc1234 one");
        finish(20, "KLAAR: done", null);
        assertThat(fx.lastBody).contains("Do K2.", "(Part of brief H-026.)").doesNotContain("secret");
    }

    @Test
    void aFailingPushFailsTheTaskInsteadOfLosingIt() throws Exception {
        running(21);
        fx.pushFails = new IllegalStateException("bundle failed: boom");
        finish(21, "KLAAR: done", null);
        assertThat(task(21).status()).isEqualTo("failed");
        assertThat(task(21).str("note")).isEqualTo("finishing failed: bundle failed: boom");
        assertThat(fx.notifications).containsExactly("Inbox 21 failed|bundle failed: boom|true");
    }

    @Test
    void aSkillProposalIsSplitOffAndOnlyKept_forKlaarAndAnswers() throws Exception {
        running(22);
        fx.commits = List.of("abc1234 one");
        finish(22, "KLAAR: done\n\nSKILL-VOORSTEL: my-skill\nbeschrijving: does a thing\nsteps here", null);
        assertThat(fx.calls()).contains("proposeSkill 22 my-skill");
        assertThat(task(22).str("summary")).isEqualTo("done");
        running(23);
        finish(23, "VRAAG: why\n\nSKILL-VOORSTEL: other\nbeschrijving: d\nsteps", null);
        running(24);
        fx.commits = List.of("abc1234 one");
        finish(24, "KLAAR: x\n\nSKILL-VOORSTEL: capped-one\nbeschrijving: d\nsteps", "80 turns");
        assertThat(fx.calls()).noneMatch(c -> c.startsWith("proposeSkill 23") || c.startsWith("proposeSkill 24"));
    }

    @Test
    void autoModeDenialsAreKeptInTheNote() throws Exception {
        running(25);
        finisher.finish(25, "/c", "ANTWOORD: ok", 3, null);
        assertThat(task(25).str("note")).isEqualTo("3 action(s) refused by auto mode");
    }
}
