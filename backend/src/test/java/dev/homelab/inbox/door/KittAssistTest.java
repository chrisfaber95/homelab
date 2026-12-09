package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.voice.ClaudeVoiceAnswerer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Kitt as an assistant (docs/kitt.md): the quick answer, LOOKUP, and the lookup run with or without acting. */
class KittAssistTest {

    DoorFixture f;
    String quick = "Your disk is 40% used.";
    RouteAnswer looked = new RouteAnswer("The voice service refused port 8130 at 06:57.", false, "");
    final List<String> quickPrompts = new ArrayList<>();
    final List<String> assistPrompts = new ArrayList<>();
    final List<Boolean> assistActs = new ArrayList<>();
    boolean acts = true;
    int lookingUp;
    ClaudeVoiceAnswerer answerer;

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset(KittDoorTest.clients(KittDoorTest.ALL));
        RouteClaude claude = new RouteClaude() {
            @Override
            public RouteAnswer route(long taskId, String system, String prompt) {
                quickPrompts.add(prompt);
                return new RouteAnswer(quick, false, "");
            }

            @Override
            public RouteAnswer assist(long id, String prompt, boolean mayAct) {
                assistPrompts.add(prompt);
                assistActs.add(mayAct);
                return looked;
            }
        };
        answerer = new ClaudeVoiceAnswerer(claude, () -> Map.of("disk", Map.of("status", "OK", "text", "40% used")),
                f.chat, f.search, () -> "en", () -> acts);
    }

    @Test
    void anAnswerFromTheNotesNeedsNoLookup() {
        String a = answerer.answer("how full is the disk?", () -> lookingUp++, false);
        assertThat(a).isEqualTo("Your disk is 40% used.");
        assertThat(lookingUp).isZero();
        assertThat(assistPrompts).isEmpty();
    }

    @Test
    void lookupHandsOverToTheLookupRunAfterSayingSo() {
        quick = "LOOKUP";
        String a = answerer.answer("show me the last logs of the voice service", () -> lookingUp++, false);
        assertThat(a).isEqualTo("The voice service refused port 8130 at 06:57.");
        assertThat(lookingUp).isEqualTo(1);
        assertThat(assistPrompts).hasSize(1);
        assertThat(assistPrompts.get(0)).contains("Chris asked: show me the last logs of the voice service")
                .contains("disk: OK 40% used").contains("shown in kitt's chat").contains("You may act");
        assertThat(assistActs).containsExactly(true);
    }

    @Test
    void withActingOffTheLookupRunIsReadOnly() {
        quick = "LOOKUP";
        acts = false;
        answerer.answer("restart the f1-dashboard", () -> lookingUp++, true);
        assertThat(assistActs).containsExactly(false);
        assertThat(assistPrompts.get(0)).contains("Acting is switched off").contains("read out loud");
    }

    @Test
    void aFailedLookupSaysWhyInsteadOfStayingSilent() {
        quick = "LOOKUP";
        looked = new RouteAnswer("", true, "the lookup took longer than 300 s");
        String a = answerer.answer("what changed in the last claude-dashboard PR?", () -> lookingUp++, false);
        assertThat(a).isEqualTo("The lookup did not finish: the lookup took longer than 300 s.");
    }

    @Test
    void aSecretTheLookupRunSawIsScrubbedBeforeItIsSpokenOrShown() {
        quick = "LOOKUP";
        looked = new RouteAnswer("The log says token ghp_abcdefghijklmnopqrstuvwxyz0123456789 was refused.", false, "");
        String a = answerer.answer("why did the deploy fail?", () -> lookingUp++, true);
        assertThat(a).doesNotContain("ghp_abcdefghijklmnopqrstuvwxyz0123456789").contains("was refused");
    }

    @Test
    void theQuickAnswerUsesTheRankedSearchNotTheSlowAnswer() {
        f.search.found = Result.of(200, "results", List.of(Map.of("path", "docs/kitt.md", "location", "Which model answers",
                "date", "2026-12-09", "snippet", "Kitt uses Claude\nby default")));
        answerer.answer("which model answers kitt?", () -> lookingUp++, false);
        assertThat(f.search.finds).containsExactly("which model answers kitt?");
        assertThat(f.search.asked).isEmpty();
        assertThat(quickPrompts.get(0)).contains("docs/kitt.md · Which model answers · 2026-12-09: Kitt uses Claude by default");
    }

    @Test
    void theQuickAnswerIsToldToLookUpInsteadOfSayingItCannotCheck() {
        assertThat(answerer.system().replaceAll("\\s+", " ")).contains("answer with exactly LOOKUP").contains("Never say you cannot check");
    }
}
