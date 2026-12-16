package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.TaskStore;
import dev.homelab.inbox.door.KittStreams.Out;
import dev.homelab.inbox.door.KittStreams.Prepared;
import dev.homelab.inbox.home.HomeFeed;
import dev.homelab.inbox.home.HomeService;
import dev.homelab.inbox.push.ChangeBus;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The kitt streams (H-032) without HTTP: what each stream sends first, what it pushes, and what frees it. */
class KittStreamsTest {

    /** A client that keeps what it was sent; {@code gone} makes its next write fail like a closed connection. */
    static final class Capture implements Out {
        final List<String> frames = new CopyOnWriteArrayList<>();
        volatile boolean gone;
        volatile boolean ended;

        @Override
        public void write(String frame) throws IOException {
            if (gone) {
                throw new IOException("closed");
            }
            frames.add(frame);
        }

        @Override
        public void end() {
            ended = true;
        }

        List<String> events() {
            return frames.stream().filter(f -> f.startsWith("event:")).toList();
        }
    }

    /** Home's feed: the test pushes states to every listener, as the home controller does. */
    static final class FakeFeed implements HomeFeed {
        final List<Consumer<HomeService.Result>> sinks = new CopyOnWriteArrayList<>();
        volatile Map<String, Object> state = Map.of();
        int left;

        @Override
        public Runnable listen(String client, Consumer<HomeService.Result> sink) {
            assertThat(client).isEqualTo("kitt");
            sinks.add(sink);
            sink.accept(new HomeService.Result(200, state));
            return () -> left++;
        }

        void push(Map<String, Object> next) {
            state = next;
            sinks.forEach(s -> s.accept(new HomeService.Result(200, next)));
        }
    }

    DoorFixture f;
    ChangeBus bus;
    FakeFeed feed;
    KittStreams streams;

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset(KittDoorTest.clients(KittDoorTest.ALL));
        bus = new ChangeBus();
        f.store.changes(bus);
        feed = new FakeFeed();
        streams = new KittStreams(bus, f.kitt, f.store, feed, DoorFixture.JSON, 1);
    }

    @AfterEach
    void tearDown() {
        streams.close();
    }

    static Map<String, Object> item(String id, String state) {
        return Map.of("id", id, "name", id, "kind", "light", "state", state, "on", state.equals("on"));
    }

    static Map<String, Object> home(boolean control, Map<String, Object>... items) {
        return Map.of("reachable", true, "home_control", control, "lights_on", 0, "unavailable", List.of(), "items",
                List.of(items));
    }

    Capture open(String path, Map<String, String> query) {
        Capture c = new Capture();
        Prepared p = streams.prepare(path, query, c);
        assertThat(p.refusal()).isNull();
        p.start().run();
        streams.drain();
        return c;
    }

    @Test
    void homeStartsWithTheSnapshotThenPushesOnlyTheItemThatChanged() throws Exception {
        feed.state = home(true, item("light.desk", "on"), item("light.hall", "off"));
        Capture c = open("/api/home/stream", Map.of());
        assertThat(c.frames.get(0)).isEqualTo("retry: 3000\n\n");
        assertThat(c.events()).hasSize(1);
        assertThat(c.events().get(0)).startsWith("event: snapshot\n").contains("\"light.desk\"", "\"home_control\":true");

        feed.push(home(true, item("light.desk", "on"), item("light.hall", "on")));
        streams.drain();
        assertThat(c.events()).hasSize(2);
        String update = c.events().get(1);
        assertThat(update).startsWith("event: update\n").contains("\"light.hall\"", "\"state\":\"on\"")
                .doesNotContain("light.desk");

        feed.push(home(true, item("light.desk", "on"), item("light.hall", "on")));
        streams.drain();
        assertThat(c.events()).as("nothing changed").hasSize(2);

        feed.push(home(false, item("light.desk", "on"), item("light.hall", "on")));
        streams.drain();
        assertThat(c.events().get(2)).as("home control is not an item: the full state").startsWith("event: snapshot\n");
    }

    @Test
    void aTypedAnswersSpeechGoesToTheChatStreamOfItsOwnTabOnly() throws Exception {
        Capture one = open("/api/chat/stream", Map.of("tab", "tab-1"));
        Capture two = open("/api/chat/stream", Map.of("tab", "tab-2"));
        Capture anon = open("/api/chat/stream", Map.of());

        streams.progressTo("tab-1", Map.of("turn", 7, "stage", "audio", "typed", true));
        streams.drain();

        assertThat(one.events()).hasSize(2);
        assertThat(one.events().get(1)).startsWith("event: voice\n").contains("\"typed\":true");
        assertThat(two.events()).hasSize(1);
        assertThat(anon.events()).hasSize(1);
        streams.progressTo(null, Map.of("stage", "audio"));
        streams.drain();
        assertThat(one.events()).hasSize(2);
    }

    @Test
    void chatStartsWithTheRecentMessagesThenDeliversANewOneWithItsId() throws Exception {
        f.store.append("chris", "discord", "question", "first", null, null);
        Capture c = open("/api/chat/stream", Map.of());
        assertThat(c.events()).hasSize(1);
        assertThat(c.events().get(0)).startsWith("event: snapshot\n").contains("\"entries\"", "first", "\"cursor\":1");

        f.store.append("chris", "discord", "question", "written in Discord", null, null);
        bus.publish(ChangeBus.Kind.ENTRY, 2);
        streams.drain();
        assertThat(c.events()).hasSize(2);
        assertThat(c.events().get(1)).startsWith("event: update\nid: 2\n").contains("written in Discord", "\"client\":\"discord\"");
    }

    @Test
    void chatCarriesTheWorkingSessionsStateInTheSnapshotAndPushesEachChange() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> state = new java.util.concurrent.atomic.AtomicReference<>("idle");
        f.kitt.workState(() -> {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("state", state.get());
            m.put("resets_at", state.get().equals("paused") ? "14:30 UTC" : null);
            return m;
        });
        Capture c = open("/api/chat/stream", Map.of());
        assertThat(c.events()).hasSize(1);
        assertThat(c.events().get(0)).startsWith("event: snapshot\n")
                .contains("\"working\":{\"state\":\"idle\",\"busy\":false,\"paused\":false,\"resets_at\":null}");

        state.set("busy");
        streams.workChanged();
        streams.drain();
        assertThat(c.events()).hasSize(2);
        assertThat(c.events().get(1)).startsWith("event: update\n").contains("\"working\":{\"state\":\"busy\",\"busy\":true");

        streams.workChanged();
        f.store.append("box", "kitt", "notification", "Bash: ls", null, "progress");
        bus.publish(ChangeBus.Kind.ENTRY, 1);
        streams.drain();
        assertThat(c.events()).as("the progress line, and no update for a state that did not change").hasSize(3);
        assertThat(c.events().get(2)).contains("\"progress\":true").doesNotContain("working");

        state.set("paused");
        streams.workChanged();
        streams.drain();
        assertThat(c.events().get(3)).contains("\"paused\":true", "\"busy\":false", "\"resets_at\":\"14:30 UTC\"");

        Capture again = open("/api/chat/stream", Map.of());
        assertThat(again.events().get(0)).as("a reconnect gets the state again").startsWith("event: snapshot\n")
                .contains("\"state\":\"paused\"");
    }

    @Test
    void chatHasNoWorkingStateWhenNoWorkingSessionIsWired() throws Exception {
        Capture c = open("/api/chat/stream", Map.of());
        assertThat(c.events().get(0)).doesNotContain("working");
        streams.workChanged();
        streams.drain();
        assertThat(c.events()).hasSize(1);
    }

    @Test
    void logsStartWithTheRecentLinesThenDeliverTheNewOnes() throws Exception {
        long tid = f.tasks.newTask("homelab", "do it", null);
        f.tasks.update(tid, TaskStore.fields("status", "running", "started", f.tasks.now()));
        f.logs.put("t" + tid, new Ports.Chunk(List.of(Map.of("at", "2026-11-18T10:00:01+00:00", "kind", "out", "text", "one")), 1));
        Capture c = open("/api/logs/stream", Map.of("log", "t" + tid));
        assertThat(c.events().get(0)).startsWith("event: snapshot\n").contains("\"log\":\"t1\"", "[out] one", "\"state\":\"running\"");

        f.logs.put("t" + tid, new Ports.Chunk(List.of(Map.of("at", "2026-11-18T10:00:02+00:00", "kind", "out", "text", "two")), 2));
        bus.publish(ChangeBus.Kind.LOG, "t" + tid);
        bus.publish(ChangeBus.Kind.LOG, "t9");
        streams.drain();
        assertThat(c.events()).hasSize(2);
        assertThat(c.events().get(1)).startsWith("event: update\n").contains("\"log\":\"t1\"", "[out] two");
    }

    @Test
    void aQuietStreamGetsACommentLineEverySecondAndIsNeverSilentLong() throws Exception {
        feed.state = home(true, item("light.desk", "on"));
        Capture c = open("/api/home/stream", Map.of());
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (c.frames.stream().noneMatch(x -> x.equals(": keep-alive\n\n")) && System.nanoTime() < end) {
            Thread.sleep(50);
        }
        assertThat(c.frames).contains(": keep-alive\n\n");
        assertThat(c.events()).hasSize(1);
    }

    @Test
    void theOpenCountGoesDownWhenTheClientLeavesOrItsConnectionDies() throws Exception {
        Capture a = open("/api/home/stream", Map.of());
        Capture b = open("/api/chat/stream", Map.of());
        Capture dead = open("/api/chat/stream", Map.of());
        assertThat(streams.open()).isEqualTo(3);
        assertThat(f.kitt.clientState().get("streams")).isEqualTo(3);

        Prepared p = streams.prepare("/api/chat/stream", Map.of(), new Capture());
        p.start().run();
        assertThat(streams.open()).isEqualTo(4);
        p.handle().close();
        p.handle().close();  // twice is still one
        assertThat(streams.open()).isEqualTo(3);

        dead.gone = true;  // no goodbye: the next heartbeat finds it
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (streams.open() > 2 && System.nanoTime() < end) {
            Thread.sleep(50);
        }
        assertThat(streams.open()).isEqualTo(2);
        assertThat(dead.ended).isTrue();
        assertThat(a.ended).isFalse();
        assertThat(feed.left).as("home's listener is still there").isZero();
        streams.close();
        assertThat(streams.open()).isZero();
        assertThat(feed.left).as("home's listener is freed").isEqualTo(1);
        assertThat(b.ended).isTrue();
    }

    @Test
    void aStreamIsNotOpenedWhenKittMayNotReadOrTheLogIsUnknown() throws Exception {
        f.setClients(KittDoorTest.clients(List.of()));
        Prepared chat = streams.prepare("/api/chat/stream", Map.of(), new Capture());
        assertThat(chat.refusal().status()).isEqualTo(403);
        f.setClients(KittDoorTest.clients(KittDoorTest.ALL));
        assertThat(streams.prepare("/api/logs/stream", Map.of("log", "x1"), new Capture()).refusal().status()).isEqualTo(404);
        assertThat(streams.prepare("/api/logs/stream", Map.of("log", "t99"), new Capture()).refusal().status()).isEqualTo(404);
        assertThat(streams.open()).isZero();
    }
}
