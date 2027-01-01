package dev.homelab.inbox.limit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** HL-7: the Claude CLI's own words for a reached usage limit, and the reset time in them. */
class LimitMessageTest {

    private static final Instant NOW = Instant.parse("2026-12-09T10:00:00Z"); // 11:00 in Amsterdam

    @ParameterizedTest
    @CsvSource(delimiter = '#', value = {
            "Claude AI usage limit reached|4102444800 # 2100-01-01T00:00:00Z",
            "Claude AI usage limit reached|4102444800000 # 2100-01-01T00:00:00Z",
            "You've hit your limit · resets 3pm (Europe/Amsterdam) # 2026-12-09T14:00:00Z",
            "You've hit your limit · resets 9am (Europe/Amsterdam) # 2026-12-10T08:00:00Z",
            "You've hit your 5-hour limit · resets 1:10pm (UTC) # 2026-12-09T13:10:00Z",
            "You've hit your 5-hour limit · resets 12am (UTC) # 2026-12-10T00:00:00Z",
            "You've hit your weekly limit · resets Dec 12, 9am (UTC) # 2026-12-12T09:00:00Z",
            "You've hit your weekly limit · resets Jan 3 at 9:30am (UTC) # 2027-01-03T09:30:00Z",
            "Usage limit reached. It resets at 14:30 (UTC) # 2026-12-09T14:30:00Z"})
    void readsTheResetTime(String text, String expected) {
        assertThat(LimitMessage.read(text, NOW)).get().extracting(LimitMessage.Hit::resetsAt).isEqualTo(Instant.parse(expected));
    }

    @ParameterizedTest
    @ValueSource(strings = {"You've hit your limit", "You've reached your Opus limit", "Session limit reached",
            "You're out of extra usage", "usage limit reached, resets in 3 hours", "You've hit your limit · resets 3pm (Mars/Base)",
            "You've hit your limit · resets 25:99 (UTC)"})
    void aLimitWithoutAReadableTimeIsStillALimit(String text) {
        assertThat(LimitMessage.read(text, NOW)).get().extracting(LimitMessage.Hit::resetsAt).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "boom", "rate limited", "API Error: Rate limit reached", "the time limit of 5 minutes was reached",
            "No conversation found"})
    void otherFailuresAreNotTheLimit(String text) {
        assertThat(LimitMessage.read(text, NOW)).isEmpty();
    }

    @Test
    void noTextIsNotTheLimit() {
        assertThat(LimitMessage.isLimit(null)).isFalse();
    }
}
