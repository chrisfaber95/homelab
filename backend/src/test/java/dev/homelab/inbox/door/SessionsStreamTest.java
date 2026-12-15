package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.RunRecords;
import dev.homelab.inbox.door.KittStreamsTest.Capture;
import dev.homelab.inbox.door.Ports.JobInfo;
import dev.homelab.inbox.home.HomeFeed;
import dev.homelab.inbox.home.HomeService;
import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.read.Cron;
import dev.homelab.inbox.sessions.Sessions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The sessions and jobs streams and the transcript route (H-040): snapshot first, then updates within 2 s. */
class SessionsStreamTest {

    static final String LOOKUP = "11111111-1111-4111-8111-111111111111";
    static final String BUILD = "44444444-4444-4444-8444-444444444444";

    @TempDir
    Path tmp;
    DoorFixture f;
    ChangeBus bus;
    KittStreams streams;
    RunRecords runs;
    final Set<Long> alive = ConcurrentHashMap.newKeySet();

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset(KittDoorTest.clients(KittDoorTest.ALL));
        bus = new ChangeBus();
        f.store.changes(bus);
        Path home = tmp.resolve("home");
        Files.createDirectories(home.resolve(".claude/projects/-x"));
        Files.createDirectories(tmp.resolve("inbox"));
        runs = new RunRecords(tmp.resolve("runs"), Clock.systemUTC(),
                id -> Files.exists(home.resolve(".claude/projects/-x/" + id + ".jsonl")));
        f.kitt.attachSessions(new Sessions(home, tmp.resolve("inbox"), runs, Clock.systemUTC(),
                (pid, start) -> alive.contains(pid)));
        HomeFeed feed = (client, sink) -> {
            sink.accept(new HomeService.Result(200, Map.of("items", java.util.List.of())));
            return () -> { };
        };
        streams = new KittStreams(bus, f.kitt, f.store, feed, DoorFixture.JSON, 0);
    }

    @AfterEach
    void tearDown() {
        streams.close();
    }

    Capture open(String path) {
        Capture c = new Capture();
        KittStreams.Prepared p = streams.prepare(path, Map.of(), c);
        assertThat(p.refusal()).isNull();
        p.start().run();
        streams.drain();
        return c;
    }

    /** Waits up to 2 s, the promise to the client, for the stream to have {@code n} events. */
    void within2s(Capture c, int n) throws Exception {
        long end = System.nanoTime() + 2_000_000_000L;
        while (c.events().size() < n && System.nanoTime() < end) {
            Thread.sleep(20);
        }
        assertThat(c.events()).hasSizeGreaterThanOrEqualTo(n);
    }

    @Test
    void theSessionsStreamSendsASnapshotThenAnUpdateWithinTwoSecondsOfARunStartingAndEnding() throws Exception {
        Capture c = open("/api/sessions/stream");
        assertThat(c.events()).hasSize(1);
        assertThat(c.events().get(0)).startsWith("event: snapshot\n").contains("{\"sessions\":[]}");

        RunRecords.Run r = runs.start(LOOKUP, "lookup", "act", "kitt", 300);
        within2s(c, 2);
        assertThat(c.events().get(1)).as("a started run is a new item: the full list").startsWith("event: snapshot\n")
                .contains("\"id\":\"" + LOOKUP + "\"", "\"live\":true", "\"can_stop\":true");

        runs.finish(r.id(), RunRecords.DONE, "Done.");
        within2s(c, 3);
        assertThat(c.events().get(2)).startsWith("event: update\n").contains("\"id\":\"" + LOOKUP + "\"", "\"live\":false",
                "\"status\":\"done\"", "\"can_stop\":false");
    }

    @Test
    void aReconnectGetsTheFullStateAgain() throws Exception {
        runs.start(LOOKUP, "lookup", "read", "kitt", 300);
        Capture c = open("/api/sessions/stream");
        assertThat(c.events().get(0)).startsWith("event: snapshot\n").contains(LOOKUP);
    }

    @Test
    void aLiveInboxSessionIsInTheStreamAsInboxWithNoControlsAndEndsWhenItsProcessGoes() throws Exception {
        Files.writeString(tmp.resolve("inbox/7001.json"), "{\"pid\":7001,\"sessionId\":\"" + BUILD
                + "\",\"cwd\":\"/var/lib/inbox/work/9/repo\",\"startedAt\":1000,\"kind\":\"interactive\",\"entrypoint\":\"sdk-cli\",\"status\":\"busy\"}");
        alive.add(7001L);
        Capture c = open("/api/sessions/stream");
        assertThat(c.events().get(0)).contains("\"source\":\"inbox\"", "\"can_stop\":false", "\"can_resume\":false",
                "\"live\":true");
        alive.clear();
        within2s(c, 2);
        assertThat(c.events().get(1)).as("an inbox session whose process is gone is dropped from the list")
                .startsWith("event: snapshot\n").doesNotContain(BUILD);
    }

    @Test
    void theJobsStreamStartsWithTheJobsRouteBodyAndReflectsPauseAndResumeWithinTwoSeconds() throws Exception {
        f.jobs.jobs.put("nightly", job(false));
        Capture c = open("/api/jobs/stream");
        assertThat(c.events().get(0)).startsWith("event: snapshot\n").contains("\"jobs\":[{\"name\":\"nightly\"")
                .contains("\"paused\":false");

        f.jobs.jobs.put("nightly", job(true));
        bus.publish(ChangeBus.Kind.JOB, "nightly");
        within2s(c, 2);
        assertThat(c.events().get(1)).startsWith("event: update\n").contains("\"name\":\"nightly\"", "\"paused\":true")
                .doesNotContain("\"jobs\"");

        f.jobs.jobs.put("nightly", job(false));
        bus.publish(ChangeBus.Kind.JOB, "nightly");
        within2s(c, 3);
        assertThat(c.events().get(2)).contains("\"paused\":false");

        bus.publish(ChangeBus.Kind.RUN, 1);
        streams.drain();
        assertThat(c.events()).as("nothing changed: no frame").hasSize(3);
    }

    @Test
    void theStreamsAndTheTranscriptNeedTheReadPermission() throws Exception {
        f.setClients(KittDoorTest.clients(java.util.List.of("write")));
        assertThat(streams.prepare("/api/sessions/stream", Map.of(), new Capture()).refusal().status()).isEqualTo(403);
        assertThat(streams.prepare("/api/jobs/stream", Map.of(), new Capture()).refusal().status()).isEqualTo(403);
        assertThat(f.kitt.route("GET", "/api/sessions/" + LOOKUP + "/transcript", Map.of(), DoorFixture.JSON.createObjectNode())
                .status()).isEqualTo(403);
    }

    @Test
    void aTranscriptIsFetchedByIdAndANeverSeenIdIs404() throws Exception {
        Files.writeString(tmp.resolve("home/.claude/projects/-x/" + LOOKUP + ".jsonl"),
                "{\"type\":\"user\",\"message\":{\"content\":\"hello\"}}\n");
        Result r = f.kitt.route("GET", "/api/sessions/" + LOOKUP + "/transcript", Map.of(), DoorFixture.JSON.createObjectNode());
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().get("entries").toString()).contains("hello");
        Result none = f.kitt.route("GET", "/api/sessions/" + BUILD + "/transcript", Map.of(), DoorFixture.JSON.createObjectNode());
        assertThat(none.status()).isEqualTo(404);
    }

    static JobInfo job(boolean paused) {
        return new JobInfo("nightly", null, "digest", "daily 7:00", "0 7 * * *", "local", "page", paused,
                new Cron("0 7 * * *"));
    }
}
