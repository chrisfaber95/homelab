package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.announce.AnnounceSettings;
import dev.homelab.inbox.announce.AnnounceStore;
import dev.homelab.inbox.announce.Announcer;
import dev.homelab.inbox.announce.SpeakSettings;
import dev.homelab.inbox.core.TaskStore;
import dev.homelab.inbox.events.BoxEvent;
import dev.homelab.inbox.events.BoxEvents;
import dev.homelab.inbox.events.EventKind;
import dev.homelab.inbox.events.FakeEventFeed;
import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.results.ResultFollowups;
import dev.homelab.inbox.results.StartedWork;
import dev.homelab.inbox.results.WatchedGitHub;
import dev.homelab.inbox.voice.VoiceSettings;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * H-041, results of work kitt started: a task's PR, its outcome and CI on any repo of repos.conf go into the conversation
 * the work came from, once (also with several tabs and after a restart), over the existing chat stream; they are spoken
 * only under the announcer's rules. Driven by a fake GitHub and the fake event feed: no real PR, CI or Claude.
 */
class ResultFollowupsTest {

    static final String CLIENTS = WorkGateTest.CLIENTS;
    static final String SHA1 = "1111111111111111111111111111111111111111";
    static final String SHA2 = "2222222222222222222222222222222222222222";

    @TempDir
    Path dir;
    DoorFixture f;
    ChangeBus bus;
    BoxEvents events;
    FakeEventFeed feed;
    WorkGate gate;
    ResultFollowups results;
    AnnounceStore store;
    AnnounceSettings settings;
    Announcer announcer;
    KittStreams streams;
    final Map<String, JsonNode> github = new HashMap<>();
    final List<KittStreams.Prepared> tabs = new ArrayList<>();
    long conversationId = 7;

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset(CLIENTS);
        bus = new ChangeBus();
        f.store.changes(bus);
        events = new BoxEvents(f.db, f.clock, bus);
        feed = new FakeEventFeed(events);
        Files.writeString(dir.resolve("repos.conf"), "# name slug branch\npixel-quest chrisfaber95/pixel-quest main\n"
                + "homelab chrisfaber95/homelab main\n");
        gate = new WorkGate(f.db, f.notes, (repo, pr, sha, title) -> { }, () -> conversationId, () -> Set.of(), f.clock);
        f.chat.attachGate(gate);
        store = new AnnounceStore(f.db);
        settings = new AnnounceSettings(f.store, store, f.clock, ZoneId.of("UTC"));
        VoiceSettings voice = new VoiceSettings(f.store);
        announcer = new Announcer(events, store, new SpeakSettings(settings, voice), f.store, f.clock,
                "https://kitt.example", 120);
        bus.listen(announcer::onChange);
        streams = new KittStreams(bus, f.kitt, f.store, new KittStreamsTest.FakeFeed(), DoorFixture.JSON, 0);
        streams.attachAnnouncer(announcer);
        f.kitt.attachAnnouncer(announcer);
        results = followups();
        bus.listen(results::onChange);
        announcer.results(results::posted);
    }

    ResultFollowups followups() {
        return new ResultFollowups(f.db, events, f.store, new StartedWork(f.tasks::get, gate::conversationOfTask), () -> "en",
                new WatchedGitHub(dir.resolve("repos.conf"),
                        path -> github.getOrDefault(path, DoorFixture.JSON.createObjectNode())), f.clock);
    }

    @AfterEach
    void tearDown() {
        streams.close();
    }

    // --- helpers ------------------------------------------------------------------------------------------------------

    KittStreamsTest.Capture openTab() {
        KittStreamsTest.Capture c = new KittStreamsTest.Capture();
        KittStreams.Prepared p = streams.prepare("/api/announcements/stream", Map.of(), c);
        p.start().run();
        tabs.add(p);
        streams.drain();
        return c;
    }

    void json(String path, String body) {
        github.put(path, DoorFixture.JSON.readTree(body));
    }

    List<Map<String, Object>> results() {
        return f.store.read(0, 1000).stream().filter(e -> String.valueOf(e.get("ref")).startsWith("result:")).toList();
    }

    List<Map<String, Object>> announcementEntries() {
        return f.store.read(0, 1000).stream().filter(e -> String.valueOf(e.get("ref")).startsWith("announce:")).toList();
    }

    void settle() {
        f.clock.advance(Duration.ofSeconds(121));
        announcer.tick();
    }

    /** A task kitt started in conversation 7, as the working session does it. */
    long kittTask(String repo) {
        Result r = f.chat.startTask("kitt-assist", repo, "add a thing");
        assertThat(r.status()).isEqualTo(200);
        return ((Number) r.get("task")).longValue();
    }

    /** The task opened a PR: the row changes and the bus says so. */
    void taskOpensPr(long id, String repo, int number) {
        f.tasks.update(id, TaskStore.fields("status", "pr_open", "pr_number", number,
                "pr_url", "https://github.com/chrisfaber95/" + repo + "/pull/" + number));
        bus.publish(ChangeBus.Kind.TASK, String.valueOf(id));  // the fixture's store has no bus of its own
    }

    void ciOnPixelQuest(int number, String sha, String state, String conclusion) {
        String repo = "/repos/chrisfaber95/pixel-quest";
        json(repo + "/pulls/" + number, "{\"state\":\"open\",\"title\":\"Add formatDuration\",\"html_url\":"
                + "\"https://github.com/chrisfaber95/pixel-quest/pull/" + number + "\",\"head\":{\"sha\":\"" + sha + "\"}}");
        json(repo + "/commits/" + sha + "/check-runs?per_page=100", "{\"check_runs\":[{\"status\":\"" + state + "\",\"conclusion\":"
                + (conclusion == null ? "null" : "\"" + conclusion + "\"") + "}]}");
        json(repo + "/commits/" + sha + "/status", "{\"total_count\":0,\"state\":\"pending\"}");
    }

    // --- PR opened and the task's outcome -----------------------------------------------------------------------------

    @Test
    void whenATaskKittStartedOpensAPrALineWithTheLinkIsPostedOnce() {
        long id = kittTask("pixel-quest");
        taskOpensPr(id, "pixel-quest", 11);
        taskOpensPr(id, "pixel-quest", 11);  // the row is touched again
        List<Map<String, Object>> posted = results();
        assertThat(posted).hasSize(1);
        assertThat(posted.get(0).get("text").toString()).contains("Pull request opened in chrisfaber95/pixel-quest#11")
                .contains("https://github.com/chrisfaber95/pixel-quest/pull/11");
        assertThat(posted.get(0).get("link")).isEqualTo("https://github.com/chrisfaber95/pixel-quest/pull/11");
        assertThat(posted.get(0).get("ref").toString()).startsWith("result:7:");  // the conversation it came from
        assertThat(posted.get(0).get("kind")).isEqualTo("notification");
    }

    @Test
    void aTaskNobodyLinkedPostsNothing() {
        long id = f.tasks.newTask("pixel-quest", "from the page", "page");
        taskOpensPr(id, "pixel-quest", 12);
        real("task:" + id + ":done", EventKind.TASK_DONE, Map.of("task", id, "repo", "pixel-quest", "build", false, "title", "x"));
        assertThat(results()).isEmpty();
    }

    BoxEvent real(String id, EventKind kind, Map<String, Object> payload) {
        BoxEvent e = events.event(id, kind, false, payload);
        assertThat(events.emit(e)).isTrue();
        return e;
    }

    @Test
    void aFinishedAndAFailedTaskPostTheirOutcomeOnceAlsoWithTwoTabsAndAfterARestart() {
        KittStreamsTest.Capture one = openTab();
        KittStreamsTest.Capture two = openTab();
        long ok = kittTask("pixel-quest");
        long bad = kittTask("pixel-quest");
        real("task:" + ok + ":done", EventKind.TASK_DONE,
                Map.of("task", ok, "repo", "pixel-quest", "build", false, "title", "add a thing", "summary", "Added formatDuration."));
        real("task:" + bad + ":failed", EventKind.TASK_FAILED,
                Map.of("task", bad, "repo", "pixel-quest", "build", false, "title", "add a thing", "note", "Tests failed."));
        List<Map<String, Object>> posted = results();
        assertThat(posted).hasSize(2);
        assertThat(posted.get(0).get("text").toString()).contains("Task #" + ok).contains("Added formatDuration.");
        assertThat(posted.get(1).get("text").toString()).contains("failed").contains("Tests failed.");

        // a restart: a new poster on the same box, the same events replayed
        ResultFollowups again = followups();
        events.recent(50).forEach(e -> again.onChange(new ChangeBus.Change(ChangeBus.Kind.EVENT, e.id())));
        again.recover();
        assertThat(results()).hasSize(2);
        assertThat(again.posted("task:" + ok + ":done")).isTrue();

        // on screen once: the announcement covers speech and the stream and writes no second entry
        settle();
        assertThat(announcementEntries()).isEmpty();
        streams.drain();
        assertThat(one.events().stream().filter(e -> e.startsWith("event: update")).count()).isEqualTo(1);  // one announcement
        assertThat(two.events().stream().filter(e -> e.startsWith("event: update")).count()).isEqualTo(1);
    }

    // --- CI on any repo of repos.conf ---------------------------------------------------------------------------------

    @Test
    void ciOnAPixelQuestPrOfAKittTaskIsPostedGreenOrRedOncePerCommit() {
        long id = kittTask("pixel-quest");
        taskOpensPr(id, "pixel-quest", 11);
        ciOnPixelQuest(11, SHA1, "in_progress", null);
        results.pass();
        assertThat(results()).as("still running: only the PR line").hasSize(1);

        ciOnPixelQuest(11, SHA1, "completed", "success");
        results.pass();
        results.pass();
        assertThat(results()).hasSize(2);
        assertThat(results().get(1).get("text").toString()).startsWith("CI is green on chrisfaber95/pixel-quest#11");
        assertThat(results().get(1).get("ref").toString()).startsWith("result:7:ci:chrisfaber95/pixel-quest#11:" + SHA1);

        // a restart does not post it again; a new commit with a red run is a new result
        results = followups();
        results.pass();
        assertThat(results()).hasSize(2);
        ciOnPixelQuest(11, SHA2, "completed", "failure");
        results.pass();
        assertThat(results()).hasSize(3);
        assertThat(results().get(2).get("text").toString()).startsWith("CI is red on chrisfaber95/pixel-quest#11");
    }

    @Test
    void aPrKittsSessionOpenedIsWatchedToo() {
        assertThat(f.chat.linkPr("kitt-assist", "chrisfaber95/pixel-quest", "11").status()).isEqualTo(200);
        ciOnPixelQuest(11, SHA1, "completed", "failure");
        results.pass();
        assertThat(results()).hasSize(1);
        assertThat(results().get(0).get("text").toString()).startsWith("CI is red");
    }

    @Test
    void aMergedPrIsNotWatchedAndARepoOutsideReposConfIsIgnored() {
        long id = kittTask("pixel-quest");
        taskOpensPr(id, "pixel-quest", 11);
        json("/repos/chrisfaber95/pixel-quest/pulls/11", "{\"state\":\"closed\",\"head\":{\"sha\":\"" + SHA1 + "\"}}");
        results.pass();
        assertThat(results()).hasSize(1);  // the PR line only

        assertThat(f.chat.linkPr("kitt-assist", "chrisfaber95/not-in-repos-conf", "3").status()).isEqualTo(200);
        json("/repos/chrisfaber95/not-in-repos-conf/pulls/3", "{\"state\":\"open\",\"head\":{\"sha\":\"" + SHA1 + "\"}}");
        json("/repos/chrisfaber95/not-in-repos-conf/commits/" + SHA1 + "/check-runs?per_page=100",
                "{\"check_runs\":[{\"status\":\"completed\",\"conclusion\":\"failure\"}]}");
        results.pass();
        assertThat(results()).hasSize(1);
    }

    @Test
    void aPrFromAnotherConversationGoesToThatConversation() {
        conversationId = 8;
        assertThat(f.chat.linkPr("kitt-assist", "chrisfaber95/pixel-quest", "11").status()).isEqualTo(200);
        conversationId = 9;  // the current one is another by now
        ciOnPixelQuest(11, SHA1, "completed", "success");
        results.pass();
        assertThat(results().get(0).get("ref").toString()).startsWith("result:8:");
    }

    @Test
    void testEventsFromTheFakeFeedAreNeverPostedToTheConversation() {
        long id = kittTask("pixel-quest");
        feed.inject(EventKind.CI_RED, null, Map.of("repo", "chrisfaber95/pixel-quest", "number", 11, "conversation", 7,
                "task", id));
        feed.inject(EventKind.TASK_DONE, null, Map.of("task", id, "repo", "pixel-quest", "build", false, "title", "x"));
        assertThat(results()).isEmpty();
    }

    // --- speaking: H-035's rules --------------------------------------------------------------------------------------

    @Test
    void resultsAreSpokenUnderTheAnnouncersRulesAndNeverTwice() {
        KittStreamsTest.Capture tab = openTab();
        f.clock.set("2026-12-15T10:00:00Z");
        real("ci:a#1:x", EventKind.CI_GREEN, Map.of("repo", "chrisfaber95/pixel-quest", "number", 11, "conversation", 7));
        real("ci:a#2:y", EventKind.CI_RED, Map.of("repo", "chrisfaber95/pixel-quest", "number", 12, "conversation", 7));
        settle();  // two results within the window: one announcement
        List<Map<String, Object>> a = store.recent(10);
        assertThat(a).hasSize(1);
        assertThat(a.get(0).get("spoken")).isEqualTo(true);
        assertThat(a.get(0).get("needs_now")).isEqualTo(false);  // a red CI is not "needs Chris now"
        assertThat(results()).hasSize(2);  // each on screen in its conversation
        assertThat(announcementEntries()).as("no second entry for a posted result").isEmpty();

        // quiet hours: shown, not spoken
        f.clock.set("2026-12-15T23:30:00Z");
        real("ci:a#3:z", EventKind.CI_RED, Map.of("repo", "chrisfaber95/pixel-quest", "number", 13, "conversation", 7));
        settle();
        assertThat(store.recent(10).get(0).get("spoken")).isEqualTo(false);
        assertThat(results()).hasSize(3);

        // the daily cap counts them with everything else
        f.clock.set("2026-12-16T10:00:00Z");
        for (int i = 0; i < Announcer.CAP; i++) {
            real("ci:b#" + i + ":s", EventKind.CI_GREEN, Map.of("repo", "chrisfaber95/pixel-quest", "number", 20 + i, "conversation", 7));
            settle();
        }
        real("ci:b#99:s", EventKind.CI_GREEN, Map.of("repo", "chrisfaber95/pixel-quest", "number", 99, "conversation", 7));
        settle();
        assertThat(store.recent(1).get(0).get("spoken")).isEqualTo(false);
        assertThat(results()).hasSize(3 + Announcer.CAP + 1);
        assertThat(tab.events()).isNotEmpty();
    }

    @Test
    void withNoTabOpenTheResultStillReachesTheConversationAndSoDiscordButIsNotSpoken() {
        real("ci:a#1:x", EventKind.CI_RED, Map.of("repo", "chrisfaber95/pixel-quest", "number", 11, "conversation", 7));
        settle();
        assertThat(results()).hasSize(1);
        // Discord relays every entry except the announcer's ":kitt" ones, its own echoes and progress lines
        String ref = results().get(0).get("ref").toString();
        assertThat(ref).doesNotEndWith(":kitt").isNotEqualTo("progress");
        assertThat(results().get(0).get("client")).isEqualTo("results");
        assertThat(announcementEntries()).as("one line only, not the announcement as well").isEmpty();
        assertThat(store.recent(1).get(0).get("spoken")).isEqualTo(false);
    }

    @Test
    void otherEventsInTheSameGroupStillGetTheirAnnouncementEntry() {
        openTab();
        real("ci:a#1:x", EventKind.CI_GREEN, Map.of("repo", "chrisfaber95/pixel-quest", "number", 11, "conversation", 7));
        real("deploy:kitt:1:1", EventKind.DEPLOY_OK, Map.of("repo", "kitt"));
        settle();
        assertThat(announcementEntries()).hasSize(1);
        assertThat(announcementEntries().get(0).get("text").toString()).contains("kitt").doesNotContain("CI is green");
        assertThat(results()).hasSize(1);
    }
}
