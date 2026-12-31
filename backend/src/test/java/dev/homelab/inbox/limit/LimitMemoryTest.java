package dev.homelab.inbox.limit;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.limit.LimitState.Kind;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** HL-7: what the box remembers of Claude's usage limit, for how long, and over a restart. */
class LimitMemoryTest {

    private static final Instant START = Instant.parse("2026-12-09T10:00:00Z");
    private static final Instant RESET = START.plus(Duration.ofHours(3));

    final LimitBox.At clock = new LimitBox.At(START.toString());
    final LimitBox box = new LimitBox(clock);
    final LimitMemory memory = box.memory;

    @Test
    void nothingSaidIsUnknownAndNeverNotReached() throws Exception {
        assertThat(memory.now()).isEqualTo(LimitState.UNKNOWN);
        assertThat(box.endpoint().path("state").asString()).isEqualTo("unknown");
        assertThat(box.endpoint().path("reached").isNull()).as("null, not false").isTrue();
        assertThat(box.endpoint().path("known").asBoolean(true)).isFalse();
    }

    @Test
    void aReachedLimitLastsUntilItsResetAndIsUnknownAfterIt() {
        memory.reached("inbox task", RESET);
        clock.now = RESET.minusSeconds(1);
        assertThat(memory.now()).isEqualTo(new LimitState(Kind.REACHED, RESET, START, "inbox task"));
        clock.now = RESET;
        assertThat(memory.now().kind()).isEqualTo(Kind.UNKNOWN);
    }

    @Test
    void withoutAResetTimeItIsHeldForAnHour() {
        memory.reached("inbox task", null);
        clock.now = START.plus(Duration.ofMinutes(59));
        assertThat(memory.now().reached()).isTrue();
        clock.now = START.plus(LimitMemory.HOLD);
        assertThat(memory.now().kind()).isEqualTo(Kind.UNKNOWN);
    }

    @Test
    void anAnswerProvesNotReachedForHalfAnHourOnly() {
        memory.reached("inbox task", RESET);
        memory.answered("idea run");
        assertThat(memory.now().kind()).isEqualTo(Kind.NOT_REACHED);
        clock.now = START.plus(LimitMemory.FRESH);
        assertThat(memory.now().kind()).isEqualTo(Kind.UNKNOWN);
    }

    @Test
    void aSecondRefusalWithoutATimeKeepsTheTimeThatIsKnown() {
        memory.reached("inbox task", RESET);
        clock.now = START.plusSeconds(60);
        memory.reached("idea run", null);
        assertThat(memory.now().resetsAt()).isEqualTo(RESET);
        assertThat(memory.now().since()).as("reached since the first refusal").isEqualTo(START);
    }

    @Test
    void aFailureCountsOnlyWhenItIsTheLimit() {
        assertThat(memory.failed("inbox task", "boom")).isFalse();
        assertThat(memory.now().kind()).isEqualTo(Kind.UNKNOWN);
        assertThat(memory.failed("inbox task", "You've hit your 5-hour limit · resets 1pm (UTC)")).isTrue();
        assertThat(memory.now().resetsAt()).isEqualTo(RESET);
    }

    @Test
    void itSurvivesARestart() {
        memory.reached("inbox task", RESET);
        LimitMemory after = box.restarted();
        assertThat(after.now()).isEqualTo(memory.now());
        box.timers.clear();
        after.start();
        assertThat(box.timers).singleElement().extracting(LimitBox.Due::delay).isEqualTo(Duration.ofHours(3));
    }

    @Test
    void everyChangeIsPushedOnceAndSoIsTheEnd() {
        memory.reached("inbox task", RESET);
        memory.reached("idea run", RESET);
        assertThat(box.published).containsExactly("LIMIT reached");
        box.timers.get(0).task().run(); // too early: a timer never lifts a limit
        assertThat(box.published).hasSize(1);
        clock.now = RESET;
        box.timers.get(0).task().run();
        assertThat(box.published).containsExactly("LIMIT reached", "LIMIT unknown");
        memory.answered("inbox task");
        assertThat(box.published).endsWith("LIMIT not_reached");
    }

    @Test
    void aCheckAsksClaudeUnlessARecentAnswerSaysEnough() {
        box.probe = () -> memory.answered("router check");
        assertThat(memory.check().kind()).isEqualTo(Kind.NOT_REACHED);
        memory.check();
        assertThat(box.probes).isEqualTo(1);
        memory.reached("inbox task", RESET);
        memory.check(); // the limit may have been lifted early
        assertThat(box.probes).isEqualTo(2);
    }

    @Test
    void aBrokenStoreDoesNotBreakTheRunThatReports() {
        box.store.broken = true;
        assertThat(memory.now().kind()).isEqualTo(Kind.UNKNOWN);
        memory.reached("inbox task", RESET);
        assertThat(memory.now().reached()).isTrue();
    }
}
