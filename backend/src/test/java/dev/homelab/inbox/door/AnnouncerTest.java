package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.announce.AnnounceSettings;
import dev.homelab.inbox.announce.AnnounceTexts;
import dev.homelab.inbox.announce.Announcer;
import dev.homelab.inbox.announce.Briefings;
import dev.homelab.inbox.announce.SpeakSettings;
import dev.homelab.inbox.events.BoxEvent;
import dev.homelab.inbox.events.EventKind;
import dev.homelab.inbox.events.FakeEventFeed;
import dev.homelab.inbox.push.ChangeBus;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The announcer (H-035) driven by the fake event feed: one announcement per kind, grouping, never twice, the cap, quiet
 * hours and the quiet control, kitt open versus Discord, the greeting, the switch, offers and no Claude calls.
 */
class AnnouncerTest extends AnnouncerSetup {

    // --- events -------------------------------------------------------------------------------------------------------

    @Test
    void eachKindOfTheFakeFeedProducesExactlyOneAnnouncement() {
        KittStreamsTest.Capture tab = openTab();
        for (EventKind k : EventKind.values()) {
            BoxEvent e = feed.inject(k, null, null);
            settle();
            List<Map<String, Object>> mine = announcements().stream()
                    .filter(a -> ((List<?>) a.get("events")).contains(e.id())).toList();
            assertThat(mine).as(k.wire()).hasSize(1);
            assertThat(mine.get(0).get("test")).isEqualTo(true);
        }
        assertThat(announcements()).hasSize(EventKind.values().length);
        assertThat(updates(tab)).hasSize(EventKind.values().length);
        // test events are on the stream only: not in the conversation, never spoken, never counted
        assertThat(f.store.read(0, 1000)).isEmpty();
        assertThat(announcements()).allMatch(a -> Boolean.FALSE.equals(a.get("spoken")));
        assertThat(store.spoken(settings.day())).isZero();
    }

    @Test
    void aFlaggedTestEventReachesTheStreamAtOnceWithoutHoldingBackOrFlushingRealOnes() {
        KittStreamsTest.Capture tab = openTab();
        BoxEvent r = real("pr:a/b#9", EventKind.PR_MERGED, Map.of("repo", "a/b", "number", 9, "title", "Nine"));
        BoxEvent e = feed.inject(EventKind.DEPLOY_OK, "check-1", Map.of("repo", "voice-check", "flush", true));
        assertThat(updates(tab)).as("no clock advance, no tick").hasSize(1);
        assertThat(announcements().get(0).get("events")).isEqualTo(List.of(e.id()));
        assertThat(announcements()).as("the real event still waits for its window").hasSize(1);
        settle();
        assertThat(of(r.id()).get("events")).isEqualTo(List.of(r.id()));
        assertThat(announcements()).hasSize(2);
    }

    @Test
    void eventsWithinTwoMinutesAreOneAnnouncementAndLaterOnesAreAnother() {
        real("pr:a/b#1", EventKind.PR_MERGED, Map.of("repo", "a/b", "number", 1, "title", "One"));
        f.clock.advance(Duration.ofSeconds(60));
        real("pr:a/b#2", EventKind.PR_MERGED, Map.of("repo", "a/b", "number", 2, "title", "Two"));
        f.clock.advance(Duration.ofSeconds(50));
        real("task:7:done", EventKind.TASK_DONE, Map.of("task", 7, "build", true, "title", "H-035"));
        f.clock.advance(Duration.ofSeconds(10));
        announcer.tick();
        assertThat(announcements()).hasSize(1);
        assertThat(announcements().get(0).get("kinds")).isEqualTo(Map.of("task_done", 1, "pr_merged", 2));
        assertThat(conversationOf("announce:")).hasSize(1);

        f.clock.advance(Duration.ofMinutes(5));
        real("pr:a/b#3", EventKind.PR_MERGED, Map.of("repo", "a/b", "number", 3, "title", "Three"));
        settle();
        assertThat(announcements()).hasSize(2);
        assertThat(conversationOf("announce:")).hasSize(2);
    }

    @Test
    void anEventIsNeverAnnouncedTwiceNotAfterARestartAndNotWithTwoTabs() {
        KittStreamsTest.Capture one = openTab();
        KittStreamsTest.Capture two = openTab();
        BoxEvent e = real("deploy:kitt:abc:1", EventKind.DEPLOY_OK, Map.of("repo", "kitt"));
        assertThat(events.emit(e)).isFalse();  // the same id again publishes nothing
        settle();
        assertThat(announcements()).hasSize(1);
        // both tabs get it; only one of them is told to speak it
        List<String> a = updates(one);
        List<String> b = updates(two);
        assertThat(a).hasSize(1);
        assertThat(b).hasSize(1);
        assertThat(a.get(0).contains("\"spoken\":true") ^ b.get(0).contains("\"spoken\":true")).isTrue();

        // a restart: a new announcer on the same box finds the event again (recover, or a replayed signal)
        Announcer again = new Announcer(events, store, new SpeakSettings(settings, voice), f.store, f.clock,
                "https://kitt.example", 120);
        again.onChange(new ChangeBus.Change(ChangeBus.Kind.EVENT, e.id()));
        again.recover();
        f.clock.advance(Duration.ofMinutes(3));
        again.tick();
        assertThat(announcements()).hasSize(1);
        assertThat(conversationOf("announce:")).hasSize(1);

        // a reload: the new stream's snapshot lists it but is never to be spoken
        KittStreamsTest.Capture reloaded = openTab();
        assertThat(reloaded.events().get(0)).startsWith("event: snapshot").contains("\"replayed\":true")
                .doesNotContain("\"spoken\":true");
        assertThat(updates(reloaded)).isEmpty();
    }

    // --- needs Chris, the cap and quiet -------------------------------------------------------------------------------

    @Test
    void onlyARedHealthCheckNeedsChrisAndIsSpokenInQuietHoursAndAboveTheCap() {
        KittStreamsTest.Capture tab = openTab();
        f.clock.set("2026-11-18T23:30:00Z");  // quiet hours
        real("deploy:kitt:1:1", EventKind.DEPLOY_FAILED, Map.of("repo", "kitt", "sha", "abc"));
        settle();
        real("health:red:1", EventKind.HEALTH_RED, Map.of("checks", Map.of("disk", "full")));  // no waiting for the window
        assertThat(of("deploy:kitt:1:1").get("spoken")).isEqualTo(false);
        assertThat(of("deploy:kitt:1:1").get("needs_now")).isEqualTo(false);
        assertThat(of("health:red:1").get("spoken")).isEqualTo(true);
        assertThat(of("health:red:1").get("needs_now")).isEqualTo(true);
        assertThat(of("health:red:1").get("remark")).isNull();

        // above the cap a red check is still spoken, and does not count
        f.clock.set("2026-11-19T10:00:00Z");
        for (int i = 0; i < Announcer.CAP; i++) {
            real("pr:a/b#" + (100 + i), EventKind.PR_MERGED, Map.of("repo", "a/b", "title", "n" + i));
            settle();
            assertThat(of("pr:a/b#" + (100 + i)).get("spoken")).isEqualTo(true);
        }
        assertThat(store.spoken(settings.day())).isEqualTo(Announcer.CAP);
        real("pr:a/b#200", EventKind.PR_MERGED, Map.of("repo", "a/b", "title", "ninth"));
        settle();
        assertThat(of("pr:a/b#200").get("spoken")).isEqualTo(false);
        assertThat(of("pr:a/b#200").get("text").toString()).contains("ninth");  // still on screen
        real("health:red:2", EventKind.HEALTH_RED, Map.of("checks", Map.of("router", "down")));
        assertThat(of("health:red:2").get("spoken")).isEqualTo(true);
        assertThat(store.spoken(settings.day())).isEqualTo(Announcer.CAP);
        assertThat(conversationOf("announce:")).hasSize(2 + Announcer.CAP + 2);
        assertThat(updates(tab)).hasSize(2 + Announcer.CAP + 2);
        // the greeting is not counted either
        announcer.greeting(null);
        assertThat(store.spoken(settings.day())).isEqualTo(Announcer.CAP);
        // the next day the count starts again
        f.clock.set("2026-11-20T10:00:00Z");
        real("pr:a/b#300", EventKind.PR_MERGED, Map.of("repo", "a/b", "title", "next day"));
        settle();
        assertThat(of("pr:a/b#300").get("spoken")).isEqualTo(true);
    }

    @Test
    void quietHoursAreEditableAndTheQuietControlHolds() throws Exception {
        openTab();
        f.clock.set("2026-11-18T06:59:00Z");
        real("pr:a/b#1", EventKind.PR_MERGED, Map.of("repo", "a/b", "title", "early"));
        settle();  // 07:01
        assertThat(of("pr:a/b#1").get("spoken")).isEqualTo(true);

        assertThat(settings.setQuietHours("09:00", "11:00")).isTrue();
        f.clock.set("2026-11-18T10:00:00Z");
        real("pr:a/b#2", EventKind.PR_MERGED, Map.of("repo", "a/b", "title", "in my hours"));
        settle();
        assertThat(of("pr:a/b#2").get("spoken")).isEqualTo(false);
        assertThat(settings.setQuietHours("nonsense", "11:00")).isFalse();
        assertThat(settings.quietStart().toString()).isEqualTo("09:00");
        assertThat(settings.setQuietHours("23:00", "07:00")).isTrue();

        // the quiet control: 1 hour holds, and ends
        f.clock.set("2026-11-18T12:00:00Z");
        assertThat(settings.setQuiet("1h")).isTrue();
        real("deploy:x:1:1", EventKind.DEPLOY_OK, Map.of("repo", "x"));
        settle();
        assertThat(of("deploy:x:1:1").get("spoken")).isEqualTo(false);
        real("health:red:3", EventKind.HEALTH_RED, Map.of("checks", Map.of("disk", "full")));
        assertThat(of("health:red:3").get("spoken")).isEqualTo(true);  // except a red health check
        f.clock.advance(Duration.ofMinutes(61));
        real("deploy:x:2:2", EventKind.DEPLOY_OK, Map.of("repo", "x"));
        settle();
        assertThat(of("deploy:x:2:2").get("spoken")).isEqualTo(true);

        // until tomorrow holds for the rest of the day
        assertThat(settings.setQuiet("tomorrow")).isTrue();
        f.clock.set("2026-11-18T22:00:00Z");
        real("deploy:x:3:3", EventKind.DEPLOY_OK, Map.of("repo", "x"));
        settle();
        assertThat(of("deploy:x:3:3").get("spoken")).isEqualTo(false);
        assertThat(settings.setQuiet("never")).isFalse();
        // and through the API
        JsonNode body = DoorFixture.JSON.readTree("{\"quiet\":\"1h\",\"quiet_start\":\"22:00\",\"quiet_end\":\"06:00\",\"language\":\"nl\"}");
        Result r = f.kitt.route("POST", "/api/announcements/settings", Map.of(), body);
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.get("quiet_start")).isEqualTo("22:00");
        assertThat(r.get("language")).isEqualTo("nl");
        assertThat(r.get("quiet_until")).isNotNull();
    }

    @Test
    void voiceOffMeansNothingIsToBeSpoken() {
        openTab();
        voice.setEnabled(false);
        real("pr:a/b#1", EventKind.PR_MERGED, Map.of("repo", "a/b", "title", "quiet"));
        settle();
        assertThat(of("pr:a/b#1").get("spoken")).isEqualTo(false);
        assertThat(store.spoken(settings.day())).isZero();
    }

    // --- kitt open versus Discord, the switch --------------------------------------------------------------------------

    @Test
    void withNoTabOpenItGoesToDiscordOnceWithALinkAndWithATabOpenItDoesNot() {
        real("pr:a/b#1", EventKind.PR_MERGED, Map.of("repo", "a/b", "title", "closed"));
        real("deploy:kitt:1:1", EventKind.DEPLOY_FAILED, Map.of("repo", "kitt"));
        settle();
        List<Map<String, Object>> entries = conversationOf("announce:");
        assertThat(entries).hasSize(1);  // one message per group
        assertThat(entries.get(0).get("ref").toString()).endsWith(":discord");
        assertThat(entries.get(0).get("link").toString()).startsWith("https://kitt.example/?announcement=a");
        assertThat(announcements().get(0).get("spoken")).isEqualTo(false);

        KittStreamsTest.Capture tab = openTab();
        real("pr:a/b#2", EventKind.PR_MERGED, Map.of("repo", "a/b", "title", "open"));
        settle();
        entries = conversationOf("announce:");
        assertThat(entries).hasSize(2);
        assertThat(entries.get(1).get("ref").toString()).endsWith(":kitt");  // the Discord bot skips :kitt entries
        assertThat(updates(tab)).hasSize(1);
    }

    @Test
    void whenKittSpeaksUpIsOffNothingIsSentAnywhere() {
        openTab();
        f.store.setSwitch(AnnounceSettings.SWITCH, false);
        real("pr:a/b#1", EventKind.PR_MERGED, Map.of("repo", "a/b", "title", "silent"));
        feed.inject(EventKind.DEPLOY_OK, null, null);
        settle();
        assertThat(announcements()).isEmpty();
        assertThat(f.store.read(0, 100)).isEmpty();
        assertThat(announcer.greeting(null)).containsEntry("greet", false);
        f.store.setSwitch(AnnounceSettings.SWITCH, true);
        assertThat(settings.speaksUp()).isTrue();
    }

    @Test
    void theSwitchIsOnByDefault() {
        assertThat(settings.speaksUp()).isTrue();
    }

    // --- the greeting -------------------------------------------------------------------------------------------------

    @Test
    void theGreetingTellsWhatChangedGroupedByKindAndLeavesOutWhatWasAnnouncedWhileOpen() {
        f.clock.set("2026-11-18T08:00:00Z");
        openTab();
        f.clock.set("2026-11-18T08:05:00Z");
        closeTabs();
        f.clock.set("2026-11-18T09:00:00Z");
        real("pr:a/b#1", EventKind.PR_MERGED, Map.of("repo", "a/b", "title", "while away"));
        real("pr:a/b#2", EventKind.PR_MERGED, Map.of("repo", "a/b", "title", "also away"));
        real("deploy:kitt:1:1", EventKind.DEPLOY_FAILED, Map.of("repo", "kitt"));
        settle();  // went to Discord
        assertThat(conversationOf("announce:")).hasSize(1);
        f.clock.set("2026-11-18T10:00:00Z");
        KittStreamsTest.Capture tab = openTab();
        real("task:5:done", EventKind.TASK_DONE, Map.of("task", 5, "build", false, "title", "x"));
        settle();
        assertThat(updates(tab)).hasSize(1);
        long before = f.shadow.calls().size();
        Map<String, Object> g = announcer.greeting(null);
        assertThat(g.get("greet")).isEqualTo(true);
        assertThat(g.get("kinds")).isEqualTo(Map.of("deploy_failed", 1, "pr_merged", 2));
        assertThat(g.get("text").toString()).startsWith("Welcome back.").contains("2 pull requests merged", "one deploy failed")
                .doesNotContain("task").doesNotContain("fire");
        assertThat(g.get("spoken")).isEqualTo(true);
        assertThat(conversationOf("greeting:")).hasSize(1);
        openTab();  // another tab in the same visit is not greeted again
        assertThat(announcer.greeting(null)).containsEntry("greet", false);
        assertThat(f.shadow.calls().size()).isEqualTo(before);
    }

    @Test
    void whenNothingChangedTheGreetingIsOneShortLineInTheChosenLanguage() {
        openTab();
        Map<String, Object> g = announcer.greeting(null);
        assertThat(g).containsEntry("greet", true).containsEntry("text", "Welcome back. All quiet.").containsEntry("changed", 0);
        closeTabs();
        f.clock.advance(Duration.ofHours(1));
        assertThat(settings.setLanguage("nl")).isTrue();
        real("pr:a/b#1", EventKind.PR_MERGED, Map.of("repo", "a/b", "title", "x"));
        openTab();
        g = announcer.greeting(null);
        assertThat(g.get("text").toString()).startsWith("Welkom terug. Sinds uw laatste bezoek: een PR gemerged");
        closeTabs();
        f.clock.advance(Duration.ofHours(1));
        openTab();
        assertThat(announcer.greeting(null).get("text")).isEqualTo("Welkom terug. Alles rustig.");
        closeTabs();  // a reload five minutes later is not greeted
        f.clock.advance(Duration.ofMinutes(5));
        openTab();
        assertThat(announcer.greeting(null)).containsEntry("greet", false);
    }

    @Test
    void theGreetingCarriesTheBriefingTheBriefingTaskLeftForIt() {
        List<String> played = new ArrayList<>();
        announcer.briefings(new Briefings() {
            @Override
            public Optional<String> unplayed(LocalDate day) {
                return played.isEmpty() ? Optional.of("Good morning. All is well.") : Optional.empty();
            }

            @Override
            public void played(LocalDate day) {
                played.add(day.toString());
            }
        });
        openTab();
        assertThat(announcer.greeting(null).get("text").toString()).endsWith("Good morning. All is well.");
        assertThat(played).containsExactly("2026-11-18");
        closeTabs();
        f.clock.advance(Duration.ofHours(1));
        openTab();
        assertThat(announcer.greeting(null).get("text").toString()).doesNotContain("Good morning");
    }

    // --- texts --------------------------------------------------------------------------------------------------------

    @Test
    void failuresCarryNoRemarkAndGoodNewsMayAndTextsFollowTheLanguage() {
        for (EventKind k : EventKind.values()) {
            BoxEvent e = events.event("x:" + k, k, true, FakeEventFeed.sample(k));
            for (String lang : List.of("en", "nl")) {
                AnnounceTexts.Composed c = AnnounceTexts.compose(List.of(e), lang);
                assertThat(c.text()).as(k + " " + lang).isNotBlank();
                if (AnnounceTexts.isGood(k)) {
                    assertThat(c.remark()).isNotNull();
                } else {
                    assertThat(c.remark()).as(k + " is not joked about").isNull();
                }
            }
        }
        AnnounceTexts.Composed mixed = AnnounceTexts.compose(List.of(
                events.event("a", EventKind.PR_MERGED, true, FakeEventFeed.sample(EventKind.PR_MERGED)),
                events.event("b", EventKind.DEPLOY_FAILED, true, FakeEventFeed.sample(EventKind.DEPLOY_FAILED))), "en");
        assertThat(mixed.remark()).isNull();
        assertThat(mixed.text()).startsWith("The deploy of example failed.");
        assertThat(AnnounceTexts.compose(List.of(events.event("c", EventKind.BRIEF_WAITING, true,
                Map.of("brief", "H-036"))), "nl").text()).isEqualTo("H-036 wacht op uw goedkeuring. Zal ik hem openen?");

        openTab();
        settings.setLanguage("nl");
        real("deploy:kitt:1:1", EventKind.DEPLOY_OK, Map.of("repo", "kitt"));
        settle();
        assertThat(of("deploy:kitt:1:1").get("text").toString()).startsWith("Deploy van kitt gelukt.");
        assertThat(of("deploy:kitt:1:1").get("language")).isEqualTo("nl");
        settings.setLanguage("auto");
        assertThat(settings.effectiveLanguage(null)).isEqualTo("en");
        assertThat(settings.effectiveLanguage("nl")).isEqualTo("nl");
    }
}
