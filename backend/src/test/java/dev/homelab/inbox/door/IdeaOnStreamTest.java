package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.door.KittStreams.Prepared;
import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.voice.IdeaContext;
import dev.homelab.inbox.voice.IdeaModel.Outcome;
import dev.homelab.inbox.voice.IdeaRuns;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The idea run's state on kitt's chat stream (R14): in the snapshot, and one update for every start and end of a run. */
class IdeaOnStreamTest {

    private static final String CHAT = "/api/chat/stream";

    private DoorFixture f;
    private ChangeBus bus;
    private KittStreams streams;
    private IdeaRuns runs;
    /** The started runs: the test decides when the model works. */
    private final Queue<Runnable> work = new ArrayDeque<>();
    private Runnable timeIsUp;
    private Outcome outcome = Outcome.done("Three ideas.");

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset(KittDoorTest.clients(KittDoorTest.ALL));
        bus = new ChangeBus();
        f.store.changes(bus);
        streams = new KittStreams(bus, f.kitt, f.store, new KittStreamsTest.FakeFeed(), DoorFixture.JSON, 0);
        IdeaContext context = new IdeaContext() {
            @Override
            public Map<String, String> described() {
                return Map.of();
            }

            @Override
            public List<String> planned() {
                return List.of();
            }
        };
        runs = new IdeaRuns(f.clock, work::add, (delay, task) -> {
            timeIsUp = task;
            return () -> { };
        }, (request, partial) -> {
            partial.accept("Half an idea.");
            if (outcome == null) { // the time runs out while the model works
                timeIsUp.run();
                throw new InterruptedException();
            }
            return outcome;
        }, null, context, text -> { });
        f.kitt.attachIdeaControl(runs.control());
    }

    @AfterEach
    void tearDown() {
        streams.close();
    }

    private KittStreamsTest.Capture open() {
        KittStreamsTest.Capture c = new KittStreamsTest.Capture();
        prepare(c).start().run();
        streams.drain();
        return c;
    }

    private Prepared prepare(KittStreamsTest.Capture c) {
        return streams.prepare(CHAT, Map.of(), c);
    }

    /** The data of event {@code i}, which must be a {@code name} event. */
    private JsonNode data(KittStreamsTest.Capture c, int i, String name) {
        streams.drain();
        assertThat(c.events()).hasSize(i + 1);
        String frame = c.events().get(i);
        assertThat(frame).startsWith("event: " + name + "\n");
        return DoorFixture.JSON.readTree(frame.substring(frame.indexOf("data: ") + 6));
    }

    /** What {@code GET /api/idea} answers now. */
    private JsonNode asked() {
        return DoorFixture.JSON.readTree(DoorFixture.JSON.writeValueAsString(f.kitt.idea()));
    }

    /** Event {@code i} is an update with only {@code idea}, equal to what {@code GET /api/idea} answers. */
    private void update(KittStreamsTest.Capture c, int i, String state) {
        JsonNode d = data(c, i, "update");
        assertThat(d.propertyNames()).containsExactly("idea");
        assertThat(d.get("idea")).isEqualTo(asked());
        assertThat(d.at("/idea/idea/state").asString()).isEqualTo(state);
        assertThat(d.at("/idea/running").asBoolean()).isEqualTo(state.equals("running"));
    }

    private KittStreamsTest.Capture openWithARunStarted() {
        KittStreamsTest.Capture c = open();
        runs.start("brainstorm something", null);
        update(c, 1, "running");
        return c;
    }

    @Test
    void theSnapshotSaysThereIsNoRun() {
        JsonNode idea = data(open(), 0, "snapshot").get("idea");
        assertThat(idea).isEqualTo(asked());
        assertThat(idea.get("running").asBoolean()).isFalse();
        assertThat(idea.get("idea").isNull()).isTrue();
    }

    @Test
    void theSnapshotHasTheRunningRunAndAfterwardsTheLastOne() {
        runs.start("brainstorm something", "forge");
        JsonNode running = data(open(), 0, "snapshot").get("idea");
        assertThat(running).isEqualTo(asked());
        assertThat(running.at("/idea/project").asString()).isEqualTo("forge");
        assertThat(running.get("running").asBoolean()).isTrue();

        work.remove().run();
        assertThat(data(open(), 0, "snapshot").at("/idea/idea/result").asString()).isEqualTo("Three ideas.");
    }

    @Test
    void aStartAndAStopAreOneUpdateEach() {
        KittStreamsTest.Capture c = openWithARunStarted();
        runs.stop();
        update(c, 2, "stopped");
        runs.stop(); // nothing runs: nothing changed
        work.remove().run(); // the worker of the stopped run
        update(c, 2, "stopped");
    }

    @Test
    void aFinishedRunIsOneUpdate() {
        KittStreamsTest.Capture c = openWithARunStarted();
        work.remove().run();
        update(c, 2, "done");
    }

    @Test
    void aRunThatIsCutShortIsOneUpdate() {
        KittStreamsTest.Capture c = openWithARunStarted();
        outcome = null;
        work.remove().run();
        update(c, 2, "cut_short");
    }

    @Test
    void aFailedRunIsOneUpdate() {
        KittStreamsTest.Capture c = openWithARunStarted();
        outcome = Outcome.failed("no answer");
        work.remove().run();
        update(c, 2, "failed");
    }

    @Test
    void anEntryBringsNoIdeaUpdateWhenNothingChanged() {
        KittStreamsTest.Capture c = openWithARunStarted();
        f.store.append("chris", "kitt", "question", "and the disk?", null, null);
        bus.publish(ChangeBus.Kind.ENTRY, 1);
        assertThat(data(c, 2, "update").has("idea")).isFalse();
    }

    @Test
    void withoutReadThereIsNoStreamAndAnOpenOneGetsNothing() throws Exception {
        KittStreamsTest.Capture c = open();
        f.setClients(KittDoorTest.clients(List.of()));
        runs.start("brainstorm something", null);
        streams.drain();
        assertThat(c.events()).as("only the snapshot of before").hasSize(1);
        KittStreamsTest.Capture refused = new KittStreamsTest.Capture();
        assertThat(prepare(refused).refusal().status()).isEqualTo(403);
        assertThat(refused.frames).isEmpty();
    }

    @Test
    void aSnapshotOfAClientThatLostReadHasNoIdeaField() throws Exception {
        KittStreamsTest.Capture c = new KittStreamsTest.Capture();
        Prepared p = prepare(c);
        f.setClients(KittDoorTest.clients(List.of()));
        p.start().run();
        assertThat(data(c, 0, "snapshot").has("idea")).isFalse();
    }

    @Test
    void aClosedStreamIsRemovedAndGetsNothing() {
        KittStreamsTest.Capture left = new KittStreamsTest.Capture();
        Prepared p = prepare(left);
        p.start().run();
        streams.drain();
        KittStreamsTest.Capture dead = open();
        p.handle().close();
        dead.gone = true; // no goodbye: the update finds it
        runs.start("brainstorm something", null);
        streams.drain();
        assertThat(streams.open()).isZero();
        assertThat(left.events()).hasSize(1);
        assertThat(dead.ended).isTrue();
    }
}
