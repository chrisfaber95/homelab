package dev.homelab.inbox.limit;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.CommandRunner.Command;
import dev.homelab.inbox.core.CommandRunner.Finished;
import dev.homelab.inbox.limit.LimitState.Kind;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** HL-7: every one-process Claude run is recognised by its command and its output is read for the limit. */
class LimitWatchTest {

    private static final String REFUSED = "{\"type\":\"result\",\"is_error\":true,\"result\":\"You've hit your 5-hour limit · resets 1:10pm (UTC)\"}";
    private static final String ANSWER = "{\"type\":\"result\",\"is_error\":false,\"result\":\"An essay about the usage limit reached.\"}";

    final LimitBox box = new LimitBox(new LimitBox.At("2026-12-09T10:00:00Z"));

    private LimitState after(String command, String stdout, String stderr, int code) {
        Finished done = new Finished(code, stdout, stderr, false);
        assertThat(new LimitWatch(c -> done, box.memory).run(Command.of(command.split(" ")))).isSameAs(done);
        return box.memory.now();
    }

    @ParameterizedTest
    @CsvSource({"python3 -I /r/round.py 11 abc new,inbox task", "python3 -I /r/route.py 11,task router",
            "python3 -I /r/route.py 11 answer,task router", "python3 -I /r/review.py 11,brief review",
            "python3 -I /r/draft.py d3,job draft", "sudo -n -u claude /b/homelab-kitt-assist 4 read,kitt's lookup",
            "sudo -n -u claude /b/homelab-kitt-idea 4 opus,idea run",
            "sudo -n -u inbox /usr/local/bin/homelab-inbox-task plan r12,brief planner"})
    void everyClaudeRunHasItsName(String command, String source) {
        assertThat(LimitWatch.source(List.of(command.split(" ")))).contains(source);
    }

    @ParameterizedTest
    @CsvSource({"git fetch origin", "gh pr view 3", "sudo -n -u inbox /usr/local/bin/homelab-inbox-task prepare t12 homelab"})
    void otherCommandsAreLeftAlone(String command) {
        assertThat(LimitWatch.source(List.of(command.split(" ")))).isEmpty();
        assertThat(after(command, "usage limit reached", "", 1)).isEqualTo(LimitState.UNKNOWN);
    }

    @Test
    void theRunnersEventCarriesClaudesDocument() {
        LimitState s = after("python3 /r/round.py 1", "{\"event\":\"log\",\"text\":\"x\"}\n{\"event\":\"result\",\"raw\":" + REFUSED + "}", "", 1);
        assertThat(s.reached()).isTrue();
        assertThat(s.resetsAt()).hasToString("2026-12-09T13:10:00Z");
        assertThat(s.source()).isEqualTo("inbox task");
    }

    @Test
    void aRunnerWithoutADocumentIsReadFromItsErrorText() {
        assertThat(after("python3 /r/route.py 1",
                "{\"event\":\"result\",\"is_error\":true,\"raw\":null,\"stderr\":\"Claude AI usage limit reached|4102444800\"}", "", 0)
                .reached()).isTrue();
    }

    @Test
    void aRejectedEventGivesTheTimeTheMessageLacks() {
        LimitState s = after("/b/homelab-kitt-idea 1 opus",
                "{\"type\":\"rate_limit_event\",\"rate_limit_info\":{\"status\":\"rejected\",\"resetsAt\":4102444800}}\n"
                        + "{\"type\":\"result\",\"is_error\":true,\"result\":\"nope\"}", "", 1);
        assertThat(s.resetsAt()).hasToString("2100-01-01T00:00:00Z");
    }

    @Test
    void plainTextOnAnyStreamCountsWhenTheRunFailed() {
        assertThat(after("/b/homelab-kitt-idea 1 opus", "Claude AI usage limit reached|4102444800", "", 1).reached()).isTrue();
        box.memory.answered("x");
        assertThat(after("/b/homelab-kitt-idea 1 opus", "", "You've hit your weekly limit", 1).reached()).isTrue();
    }

    @Test
    void anAnswerThatTalksAboutLimitsIsAnAnswer() {
        assertThat(after("/b/homelab-kitt-idea 1 opus", ANSWER, "warning: usage limit reached soon", 0).kind()).isEqualTo(Kind.NOT_REACHED);
    }

    @Test
    void anotherFailureSaysNothing() {
        assertThat(after("python3 /r/round.py 1", "", "boom", 1)).isEqualTo(LimitState.UNKNOWN);
    }
}
