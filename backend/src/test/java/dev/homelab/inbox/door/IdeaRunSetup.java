package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.door.DoorFixture.Reply;
import dev.homelab.inbox.limit.LimitBox;
import dev.homelab.inbox.voice.ClaudeVoiceAnswerer;
import dev.homelab.inbox.voice.IdeaContext;
import dev.homelab.inbox.voice.IdeaModel;
import dev.homelab.inbox.voice.IdeaRuns;
import dev.homelab.inbox.voice.IntentRouter;
import dev.homelab.inbox.voice.IdeaRuns.Status;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

/**
 * Idea runs (H-038) with a fake model and a fake clock. The clock and the timer are one fake: advancing the clock fires the
 * timers that are due, so the time limit needs no real waiting.
 */
abstract class IdeaRunSetup {

    /** The model: waits until the test lets it finish, unless it is interrupted (stopped, cut short). */
    static final class FakeModel implements IdeaModel {
        final List<Request> requests = new CopyOnWriteArrayList<>();
        volatile CountDownLatch started = new CountDownLatch(1);
        volatile CountDownLatch release = new CountDownLatch(1);
        volatile CountDownLatch interrupted = new CountDownLatch(1);
        volatile Outcome outcome = Outcome.done("1. A thing nobody has built.\n2. Another thing.");
        volatile String partialText;
        volatile boolean block = true;

        void next() {
            started = new CountDownLatch(1);
            release = new CountDownLatch(1);
            interrupted = new CountDownLatch(1);
        }

        @Override
        public Outcome run(Request request, Consumer<String> partial) throws InterruptedException {
            requests.add(request);
            if (partialText != null) {
                partial.accept(partialText);
            }
            started.countDown(); // after the partial text: a test that waits for this counts on it
            if (block) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    interrupted.countDown();
                    throw e;
                }
            }
            return outcome;
        }
    }

    /** A clock that also is the timer: {@link #advance} fires what is due. */
    static final class FakeTime implements IdeaRuns.Timer {
        final DoorFixture.MutableClock clock = new DoorFixture.MutableClock("2026-12-14T10:00:00Z");
        private final List<Object[]> timers = new ArrayList<>();

        @Override
        public synchronized Runnable after(Duration delay, Runnable task) {
            Object[] t = {clock.instant().plus(delay), task};
            timers.add(t);
            return () -> {
                synchronized (FakeTime.this) {
                    timers.remove(t);
                }
            };
        }

        void advance(Duration d) {
            clock.advance(d);
            List<Runnable> due = new ArrayList<>();
            synchronized (this) {
                timers.removeIf(t -> {
                    boolean fire = !((java.time.Instant) t[0]).isAfter(clock.instant());
                    if (fire) {
                        due.add((Runnable) t[1]);
                    }
                    return fire;
                });
            }
            due.forEach(Runnable::run);
        }
    }

    DoorFixture f;
    DoorHttp http;
    FakeModel model;
    FakeTime time;
    ExecutorService pool;
    IdeaRuns runs;
    ClaudeVoiceAnswerer answerer;
    final List<String> kittSays = new CopyOnWriteArrayList<>();
    final List<Status> ended = new CopyOnWriteArrayList<>();
    LimitBox limit;
    String quick = "Your disk is 40% used.";
    /** What the quick answer says when its prompt has the trigger-word hint (the fake model follows the hint). */
    volatile String onTrigger = "IDEA";
    volatile boolean quickFails;
    final List<String> quickPrompts = new CopyOnWriteArrayList<>();
    /** What the project guess answers; a plain question never asks it. */
    volatile String guess = "PROJECT NONE";
    volatile boolean guessFails;
    final List<String> guessPrompts = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset("""
                {"clients": {
                  "kitt": {"permissions": ["read", "write", "ask", "start_task", "run_job", "approve"], "tasks_per_day": 5},
                  "discord": {"permissions": ["read", "write", "ask"], "tasks_per_day": 3},
                  "reader": {"permissions": ["read"]}}}""");
        model = new FakeModel();
        time = new FakeTime();
        pool = Executors.newCachedThreadPool();
        limit = new LimitBox(time.clock);
        IdeaContext context = new IdeaContext() {
            @Override
            public Map<String, String> described() {
                return Map.of("forge", "Forge starts and stops the build machine.");
            }

            @Override
            public List<String> planned() {
                return List.of("H-033 Voice mode in kitt");
            }
        };
        runs = new IdeaRuns(time.clock, pool, time, model, limit.memory, context, kittSays::add);
        runs.onEnd(ended::add);
        RouteClaude claude = (id, system, prompt) -> {
            if (system.equals(IntentRouter.PROJECT_SYSTEM)) {
                guessPrompts.add(prompt);
                return guessFails ? new RouteAnswer("", true, "the guess failed") : new RouteAnswer(guess, false, "");
            }
            quickPrompts.add(prompt);
            if (quickFails) {
                return new RouteAnswer("", true, "the quick answer failed");
            }
            return new RouteAnswer(prompt.contains("usually asks for an idea run") ? onTrigger : quick, false, "");
        };
        answerer = new ClaudeVoiceAnswerer(claude, () -> Map.of(), f.chat, f.search, () -> "en", () -> true);
        answerer.attachIdeaRuns(runs);
        f.kitt.attachIdeaControl(runs.control());
        f.chat.attachIdeaControl(runs.control());
        http = new DoorHttp(f.kitt, f.chatDoor, DoorFixture.JSON);
    }

    @AfterEach
    void tearDown() {
        model.release.countDown();
        http.close();
        pool.shutdownNow();
    }

    static void await(CountDownLatch l) throws InterruptedException {
        assertThat(l.await(5, TimeUnit.SECONDS)).as("the latch opened").isTrue();
    }

    static void until(BooleanSupplier c) throws InterruptedException {
        for (int i = 0; i < 500 && !c.getAsBoolean(); i++) {
            Thread.sleep(10);
        }
        assertThat(c.getAsBoolean()).isTrue();
    }

    Reply kittCall(String method, String path) throws Exception {
        return DoorFixture.call(http.port(), method, path, method.equals("POST") ? "{}" : null,
                Map.of("X-Homelab-Client", "kitt", "Tailscale-User-Login", DoorFixture.OWNER, "Content-Type", "application/json"));
    }

    Reply discord(String token, String action) throws Exception {
        return DoorFixture.call(http.port(), "POST", "/api/chat/action", "{\"action\":\"" + action + "\"}",
                Map.of("Authorization", "Bearer " + token));
    }
}
