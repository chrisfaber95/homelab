package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.door.DoorFixture.Reply;
import dev.homelab.inbox.own.ClaudeLimit;
import dev.homelab.inbox.voice.ClaudeVoiceAnswerer;
import dev.homelab.inbox.voice.IdeaContext;
import dev.homelab.inbox.voice.IdeaModel;
import dev.homelab.inbox.voice.IdeaRuns;
import dev.homelab.inbox.voice.IdeaRuns.State;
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
import org.junit.jupiter.api.Test;

/**
 * H-038: starting, stopping and time-limiting idea runs, with a fake model and a fake clock. The clock and the timer are
 * one fake: advancing the clock fires the timers that are due, so the time limit needs no real waiting.
 */
class IdeaRunsTest {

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
    volatile boolean limitReached;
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
        ClaudeLimit limit = check -> limitReached
                ? Map.of("reached", true, "resets_at", "2026-12-14T15:00:00Z", "known", true) : ClaudeLimit.unknown("fine");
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
        runs = new IdeaRuns(time.clock, pool, time, model, limit, context, kittSays::add);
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

    // --- starting ----------------------------------------------------------------------------------------------------

    @Test
    void startingSaysIdeaModeAndHowLongItTakes() throws Exception {
        String said = answerer.answer("brainstorm something completely new", () -> { }, false);
        assertThat(said).contains("idea mode").contains("about 5 minutes");
        await(model.started);
        assertThat(runs.running().state()).isEqualTo(State.RUNNING);
        IdeaModel.Request r = model.requests.get(0);
        assertThat(r.model()).isEqualTo("claude-opus-5-5");
        assertThat(r.prompt()).contains("brainstorm something completely new").contains("H-033 Voice mode in kitt");
        assertThat(r.permissions().allowedTools()).containsExactly("WebSearch", "WebFetch");
    }

    @Test
    void aTimeInTheQuestionIsTheTimeKittNames() throws Exception {
        assertThat(answerer.answer("brainstorm for 10 minutes about food", () -> { }, false)).contains("about 10 minutes");
        assertThat(runs.running().budget()).isEqualTo(Duration.ofMinutes(10));
    }

    @Test
    void anIdeaQuestionTheModelRoutesStartsARunToo() throws Exception {
        quick = "IDEA";
        assertThat(answerer.answer("what could we build that is new?", () -> { }, false)).contains("idea mode");
        await(model.started);
    }

    // --- one at a time -----------------------------------------------------------------------------------------------

    @Test
    void aSecondRunWhileOneWorksGetsAnAnswerSayingSo() throws Exception {
        answerer.answer("brainstorm one", () -> { }, false);
        await(model.started);
        time.advance(Duration.ofMinutes(1));
        String again = answerer.answer("think freely about two", () -> { }, false);
        assertThat(again).contains("already working").contains("stop it first");
        assertThat(model.requests).hasSize(1);
        assertThat(runs.running().question()).isEqualTo("brainstorm one");
    }

    @Test
    void afterARunEndsTheNextOneStarts_andThereIsNoDailyCap() throws Exception {
        model.block = false;
        for (int i = 0; i < 25; i++) {
            IdeaRuns.Started s = runs.start("brainstorm number " + i, null);
            assertThat(s.started()).as("run " + i).isTrue();
            int n = i + 1;
            until(() -> ended.size() == n);
        }
        assertThat(ended).allMatch(s -> s.state() == State.DONE);
    }

    // --- stopping ----------------------------------------------------------------------------------------------------

    @Test
    void kittCanStopARunAndNoResultIsDelivered() throws Exception {
        answerer.answer("brainstorm something", () -> { }, false);
        await(model.started);
        assertThat(kittCall("GET", "/api/idea").body().path("running").asBoolean()).isTrue();

        Reply r = kittCall("POST", "/api/idea/stop");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().path("stopped").asBoolean()).isTrue();
        assertThat(r.body().path("idea").path("state").asString()).isEqualTo("stopped");
        assertNoResult();
    }

    @Test
    void discordCanStopARunAndNoResultIsDelivered() throws Exception {
        answerer.answer("brainstorm something", () -> { }, false);
        await(model.started);
        Reply r = discord("tok-discord", "idea_stop");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().path("stopped").asBoolean()).isTrue();
        assertNoResult();
    }

    @Test
    void aClientWithoutWritePermissionCannotStop() throws Exception {
        answerer.answer("brainstorm something", () -> { }, false);
        await(model.started);
        assertThat(discord("tok-reader", "idea_stop").status()).isEqualTo(403);
        assertThat(runs.running()).isNotNull();
    }

    @Test
    void stoppingWhenNothingRunsSaysSo() throws Exception {
        Reply r = kittCall("POST", "/api/idea/stop");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().path("stopped").asBoolean()).isFalse();
        assertThat(r.body().path("say").asString()).contains("No idea run");
    }

    /** The run is stopped, its model was interrupted, and even a result that was nearly ready is never delivered. */
    private void assertNoResult() throws Exception {
        await(model.interrupted);
        assertThat(ended).hasSize(1);
        assertThat(ended.get(0).state()).isEqualTo(State.STOPPED);
        assertThat(ended.get(0).result()).isNull();
        assertThat(runs.current().state()).isEqualTo(State.STOPPED);
        assertThat(runs.current().result()).isNull();
        assertThat(runs.running()).isNull();
        time.advance(Duration.ofMinutes(30)); // the time limit of a stopped run does not fire either
        assertThat(ended).hasSize(1);
        assertThat(kittSays).isEmpty();
    }

    @Test
    void aResultThatArrivesAfterTheStopIsDropped() throws Exception {
        model.partialText = "half an idea";
        runs.start("brainstorm", null);
        await(model.started);
        runs.stop();
        model.release.countDown();
        Thread.sleep(100);
        assertThat(ended).hasSize(1);
        assertThat(ended.get(0).state()).isEqualTo(State.STOPPED);
        assertThat(ended.get(0).result()).isNull();
    }

    // --- the time limit (fake clock) ---------------------------------------------------------------------------------

    @Test
    void aRunThatReachesItsLimitEndsWithWhatItHasMarkedAsCutShort() throws Exception {
        model.partialText = "Direction 1: a thing.\n\nDirection 2: another thing.";
        runs.start("brainstorm", null);
        await(model.started);
        time.advance(Duration.ofMinutes(4).plusSeconds(59));
        assertThat(runs.running()).as("one second before the limit").isNotNull();
        time.advance(Duration.ofSeconds(1));
        assertThat(runs.running()).isNull();
        await(model.interrupted);
        assertThat(ended).hasSize(1);
        Status s = ended.get(0);
        assertThat(s.state()).isEqualTo(State.CUT_SHORT);
        assertThat(s.result()).isEqualTo("Direction 1: a thing.\n\nDirection 2: another thing.");
        assertThat(s.marker()).contains("Cut short").contains("5 minutes");
        assertThat(s.toMap()).containsEntry("state", "cut_short").containsEntry("cut_short", true);
    }

    @Test
    void aRunThatFinishesInTimeIsDoneNotCutShort() throws Exception {
        runs.start("brainstorm", null);
        await(model.started);
        time.advance(Duration.ofMinutes(2));
        model.release.countDown();
        until(() -> ended.size() == 1);
        assertThat(ended.get(0).state()).isEqualTo(State.DONE);
        assertThat(ended.get(0).result()).contains("A thing nobody has built");
        assertThat(ended.get(0).marker()).isNull();
        time.advance(Duration.ofMinutes(10)); // its timer was cancelled
        assertThat(ended).hasSize(1);
    }

    @Test
    void aCutShortRunWithNothingYetFailsAndSaysWhy() throws Exception {
        runs.start("brainstorm", null);
        await(model.started);
        time.advance(Duration.ofMinutes(5));
        assertThat(ended.get(0).state()).isEqualTo(State.FAILED);
        assertThat(kittSays).singleElement().asString().contains("idea run failed").contains("time limit");
    }

    // --- the usage limit and failures --------------------------------------------------------------------------------

    @Test
    void whenTheUsageLimitIsHitKittSaysSoAndStartsNoRun() throws Exception {
        limitReached = true;
        String said = answerer.answer("brainstorm something", () -> { }, false);
        assertThat(said).contains("usage limit").contains("not starting");
        assertThat(runs.current()).isNull();
        assertThat(model.requests).isEmpty();
    }

    @Test
    void aRunThatMeetsTheUsageLimitFailsSayingSo() throws Exception {
        model.outcome = IdeaModel.Outcome.limit("Claude usage limit reached");
        model.block = false;
        runs.start("brainstorm", null);
        until(() -> ended.size() == 1);
        assertThat(ended.get(0).state()).isEqualTo(State.FAILED);
        assertThat(kittSays).singleElement().asString().contains("usage limit");
    }

    @Test
    void aFailedRunSaysWhyInKitt() throws Exception {
        model.outcome = IdeaModel.Outcome.failed("the web search was refused");
        model.block = false;
        runs.start("brainstorm", null);
        until(() -> ended.size() == 1);
        assertThat(ended.get(0).state()).isEqualTo(State.FAILED);
        assertThat(ended.get(0).result()).isNull();
        assertThat(ended.get(0).why()).isEqualTo("the web search was refused");
        assertThat(kittSays).containsExactly("The idea run failed: the web search was refused.");
    }

    @Test
    void aFailedRunDoesNotBlockTheNextOne() throws Exception {
        model.outcome = IdeaModel.Outcome.failed("boom");
        model.block = false;
        runs.start("brainstorm", null);
        until(() -> ended.size() == 1);
        assertThat(runs.start("brainstorm again", null).started()).isTrue();
    }

    // --- chatting while a run works ----------------------------------------------------------------------------------

    @Test
    void chatKeepsBeingAnsweredWhileARunWorks() throws Exception {
        answerer.answer("brainstorm something", () -> { }, false);
        await(model.started);
        assertThat(runs.running()).isNotNull();
        // the run holds a worker thread, not the chat: a plain question gets its answer at once
        assertThat(answerer.answer("how full is the disk?", () -> { }, false)).isEqualTo("Your disk is 40% used.");
        assertThat(runs.running()).isNotNull();
    }

    // --- the model decides, the words are hints (2026-12-15) --------------------------------------------------------

    @Test
    void aTriggerWordIsAHintTheModelCanOverrule() throws Exception {
        onTrigger = "Your disk is 40% used.";
        assertThat(answerer.answer("don't brainstorm, just tell me how full the disk is", () -> { }, false))
                .isEqualTo("Your disk is 40% used.");
        assertThat(quickPrompts.get(0)).contains("Hints from fixed word patterns").contains("brainstorm");
        assertThat(runs.running()).isNull();
        assertThat(model.requests).isEmpty();
    }

    @Test
    void aMessageWithoutTriggerWordsGetsNoHint() throws Exception {
        answerer.answer("how full is the disk?", () -> { }, false);
        assertThat(quickPrompts.get(0)).doesNotContain("Hints from fixed word patterns");
    }

    @Test
    void whenTheRoutingCallFailsATriggerWordStillStartsARun() throws Exception {
        quickFails = true;
        assertThat(answerer.answer("brainstorm something", () -> { }, false)).contains("idea mode");
        await(model.started);
    }

    @Test
    void whenTheRoutingCallFailsAPlainQuestionGetsNoAnswer() throws Exception {
        quickFails = true;
        assertThat(answerer.answer("how full is the disk?", () -> { }, false)).isNull();
        assertThat(runs.running()).isNull();
    }

    @Test
    void aGuessedProjectIsSaidAndGivenToTheRun() throws Exception {
        guess = "PROJECT kitt";
        String said = answerer.answer("brainstorm how to make you better at helping me", () -> { }, false);
        assertThat(said).contains("ideas for kitt").contains("my reading").contains("idea mode");
        await(model.started);
        assertThat(model.requests.get(0).prompt()).contains("Chris named the project kitt").contains("Stay on kitt");
    }

    @Test
    void theGuessIsToldTheProjectsAndWhatTheyAre() throws Exception {
        answerer.answer("brainstorm something", () -> { }, false);
        assertThat(guessPrompts).hasSize(1);
        assertThat(guessPrompts.get(0)).contains("- kitt").contains("- forge: Forge starts and stops the build machine.")
                .contains("Chris asked: brainstorm something");
    }

    @Test
    void aSureNoneStartsARunOutsideTheProjects() throws Exception {
        guess = "PROJECT NONE";
        assertThat(answerer.answer("brainstorm a new hobby project", () -> { }, false))
                .contains("ideas outside your current projects");
        await(model.started);
        assertThat(model.requests.get(0).prompt()).contains("Chris named none of them");
    }

    @Test
    void aNamedProjectIsAHintAndTheModelDecides() throws Exception {
        guess = "PROJECT NONE";
        assertThat(answerer.answer("brainstorm something new, not another forge feature", () -> { }, false))
                .contains("ideas outside your current projects");
        await(model.started);
        assertThat(guessPrompts.get(0)).contains("The words name the project forge");
        assertThat(model.requests.get(0).prompt()).contains("Chris named none of them");
    }

    @Test
    void aPlainlyNamedProjectTheModelConfirmsIsNotCalledAReading() throws Exception {
        guess = "PROJECT forge";
        assertThat(answerer.answer("brainstorm new ideas for forge", () -> { }, false)).contains("ideas for forge")
                .doesNotContain("my reading");
        await(model.started);
        assertThat(guessPrompts).hasSize(1);
        assertThat(model.requests.get(0).prompt()).contains("Stay on forge");
    }

    @Test
    void selfImproveIsAHintForKitt() throws Exception {
        quick = "IDEA";
        guess = "PROJECT kitt";
        assertThat(answerer.answer("I want you to self-improve. What could we do?", () -> { }, false))
                .contains("ideas for kitt");
        await(model.started);
        assertThat(guessPrompts.get(0)).contains("address kitt itself");
    }

    @Test
    void whenTheGuessFailsTheNamedProjectIsTheFallback() throws Exception {
        guess = "I think it is about forge";
        assertThat(answerer.answer("brainstorm ideas for forge", () -> { }, false)).contains("ideas for forge")
                .contains("my reading");
        await(model.started);
        assertThat(model.requests.get(0).prompt()).contains("Stay on forge");
    }

    @Test
    void whenTheGuessFailsAndNoProjectIsNamedTheRunIsOutsideTheProjects() throws Exception {
        guessFails = true;
        assertThat(answerer.answer("brainstorm something", () -> { }, false))
                .contains("ideas outside your current projects");
        await(model.started);
    }

    @Test
    void whenUnsureKittAsksAndStartsNothing() throws Exception {
        guess = "UNSURE forge";
        String said = answerer.answer("brainstorm how to make it faster", () -> { }, false);
        assertThat(said).contains("Before I go into idea mode").contains("forge").contains("something new");
        assertThat(runs.running()).isNull();
        assertThat(model.requests).isEmpty();
    }

    @Test
    void theAnswerGoesToTheModelWithItsHints() throws Exception {
        guess = "UNSURE forge";
        answerer.answer("brainstorm how to make it faster", () -> { }, false);
        guess = "PROJECT kitt";
        assertThat(answerer.answer("kitt", () -> { }, false)).contains("ideas for kitt").contains("idea mode");
        await(model.started);
        assertThat(guessPrompts).hasSize(2);
        assertThat(guessPrompts.get(1)).contains("Chris answered: kitt").contains("The words name the project kitt")
                .contains("Chris asked: brainstorm how to make it faster");
        assertThat(model.requests.get(0).prompt()).contains("brainstorm how to make it faster")
                .contains("Chris answered: kitt").contains("Stay on kitt");
    }

    @Test
    void yesIsAHintForTheOfferedGuess() throws Exception {
        guess = "UNSURE forge";
        answerer.answer("brainstorm how to make it faster", () -> { }, false);
        guess = "PROJECT forge";
        assertThat(answerer.answer("yes", () -> { }, false)).contains("ideas for forge");
        await(model.started);
        assertThat(guessPrompts.get(1)).contains("starts with a yes").contains("(forge)");
    }

    @Test
    void somethingNewIsAHintForNoProject() throws Exception {
        guess = "UNSURE forge";
        answerer.answer("brainstorm how to make it faster", () -> { }, false);
        guess = "PROJECT NONE";
        assertThat(answerer.answer("something new", () -> { }, false)).contains("ideas outside your current projects");
        await(model.started);
        assertThat(guessPrompts.get(1)).contains("maybe no project");
        assertThat(model.requests.get(0).prompt()).contains("Chris named none of them");
    }

    @Test
    void anAnswerWithoutHintsIsReadByTheModel() throws Exception {
        guess = "UNSURE forge";
        answerer.answer("brainstorm how to make it faster", () -> { }, false);
        guess = "PROJECT f1-dashboard";
        assertThat(answerer.answer("the racing one", () -> { }, false)).contains("ideas for f1-dashboard");
        await(model.started);
        assertThat(guessPrompts.get(1)).contains("Chris answered: the racing one").doesNotContain("Hints from");
    }

    @Test
    void whenTheGuessFailsOnTheAnswerTheWordsAreTheFallback() throws Exception {
        guess = "UNSURE forge";
        answerer.answer("brainstorm how to make it faster", () -> { }, false);
        guessFails = true;
        assertThat(answerer.answer("yes", () -> { }, false)).contains("ideas for forge");
        await(model.started);
    }

    @Test
    void anAnswerTheModelCannotPlaceIsANewMessage() throws Exception {
        guess = "UNSURE forge";
        answerer.answer("brainstorm how to make it faster", () -> { }, false);
        guess = "UNSURE NONE";
        assertThat(answerer.answer("how full is the disk?", () -> { }, false)).isEqualTo("Your disk is 40% used.");
        assertThat(model.requests).isEmpty();
        // the question is dropped: a later "kitt" is just a message
        assertThat(answerer.answer("kitt", () -> { }, false)).isEqualTo("Your disk is 40% used.");
        assertThat(runs.running()).isNull();
    }

    @Test
    void theQuestionExpires() throws Exception {
        DoorFixture.MutableClock clock = new DoorFixture.MutableClock("2026-12-15T10:00:00Z");
        answerer.useClock(clock);
        guess = "UNSURE forge";
        answerer.answer("brainstorm how to make it faster", () -> { }, false);
        clock.advance(Duration.ofMinutes(11));
        guess = "PROJECT kitt";
        assertThat(answerer.answer("kitt", () -> { }, false)).isEqualTo("Your disk is 40% used.");
        assertThat(runs.running()).isNull();
    }

    @Test
    void whileARunWorksKittDoesNotAskWhichProject() throws Exception {
        answerer.answer("brainstorm one", () -> { }, false);
        await(model.started);
        guess = "UNSURE forge";
        assertThat(answerer.answer("brainstorm two", () -> { }, false)).contains("already working");
    }
}
