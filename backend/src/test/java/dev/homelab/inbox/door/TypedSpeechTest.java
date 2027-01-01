package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.announce.AnnounceSettings;
import dev.homelab.inbox.announce.AnnounceStore;
import dev.homelab.inbox.home.HomeConfig;
import dev.homelab.inbox.voice.SpokenAudio;
import dev.homelab.inbox.voice.TurnTalk;
import dev.homelab.inbox.voice.TurnTiming;
import dev.homelab.inbox.voice.VoiceAnswerer;
import dev.homelab.inbox.voice.VoiceClient;
import dev.homelab.inbox.voice.VoiceSettings;
import dev.homelab.inbox.voice.VoiceTurns;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Spoken answers to typed kitt questions (H-037, docs/voice.md "Typed questions"): which tab, when silent, short versions. */
class TypedSpeechTest {

    static final String SHORT = "Disk is fine. Nothing needs you.";
    static final String LONG = "The disk is at forty percent. The memory is fine. The voice service restarted once. "
            + "The backup ran at three. The deploy of kitt worked. Nothing is waiting for you. Everything else is quiet.";

    DoorFixture f;
    VoiceSettings voiceSettings;
    AnnounceSettings announce;
    VoiceTurns turns;
    ScheduledExecutorService timers;
    final List<String> tabs = Collections.synchronizedList(new ArrayList<>());
    final List<Map<String, Object>> events = Collections.synchronizedList(new ArrayList<>());
    final List<String> spoken = Collections.synchronizedList(new ArrayList<>());
    final List<String> shortened = Collections.synchronizedList(new ArrayList<>());
    String shortVersion = "Mostly fine. The voice service restarted once. Nothing needs you.";

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset(VoiceTurnTest.CLIENTS);
        f.clock.set("2026-11-18T12:00:00Z");
        voiceSettings = new VoiceSettings(f.store);
        announce = new AnnounceSettings(f.store, new AnnounceStore(f.db), f.clock, ZoneId.of("UTC"));
        VoiceClient client = new VoiceClient() {
            @Override
            public Transcript transcribe(byte[] audio, String contentType) {
                throw new AssertionError("no audio here");
            }

            @Override
            public byte[] speak(String text, String voice) throws IOException {
                spoken.add(text);
                return text.getBytes(StandardCharsets.UTF_8);
            }
        };
        VoiceAnswerer answerer = new VoiceAnswerer() {
            @Override
            public String answer(String transcript) {
                return null;
            }

            @Override
            public String shorten(String text) {
                shortened.add(text);
                return shortVersion;
            }
        };
        timers = Executors.newSingleThreadScheduledExecutor();
        turns = new VoiceTurns(client, voiceSettings, answerer, new TurnTalk(f.chat, f.store, f.notes),
                new TurnTiming(Runnable::run, timers, f.clock), e -> { }, new SpokenAudio(f.clock));
        turns.attachTyped((tab, e) -> {
            tabs.add(tab);
            events.add(e);
        }, () -> !announce.speaksUp() || announce.quiet());
        f.kitt.attachTypedSpeech(turns::speakTyped);
        f.search.answer = Result.of(200, "found", true, "answer", SHORT, "citations", List.of());
    }

    @AfterEach
    void tearDown() {
        timers.shutdownNow();
    }

    /** Types a question in a tab and runs the answer. */
    void type(String tab, String text) {
        f.background.clear();
        Result r = f.kitt.send("question", text, tab);
        assertThat(r.status()).isEqualTo(200);
        f.background.forEach(Runnable::run);
    }

    List<String> audioTexts() {
        return events.stream().filter(e -> "audio".equals(e.get("stage"))).map(e -> String.valueOf(e.get("text"))).toList();
    }

    @Test
    void withVoiceOnATypedQuestionIsAnsweredInTextAndSpokenInItsOwnTabOnly() {
        type("tab-1", "how is the disk?");

        assertThat(f.store.read(0, 20)).anyMatch(e -> "answer".equals(e.get("kind")) && String.valueOf(e.get("text")).contains(SHORT));
        assertThat(spoken).containsExactly("Disk is fine.", "Nothing needs you.");
        assertThat(audioTexts()).containsExactly("Disk is fine.", "Nothing needs you.");
        assertThat(tabs).isNotEmpty().containsOnly("tab-1");
        assertThat(events).allMatch(e -> Boolean.TRUE.equals(e.get("typed")));
        Map<String, Object> first = events.get(0);
        assertThat(first.get("url")).isEqualTo("/api/voice/audio/" + first.get("turn") + "/0");
        assertThat(events.get(events.size() - 1)).containsEntry("stage", "done");
    }

    @Test
    void aQuestionWithoutATabIsNotSpoken() {
        type(null, "how is the disk?");
        assertThat(spoken).isEmpty();
        assertThat(events).isEmpty();
    }

    @Test
    void withVoiceModeOffNothingIsSpoken() {
        voiceSettings.setEnabled(false);
        type("tab-1", "how is the disk?");
        assertThat(spoken).isEmpty();
        assertThat(events).isEmpty();
        assertThat(f.store.read(0, 20)).anyMatch(e -> "answer".equals(e.get("kind")));  // the text answer is unchanged
    }

    @Test
    void theMuteSwitchSilencesIt() {
        f.store.setSwitch(AnnounceSettings.SWITCH, false);
        type("tab-1", "how is the disk?");
        assertThat(spoken).isEmpty();
        assertThat(events).isEmpty();
    }

    @Test
    void theQuietControlSilencesIt() {
        announce.setQuiet("1h");
        type("tab-1", "how is the disk?");
        assertThat(spoken).isEmpty();
    }

    @Test
    void quietHoursSilenceItAndTheDaytimeDoesNot() {
        f.clock.set("2026-11-18T23:30:00Z");
        type("tab-1", "how is the disk?");
        assertThat(spoken).isEmpty();
        f.clock.set("2026-11-19T06:59:00Z");
        type("tab-1", "how is the disk?");
        assertThat(spoken).isEmpty();
        f.clock.set("2026-11-19T07:00:00Z");
        type("tab-1", "how is the disk?");
        assertThat(spoken).isNotEmpty();
    }

    @Test
    void anAnswerOfFiveSentencesIsSpokenInFull() {
        String five = "One is here. Two is here. Three is here. Four is here. Five is here.";
        f.search.answer = Result.of(200, "found", true, "answer", five, "citations", List.of());
        type("tab-1", "list them");
        assertThat(shortened).isEmpty();
        assertThat(audioTexts()).hasSize(5);
    }

    @Test
    void aLongAnswerIsSpokenAsAShortVersionWhileTheFullTextStaysInTheConversation() {
        f.search.answer = Result.of(200, "found", true, "answer", LONG, "citations", List.of());
        type("tab-1", "status please");
        assertThat(shortened).containsExactly(LONG);
        assertThat(audioTexts()).containsExactly("Mostly fine.", "The voice service restarted once.", "Nothing needs you.");
        assertThat(f.store.read(0, 20)).anyMatch(e -> "answer".equals(e.get("kind")) && String.valueOf(e.get("text")).contains(LONG));
    }

    @Test
    void aLongAnswerOfFewSentencesButManyWordsIsShortenedToo() {
        String words = ("word ".repeat(70)).strip() + ".";
        f.search.answer = Result.of(200, "found", true, "answer", words, "citations", List.of());
        type("tab-1", "ramble");
        assertThat(shortened).hasSize(1);
    }

    @Test
    void whenClaudeGivesNoShortVersionTheFirstThreeSentencesAreSpoken() {
        shortVersion = null;
        f.search.answer = Result.of(200, "found", true, "answer", LONG, "citations", List.of());
        type("tab-1", "status please");
        assertThat(audioTexts()).hasSize(3).first().isEqualTo("The disk is at forty percent.");
    }

    @Test
    void aShortVersionOverThreeSentencesIsNotUsed() {
        shortVersion = "It is fine. It is calm. It is quiet. It is green.";
        f.search.answer = Result.of(200, "found", true, "answer", LONG, "citations", List.of());
        type("tab-1", "status please");
        assertThat(audioTexts()).hasSize(3).first().isEqualTo("The disk is at forty percent.");
    }

    @Test
    void aQuestionTypedInDiscordIsNeverSpokenInKitt() {
        f.chat.attachAnswerer((q, lookingUp) -> LONG);
        f.store.setSwitch(HomeConfig.KITT_CLAUDE, true);
        Result r = f.chat.ask("discord", "how is the box?");
        assertThat(r.status()).isEqualTo(200);
        f.background.forEach(Runnable::run);
        assertThat(spoken).isEmpty();
        assertThat(events).isEmpty();
    }

    @Test
    void aSpeechFailureLeavesTheTextAnswerAndTellsTheTab() {
        VoiceClient broken = new VoiceClient() {
            @Override
            public Transcript transcribe(byte[] audio, String contentType) {
                throw new AssertionError();
            }

            @Override
            public byte[] speak(String text, String voice) throws IOException {
                throw new IOException("down");
            }
        };
        VoiceTurns t = new VoiceTurns(broken, voiceSettings, s -> null, new TurnTalk(f.chat, f.store, f.notes),
                new TurnTiming(Runnable::run, timers, f.clock), e -> { }, new SpokenAudio(f.clock));
        t.attachTyped((tab, e) -> events.add(e), () -> false);
        f.kitt.attachTypedSpeech(t::speakTyped);
        type("tab-1", "how is the disk?");
        assertThat(events).extracting(e -> e.get("stage")).containsExactly("speech_failed");
        assertThat(f.store.read(0, 20)).anyMatch(e -> "answer".equals(e.get("kind")));
    }
}
