package dev.homelab.inbox.forge;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.push.ChangeBus;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** The one connection to forge: what it says is known and published at once, and a forge that is away or older is no problem. */
class ForgeFeedTest {

    static final Duration SHORT = Duration.ofMillis(20);

    final ChangeBus bus = new ChangeBus();
    final List<String> published = new CopyOnWriteArrayList<>();
    FakeForge forge;
    ForgeFeed feed;

    @BeforeEach
    void setUp() throws IOException {
        forge = new FakeForge();
        feed = feed(new ForgeFeed.Delays(SHORT, SHORT, SHORT, SHORT), Duration.ofSeconds(5));
        bus.listen(c -> published.add(c.kind() + " " + c.key()));
    }

    ForgeFeed feed(ForgeFeed.Delays delays, Duration silence) {
        return new ForgeFeed(new ForgeClient(forge.url(), JsonMapper.builder().build(), silence), bus, delays);
    }

    @AfterEach
    void tearDown() {
        feed.close();
        forge.close();
    }

    static void until(Callable<Boolean> condition) throws Exception {
        long end = System.nanoTime() + 5_000_000_000L;
        while (!condition.call()) {
            assertThat(System.nanoTime()).as("waited too long").isLessThan(end);
            Thread.sleep(5);
        }
    }

    Object now(String field) {
        return feed.state().map(s -> s.get(field)).orElse("not reachable");
    }

    List<Object> log(long from) {
        return feed.log(from, 500).orElseThrow().lines();
    }

    @Test
    void theFirstQuestionGetsTheStateAndOneConnectionServesEverybody() throws Exception {
        assertThat(forge.asked).isEmpty();
        assertThat(now("status")).isEqualTo("stopped");
        IntStream.range(0, 20).parallel().forEach(i -> assertThat(now("status")).isEqualTo("stopped"));
        assertThat(forge.asked).containsExactly("/api/stream?from=0");
    }

    @Test
    void aChangeIsLaidOverTheStateAndPublished() throws Exception {
        now("status");
        published.clear();
        forge.push(FakeForge.event("change", "{\"status\":\"running\"}"));
        until(() -> now("status").equals("running"));
        assertThat(feed.state().orElseThrow()).containsEntry("step", null);
        until(() -> published.equals(List.of("FORGE state", "LOG f1")));  // the log of a forge that stops is done
        forge.push(": keep-alive\n\n" + FakeForge.event("something-new", "{}") + FakeForge.event("change", "{\"step\":\"build\"}"));
        until(() -> published.equals(List.of("FORGE state", "LOG f1", "FORGE state")));
        assertThat(now("step")).isEqualTo("build");
        assertThat(forge.connections()).isEqualTo(1);
    }

    @Test
    void logLinesAreKeptAndPublished() throws Exception {
        forge.log = FakeForge.lines(40, "one", "two");
        now("status");
        until(() -> published.contains("LOG f1"));
        forge.push(FakeForge.lines(42, "three"));
        until(() -> log(0).size() == 3);
        assertThat(log(42)).containsExactly("2027-01-01T10:00:00+00:00 three");
        assertThat(feed.log(41, 1).orElseThrow().next()).isEqualTo(42);
        assertThat(log(43)).isEmpty();
    }

    @Test
    void aForgeThatGoesAwayIsNotReachableAndComesBackWithoutLosingLines() throws Exception {
        forge.log = FakeForge.lines(0, "one");
        now("status");
        until(() -> feed.log(0, 9).isPresent() && log(0).size() == 1);
        published.clear();
        int port = forge.port();
        forge.down();
        until(() -> now("status").equals("not reachable"));
        assertThat(published).containsExactly("FORGE state");
        assertThat(feed.log(0, 9)).isEmpty();

        forge.state = "{\"status\":\"running\"}";
        forge.log = FakeForge.lines(1, "two");
        forge.start(port);
        until(() -> now("status").equals("running") && log(0).size() == 2);
        assertThat(forge.asked.getLast()).isEqualTo("/api/stream?from=1");
    }

    @Test
    void aConnectionThatDiedSilentlyIsReplaced() throws Exception {
        feed = feed(new ForgeFeed.Delays(SHORT, SHORT, SHORT, SHORT), Duration.ofMillis(150));
        now("status");
        until(() -> forge.connections() >= 2);
        until(() -> now("status").equals("stopped"));
    }

    @Test
    void anOlderForgeIsAskedUntilItHasAStream() throws Exception {
        forge.hasStream = false;
        assertThat(now("status")).isEqualTo("stopped");
        until(() -> log(0).size() == 1);
        forge.state = "{\"status\":\"running\"}";
        until(() -> now("status").equals("running"));
        assertThat(log(0)).hasSize(1);
        forge.hasStream = true;
        until(() -> forge.asked.getLast().startsWith("/api/stream"));
        int before = forge.asked.size();
        Thread.sleep(SHORT.toMillis() * 5);
        assertThat(forge.asked).hasSize(before);  // it asks no more
    }

    @Test
    void theWaitGrowsToItsLimitAndStartOrStopEndsIt() throws Exception {
        ForgeFeed.Delays normal = ForgeFeed.Delays.NORMAL;
        assertThat(IntStream.range(0, 7).mapToObj(normal::after).map(Duration::toSeconds))
                .containsExactly(1L, 2L, 4L, 8L, 16L, 30L, 30L);
        assertThat(normal.after(1000)).isEqualTo(Duration.ofSeconds(30));

        int port = forge.port();
        forge.down();
        feed = feed(new ForgeFeed.Delays(Duration.ofMinutes(1), Duration.ofMinutes(1), SHORT, SHORT), Duration.ofSeconds(5));
        assertThat(now("status")).isEqualTo("not reachable");
        forge.start(port);
        feed.retryNow();
        until(() -> now("status").equals("stopped"));
    }

    @Test
    void aLogThatStartedOverReplacesTheOldOneAndOnlyTheLastLinesAreKept() {
        ForgeLog log = new ForgeLog();
        log.add(List.of("a", "b"), 0);
        log.add(List.of("x"), 0);
        assertThat(log.since(0, 9)).isEqualTo(new ForgeLog.Part(List.of("x"), 1));
        assertThat(log.since(7, 9).lines()).containsExactly("x");
        log.add(IntStream.range(0, ForgeLog.KEEP + 5).boxed().toList(), 1);
        assertThat(log.since(0, 1)).isEqualTo(new ForgeLog.Part(List.of(5), 7));
        assertThat(log.next()).isEqualTo(ForgeLog.KEEP + 6);
    }

    @Test
    void nonsenseFromForgeIsAForgeThatCannotBeReached() throws Exception {
        forge.state = "[1]";
        assertThat(now("status")).isEqualTo("not reachable");
        forge.state = Map.of("a", 1).toString();
        assertThat(now("status")).isEqualTo("not reachable");
    }
}
