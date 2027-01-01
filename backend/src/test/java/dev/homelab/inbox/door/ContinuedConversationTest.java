package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.conversation.ConversationSessions;
import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.voice.ClaudeVoiceAnswerer;
import dev.homelab.inbox.voice.ConversationMemory;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The continued conversation (H-037) on the real store: the quick answer sees every earlier message of kitt and Discord,
 * the lookup run uses one Claude session per conversation, the idle rule (fake clock), and the New conversation controls.
 */
class ContinuedConversationTest {

    static final String CLIENTS = "{\"clients\": {\"kitt\": {\"permissions\": [\"read\", \"write\", \"ask\"]},"
            + " \"discord\": {\"permissions\": [\"read\", \"write\", \"ask\"]}}}";

    static final class Tick extends Clock {
        Instant now = Instant.parse("2026-12-09T10:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    record Run(String session, boolean resume, String prompt) {}

    DoorFixture f;
    Tick clock;
    ConversationSessions sessions;
    ClaudeVoiceAnswerer answerer;
    final List<String> quickPrompts = new ArrayList<>();
    final List<Run> runs = new ArrayList<>();
    String quick = "The inbox.";
    String lookupError = "";

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset(CLIENTS);
        clock = new Tick();
        sessions = new ConversationSessions(f.store, clock, () -> 45);
        f.kitt.attachSessions(sessions);
        f.chat.attachSessions(sessions);
        RouteClaude claude = new RouteClaude() {
            @Override
            public RouteAnswer route(long taskId, String system, String prompt) {
                quickPrompts.add(prompt);
                return new RouteAnswer(quick, false, "");
            }

            @Override
            public RouteAnswer assist(long id, String prompt, boolean mayAct, String session, boolean resume) {
                runs.add(new Run(session, resume, prompt));
                if (!lookupError.isEmpty() && resume) {
                    return new RouteAnswer("", true, lookupError);
                }
                return new RouteAnswer("Looked it up.", false, "");
            }
        };
        answerer = new ClaudeVoiceAnswerer(claude, () -> Map.of(), f.chat, f.search, () -> "en", () -> true,
                new ConversationMemory(sessions, q -> ""));
        f.chat.attachAnswerer((q, lookingUp) -> answerer.answer(q, lookingUp, false));
    }

    /** What kitt's turn does: store the question, answer it, store the answer. */
    String ask(String client, String text) {
        f.store.append("chris", client, "question", text, null, null);
        String a = answerer.answer(text, () -> { }, false);
        f.store.append("box", client, "answer", a, null, null);
        return a;
    }

    void minutes(long m) {
        clock.now = clock.now.plus(Duration.ofMinutes(m));
    }

    @Test
    void aFollowUpSeesEveryEarlierMessageOfKittAndDiscordNothingCut() {
        for (int i = 1; i <= 30; i++) {
            ask(i % 2 == 0 ? "discord" : "kitt", "message number " + i);
        }
        quickPrompts.clear();
        ask("kitt", "and the other one?");
        String prompt = quickPrompts.get(0);
        assertThat(prompt).contains("Chris (kitt): message number 1\n").contains("Chris (discord): message number 2\n")
                .contains("Chris (discord): message number 30\n").contains("Kitt: The inbox.\n");
        assertThat(prompt).contains("Chris asked: and the other one?");
        assertThat(prompt.indexOf("message number 1\n")).isLessThan(prompt.indexOf("message number 30\n"));
        assertThat(prompt.indexOf("and the other one?")).isEqualTo(prompt.lastIndexOf("and the other one?"));  // asked once, not in the history
    }

    @Test
    void aFollowUpInDiscordSeesWhatWasSaidInKittAndDiscordsAnswerIsStored() {
        ask("kitt", "what runs on port 8105?");
        f.store.append("chris", "discord", "question", "and the other one?", null, null);
        quickPrompts.clear();
        quick = "Port 8121, the gate.";
        var r = f.chat.ask("discord", "and the other one?");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.get("answered")).isEqualTo(true);
        assertThat(r.get("answer")).isEqualTo("Port 8121, the gate.");
        assertThat(quickPrompts.get(0)).contains("Chris (kitt): what runs on port 8105?").contains("Kitt: The inbox.");
        // the answer is in the shared conversation, so the next question in kitt sees it too
        quickPrompts.clear();
        ask("kitt", "thanks, and the third?");
        assertThat(quickPrompts.get(0)).contains("Chris (discord): and the other one?").contains("Kitt: Port 8121, the gate.");
        assertThat(f.store.read(0, 100)).anyMatch(e -> "ask".equals(e.get("ref")) && "answer".equals(e.get("kind")));
    }

    @Test
    void discordAsksNothingOfClaudeWhenItIsSwitchedOffOrHasNoAnswer() {
        f.store.setSwitch("kitt_claude", false);
        assertThat(f.chat.ask("discord", "hello?").get("answered")).isEqualTo(false);
        f.store.setSwitch("kitt_claude", true);
        quick = "";
        assertThat(f.chat.ask("discord", "hello?").get("answered")).isEqualTo(false);
    }

    @Test
    void theFirstQuestionHasNoHistorySection() {
        ask("kitt", "how full is the disk?");
        assertThat(quickPrompts.get(0)).doesNotContain("Conversation so far");
    }

    @Test
    void twoConsecutiveLookupsUseTheSameClaudeSessionAndTheSecondIsToldOnlyWhatIsNew() {
        quick = "LOOKUP";
        ask("kitt", "show the voice logs");
        ask("discord", "and the deploy logs?");
        assertThat(runs).hasSize(2);
        assertThat(runs.get(1).session()).isEqualTo(runs.get(0).session());
        assertThat(runs.get(0).resume()).isFalse();
        assertThat(runs.get(1).resume()).isTrue();
        assertThat(runs.get(0).prompt()).doesNotContain("The conversation so far");
        assertThat(runs.get(1).prompt()).contains("What was said since your last lookup").contains("Chris asked: and the deploy logs?");
    }

    @Test
    void theFirstLookupAfterQuickAnswersIsToldTheWholeConversation() {
        ask("kitt", "my codeword is plum");
        quick = "LOOKUP";
        ask("kitt", "check the logs");
        assertThat(runs.get(0).prompt()).contains("The conversation so far").contains("Chris (kitt): my codeword is plum");
    }

    @Test
    void aNewConversationUsesANewSessionAndHasNoEarlierContext() {
        quick = "LOOKUP";
        ask("kitt", "show the voice logs");
        Object started = sessions.current().get("started");
        f.chat.newConversation("discord");
        quickPrompts.clear();
        ask("discord", "what did I just ask?");
        assertThat(quickPrompts.get(0)).doesNotContain("voice logs").doesNotContain("Conversation so far");
        assertThat(runs.get(1).session()).isNotEqualTo(runs.get(0).session());
        assertThat(runs.get(1).resume()).isFalse();
        assertThat(runs.get(1).prompt()).doesNotContain("voice logs");
        assertThat(started).isNotNull();
    }

    @Test
    void aSessionThatIsGoneIsReplacedOnceFromTheWholeConversation() {
        quick = "LOOKUP";
        ask("kitt", "first lookup");
        lookupError = "No conversation found with session ID";
        ask("kitt", "second lookup");
        assertThat(runs).hasSize(3);
        assertThat(runs.get(2).resume()).isFalse();
        assertThat(runs.get(2).session()).isNotEqualTo(runs.get(0).session());
        assertThat(runs.get(2).prompt()).contains("The conversation so far").contains("first lookup");
    }

    @Test
    void theIdleRuleAt44And45MinutesOnTheRealStore() {
        ask("kitt", "one");
        Object first = sessions.current().get("id");
        minutes(44);
        ask("kitt", "two");
        assertThat(sessions.current().get("id")).isEqualTo(first);
        minutes(45);
        ask("discord", "three");
        assertThat(sessions.current().get("id")).isNotEqualTo(first);
        assertThat(sessions.talkSince(0)).extracting(e -> e.get("text")).containsExactly("three", "The inbox.");
        assertThat(sessions.past()).hasSize(1);
    }

    @Test
    void kittListsTheConversationsAndStartsANewOne() throws Exception {
        ask("kitt", "one");
        Object first = sessions.current().get("id");
        var created = f.kitt.route("POST", "/api/conversations/new", Map.of(), null);
        assertThat(created.status()).isEqualTo(200);
        var list = f.kitt.route("GET", "/api/conversations", Map.of(), null);
        assertThat(list.status()).isEqualTo(200);
        assertThat(((Map<?, ?>) list.get("current")).get("started")).isNotNull();
        assertThat((List<?>) list.get("past")).hasSize(1);
        assertThat(list.get("idle_minutes")).isEqualTo(45);
        var old = f.kitt.route("GET", "/api/conversations/" + first, Map.of(), null);
        assertThat((List<?>) old.get("entries")).hasSize(2);  // the question and its answer
        assertThat(f.kitt.route("GET", "/api/conversations/999", Map.of(), null).status()).isEqualTo(404);
        assertThat(f.kitt.clientState().get("conversation")).isNotNull();
    }

    @Test
    void newConversationNeedsTheWritePermission() throws Exception {
        f.reset("{\"clients\": {\"kitt\": {\"permissions\": [\"read\"]}}}");
        assertThat(f.kitt.route("POST", "/api/conversations/new", Map.of(), null).status()).isEqualTo(403);
        assertThat(f.chat.newConversation("kitt").status()).isEqualTo(403);
        assertThat(f.kitt.route("GET", "/api/conversations", Map.of(), null).status()).isEqualTo(200);
    }
}
