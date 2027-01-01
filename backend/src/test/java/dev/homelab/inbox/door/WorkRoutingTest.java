package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.conversation.ConversationSessions;
import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.core.RunRecords;
import dev.homelab.inbox.voice.ClaudeVoiceAnswerer;
import dev.homelab.inbox.voice.ConversationMemory;
import dev.homelab.inbox.work.WorkLauncher;
import dev.homelab.inbox.work.WorkProc;
import dev.homelab.inbox.work.WorkingSessions;
import java.nio.file.Files;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Which messages reach a working session (H-041): a status question keeps the quick Haiku answer and starts no process; a
 * lookup goes into the session; a message while the session is busy skips the quick answer; Discord's messages go into the session too but wait behind a busy run.
 * The launcher is in memory: no process is started.
 */
class WorkRoutingTest {

    static final class FakeProc implements WorkProc {
        final List<String> written = new ArrayList<>();

        public long pid() {
            return 4242;
        }

        public void write(String line) {
            written.add(line);
        }

        public boolean alive() {
            return true;
        }

        public void kill() { }
    }

    DoorFixture f;
    ConversationSessions sessions;
    ClaudeVoiceAnswerer answerer;
    WorkingSessions work;
    final List<FakeProc> procs = new ArrayList<>();
    final List<String> quickPrompts = new ArrayList<>();
    final List<String> oneOff = new ArrayList<>();
    String quick = "LOOKUP";

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset(ContinuedConversationTest.CLIENTS);
        sessions = new ConversationSessions(f.store, Clock.system(ZoneOffset.UTC), () -> 45);
        RouteClaude claude = new RouteClaude() {
            @Override
            public RouteAnswer route(long taskId, String system, String prompt) {
                quickPrompts.add(prompt);
                return new RouteAnswer(quick, false, "");
            }

            @Override
            public RouteAnswer assist(long id, String prompt, boolean mayAct, String session, boolean resume) {
                oneOff.add(prompt);
                return new RouteAnswer("one-off answer", false, "");
            }

            @Override
            public RouteAnswer assist(long id, String prompt, boolean mayAct) {
                oneOff.add(prompt);
                return new RouteAnswer("one-off answer", false, "");
            }
        };
        WorkLauncher launcher = (launch, onLine, onExit) -> {
            FakeProc p = new FakeProc();
            procs.add(p);
            return p;
        };
        work = new WorkingSessions(launcher, sessions, new RunRecords(Files.createTempDirectory("runs"), Clock.systemUTC(), id -> false),
                f.notes, Runnable::run, dev.homelab.inbox.limit.LimitReports.NONE);
        answerer = new ClaudeVoiceAnswerer(claude, () -> Map.of(), f.chat, f.search, () -> "en", () -> true,
                new ConversationMemory(sessions, q -> ""));
        answerer.attachWork(work);
    }

    @Test
    void aStatusQuestionKeepsTheQuickAnswerAndStartsNoProcess() {
        quick = "The backup ran at 03:00 and is fine.";
        String a = answerer.answer("is the backup ok?", () -> { }, false);
        assertThat(a).isEqualTo(quick);
        assertThat(procs).isEmpty();
    }

    @Test
    void aLookupGoesIntoTheSessionAndTheAnswerIsStoredLater() {
        String a = answerer.answer("check the PR and merge it", () -> { }, false);
        assertThat(a).isEqualTo(WorkingSessions.HANDED);
        assertThat(procs).hasSize(1);
        assertThat(procs.get(0).written.get(0)).contains("check the PR and merge it");
        assertThat(oneOff).isEmpty();
    }

    @Test
    void aMessageWhileTheSessionIsBusySkipsTheQuickAnswerAndUsesTheSameProcess() {
        answerer.answer("do the long job", () -> { }, false);
        quickPrompts.clear();
        String a = answerer.answer("also look at the logs", () -> { }, false);
        assertThat(a).isEqualTo(WorkingSessions.HANDED);
        assertThat(quickPrompts).as("no quick answer for a message into a busy run").isEmpty();
        assertThat(procs).hasSize(1);
        assertThat(procs.get(0).written).hasSize(2);
    }

    @Test
    void discordGoesIntoTheWorkingSessionAndTheAnswerIsStoredLater() {
        String a = answerer.answerDiscord("restart the thing", () -> { });
        assertThat(a).isEqualTo(WorkingSessions.HANDED);
        assertThat(procs).hasSize(1);
        assertThat(oneOff).isEmpty();
    }

    @Test
    void aDiscordMessageWhileTheSessionIsBusyIsQueuedAndNotWrittenIntoTheRun() {
        answerer.answer("do the long job", () -> { }, false);
        quickPrompts.clear();
        String a = answerer.answerDiscord("also look at the logs", () -> { });
        assertThat(a).isEqualTo(WorkingSessions.QUEUED);
        assertThat(quickPrompts).isEmpty();
        assertThat(procs).hasSize(1);
        assertThat(procs.get(0).written).as("only the first message is in the run").hasSize(1);
    }

    @Test
    void theAskActionTellsDiscordTheMessageIsHandedOrQueuedAndStoresNothingItself() {
        f.chat.attachAnswerer((q, lookingUp) -> answerer.answerDiscord(q, lookingUp));
        var first = f.chat.ask("discord", "restart the thing");
        assertThat(first.get("answered")).isEqualTo(true);
        assertThat(first.get("handed")).isEqualTo(true);
        assertThat(first.get("queued")).isEqualTo(false);
        assertThat(first.get("answer")).isNull();
        var second = f.chat.ask("discord", "and the logs");
        assertThat(second.get("queued")).isEqualTo(true);
        assertThat(f.store.read(0, 100)).noneMatch(e -> "answer".equals(e.get("kind")));
    }

    @Test
    void discordHasNoInterruptAction() {
        assertThat(f.chat.getClass().getMethods()).noneMatch(m -> m.getName().toLowerCase().contains("interrupt"));
        assertThat(f.chatDoor.action("discord", "POST", "{\"action\":\"interrupt\"}".getBytes()).status()).isEqualTo(400);
    }

    @Test
    void kittsDoorStoresNothingForAHandedMessage() {
        f.kitt.answerWith((q, lookingUp) -> answerer.answer(q, lookingUp, false));
        f.store.append("chris", "kitt", "question", "fix the thing", null, null);
        f.kitt.answerQuestion("fix the thing");
        assertThat(procs).hasSize(1);
        assertThat(f.store.read(0, 100)).noneMatch(e -> "answer".equals(e.get("kind")));
    }

    @Test
    void kittReadsInterruptsAndResumesTheSessionThroughItsDoor() {
        var none = DoorFixture.JSON.createObjectNode();
        assertThat(f.kitt.route("GET", "/api/work", Map.of(), none).status()).as("not wired").isEqualTo(503);
        f.kitt.attachWork(work);
        assertThat(f.kitt.route("GET", "/api/work", Map.of(), none).get("state")).isEqualTo("none");
        assertThat(f.kitt.route("POST", "/api/work/interrupt", Map.of(), none).status()).isEqualTo(409);
        assertThat(f.kitt.route("POST", "/api/work/resume", Map.of(), none).status()).isEqualTo(409);
        answerer.answer("do the long job", () -> { }, false);
        assertThat(f.kitt.route("GET", "/api/work", Map.of(), none).get("state")).isEqualTo("busy");
        assertThat(f.kitt.route("POST", "/api/work/interrupt", Map.of(), none).get("interrupted")).isEqualTo(true);
        Result sent = f.kitt.route("POST", "/api/work/message", Map.of(), none.put("text", "and the logs"));
        assertThat(sent.status()).isEqualTo(200);
    }
}
