package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/** H-038: whether a message starts an idea run and for which project. The model decides, the words are hints. */
class IdeaRoutingTest extends IdeaRunSetup {

    @Test
    void aTriggerWordIsAHintTheModelCanOverrule() throws Exception {
        onTrigger = "Your disk is 40% used.";
        assertThat(answerer.answer("don't brainstorm, just tell me how full the disk is", () -> { }, false))
                .isEqualTo("Your disk is 40% used.");
        assertThat(quickPrompts.get(0)).contains("Hints from fixed word patterns").contains("brainstorm");
        assertThat(runs.running()).isNull();
        assertThat(model.requests).isEmpty();
    }

    @Test
    void aMessageWithoutTriggerWordsGetsNoHint() throws Exception {
        answerer.answer("how full is the disk?", () -> { }, false);
        assertThat(quickPrompts.get(0)).doesNotContain("Hints from fixed word patterns");
    }

    @Test
    void whenTheRoutingCallFailsATriggerWordStillStartsARun() throws Exception {
        quickFails = true;
        assertThat(answerer.answer("brainstorm something", () -> { }, false)).contains("idea mode");
        await(model.started);
    }

    @Test
    void whenTheRoutingCallFailsAPlainQuestionGetsNoAnswer() throws Exception {
        quickFails = true;
        assertThat(answerer.answer("how full is the disk?", () -> { }, false)).isNull();
        assertThat(runs.running()).isNull();
    }

    @Test
    void aGuessedProjectIsSaidAndGivenToTheRun() throws Exception {
        guess = "PROJECT kitt";
        String said = answerer.answer("brainstorm how to make you better at helping me", () -> { }, false);
        assertThat(said).contains("ideas for kitt").contains("my reading").contains("idea mode");
        await(model.started);
        assertThat(model.requests.get(0).prompt()).contains("Chris named the project kitt").contains("Stay on kitt");
    }

    @Test
    void theGuessIsToldTheProjectsAndWhatTheyAre() throws Exception {
        answerer.answer("brainstorm something", () -> { }, false);
        assertThat(guessPrompts).hasSize(1);
        assertThat(guessPrompts.get(0)).contains("- kitt").contains("- forge: Forge starts and stops the build machine.")
                .contains("Chris asked: brainstorm something");
    }

    @Test
    void aSureNoneStartsARunOutsideTheProjects() throws Exception {
        guess = "PROJECT NONE";
        assertThat(answerer.answer("brainstorm a new hobby project", () -> { }, false))
                .contains("ideas outside your current projects");
        await(model.started);
        assertThat(model.requests.get(0).prompt()).contains("Chris named none of them");
    }

    @Test
    void aNamedProjectIsAHintAndTheModelDecides() throws Exception {
        guess = "PROJECT NONE";
        assertThat(answerer.answer("brainstorm something new, not another forge feature", () -> { }, false))
                .contains("ideas outside your current projects");
        await(model.started);
        assertThat(guessPrompts.get(0)).contains("The words name the project forge");
        assertThat(model.requests.get(0).prompt()).contains("Chris named none of them");
    }

    @Test
    void aPlainlyNamedProjectTheModelConfirmsIsNotCalledAReading() throws Exception {
        guess = "PROJECT forge";
        assertThat(answerer.answer("brainstorm new ideas for forge", () -> { }, false)).contains("ideas for forge")
                .doesNotContain("my reading");
        await(model.started);
        assertThat(guessPrompts).hasSize(1);
        assertThat(model.requests.get(0).prompt()).contains("Stay on forge");
    }

    @Test
    void selfImproveIsAHintForKitt() throws Exception {
        quick = "IDEA";
        guess = "PROJECT kitt";
        assertThat(answerer.answer("I want you to self-improve. What could we do?", () -> { }, false))
                .contains("ideas for kitt");
        await(model.started);
        assertThat(guessPrompts.get(0)).contains("address kitt itself");
    }

    @Test
    void whenTheGuessFailsTheNamedProjectIsTheFallback() throws Exception {
        guess = "I think it is about forge";
        assertThat(answerer.answer("brainstorm ideas for forge", () -> { }, false)).contains("ideas for forge")
                .contains("my reading");
        await(model.started);
        assertThat(model.requests.get(0).prompt()).contains("Stay on forge");
    }

    @Test
    void whenTheGuessFailsAndNoProjectIsNamedTheRunIsOutsideTheProjects() throws Exception {
        guessFails = true;
        assertThat(answerer.answer("brainstorm something", () -> { }, false))
                .contains("ideas outside your current projects");
        await(model.started);
    }

    @Test
    void whenUnsureKittAsksAndStartsNothing() throws Exception {
        guess = "UNSURE forge";
        String said = answerer.answer("brainstorm how to make it faster", () -> { }, false);
        assertThat(said).contains("Before I go into idea mode").contains("forge").contains("something new");
        assertThat(runs.running()).isNull();
        assertThat(model.requests).isEmpty();
    }

    @Test
    void theAnswerGoesToTheModelWithItsHints() throws Exception {
        guess = "UNSURE forge";
        answerer.answer("brainstorm how to make it faster", () -> { }, false);
        guess = "PROJECT kitt";
        assertThat(answerer.answer("kitt", () -> { }, false)).contains("ideas for kitt").contains("idea mode");
        await(model.started);
        assertThat(guessPrompts).hasSize(2);
        assertThat(guessPrompts.get(1)).contains("Chris answered: kitt").contains("The words name the project kitt")
                .contains("Chris asked: brainstorm how to make it faster");
        assertThat(model.requests.get(0).prompt()).contains("brainstorm how to make it faster")
                .contains("Chris answered: kitt").contains("Stay on kitt");
    }

    @Test
    void yesIsAHintForTheOfferedGuess() throws Exception {
        guess = "UNSURE forge";
        answerer.answer("brainstorm how to make it faster", () -> { }, false);
        guess = "PROJECT forge";
        assertThat(answerer.answer("yes", () -> { }, false)).contains("ideas for forge");
        await(model.started);
        assertThat(guessPrompts.get(1)).contains("starts with a yes").contains("(forge)");
    }

    @Test
    void somethingNewIsAHintForNoProject() throws Exception {
        guess = "UNSURE forge";
        answerer.answer("brainstorm how to make it faster", () -> { }, false);
        guess = "PROJECT NONE";
        assertThat(answerer.answer("something new", () -> { }, false)).contains("ideas outside your current projects");
        await(model.started);
        assertThat(guessPrompts.get(1)).contains("maybe no project");
        assertThat(model.requests.get(0).prompt()).contains("Chris named none of them");
    }

    @Test
    void anAnswerWithoutHintsIsReadByTheModel() throws Exception {
        guess = "UNSURE forge";
        answerer.answer("brainstorm how to make it faster", () -> { }, false);
        guess = "PROJECT f1-dashboard";
        assertThat(answerer.answer("the racing one", () -> { }, false)).contains("ideas for f1-dashboard");
        await(model.started);
        assertThat(guessPrompts.get(1)).contains("Chris answered: the racing one").doesNotContain("Hints from");
    }

    @Test
    void whenTheGuessFailsOnTheAnswerTheWordsAreTheFallback() throws Exception {
        guess = "UNSURE forge";
        answerer.answer("brainstorm how to make it faster", () -> { }, false);
        guessFails = true;
        assertThat(answerer.answer("yes", () -> { }, false)).contains("ideas for forge");
        await(model.started);
    }

    @Test
    void anAnswerTheModelCannotPlaceIsANewMessage() throws Exception {
        guess = "UNSURE forge";
        answerer.answer("brainstorm how to make it faster", () -> { }, false);
        guess = "UNSURE NONE";
        assertThat(answerer.answer("how full is the disk?", () -> { }, false)).isEqualTo("Your disk is 40% used.");
        assertThat(model.requests).isEmpty();
        // the question is dropped: a later "kitt" is just a message
        assertThat(answerer.answer("kitt", () -> { }, false)).isEqualTo("Your disk is 40% used.");
        assertThat(runs.running()).isNull();
    }

    @Test
    void theQuestionExpires() throws Exception {
        DoorFixture.MutableClock clock = new DoorFixture.MutableClock("2026-12-15T10:00:00Z");
        answerer.useClock(clock);
        guess = "UNSURE forge";
        answerer.answer("brainstorm how to make it faster", () -> { }, false);
        clock.advance(Duration.ofMinutes(11));
        guess = "PROJECT kitt";
        assertThat(answerer.answer("kitt", () -> { }, false)).isEqualTo("Your disk is 40% used.");
        assertThat(runs.running()).isNull();
    }

    @Test
    void whileARunWorksKittDoesNotAskWhichProject() throws Exception {
        answerer.answer("brainstorm one", () -> { }, false);
        await(model.started);
        guess = "UNSURE forge";
        assertThat(answerer.answer("brainstorm two", () -> { }, false)).contains("already working");
    }
}
