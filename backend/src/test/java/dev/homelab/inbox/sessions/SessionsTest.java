package dev.homelab.inbox.sessions;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.RunRecords;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The box's sessions (H-040) from fake session files, fake pids, run records and transcripts. */
class SessionsTest {

    static final String LOOKUP = "11111111-1111-4111-8111-111111111111";
    static final String TERMINAL = "22222222-2222-4222-8222-222222222222";
    static final String OLD = "33333333-3333-4333-8333-333333333333";
    static final String BUILD = "44444444-4444-4444-8444-444444444444";
    static final String LOST = "55555555-5555-4555-8555-555555555555";

    @TempDir
    Path tmp;
    Path home;
    Path inbox;
    Set<Long> alive = new HashSet<>();
    Instant now = Instant.parse("2026-12-15T10:00:00Z");
    Clock clock = new Clock() {
        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId z) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    };
    RunRecords runs;
    Sessions sessions;

    @BeforeEach
    void setUp() throws IOException {
        home = tmp.resolve("claude");
        inbox = tmp.resolve("inbox-sessions");
        Files.createDirectories(home.resolve(".claude/sessions"));
        Files.createDirectories(home.resolve(".claude/projects/-srv-x"));
        Files.createDirectories(inbox);
        runs = new RunRecords(tmp.resolve("runs"), clock, id -> Files.exists(transcript(id)));
        sessions = new Sessions(home, inbox, runs, clock, (pid, start) -> alive.contains(pid));
    }

    Path transcript(String id) {
        return home.resolve(".claude/projects/-srv-x/" + id + ".jsonl");
    }

    void file(Path dir, long pid, String id, String cwd, String kind, String entry, long startedMs) throws IOException {
        Files.writeString(dir.resolve(pid + ".json"), "{\"pid\":" + pid + ",\"sessionId\":\"" + id + "\",\"cwd\":\"" + cwd
                + "\",\"startedAt\":" + startedMs + ",\"procStart\":\"1\",\"kind\":\"" + kind + "\",\"entrypoint\":\"" + entry
                + "\",\"status\":\"busy\",\"updatedAt\":" + startedMs + "}");
    }

    Map<String, Object> byId(String id) {
        return sessions.list().stream().filter(s -> id.equals(s.get("id"))).findFirst().orElseThrow();
    }

    @Test
    void aRunningLookupIsInTheListAtOnceWithItsFieldsAndCanBeStopped() throws Exception {
        runs.start(LOOKUP, "lookup", "act", "kitt", 300);
        Map<String, Object> s = byId(LOOKUP);
        assertThat(s).containsEntry("source", "kitt").containsEntry("user", "claude").containsEntry("kind", "lookup")
                .containsEntry("mode", "act").containsEntry("conversation", "kitt").containsEntry("limit_seconds", 300)
                .containsEntry("live", true).containsEntry("status", "running").containsEntry("can_stop", true)
                .containsEntry("can_resume", false).containsEntry("transcript", false);
        assertThat(s.get("started_at")).isEqualTo("2026-12-15T10:00:00Z");
        assertThat(s.get("ended_at")).isNull();
    }

    @Test
    void aFinishedRunKeepsSummaryPrsAndOutcomeAndCanBeResumed() throws Exception {
        RunRecords.Run r = runs.start(LOOKUP, "lookup", "act", "kitt", 300);
        Files.writeString(transcript(LOOKUP), "{}\n");
        now = now.plusSeconds(20);
        runs.finish(r.id(), RunRecords.DONE, "Merged https://github.com/a/b/pull/7 for you.");
        Map<String, Object> s = byId(LOOKUP);
        assertThat(s).containsEntry("live", false).containsEntry("status", "done").containsEntry("transcript", true)
                .containsEntry("can_stop", false).containsEntry("can_resume", true);
        assertThat(s.get("prs")).isEqualTo(List.of("https://github.com/a/b/pull/7"));
        assertThat(s.get("summary").toString()).startsWith("Merged");
        assertThat(s.get("ended_at")).isEqualTo("2026-12-15T10:00:20Z");
    }

    @Test
    void aLiveTerminalSessionOfClaudeShowsFolderKindAndStart() throws Exception {
        file(home.resolve(".claude/sessions"), 4001, TERMINAL, "/home/claude/dev/x", "interactive", "cli", 1_000);
        file(home.resolve(".claude/sessions"), 4002, LOST, "/tmp/y", "headless", "sdk-cli", 2_000);
        alive.addAll(List.of(4001L, 4002L));
        Map<String, Object> s = byId(TERMINAL);
        assertThat(s).containsEntry("source", "claude").containsEntry("kind", "interactive")
                .containsEntry("folder", "/home/claude/dev/x").containsEntry("live", true).containsEntry("can_stop", true);
        assertThat(s.get("started_at")).isEqualTo("1970-01-01T00:00:01Z");
        assertThat(byId(LOST)).containsEntry("kind", "background");
    }

    @Test
    void aSessionWhoseProcessIsGoneLeavesTheLiveList() throws Exception {
        file(home.resolve(".claude/sessions"), 4001, TERMINAL, "/home/claude/dev/x", "interactive", "cli", 1_000);
        alive.add(4001L);
        assertThat(byId(TERMINAL)).containsEntry("live", true);
        alive.clear();  // the file outlives its process
        Map<String, Object> s = byId(TERMINAL);
        assertThat(s).containsEntry("live", false).containsEntry("status", "finished").containsEntry("can_stop", false)
                .containsEntry("folder", "/home/claude/dev/x");
        assertThat(s.get("ended_at")).isNotNull();
    }

    @Test
    void inboxSessionsAreLiveOnlyReadOnlyAndMarkedAsInbox() throws Exception {
        file(inbox, 5001, BUILD, "/var/lib/inbox/work/9/repo", "interactive", "sdk-cli", 3_000);
        file(inbox, 5002, LOST, "/var/lib/inbox/work/8/repo", "interactive", "sdk-cli", 3_000);
        alive.add(5001L);
        Map<String, Object> s = byId(BUILD);
        assertThat(s).containsEntry("source", "inbox").containsEntry("user", "inbox").containsEntry("live", true)
                .containsEntry("can_stop", false).containsEntry("can_resume", false).containsEntry("transcript", false)
                .containsEntry("folder", "/var/lib/inbox/work/9/repo");
        assertThat(sessions.list()).as("a copied file whose process is gone is not listed").noneMatch(x -> LOST.equals(x.get("id")));
        assertThat(sessions.transcript(BUILD)).isEmpty();
    }

    @Test
    void aSessionKittDidNotStartThatOnlyHasATranscriptIsListedAsFinishedWithFolderAndEndTime() throws Exception {
        Files.writeString(transcript(OLD), "{\"type\":\"user\",\"cwd\":\"/home/claude/dev/old\",\"timestamp\":\"2026-12-14T08:00:00Z\","
                + "\"message\":{\"content\":\"hi\"}}\n");
        Files.setLastModifiedTime(transcript(OLD), FileTime.from(Instant.parse("2026-12-14T08:30:00Z")));
        Map<String, Object> s = byId(OLD);
        assertThat(s).containsEntry("live", false).containsEntry("folder", "/home/claude/dev/old")
                .containsEntry("transcript", true).containsEntry("can_resume", true).containsEntry("can_stop", false);
        assertThat(s.get("started_at")).isEqualTo("2026-12-14T08:00:00Z");
        assertThat(s.get("ended_at")).isEqualTo("2026-12-14T08:30:00Z");
    }

    @Test
    void aKittRunsSessionFileIsNotListedTwiceAndGivesItsFolder() throws Exception {
        runs.start(LOOKUP, "lookup", "read", "kitt", 300);
        file(home.resolve(".claude/sessions"), 4001, LOOKUP, "/home/claude", "interactive", "sdk-cli", 1_000);
        alive.add(4001L);
        assertThat(sessions.list()).filteredOn(x -> LOOKUP.equals(x.get("id"))).hasSize(1);
        assertThat(byId(LOOKUP)).containsEntry("source", "kitt").containsEntry("folder", "/home/claude");
    }

    @Test
    void runRecordsOlderThanThirtyDaysAreNotListedAndKeyFilesAreNeverRead() throws Exception {
        runs.start(LOOKUP, "lookup", "act", "kitt", 300);
        Files.writeString(home.resolve(".claude/sessions/4001.abcdef.key"), "{\"pid\":4001,\"sessionId\":\"" + TERMINAL + "\"}");
        alive.add(4001L);
        now = now.plus(java.time.Duration.ofDays(31));
        assertThat(sessions.list()).isEmpty();
    }

    @Test
    void aTranscriptIsFetchedBySessionIdScrubbedAndOnlyForAValidId() throws Exception {
        Files.writeString(transcript(LOOKUP), String.join("\n",
                "{\"type\":\"user\",\"timestamp\":\"2026-12-15T09:00:00Z\",\"message\":{\"content\":\"what runs?\"}}",
                "{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"text\",\"text\":\"Looking.\"},"
                        + "{\"type\":\"tool_use\",\"name\":\"Bash\",\"input\":{\"command\":\"ls\"}}]}}",
                "{\"type\":\"summary\"}", "") + "\n");
        List<Map<String, Object>> t = sessions.transcript(LOOKUP).orElseThrow();
        assertThat(t).hasSize(2);
        assertThat(t.get(0)).containsEntry("role", "user").containsEntry("text", "what runs?");
        assertThat(t.get(1).get("text").toString()).contains("Looking.", "Bash");
        assertThat(sessions.transcript("../../etc/passwd")).isEmpty();
        assertThat(sessions.transcript(OLD)).isEmpty();
    }
}
