package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.BriefParsing.Brief;
import dev.homelab.inbox.core.ShadowEffects;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DraftDatesTest {

    private static final Instant SINCE = Instant.parse("2026-11-16T09:30:05Z");

    private int asked;
    private RuntimeException fails;
    private final DraftDates dates = new DraftDates(new ShadowEffects() {
        @Override
        public Instant draftSince(String path) {
            asked++;
            if (fails != null) {
                throw fails;
            }
            return SINCE;
        }
    });

    private static Brief brief(String text) {
        return new Brief("H-1", "A brief", "draft", "must", List.of(), Map.of(), null, "homelab", "homelab/briefs/H-1.md", text);
    }

    @Test
    void theHistoryIsAskedOncePerTextOfABrief() {
        assertThat(dates.since(brief("one"))).isEqualTo(SINCE);
        assertThat(dates.since(brief("one"))).isEqualTo(SINCE);
        assertThat(asked).isEqualTo(1);
        dates.since(brief("two"));
        assertThat(asked).isEqualTo(2);
    }

    @Test
    void aFailureGivesNoDateAndIsAskedAgain() {
        fails = new IllegalStateException("git log: no");
        assertThat(dates.since(brief("one"))).isNull();
        fails = null;
        assertThat(dates.since(brief("one"))).isEqualTo(SINCE);
    }
}
