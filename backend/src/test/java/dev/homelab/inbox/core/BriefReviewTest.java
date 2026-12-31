package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** HL-14: the brief reviewer also judges the structure of new code; that is a note and never a miss. */
class BriefReviewTest {

    private static final String ANSWER = """
            ```review
            {"summary": "fine", "criteria": [{"criterion": "c", "verdict": "pass", "note": ""}],
             "structure": ["app.ts: one function handles every route"]}
            ```""";

    @Test
    void aStructureNoteIsShownAndIsNoMiss() {
        BriefReview review = BriefReview.parse(ANSWER);
        assertThat(review.met()).isEqualTo(1);
        assertThat(review.comment("H-001", 1)).contains("📐 Structure (a note, not a miss):\n- app.ts: one function handles every route");
        assertThat(review.verdict()).isEqualTo("1 of 1 criteria met. fine. Structure: app.ts: one function handles every route");
    }

    @Test
    void theReviewerGetsTheRule() {
        assertThat(BriefReview.SYSTEM).contains("breaks the structure rule", "at\nmost 400 (600 for a test)");
    }
}
