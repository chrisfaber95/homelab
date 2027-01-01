package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.announce.AnnounceSettings;
import dev.homelab.inbox.announce.AnnounceStore;
import dev.homelab.inbox.announce.Announcer;
import dev.homelab.inbox.announce.BriefingSources;
import dev.homelab.inbox.announce.MorningBriefing;
import dev.homelab.inbox.announce.MorningBriefing.ForgeStatus;
import dev.homelab.inbox.announce.Persona;
import dev.homelab.inbox.announce.SpeakSettings;
import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.door.KittStreams.Prepared;
import dev.homelab.inbox.events.BoxEvents;
import dev.homelab.inbox.events.EventKind;
import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.voice.ClaudeVoiceAnswerer;
import dev.homelab.inbox.voice.VoiceSettings;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The morning briefing (H-035): the time and the day's single run, at most one Claude call a day (counted), the length
 * bound, kitt open versus Discord, the greeting playing a Discord briefing once, the "Kitt speaks up" switch, the
 * character in the prompts and the language.
 */
class MorningBriefingTest {

    DoorFixture f;
    ChangeBus bus;
    BoxEvents events;
    AnnounceStore store;
    AnnounceSettings settings;
    Announcer announcer;
    KittStreams streams;
    MorningBriefing briefing;
    final List<Prepared> tabs = new ArrayList<>();
    final AtomicInteger calls = new AtomicInteger();
    final List<String> systems = new ArrayList<>();
    String answer = "Good morning. Overnight a pull request was merged. One brief is waiting for you. Health is green.";
    boolean claudeFails;
    List<String> waiting = List.of("H-036 Kitt acts on its own");
    ForgeStatus forge = new ForgeStatus(true, true, false, "3", "kitt");

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset(KittDoorTest.clients(KittDoorTest.ALL));
        f.clock.set("2026-11-18T06:00:00Z");
        bus = new ChangeBus();
        f.store.changes(bus);
        events = new BoxEvents(f.db, f.clock, bus);
        store = new AnnounceStore(f.db);
        settings = new AnnounceSettings(f.store, store, f.clock, ZoneId.of("UTC"));
        announcer = new Announcer(events, store, new SpeakSettings(settings, new VoiceSettings(f.store)), f.store, f.clock,
                "https://kitt.example", 120);
        bus.listen(announcer::onChange);
        streams = new KittStreams(bus, f.kitt, f.store, new KittStreamsTest.FakeFeed(), DoorFixture.JSON, 0);
        streams.attachAnnouncer(announcer);
        f.kitt.attachAnnouncer(announcer);
        briefing = new MorningBriefing(announcer, settings, store, new BriefingSources(events, () -> waiting, () -> forge), (id, system, prompt) -> {
            calls.incrementAndGet();
            systems.add(system);
            if (claudeFails) {
                throw new IllegalStateException("claude is down");
            }
            return new RouteAnswer(answer, false, "");
        }, f.clock);
        announcer.briefings(briefing);
    }

    @AfterEach
    void tearDown() {
        streams.close();
    }

    KittStreamsTest.Capture openTab() {
        KittStreamsTest.Capture c = new KittStreamsTest.Capture();
        Prepared p = streams.prepare("/api/announcements/stream", Map.of(), c);
        p.start().run();
        tabs.add(p);
        streams.drain();
        return c;
    }

    /** From 06:00 through 07:31: the timer sees the time pass. */
    void pastBriefingTime() {
        briefing.tick();
        f.clock.advance(Duration.ofMinutes(91));
        briefing.tick();
    }

    List<Map<String, Object>> entries(String refStart) {
        return f.store.read(0, 1000).stream().filter(e -> String.valueOf(e.get("ref")).startsWith(refStart)).toList();
    }

    @Test
    void nothingRunsBeforeTheTimeAndTheDefaultIsHalfPastSeven() {
        assertThat(settings.briefingTime().toString()).isEqualTo("07:30");
        briefing.tick();
        f.clock.advance(Duration.ofMinutes(89));  // 07:29
        briefing.tick();
        assertThat(calls).hasValue(0);
        f.clock.advance(Duration.ofMinutes(2));
        briefing.tick();
        assertThat(calls).hasValue(1);
    }

    @Test
    void theTimeIsEditable() {
        assertThat(settings.setBriefingTime("06:45")).isTrue();
        assertThat(settings.setBriefingTime("soon")).isFalse();
        assertThat(settings.state()).containsEntry("briefing_time", "06:45");
        briefing.tick();
        f.clock.advance(Duration.ofMinutes(50));  // 06:50
        briefing.tick();
        assertThat(calls).hasValue(1);
    }

    @Test
    void atMostOneClaudeCallADayAcrossTicksRestartsAndATimeChange() {
        pastBriefingTime();
        for (int i = 0; i < 5; i++) {
            f.clock.advance(Duration.ofMinutes(10));
            briefing.tick();
        }
        assertThat(calls).as("the same day").hasValue(1);
        // a second timer (a restart) and a new time later the same day
        settings.setBriefingTime("08:00");
        f.clock.advance(Duration.ofMinutes(5));
        briefing.tick();
        assertThat(briefing.run(LocalDate.parse("2026-11-18"))).isFalse();
        assertThat(calls).hasValue(1);
        // the next day it makes one more
        f.clock.advance(Duration.ofHours(24));
        briefing.tick();
        assertThat(calls).hasValue(2);
    }

    @Test
    void whenClaudeFailsTheTemplateSpeaksAndThereIsNoSecondCall() {
        claudeFails = true;
        openTab();
        pastBriefingTime();
        assertThat(calls).hasValue(1);
        String text = entries("briefing:").get(0).get("text").toString();
        assertThat(text).startsWith("Good morning.").contains("One brief is waiting").contains("Forge is working at step 3 on kitt");
    }

    @Test
    void theBriefingIsBoundedByWordsSoItIsUnderSixtySecondsSpoken() {
        answer = ("Good morning. ".repeat(1) + "Something happened overnight and it is worth saying properly. ".repeat(40)).strip();
        openTab();
        pastBriefingTime();
        String text = entries("briefing:").get(0).get("text").toString();
        int words = text.split("\\s+").length;
        assertThat(words).isLessThanOrEqualTo(MorningBriefing.MAX_WORDS);
        assertThat(MorningBriefing.spokenSeconds(text)).isLessThan(60.0);
        assertThat(text).endsWith(".");
        assertThat(MorningBriefing.MAX_WORDS / MorningBriefing.WORDS_PER_SECOND).isLessThan(60.0);
    }

    @Test
    void theTemplateIsShortEnoughInBothLanguagesEvenOnABadNight() {
        claudeFails = true;
        for (EventKind k : EventKind.values()) {
            events.emit(events.event("n:" + k, k, false, dev.homelab.inbox.events.FakeEventFeed.sample(k)));
        }
        waiting = List.of("H-1 a", "H-2 b", "H-3 c");
        settings.setLanguage("nl");
        openTab();
        pastBriefingTime();
        String text = entries("briefing:").get(0).get("text").toString();
        assertThat(text).startsWith("Goedemorgen.");
        assertThat(MorningBriefing.spokenSeconds(text)).isLessThan(60.0);
        assertThat(text).as("a bad night has no closing remark").doesNotContain("prima begin");
    }

    @Test
    void withATabOpenItGoesToKittAndNotToDiscord() {
        KittStreamsTest.Capture tab = openTab();
        pastBriefingTime();
        assertThat(entries("briefing:2026-11-18:kitt")).hasSize(1);
        assertThat(entries("briefing:2026-11-18:discord")).isEmpty();
        streams.drain();
        assertThat(tab.events().stream().filter(e -> e.startsWith("event: update"))).hasSize(1);
    }

    @Test
    void withoutATabItGoesToDiscordAndTheGreetingPlaysItOnceThatDay() {
        pastBriefingTime();
        assertThat(entries("briefing:2026-11-18:discord")).hasSize(1);
        openTab();
        Map<String, Object> g = announcer.greeting(null);
        assertThat(g).containsEntry("greet", true).containsEntry("briefing", true);
        assertThat(g.get("text").toString()).contains("One brief is waiting for you.");
        // not repeated: a later visit the same day gets no briefing
        tabs.forEach(p -> p.handle().close());
        tabs.clear();
        f.clock.advance(Duration.ofHours(2));
        openTab();
        Map<String, Object> again = announcer.greeting(null);
        assertThat(again.getOrDefault("briefing", false)).isEqualTo(false);
        assertThat(String.valueOf(again.get("text"))).doesNotContain("One brief is waiting");
    }

    @Test
    void aBriefingThatWentToKittIsNotPlayedAgainByTheGreeting() {
        openTab();
        pastBriefingTime();
        tabs.forEach(p -> p.handle().close());
        tabs.clear();
        f.clock.advance(Duration.ofHours(1));
        openTab();
        assertThat(announcer.greeting(null).getOrDefault("briefing", false)).isEqualTo(false);
    }

    @Test
    void withKittSpeaksUpOffNothingIsMadeOrSent() {
        f.store.setSwitch(AnnounceSettings.SWITCH, false);
        pastBriefingTime();
        assertThat(calls).hasValue(0);
        assertThat(entries("briefing:")).isEmpty();
    }

    @Test
    void thePromptsCarryTheCharacterAndTheLanguage() {
        openTab();
        pastBriefingTime();
        assertThat(systems).hasSize(1);
        assertThat(systems.get(0)).contains("polite British butler").contains("Never joke about a failure")
                .contains("Write in English.");
        assertThat(Persona.rules("nl")).contains("formal \"u\"");
    }

    @Test
    void chatAnswersFollowThePersonaInTheLanguageOfThePicker() {
        List<String> seen = new ArrayList<>();
        String[] lang = {"en"};
        var answerer = new ClaudeVoiceAnswerer((id, system, prompt) -> {
            seen.add(system);
            return new RouteAnswer("Zeker.", false, "");
        }, () -> Map.of(), f.chat, null, () -> lang[0]);
        assertThat(answerer.system()).contains("polite British butler").contains("Write in English.");
        lang[0] = "nl";
        assertThat(answerer.system()).contains("polite British butler").contains("formal \"u\"").doesNotContain("Write in English.");
        assertThat(answerer.system()).contains("APPROVE");
    }
}
