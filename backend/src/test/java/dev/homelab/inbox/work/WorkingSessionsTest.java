package dev.homelab.inbox.work;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.homelab.inbox.conversation.ConversationSessions;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.core.ProcessCommandRunner;
import dev.homelab.inbox.core.RunRecords;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

/**
 * kitt's working session (H-041) against a fake {@code claude} process (src/test/resources/work/fake-claude.py), a fake
 * clock for the conversation's quiet rule, and an in-memory conversation. Real processes are started (the PID and
 * "process gone" checks go through /proc), never a real Claude; nothing here sleeps for minutes: a long request is a
 * fake claude that waits until the test releases it while the clock moves.
 */
class WorkingSessionsTest {

    static final class Tick extends Clock {
        volatile Instant now = Instant.parse("2026-12-15T10:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }
    }

    /** The conversation: entries in memory, the store's hook calls for what is said, as ConversationStore does. */
    final class Chat implements ConversationSessions.Backing, ConversationNotes {
        final Map<String, String> kv = new LinkedHashMap<>();
        final List<Map<String, Object>> entries = new CopyOnWriteArrayList<>();

        @Override
        public String get(String key) {
            return kv.get(key);
        }

        @Override
        public void put(String key, String value) {
            kv.put(key, value);
        }

        @Override
        public synchronized long lastId() {
            return entries.size();
        }

        @Override
        public synchronized List<Map<String, Object>> read(long after, long limit) {
            return entries.stream().filter(e -> ((Number) e.get("id")).longValue() > after).limit(limit).toList();
        }

        synchronized void add(String author, String client, String kind, String text, String ref) {
            boolean said = ConversationSessions.SAID.contains(kind);
            if (said) {
                sessions.before("chris".equals(author));
            }
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("id", (long) entries.size() + 1);
            e.put("author", author);
            e.put("client", client);
            e.put("kind", kind);
            e.put("text", text);
            e.put("ref", ref);
            entries.add(e);
            if (said) {
                sessions.after();
            }
        }

        @Override
        public void note(String author, String client, String kind, String text, String link, String ref) {
            add(author, client, kind, text, ref);
        }

        List<String> answers() {
            return entries.stream().filter(e -> "answer".equals(e.get("kind"))).map(e -> (String) e.get("text")).toList();
        }

        List<String> progress() {
            return entries.stream().filter(e -> "progress".equals(e.get("ref"))).map(e -> (String) e.get("text")).toList();
        }
    }

    @TempDir
    Path dir;

    Tick clock;
    dev.homelab.inbox.limit.LimitBox limit;
    Chat chat;
    ConversationSessions sessions;
    RunRecords runs;
    WorkingSessions work;
    Path state;
    private String denied;
    private final List<Long> pids = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        denied = System.getProperty(ProcessCommandRunner.DENY_PROPERTY);
        System.clearProperty(ProcessCommandRunner.DENY_PROPERTY);
        assumeThat(Files.isExecutable(Path.of("/usr/bin/python3")) || Files.isExecutable(Path.of("/bin/python3"))).isTrue();
        Path script = dir.resolve("fake-claude.py");
        try (InputStream in = getClass().getResourceAsStream("/work/fake-claude.py")) {
            Files.copy(in, script, StandardCopyOption.REPLACE_EXISTING);
        }
        state = dir.resolve("state");
        clock = new Tick();
        limit = new dev.homelab.inbox.limit.LimitBox(clock);
        chat = new Chat();
        sessions = new ConversationSessions(chat, clock, () -> 45);
        runs = new RunRecords(dir.resolve("runs"), clock, id -> false);
        work = new WorkingSessions(new ProcessLauncher(List.of("python3", script.toString(), state.toString()), 1), sessions, runs,
                chat, task -> Thread.ofPlatform().daemon().start(task), limit.memory);
        work.stopWait(300);
    }

    @AfterEach
    void tearDown() {
        work.close();
        for (long pid : pids) {
            ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
        }
        if (denied != null) {
            System.setProperty(ProcessCommandRunner.DENY_PROPERTY, denied);
        }
    }

    // --- helpers ------------------------------------------------------------------------------------------------------

    /** Chris says something in the conversation and it goes to the working session as it is (the prompt is the directives). */
    WorkingSessions.Sent say(String text) {
        chat.add("chris", "kitt", "question", text, null);
        return work.send(text, "tab-1", true, s -> text);
    }

    /** A message from Discord: it never goes into a busy run, it waits and goes in after it. */
    WorkingSessions.Sent sayFromDiscord(String text) {
        chat.add("chris", "discord", "question", text, null);
        return work.sendQueued(true, s -> text);
    }

    List<?> toldToSession() throws IOException {
        String session = (String) starts().get(0).get("session");
        return new tools.jackson.databind.json.JsonMapper().readValue(Files.readString(state.resolve("ctx-" + session + ".json")), List.class);
    }

    void release() throws IOException {
        Files.createDirectories(state);
        Files.writeString(state.resolve("release"), "go");
    }

    void unrelease() throws IOException {
        Files.deleteIfExists(state.resolve("release"));
    }

    static void until(String what, BooleanSupplier ok) throws InterruptedException {
        long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!ok.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("timed out waiting for " + what);
            }
            Thread.sleep(20);
        }
    }

    void answers(int n) throws InterruptedException {
        until(n + " answers", () -> chat.answers().size() >= n);
    }

    /** The processes the fake claude recorded, as started (pid, session, new or resume). */
    List<Map<String, Object>> starts() {
        try {
            Path f = state.resolve("starts");
            if (!Files.exists(f)) {
                return List.of();
            }
            var json = tools.jackson.databind.json.JsonMapper.builder().build();
            List<Map<String, Object>> out = new ArrayList<>();
            for (String l : Files.readAllLines(f)) {
                out.add(json.readValue(l, Map.class));
            }
            return out;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    static boolean alive(long pid) {
        try {
            String stat = Files.readString(Path.of("/proc", String.valueOf(pid), "stat"));
            return !stat.substring(stat.lastIndexOf(')') + 2).startsWith("Z");
        } catch (IOException e) {
            return false;
        }
    }

    static String pidIn(String answer) {
        return answer.replaceAll("(?s).*pid=(\\d+).*", "$1");
    }

    // --- the criteria -------------------------------------------------------------------------------------------------

    @Test
    void aRequestThatSleepsSixMinutesFinishesAndItsAnswerIsInTheChat() throws Exception {
        say("tool:Bash:sleep 360;wait;the build is done");
        until("the progress line", () -> chat.progress().size() == 1);
        clock.advance(Duration.ofMinutes(6));  // past the old ASSIST_SECONDS = 300
        Thread.sleep(300);
        assertThat(chat.answers()).as("no time limit ended it").isEmpty();
        assertThat(work.state()).containsEntry("state", "busy");
        release();
        answers(1);
        assertThat(chat.answers().get(0)).contains("the build is done");
        assertThat(runs.list()).singleElement().extracting(RunRecords.Run::outcome).isEqualTo(RunRecords.DONE);
    }

    @Test
    void aRequestThatRunsSixtyMinutesIsNotEndedByAnyTimeLimit() throws Exception {
        say("wait;finally");
        until("a process", () -> work.processOf(sessions.currentId()) != null);
        long pid = work.processOf(sessions.currentId()).pid();
        for (int i = 0; i < 60; i++) {
            clock.advance(Duration.ofMinutes(1));
            work.sweep();
        }
        assertThat(alive(pid)).isTrue();
        assertThat(chat.answers()).isEmpty();
        assertThat(runs.list().get(0).outcome()).isEqualTo(RunRecords.RUNNING);
        assertThat(runs.list().get(0).limitSeconds()).as("the Sessions card shows no limit").isZero();
        release();
        answers(1);
        assertThat(chat.answers().get(0)).contains("finally");
    }

    @Test
    void aRunBusyForFiftyMinutesKeepsItsConversation() throws Exception {
        say("wait;long job");
        long conversation = sessions.currentId();
        clock.advance(Duration.ofMinutes(50));
        work.sweep();
        assertThat(sessions.quiet()).as("a busy conversation is not quiet").isFalse();
        chat.add("chris", "kitt", "question", "still there?", null);  // the rule would end it at 45 minutes
        assertThat(sessions.currentId()).isEqualTo(conversation);
        assertThat(work.processOf(conversation)).isNotNull();
        release();
        answers(1);
        assertThat(sessions.currentId()).isEqualTo(conversation);
    }

    @Test
    void twoMessagesUseTheSameProcess() throws Exception {
        say("first");
        answers(1);
        say("second");
        answers(2);
        assertThat(pidIn(chat.answers().get(1))).isEqualTo(pidIn(chat.answers().get(0)));
        assertThat(starts()).hasSize(1);
        assertThat(alive(Long.parseLong(pidIn(chat.answers().get(0))))).isTrue();
    }

    @Test
    void aMessageWhileBusyGoesIntoTheSameProcessAndIsAnsweredByIt() throws Exception {
        say("wait;one");
        until("busy", () -> work.engaged());
        assertThat(work.engaged()).isTrue();
        WorkingSessions.Sent sent = say("two");  // mid-run: same process, no new one
        assertThat(sent.handed()).isTrue();
        release();
        answers(2);
        assertThat(starts()).hasSize(1);
        assertThat(pidIn(chat.answers().get(0))).isEqualTo(pidIn(chat.answers().get(1)));
        assertThat(chat.entries.stream().filter(e -> "question".equals(e.get("kind"))).count()).as("it is in the chat at once").isEqualTo(2);
    }

    @Test
    void aDiscordMessageWhileABusyRunWaitsAndIsAnsweredAfterThatRunByTheSameProcess() throws Exception {
        say("tool:Bash:sleep 5;wait;one");
        until("busy", () -> work.engaged());
        WorkingSessions.Sent sent = sayFromDiscord("two");
        assertThat(sent.queued()).isTrue();
        Thread.sleep(300);
        assertThat(toldToSession()).as("not injected into the busy run").hasSize(1);
        assertThat(chat.answers()).isEmpty();
        release();
        answers(2);
        assertThat(toldToSession()).hasSize(2);
        assertThat(chat.answers().get(0)).endsWith("one");
        assertThat(chat.answers().get(1)).endsWith("two");
        assertThat(starts()).hasSize(1);
        assertThat(pidIn(chat.answers().get(0))).isEqualTo(pidIn(chat.answers().get(1)));
    }

    @Test
    void severalDiscordMessagesWhileBusyAreAnsweredOneRunEachInOrder() throws Exception {
        say("wait;one");
        until("busy", () -> work.engaged());
        sayFromDiscord("two");
        sayFromDiscord("three");
        release();
        answers(3);
        assertThat(chat.answers().stream().map(a -> a.substring(a.lastIndexOf(' ') + 1)).toList()).containsExactly("one", "two", "three");
    }

    @Test
    void aDiscordMessageOnAnIdleSessionGoesInAtOnceAndGetsOnlyTheFinalAnswerNotTheSteps() throws Exception {
        WorkingSessions.Sent sent = sayFromDiscord("tool:Bash:ls;tool:Read:/etc/hostname;done");
        assertThat(sent.handed()).isTrue();
        assertThat(sent.queued()).isFalse();
        answers(1);
        assertThat(chat.progress()).hasSize(2);
        assertThat(chat.answers()).hasSize(1);
        // The bot relays entries with ref `progress` nowhere: the answer is the only entry of kind answer.
        assertThat(chat.entries.stream().filter(e -> "answer".equals(e.get("kind"))).map(e -> e.get("ref"))).containsOnly("work");
    }

    @Test
    void aDiscordMessageWhilePausedAtTheUsageLimitIsRefusedWithThePauseSentenceAndDoesNotResume() throws Exception {
        say("limit:" + (clock.now.getEpochSecond() + 3600));
        until("paused", () -> "paused".equals(work.state().get("state")));
        WorkingSessions.Sent sent = sayFromDiscord("anything");
        assertThat(sent.handed()).isFalse();
        assertThat(sent.say()).contains("usage limit");
        assertThat(work.state().get("state")).isEqualTo("paused");
    }

    @Test
    void whenTheConversationEndsTheProcessIsGoneAndTheNextMessageStartsANewOne() throws Exception {
        say("hello");
        answers(1);
        long first = Long.parseLong(pidIn(chat.answers().get(0)));
        sessions.startNew();  // the New conversation control
        until("the process to be gone", () -> !alive(first));
        say("hello again");
        answers(2);
        long second = Long.parseLong(pidIn(chat.answers().get(1)));
        assertThat(second).isNotEqualTo(first);
        assertThat(starts()).extracting(m -> m.get("how")).containsExactly("new", "new");
    }

    @Test
    void fortyFiveQuietMinutesEndTheProcess() throws Exception {
        say("hello");
        answers(1);
        long first = Long.parseLong(pidIn(chat.answers().get(0)));
        clock.advance(Duration.ofMinutes(44));
        work.sweep();
        assertThat(alive(first)).isTrue();
        clock.advance(Duration.ofMinutes(2));
        work.sweep();
        until("the process to be gone", () -> !alive(first));
        say("a new day");
        answers(2);
        assertThat(pidIn(chat.answers().get(1))).isNotEqualTo(String.valueOf(first));
    }

    @Test
    void aSessionThatCrashedIsResumedWithItsEarlierContext() throws Exception {
        say("remember the word apple");
        answers(1);
        long first = Long.parseLong(pidIn(chat.answers().get(0)));
        say("crash");
        until("the failure sentence", () -> chat.answers().size() >= 2);
        assertThat(chat.answers().get(1)).contains("no answer").doesNotContain("Exception");
        until("the crashed process to be gone", () -> !alive(first));
        say("recall");  // a follow-up that needs the earlier message
        answers(3);
        assertThat(chat.answers().get(2)).contains("first=remember the word apple");
        assertThat(starts()).extracting(m -> m.get("how")).containsExactly("new", "resume");
        assertThat(starts().get(1).get("session")).isEqualTo(starts().get(0).get("session"));
        assertThat(runs.list()).extracting(RunRecords.Run::outcome).contains(RunRecords.FAILED);
    }

    @Test
    void aTokenLikeStringInACommandIsMaskedInItsProgressLine() throws Exception {
        String token = "ghp_" + "abcdefghijklmnopqrstuvwxyz0123456789";
        say("tool:Bash:curl -H 'Authorization: token " + token + "' https://api.github.com;done");
        answers(1);
        assertThat(chat.progress()).singleElement().satisfies(l -> {
            assertThat(l).startsWith("Bash: curl");
            assertThat(l).doesNotContain(token).doesNotContain("ghp_");
        });
    }

    @Test
    void everyToolCallIsOneProgressLineWithinFiveSecondsAndNotTheAnswer() throws Exception {
        long t0 = System.nanoTime();
        say("tool:Read:/etc/hostname;tool:Grep:foo;tool:Bash:ls;wait;ok");
        until("three progress lines", () -> chat.progress().size() == 3);
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(5));
        assertThat(chat.progress()).containsExactly("Read: /etc/hostname", "Grep: foo", "Bash: ls");
        assertThat(chat.answers()).as("progress is not an answer").isEmpty();
        release();
        answers(1);
        assertThat(chat.progress()).hasSize(3);
    }

    @Test
    void anInterruptStopsTheStepWithinFiveSecondsAndTheSessionAnswersTheNextMessage() throws Exception {
        say("tool:Bash:sleep 600;wait;never");
        until("busy", () -> chat.progress().size() == 1);
        long pid = work.processOf(sessions.currentId()).pid();
        long t0 = System.nanoTime();
        assertThat(work.interrupt()).isTrue();
        answers(1);
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(5));
        assertThat(chat.answers().get(0)).startsWith("Interrupted");
        assertThat(work.state()).containsEntry("state", "idle");
        assertThat(work.interrupt()).as("nothing is busy any more").isFalse();
        say("are you there");
        answers(2);
        assertThat(pidIn(chat.answers().get(1))).isEqualTo(String.valueOf(pid));
        assertThat(starts()).hasSize(1);
    }

    @Test
    void theUsageLimitPausesTheSessionAndOnlyChrisWordGoesOn() throws Exception {
        long reset = Instant.parse("2026-12-15T14:30:00Z").getEpochSecond();
        say("limit:" + reset);
        answers(1);
        assertThat(chat.answers().get(0)).contains("paused").contains("14:30 UTC").doesNotContain("Exception");
        assertThat(work.state()).containsEntry("state", "paused").containsEntry("resets_at", "14:30 UTC");
        assertThat(limit.endpoint().path("state").asString()).as("HL-7: the whole box knows").isEqualTo("reached");
        assertThat(limit.endpoint().path("resets_at").asString()).isEqualTo("2026-12-15T14:30:00Z");
        assertThat(limit.endpoint().path("source").asString()).isEqualTo("kitt's working session");
        assertThat(work.busy()).as("a paused session still keeps its conversation").isTrue();
        clock.advance(Duration.ofHours(5));  // time passing does not go on by itself
        work.sweep();
        assertThat(work.state()).containsEntry("state", "paused");
        WorkingSessions.Sent other = say("what is the weather");
        assertThat(other.handed()).isFalse();
        assertThat(other.say()).contains("paused");
        WorkingSessions.Sent go = say("go on");
        assertThat(go.handed()).isTrue();
        answers(2);
        assertThat(chat.answers().get(1)).contains("Continue where you stopped");
        assertThat(work.state()).containsEntry("state", "idle");
        assertThat(limit.endpoint().path("state").asString()).isEqualTo("not_reached");
    }

    @Test
    void everyStateChangeIsToldToTheListenersOnceForTheChatStream() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        work.onChange(() -> seen.add(String.valueOf(work.state().get("state"))));
        say("wait;first");
        until("busy", () -> seen.contains("busy"));
        release();
        answers(1);
        until("idle", () -> seen.size() >= 2);
        unrelease();
        say("limit:" + Instant.parse("2026-12-15T14:30:00Z").getEpochSecond());
        answers(2);
        until("paused", () -> seen.contains("paused"));
        assertThat(seen).containsExactly("busy", "idle", "busy", "paused");
    }

    @Test
    void theResumeCallGoesOnAfterThePause() throws Exception {
        say("limit:" + Instant.parse("2026-12-15T14:30:00Z").getEpochSecond());
        answers(1);
        assertThat(work.resume("tab-1", true).handed()).isTrue();
        answers(2);
        assertThat(work.resume("tab-1", true).handed()).as("nothing is paused now").isFalse();
    }

    @Test
    void aRunWithoutAnAnswerSaysWhyInOnePlainSentence() throws Exception {
        say("crash");
        answers(1);
        assertThat(chat.answers().get(0)).doesNotContain("Exception").doesNotContain("java.").doesNotContain("\n")
                .startsWith("My working session ended");
    }

    @Test
    void stoppingABusyRunSaysSoAndLogsNoConcurrentModificationException() throws Exception {
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> log = new ListAppender<>();
        log.start();
        root.addAppender(log);
        try {
            say("wait;busy");
            until("busy", () -> work.engaged() && work.processOf(sessions.currentId()) != null);
            // H-040's Stop: the process is signalled, then the record is marked stopped
            long pid = work.processOf(sessions.currentId()).pid();
            RunRecords.Run run = runs.list().get(0);
            Process kill = new ProcessBuilder("kill", "-TERM", String.valueOf(pid)).start();
            kill.waitFor();
            runs.markOutcome(run.id(), RunRecords.STOPPED);
            until("the sentence", () -> !chat.answers().isEmpty());
            assertThat(chat.answers().get(0)).isEqualTo("The run was stopped, so there is no answer.");
            // the conversation ending takes the process tree down through killTree, with a child that spawns on TERM
            say("spawn;trap;wait;again");
            until("busy again", () -> work.engaged() && work.processOf(sessions.currentId()) != null);
            Thread.sleep(500);
            sessions.startNew();
            until("the process to be gone", () -> work.processOf(sessions.currentId()) == null);
            Thread.sleep(1500);
        } finally {
            root.detachAppender(log);
        }
        assertThat(log.list).noneMatch(e -> e.getFormattedMessage().contains("ConcurrentModificationException")
                || e.getThrowableProxy() != null && e.getThrowableProxy().getClassName().contains("ConcurrentModification"));
        assertThat(log.list).noneMatch(e -> e.getLevel().isGreaterOrEqual(Level.ERROR) && e.getThrowableProxy() != null
                && e.getThrowableProxy().getClassName().contains("ConcurrentModification"));
    }

    @Test
    void killTreeSurvivesAChildThatKeepsStartingNewProcesses() throws Exception {
        // The old killTree added to its set while streaming over it: a descendant that starts a process during the kill
        // gave the ConcurrentModificationException that failed a stopped run (2026-12-15).
        Process root = new ProcessBuilder("sh", "-c", "sh -c 'trap \"\" TERM; while true; do sleep 0.1; done' & wait").start();
        Thread.sleep(500);
        List<ProcessHandle> tree = root.descendants().toList();
        assertThat(tree).isNotEmpty();
        new ProcessCommandRunner(1).killTree(root);  // must not throw
        for (ProcessHandle h : tree) {
            until("a process of the tree to be gone", () -> !h.isAlive());
        }
    }

    @Test
    void anErrorOfARunIsLoggedWithItsStackTrace() throws Exception {
        Logger log = (Logger) LoggerFactory.getLogger(WorkingSessions.class);
        ListAppender<ILoggingEvent> app = new ListAppender<>();
        app.start();
        log.addAppender(app);
        try {
            say("crash");
            answers(1);
        } finally {
            log.detachAppender(app);
        }
        assertThat(app.list).anyMatch(e -> e.getLevel() == Level.ERROR && e.getThrowableProxy() != null
                && e.getThrowableProxy().getStackTraceElementProxyArray().length > 0);
    }

    @Test
    void closingEveryTabChangesNothingForARun() throws Exception {
        // nothing in the session depends on a stream or a tab: the answer is stored, and is in the conversation later
        say("wait;answer for later");
        release();
        answers(1);
        assertThat(chat.read(0, 100)).anyMatch(e -> "answer".equals(e.get("kind")) && String.valueOf(e.get("text")).contains("answer for later"));
    }

    @Test
    void everyRunIsALiveCardOnTheSessionsTab() throws Exception {
        say("wait;x");
        until("a record and a process", () -> !runs.list().isEmpty() && !starts().isEmpty());
        RunRecords.Run run = runs.list().get(0);
        assertThat(run.outcome()).isEqualTo(RunRecords.RUNNING);
        assertThat(run.sessionId()).isEqualTo(starts().get(0).get("session"));
        assertThat(run.kind()).isEqualTo("lookup");
        assertThat(run.conversation()).isEqualTo(String.valueOf(sessions.currentId()));
        release();
        answers(1);
        until("the record to end", () -> RunRecords.DONE.equals(runs.list().get(0).outcome()));
    }
}
