package dev.homelab.inbox.events;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.BriefParsing.Brief;
import dev.homelab.inbox.core.ConnectionSource;
import dev.homelab.inbox.core.CoreFixture;
import dev.homelab.inbox.core.JobRuns;
import dev.homelab.inbox.core.TaskStore;
import dev.homelab.inbox.push.ChangeBus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Box events (H-035): every kind reaches the change bus once, from its real source and from the fake feed. */
class BoxEventsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-08T12:00:00Z"), ZoneOffset.UTC);

    @TempDir Path dir;
    ConnectionSource db;
    ChangeBus bus;
    BoxEvents events;
    List<String> published;
    TaskStore tasks;
    JobRuns runs;
    Path state;
    Path monitor;
    Path reposConf;
    JsonNode prs = JSON.createArrayNode();
    List<Brief> briefs = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        db = CoreFixture.db();
        try (Connection c = db.open(); Statement s = c.createStatement()) {
            s.execute("DELETE FROM kv WHERE key LIKE 'event%'");
            s.execute("TRUNCATE tasks RESTART IDENTITY");
            s.execute("TRUNCATE job_runs RESTART IDENTITY");
        }
        bus = new ChangeBus();
        published = new ArrayList<>();
        bus.listen(c -> {
            if (c.kind() == ChangeBus.Kind.EVENT) {
                published.add(c.key());
            }
        });
        events = new BoxEvents(db, CLOCK, bus);
        tasks = new TaskStore(db, CLOCK);
        tasks.changes(bus);
        runs = new JobRuns(db);
        runs.changes(bus);
        EventDeriver d = new EventDeriver(events, tasks::get, runs::run, CLOCK);
        bus.listen(d::onChange);
        state = Files.createDirectory(dir.resolve("state"));
        monitor = Files.createDirectory(dir.resolve("monitor"));
        reposConf = dir.resolve("repos.conf");
        Files.writeString(reposConf, "# comment\nhomelab chrisfaber95/homelab sync\nkitt chrisfaber95/kitt service\n"
                + "homeassistant chrisfaber95/homelab compose\n");
    }

    private EventWatcher watcher() {
        return new EventWatcher(events, state, monitor, reposConf, path -> prs, () -> briefs, CLOCK);
    }

    @Test
    void theFakeFeedEmitsEveryKindExactlyOnce() {
        FakeEventFeed feed = new FakeEventFeed(events);
        for (EventKind k : EventKind.values()) {
            BoxEvent e = feed.inject(k, null, null);
            assertThat(e).isNotNull();
            assertThat(e.test()).isTrue();
            assertThat(events.find(e.id())).map(BoxEvent::kind).contains(k);
        }
        assertThat(published).hasSize(EventKind.values().length).doesNotHaveDuplicates();
    }

    @Test
    void anIdIsUsedOnce() {
        FakeEventFeed feed = new FakeEventFeed(events);
        assertThat(feed.inject(EventKind.DEPLOY_OK, "x", null)).isNotNull();
        assertThat(feed.inject(EventKind.DEPLOY_OK, "x", null)).isNull();
        assertThat(published).containsExactly("test:x");
    }

    @Test
    void aTaskThatEndedWellOrBadlyEmitsOnce() {
        long ok = tasks.newTask("homelab", "do it", null);
        tasks.update(ok, TaskStore.fields("status", "pr_open", "ended", "2026-12-08T11:59:00+00:00"));
        tasks.update(ok, TaskStore.fields("summary", "touched again"));
        long bad = tasks.newTask("homelab", "break it", null);
        tasks.update(bad, TaskStore.fields("status", "failed", "ended", "2026-12-08T11:59:30+00:00", "note", "boom"));
        assertThat(published).containsExactly("task:" + ok + ":done", "task:" + bad + ":failed");
        assertThat(events.find("task:" + bad + ":failed").orElseThrow().payload()).containsEntry("build", false);
    }

    @Test
    void aBuildIsNamedAsOne() {
        long b = tasks.newBuild("H-035", "build it", false, null);
        tasks.update(b, TaskStore.fields("status", "failed", "ended", "2026-12-08T11:59:00+00:00"));
        assertThat(events.find("task:" + b + ":failed").orElseThrow().payload()).containsEntry("build", true)
                .containsEntry("brief", "H-035");
    }

    @Test
    void anOldTaskBeingTouchedIsHistory() {
        long t = tasks.newTask("homelab", "old", null);
        tasks.update(t, TaskStore.fields("status", "failed", "ended", "2026-12-07T09:00:00+00:00"));
        assertThat(published).isEmpty();
    }

    @Test
    void aScheduledJobThatFailedEmitsButAManualOneDoesNot() {
        long scheduled = runs.insertRun("digest", "job", "m", "d", "2026-12-08T11:00:00+00:00", "running", false, null, null,
                null, null);
        long manual = runs.insertRun("digest", "job", "m", "d", "2026-12-08T11:00:00+00:00", "running", true, null, null,
                null, null);
        runs.updateRun(scheduled, TaskStore.fields("status", "failed", "note", "no model"));
        runs.updateRun(manual, TaskStore.fields("status", "failed"));
        assertThat(published).containsExactly("run:" + scheduled + ":failed");
    }

    private void writeDeploy(String name, boolean ok, String at) throws Exception {
        Files.writeString(state.resolve(name + ".json"), "{\"name\":\"" + name + "\",\"repo\":\"chrisfaber95/" + name
                + "\",\"last_deploy\":{\"at\":\"" + at + "\",\"sha\":\"abc\",\"ok\":" + ok + ",\"message\":\"m\"}}");
    }

    @Test
    void deploysAreBaselinedThenAnnouncedOnce() throws Exception {
        writeDeploy("kitt", true, "2026-12-08T10:00:00+00:00");
        Files.writeString(state.resolve("_loop.json"), "{}");
        EventWatcher w = watcher();
        w.deploys();
        assertThat(published).isEmpty();
        writeDeploy("kitt", false, "2026-12-08T11:58:00+00:00");
        writeDeploy("forge", true, "2026-12-08T11:59:00+00:00");
        w.deploys();
        w.deploys();
        assertThat(published).containsExactlyInAnyOrder("deploy:kitt:abc:2026-12-08T11:58:00+00:00",
                "deploy:forge:abc:2026-12-08T11:59:00+00:00");
        assertThat(events.find("deploy:kitt:abc:2026-12-08T11:58:00+00:00").orElseThrow().kind())
                .isEqualTo(EventKind.DEPLOY_FAILED);
        assertThat(events.find("deploy:forge:abc:2026-12-08T11:59:00+00:00").orElseThrow().kind())
                .isEqualTo(EventKind.DEPLOY_OK);
    }

    private void writeHealth(String status, boolean notified, String at) throws Exception {
        Files.writeString(monitor.resolve("checks.json"), "{\"disk\":{\"status\":\"" + status + "\",\"notified\":" + notified
                + ",\"text\":\"90% full\"},\"gpu\":{\"status\":\"OK\",\"notified\":false,\"text\":\"fine\"}}");
        Files.writeString(monitor.resolve("last.json"), "{\"at\":\"" + at + "\"}");
    }

    @Test
    void healthFiresOnlyOnAChange() throws Exception {
        EventWatcher w = watcher();
        writeHealth("OK", false, "2026-12-08T11:50:00+00:00");
        w.health(); // first sight: remembered, silent
        writeHealth("FAIL", false, "2026-12-08T11:52:00+00:00");
        w.health(); // one bad round: the monitor has not notified yet
        writeHealth("FAIL", true, "2026-12-08T11:54:00+00:00");
        w.health();
        w.health();
        writeHealth("FAIL", true, "2026-12-08T11:56:00+00:00");
        w.health(); // still red
        writeHealth("OK", false, "2026-12-08T11:58:00+00:00");
        w.health();
        w.health();
        assertThat(published).containsExactly("health:red:2026-12-08T11:54:00+00:00", "health:green:2026-12-08T11:58:00+00:00");
        assertThat(events.find("health:red:2026-12-08T11:54:00+00:00").orElseThrow().payload()).containsKey("checks");
    }

    private JsonNode pr(int n, String mergedAt) {
        return JSON.readTree("{\"number\":" + n + ",\"title\":\"t" + n + "\",\"html_url\":\"u\",\"user\":{\"login\":\"c\"},"
                + "\"merged_at\":" + (mergedAt == null ? "null" : "\"" + mergedAt + "\"") + "}");
    }

    @Test
    void mergedPrsOfEveryListedRepoAreAnnouncedOnceAndDuplicatesInTheListAreAskedOnce() {
        List<String> asked = new ArrayList<>();
        EventWatcher w = new EventWatcher(events, state, monitor, reposConf, path -> {
            asked.add(path);
            return JSON.createArrayNode().add(pr(7, "2026-12-08T11:55:00Z")).add(pr(6, null));
        }, () -> briefs, CLOCK);
        assertThat(w.slugs()).containsExactly("chrisfaber95/homelab", "chrisfaber95/kitt");
        w.mergedPrs(); // first sight: baseline, silent
        assertThat(published).isEmpty();
        assertThat(asked).hasSize(2);
        prs = JSON.createArrayNode().add(pr(8, "2026-12-08T11:59:00Z")).add(pr(2, "2026-12-01T11:59:00Z"));
        EventWatcher w2 = new EventWatcher(events, state, monitor, reposConf, path -> prs, () -> briefs, CLOCK);
        w2.mergedPrs();
        w2.mergedPrs();
        assertThat(published).containsExactlyInAnyOrder("pr:chrisfaber95/homelab#8", "pr:chrisfaber95/kitt#8");
    }

    private Brief brief(String id, String status) {
        return new Brief(id, "title " + id, status, "must", List.of(), Map.of(), null, null, id + ".md", "");
    }

    @Test
    void aNewDraftBriefIsWaitingForApprovalOnce() {
        briefs.add(brief("H-001", "draft"));
        EventWatcher w = watcher();
        w.briefsWaiting(); // baseline
        briefs.add(brief("H-002", "draft"));
        briefs.add(brief("H-003", "approved"));
        w.briefsWaiting();
        w.briefsWaiting();
        assertThat(published).containsExactly("brief:H-002:waiting");
    }

    @Test
    void oneSourceFailingDoesNotStopTheOthers() throws Exception {
        Files.delete(state);
        writeHealth("OK", false, "2026-12-08T11:50:00+00:00");
        watcher().pass(); // deploys fail (no directory); health and the rest still run
        assertThat(events.state(EventWatcher.HEALTH_STATE)).isEqualTo(Optional.of("green"));
    }
}
