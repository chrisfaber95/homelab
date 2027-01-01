package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.announce.AnnounceSettings;
import dev.homelab.inbox.announce.AnnounceStore;
import dev.homelab.inbox.announce.Announcer;
import dev.homelab.inbox.announce.SpeakSettings;
import dev.homelab.inbox.conversation.ConversationSessions;
import dev.homelab.inbox.conversation.ConversationSummaries;
import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.door.KittStreams.Prepared;
import dev.homelab.inbox.events.BoxEvents;
import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.voice.ClaudeVoiceAnswerer;
import dev.homelab.inbox.voice.ConversationMemory;
import dev.homelab.inbox.voice.IdeaDelivery;
import dev.homelab.inbox.voice.IdeaDelivery.End;
import dev.homelab.inbox.voice.VoiceSettings;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Delivery of a finished idea run's result (H-038), with a fake run and a fake model: the full text in the
 * conversation, the short version spoken (or not), what the Discord bot relays, a stopped run, the follow-up and the
 * end-of-conversation summary.
 */
class IdeaDeliveryTest {

    static final String RESULT = """
            Three directions came out of the research.

            1. A shared household shopping list that kitt fills from what runs out.
            2. A weekly "what changed on the box" digest written as a short podcast.
            3. A guest mode that gives visitors a spoken tour of the house.
            """;
    static final String DAY = "2026-11-18T10:00:00Z";
    static final String NIGHT = "2026-11-18T23:30:00Z";

    @TempDir
    Path inbox;
    DoorFixture f;
    AnnounceSettings settings;
    VoiceSettings voice;
    Announcer announcer;
    KittStreams streams;
    ConversationSessions sessions;
    ConversationSummaries summaries;
    ClaudeVoiceAnswerer answerer;
    IdeaDelivery delivery;
    final List<Prepared> tabs = new ArrayList<>();
    final List<String> quickPrompts = new ArrayList<>();
    final List<String> summaryPrompts = new ArrayList<>();
    String summaryAnswer = "{\"decisions\": [], \"facts\": [], \"commands\": [], \"ideas\": "
            + "[\"A shared shopping list that kitt fills.\", \"A weekly podcast digest of the box.\"], \"small_talk\": \"\"}";
    boolean shortenFails;

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset(KittDoorTest.clients(KittDoorTest.ALL));
        f.clock.set(DAY);
        ChangeBus bus = new ChangeBus();
        f.store.changes(bus);
        BoxEvents events = new BoxEvents(f.db, f.clock, bus);
        AnnounceStore store = new AnnounceStore(f.db);
        settings = new AnnounceSettings(f.store, store, f.clock, ZoneId.of("UTC"));
        voice = new VoiceSettings(f.store);
        announcer = new Announcer(events, store, new SpeakSettings(settings, voice), f.store, f.clock,
                "https://kitt.example", 120);
        streams = new KittStreams(bus, f.kitt, f.store, new KittStreamsTest.FakeFeed(), DoorFixture.JSON, 0);
        streams.attachAnnouncer(announcer);
        f.kitt.attachAnnouncer(announcer);

        RouteClaude claude = new RouteClaude() {
            @Override
            public RouteAnswer route(long id, String system, String prompt) {
                if (system.startsWith("You summarise")) {
                    summaryPrompts.add(prompt);
                    return new RouteAnswer(summaryAnswer, false, "");
                }
                if (prompt.startsWith("Three directions") || system.contains("Shorten the answer")) {
                    return shortenFails ? new RouteAnswer("", true, "limit")
                            : new RouteAnswer("Three ideas: a shopping list, a podcast digest and a guest mode.", false, "");
                }
                quickPrompts.add(prompt);
                return new RouteAnswer("The second one is the podcast digest: a short weekly recording.", false, "");
            }
        };
        sessions = new ConversationSessions(f.store, f.clock, () -> 45);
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
        delivery = new IdeaDelivery(f.store, announcer, answerer::shorten, () -> "en");
    }

    @AfterEach
    void tearDown() {
        streams.close();
    }

    KittStreamsTest.Capture openTab() {
        KittStreamsTest.Capture c = new KittStreamsTest.Capture();
        Prepared p = streams.prepare("/api/announcements/stream", Map.of(), c);
        assertThat(p.refusal()).isNull();
        p.start().run();
        tabs.add(p);
        streams.drain();
        return c;
    }

    List<String> updates(KittStreamsTest.Capture c) {
        streams.drain();
        return c.events().stream().filter(e -> e.startsWith("event: update")).toList();
    }

    List<Map<String, Object>> results() {
        return f.store.read(0, 1000).stream().filter(e -> String.valueOf(e.get("ref")).startsWith("idea:")).toList();
    }

    // --- the conversation and the voice ---------------------------------------------------------------------------------

    @Test
    void theResultArrivesAsFullTextAndKittSpeaksAShortVersion() {
        KittStreamsTest.Capture tab = openTab();
        IdeaDelivery.Outcome o = delivery.deliver("r1", End.COMPLETE, RESULT);
        assertThat(o.delivered()).isTrue();
        assertThat(o.spoken()).isTrue();
        assertThat(results()).hasSize(1);
        assertThat(results().get(0).get("text")).isEqualTo(RESULT.strip());  // full text, nothing dropped
        assertThat(results().get(0).get("kind")).isEqualTo("answer");
        List<String> spoken = updates(tab);
        assertThat(spoken).hasSize(1);
        assertThat(spoken.get(0)).contains("\"spoken\":true").contains("Three ideas: a shopping list")
                .contains("The full text is in the chat.").doesNotContain("podcast.");
        assertThat(spoken.get(0)).doesNotContain("fills from what runs out");  // the long text is not what is spoken
    }

    @Test
    void aResultCutShortKeepsTheMarkInTheConversationAndInSpeech() {
        KittStreamsTest.Capture tab = openTab();
        delivery.deliver("r2", End.CUT_SHORT, RESULT);
        assertThat(results().get(0).get("text").toString()).startsWith(IdeaDelivery.CUT_SHORT_EN).contains(RESULT.strip());
        assertThat(updates(tab).get(0)).contains("The time ran out").contains("\"cut_short\":true");
    }

    @Test
    void theMarkSurvivesTheStoresLengthBound() {
        String huge = "An idea. ".repeat(5000);  // 45000 characters: the store cuts the end
        delivery.deliver("r3", End.CUT_SHORT, huge);
        assertThat(results().get(0).get("text").toString()).startsWith(IdeaDelivery.CUT_SHORT_EN);
    }

    @Test
    void whenTheShortVersionFailsTheFirstSentencesAreSpoken() {
        shortenFails = true;
        KittStreamsTest.Capture tab = openTab();
        delivery.deliver("r4", End.COMPLETE, RESULT);
        assertThat(updates(tab).get(0)).contains("Three directions came out of the research.")
                .contains("The full text is in the chat.");
    }

    @Test
    void quietHoursTheQuietControlVoiceOffAndNoTabKeepTheResultInTheChatAndSilent() {
        KittStreamsTest.Capture tab = openTab();
        f.clock.set(NIGHT);
        assertThat(delivery.deliver("q1", End.COMPLETE, RESULT).spoken()).isFalse();  // quiet hours
        f.clock.set(DAY);
        assertThat(settings.setQuiet("1h")).isTrue();
        assertThat(delivery.deliver("q2", End.COMPLETE, RESULT).spoken()).isFalse();  // muted
        assertThat(settings.setQuiet("off")).isTrue();
        voice.setEnabled(false);
        assertThat(delivery.deliver("q3", End.COMPLETE, RESULT).spoken()).isFalse();  // voice off
        voice.setEnabled(true);
        tabs.forEach(p -> p.handle().close());
        tabs.clear();
        assertThat(delivery.deliver("q4", End.COMPLETE, RESULT).spoken()).isFalse();  // kitt is not open
        assertThat(results()).hasSize(4);
        assertThat(updates(tab)).isEmpty();
    }

    @Test
    void speakingIsNotCountedAgainstTheDailyCap() {
        openTab();
        for (int i = 0; i < Announcer.CAP + 2; i++) {
            assertThat(delivery.deliver("c" + i, End.COMPLETE, RESULT).spoken()).isTrue();
        }
    }

    @Test
    void aStoppedRunDeliversNothingNotEvenWhatItHad() {
        KittStreamsTest.Capture tab = openTab();
        IdeaDelivery.Outcome o = delivery.deliver("s1", End.STOPPED, RESULT);
        assertThat(o.delivered()).isFalse();
        assertThat(f.store.read(0, 1000)).isEmpty();
        assertThat(updates(tab)).isEmpty();
    }

    @Test
    void anEmptyResultAndASecretAreHandledLikeOtherAnswers() {
        assertThat(delivery.deliver("e1", End.COMPLETE, "  ").delivered()).isFalse();
        String token = "ghp_" + "a1B2c3D4e5F6g7H8i9J0k1L2m3N4";
        delivery.deliver("e2", End.COMPLETE, "Idea one. The key is " + token + " in the repo.");
        assertThat(results().get(0).get("text").toString()).doesNotContain(token);
    }

    // --- Discord ---------------------------------------------------------------------------------------------------------

    @Test
    void theEntryIsOneTheDiscordBotRelaysLongOrShortInQuietHoursToo() {
        f.clock.set(NIGHT);
        String longResult = ("An idea with a long explanation of why it is new. ").repeat(150);  // far over 2000 characters
        delivery.deliver("d1", End.COMPLETE, longResult);
        Map<String, Object> e = results().get(0);
        // the bot skips only announcer entries whose ref ends in :kitt and its own echoes (client discord)
        assertThat(e.get("client")).isEqualTo("kitt");
        assertThat(e.get("ref").toString()).doesNotEndWith(":kitt");
        assertThat(e.get("text").toString()).isEqualTo(longResult.strip());  // complete: the bot splits it, the store does not
    }

    // --- follow-up and summary ------------------------------------------------------------------------------------------

    @Test
    void aFollowUpIsAnsweredFromTheResult() {
        f.store.append("chris", "kitt", "question", "think of something completely new", null, null);
        delivery.deliver("f1", End.COMPLETE, RESULT);
        f.store.append("chris", "kitt", "question", "tell me more about the second one", null, null);
        String answer = answerer.answer("tell me more about the second one");
        assertThat(answer).contains("podcast digest");
        String prompt = quickPrompts.get(quickPrompts.size() - 1);
        assertThat(prompt).contains("Kitt (idea run result): Three directions came out of the research.")
                .contains("2. A weekly \"what changed on the box\" digest")
                .contains("Chris asked: tell me more about the second one");
        assertThat(answerer.system()).contains("never IDEA or LOOKUP");
    }

    @Test
    void theSummaryOfTheConversationHasTheIdeasOfARunInIt() throws Exception {
        f.store.append("chris", "kitt", "question", "think of something completely new", null, null);
        delivery.deliver("m1", End.COMPLETE, RESULT);
        sessions.startNew();
        assertThat(summaryPrompts).hasSize(1);
        assertThat(summaryPrompts.get(0)).contains("(idea run result): Three directions")
                .contains("1. A shared household shopping list");
        String note;
        try (var s = Files.list(inbox)) {
            note = Files.readString(s.toList().get(0));
        }
        assertThat(note).contains("## Ideas").contains("- A shared shopping list that kitt fills.")
                .contains("- A weekly podcast digest of the box.");
    }

    @Test
    void aStoppedRunLeavesNothingForTheSummary() {
        f.store.append("chris", "kitt", "question", "think of something completely new", null, null);
        delivery.deliver("m2", End.STOPPED, RESULT);
        sessions.startNew();
        assertThat(summaryPrompts.get(0)).doesNotContain("idea run result").doesNotContain("shopping list");
    }
}
