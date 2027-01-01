package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.conversation.ConversationSessions;
import dev.homelab.inbox.conversation.ConversationSummaries;
import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.voice.ClaudeVoiceAnswerer;
import dev.homelab.inbox.voice.ConversationMemory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The summary of every ended conversation (H-037) on the real store: one note per conversation in a test inbox, secrets
 * left out, the fallback when the inbox cannot be written, answers from a summary, and the habit pass's anonymised input.
 */
class ConversationSummaryTest {

    static final String TOKEN = "ghp_" + "a1B2c3D4e5F6g7H8i9J0k1L2m3N4";
    static final String SUMMARY = "{\"decisions\": [\"Kitt keeps Piper for Dutch.\"], \"facts\": [], \"commands\": "
            + "[\"Chris asked for the desk light on; it worked.\"], \"small_talk\": \"Chris said good morning.\"}";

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

    @TempDir
    Path inbox;
    DoorFixture f;
    Tick clock;
    ConversationSessions sessions;
    ConversationSummaries summaries;
    ClaudeVoiceAnswerer answerer;
    final List<String> summaryPrompts = new ArrayList<>();
    final List<String> quickPrompts = new ArrayList<>();
    String summaryAnswer = SUMMARY;
    boolean summaryFails;
    boolean lookup;
    final List<String> assistPrompts = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset("{\"clients\": {\"kitt\": {\"permissions\": [\"read\", \"write\", \"ask\"]}}}");
        clock = new Tick();
        sessions = new ConversationSessions(f.store, clock, () -> 45);
        RouteClaude claude = new RouteClaude() {
            @Override
            public RouteAnswer route(long taskId, String system, String prompt) {
                if (system.startsWith("You summarise")) {
                    summaryPrompts.add(prompt);
                    return summaryFails ? new RouteAnswer("", true, "limit") : new RouteAnswer(summaryAnswer, false, "");
                }
                quickPrompts.add(prompt);
                return new RouteAnswer(lookup ? "LOOKUP" : "From the summary.", false, "");
            }

            @Override
            public RouteAnswer assist(long id, String prompt, boolean mayAct) {
                assistPrompts.add(prompt);
                return new RouteAnswer("Looked up.", false, "");
            }
        };
        summaries = new ConversationSummaries(new ConversationSummaries.Kv() {
            @Override
            public String get(String key) {
                return f.store.kv(key);
            }

            @Override
            public void put(String key, String value) {
                f.store.setKv(key, value);
            }
        }, () -> claude, null, Runnable::run, inbox);
        sessions.addListener(summaries);
        answerer = new ClaudeVoiceAnswerer(claude, () -> Map.of(), f.chat, f.search, () -> "en", () -> true,
                new ConversationMemory(sessions, summaries::promptBlock));
    }

    void say(String text) {
        f.store.append("chris", "kitt", "question", text, null, null);
        f.store.append("box", "kitt", "answer", "Understood.", null, null);
    }

    void idleEnd() {
        clock.now = clock.now.plus(Duration.ofMinutes(45));
        f.store.append("chris", "kitt", "question", "a message after the quiet period", null, null);
    }

    List<Path> notes() throws IOException {
        try (Stream<Path> s = Files.list(inbox)) {
            return s.toList();
        }
    }

    @Test
    void aOneMessageConversationGetsASummaryWhenItEndsIdle() throws Exception {
        f.store.append("chris", "kitt", "message", "good morning", null, null);
        idleEnd();
        assertThat(summaryPrompts).hasSize(1);
        assertThat(notes()).hasSize(1);
        Path note = notes().get(0);
        assertThat(note.getFileName().toString()).matches("2026-12-09-kitt-conversation-[0-9]{4}\\.md");
        assertThat(Files.readString(note)).startsWith("# Kitt conversation, 2026-12-09");
    }

    @Test
    void aOneMessageConversationEndedByTheNewConversationControlGetsASummaryToo() throws Exception {
        f.store.append("chris", "kitt", "message", "hello", null, null);
        sessions.startNew();
        assertThat(notes()).hasSize(1);
        assertThat(sessions.current().get("id")).isEqualTo(2L);  // and the fresh conversation began
    }

    @Test
    void anEmptyConversationEndsWithoutASummaryBecauseNothingWasSaid() throws Exception {
        sessions.startNew();
        assertThat(summaryPrompts).isEmpty();
    }

    @Test
    void thePartsComeInOrderAnEmptyOneIsLeftOutAndSmallTalkSaysWhatItIsKeptFor() throws Exception {
        say("what did we decide about Dutch?");
        idleEnd();
        String text = Files.readString(notes().get(0));
        assertThat(text.indexOf("## Decisions")).isPositive().isLessThan(text.indexOf("## Commands"));
        assertThat(text.indexOf("## Commands")).isLessThan(text.indexOf("## Small talk"));
        assertThat(text).doesNotContain("## Facts");  // empty: left out
        assertThat(text).contains("Kept to train kitt's tone and as a note for Chris.");
        assertThat(text).contains("- Chris asked for the desk light on; it worked.").contains("Chris said good morning.");
    }

    @Test
    void whenClaudeSaysAllPartsAreEmptyTheNoteStillExists() throws Exception {
        summaryAnswer = "{\"decisions\": [], \"facts\": [], \"commands\": [], \"small_talk\": \"\"}";
        say("ok");
        idleEnd();
        assertThat(Files.readString(notes().get(0))).contains("## Small talk").doesNotContain("## Decisions");
    }

    @Test
    void aTokenInTheConversationNeverReachesClaudeOrTheNote() throws Exception {
        say("my token is " + TOKEN + " keep it safe");
        summaryAnswer = "{\"decisions\": [], \"facts\": [\"The token is " + TOKEN + ".\"], \"commands\": [], "
                + "\"small_talk\": \"Chris mentioned " + TOKEN + ".\"}";  // Claude copied it anyway
        idleEnd();
        assertThat(summaryPrompts.get(0)).doesNotContain(TOKEN);
        String note = Files.readString(notes().get(0));
        assertThat(note).doesNotContain(TOKEN).doesNotContain("a1B2c3D4");
        assertThat(f.store.kv(ConversationSummaries.KEY)).doesNotContain(TOKEN);
    }

    @Test
    void internalIdsAreLeftOutOfTheNote() throws Exception {
        summaryAnswer = "{\"decisions\": [\"Use session 123e4567-e89b-12d3-a456-426614174000 again.\"], \"facts\": [],"
                + " \"commands\": [], \"small_talk\": \"\"}";
        say("hi");
        idleEnd();
        assertThat(Files.readString(notes().get(0))).doesNotContain("123e4567");
    }

    @Test
    void aConversationIsSummarisedOnce() throws Exception {
        say("hello");
        idleEnd();
        summaries.ended(new ConversationSessions.Ended(1, "2026-12-09T10:00:00+00:00", "2026-12-09T10:45:00+00:00", "idle", List.of()));
        summaries.summarisePending();
        assertThat(summaryPrompts).hasSize(1);
        assertThat(notes()).hasSize(1);
    }

    @Test
    void whenTheInboxCannotBeWrittenTheSummaryIsKeptOnTheBoxAndTheFreshConversationStarts() throws Exception {
        assertThat(inbox.toFile().setWritable(false)).isTrue();  // no access: the service account cannot write here
        var broken = summaries;
        say("hello");
        idleEnd();
        var list = broken.list();
        assertThat(list).hasSize(1);
        assertThat(list.get(0).get("vault")).isEqualTo("kept");
        assertThat(list.get(0).get("first_line")).isEqualTo("Kitt keeps Piper for Dutch.");
        assertThat(broken.promptBlock("what did we decide last time?")).contains("Kitt keeps Piper for Dutch.");  // still usable from the box's own store
        assertThat(sessions.current().get("id")).isEqualTo(2L);
        inbox.toFile().setWritable(true);
        assertThat(notes()).isEmpty();
    }

    @Test
    void aKeptSummaryIsWrittenToTheVaultOnceItCanBeWithoutAskingClaudeAgain() throws Exception {
        assertThat(inbox.toFile().setWritable(false)).isTrue();
        say("hello");
        idleEnd();
        summaries.retryKept();  // still no access: it stays kept, nothing is written
        assertThat(summaries.list().get(0).get("vault")).isEqualTo("kept");
        inbox.toFile().setWritable(true);
        assertThat(notes()).isEmpty();
        int asked = summaryPrompts.size();
        summaries.retryKept();  // access is there now, as at a restart after inbox-runner joined group obsidian
        assertThat(notes()).extracting(p -> p.getFileName().toString()).singleElement().asString()
                .matches("\\d{4}-\\d{2}-\\d{2}-kitt-conversation-\\d{4}\\.md");
        assertThat(Files.readString(notes().get(0))).contains("Kitt keeps Piper for Dutch.");
        assertThat(summaries.list().get(0).get("vault")).isEqualTo("waiting");
        assertThat(summaryPrompts).hasSize(asked);
        summaries.retryKept();  // a second pass writes nothing more
        assertThat(notes()).hasSize(1);
    }

    @Test
    void theNextEndAlsoWritesTheSummariesThatWereKept() throws Exception {
        assertThat(inbox.toFile().setWritable(false)).isTrue();
        say("first");
        idleEnd();
        inbox.toFile().setWritable(true);
        say("second");
        idleEnd();
        assertThat(notes()).hasSize(2);
        assertThat(summaries.list()).extracting(m -> m.get("vault")).containsOnly("waiting");
    }

    @Test
    void onlyOneNewFileIsWrittenAndNothingExistingIsTouched() throws Exception {
        Path other = Files.writeString(inbox.resolve("2026-12-09-kitt-conversation-1000.md"), "an earlier note");
        say("hello");
        idleEnd();
        assertThat(notes()).hasSize(2);
        assertThat(Files.readString(other)).isEqualTo("an earlier note");
    }

    @Test
    void whenClaudeFailsTheSummaryStaysPendingAndIsMadeAtTheNextEnd() throws Exception {
        summaryFails = true;
        say("first");
        idleEnd();
        assertThat(notes()).isEmpty();
        assertThat(summaries.list().get(0).get("vault")).isEqualTo("pending");
        summaryFails = false;
        say("second");
        idleEnd();
        assertThat(notes()).hasSize(2);
        assertThat(summaries.list()).extracting(m -> m.get("vault")).containsOnly("waiting");
    }

    @Test
    void thePageListsDateFirstLineAndWhetherTheVaultProcessedIt() throws Exception {
        say("hello");
        idleEnd();
        var row = summaries.list().get(0);
        assertThat(row.get("date")).isEqualTo("2026-12-09");
        assertThat(row.get("first_line")).isEqualTo("Kitt keeps Piper for Dutch.");
        assertThat(row.get("vault")).isEqualTo("waiting");
        Files.delete(notes().get(0));  // second-brain-ingest moved it out of raw/inbox
        assertThat(summaries.list().get(0).get("vault")).isEqualTo("processed");
    }

    @Test
    void aQuestionAboutAnEndedConversationIsAnsweredFromItsSummary() {
        say("let's pick the voice");
        idleEnd();  // the fresh conversation has begun
        answerer.answer("what did we decide about the voice?", () -> { }, false);
        String prompt = quickPrompts.get(quickPrompts.size() - 1);
        assertThat(prompt).contains("Summaries of earlier conversations").contains("Kitt keeps Piper for Dutch.")
                .contains("Chris said good morning.");  // small talk too
        assertThat(prompt).contains("say it comes from an earlier conversation");
        assertThat(answerer.system().replaceAll("\\s+", " ")).contains("say it comes from an earlier conversation");
    }

    @Test
    void aQuestionThatNeitherLooksBackNorMatchesASummaryGetsNoSummaries() {
        say("let's pick the voice");
        idleEnd();
        for (String q : new String[] {"is everything green?", "why did the deploy fail?", "restart the search service", "hoe laat is het?"}) {
            answerer.answer(q, () -> { }, false);
            String prompt = quickPrompts.get(quickPrompts.size() - 1);
            assertThat(prompt).as(q).doesNotContain("Summaries of earlier conversations").doesNotContain("Kitt keeps Piper")
                    .doesNotContain("Chris said good morning.");
        }
        lookup = true;
        answerer.answer("is everything green?", () -> { }, false);
        assertThat(assistPrompts).hasSize(1);
        assertThat(assistPrompts.get(0)).doesNotContain("Summaries of earlier conversations").doesNotContain("Kitt keeps Piper");
    }

    @Test
    void aQuestionAboutLastTimeGetsTheMatchingSummariesAndSaysSo() {
        say("let's pick the voice");
        idleEnd();
        String q = "What did we decide about Piper last time?";
        answerer.answer(q, () -> { }, false);
        assertThat(quickPrompts.get(quickPrompts.size() - 1)).contains("Summaries of earlier conversations")
                .contains("Kitt keeps Piper for Dutch.").contains("say it comes from an earlier conversation");
        lookup = true;
        answerer.answer(q, () -> { }, false);
        assertThat(assistPrompts.get(0)).contains("Kitt keeps Piper for Dutch.").contains("say it comes from an earlier conversation");
        assertThat(ConversationSummaries.refersToEarlier("Wat hebben we vorige keer afgesproken?")).isTrue();
    }

    @Test
    void aQuestionOnTheSubjectOfASummaryGetsItWithoutSayingLastTime() {
        say("let's pick the voice");
        idleEnd();
        answerer.answer("Which Piper voice does kitt use for Dutch?", () -> { }, false);
        assertThat(quickPrompts.get(quickPrompts.size() - 1)).contains("Kitt keeps Piper for Dutch.");
        lookup = true;
        answerer.answer("Which Piper voice does kitt use for Dutch?", () -> { }, false);
        assertThat(assistPrompts.get(0)).contains("Kitt keeps Piper for Dutch.");
        assertThat(summaries.promptBlock("Which Piper voice is that?")).isEmpty();  // one shared word is not enough
    }

    @Test
    void theHabitPassGetsTheSummariesSmallTalkIncludedOnlyThroughTheAnonymisingStep() {
        say("hello");
        idleEnd();
        List<String> seen = new ArrayList<>();
        List<String> input = summaries.forHabitPass(t -> {
            seen.add(t);
            return t.replace("Piper", "[voice]").replace("desk light", "light 1");
        });
        assertThat(seen).hasSize(1);
        assertThat(input).hasSize(1);
        assertThat(input.get(0)).contains("Chris said good morning.").contains("[voice]").contains("light 1")
                .doesNotContain("Piper").doesNotContain("desk light");
    }
}
