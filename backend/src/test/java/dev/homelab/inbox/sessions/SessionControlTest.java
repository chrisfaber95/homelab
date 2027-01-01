package dev.homelab.inbox.sessions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import dev.homelab.inbox.core.ProcessCommandRunner;
import dev.homelab.inbox.core.RunRecords;
import dev.homelab.inbox.sessions.SessionControl.Caller;
import dev.homelab.inbox.sessions.SessionControl.Reply;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Stop and resume of Claude sessions (H-040) with fake processes: a shell script that starts children stands in for
 * Claude and its tools, and {@code bin/homelab-kitt-session} (the real script, run as the test's own user instead of
 * through sudo) signals them. No real Claude. The checks on "gone" go through {@code ps}.
 */
class SessionControlTest {

    static final String S1 = "11111111-1111-4111-8111-111111111111";
    static final String S2 = "22222222-2222-4222-8222-222222222222";
    static final String S3 = "33333333-3333-4333-8333-333333333333";
    static final Path SCRIPT = Path.of("..", "bin", "homelab-kitt-session").toAbsolutePath().normalize();

    @TempDir
    Path tmp;
    Path home;
    Path inbox;
    Path audit;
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
    String denied;
    RunRecords runs;
    Sessions sessions;
    SessionControl control;
    AtomicBoolean mayAct = new AtomicBoolean(true);
    List<String> discord = new ArrayList<>();
    List<String> continued = new ArrayList<>();
    AtomicInteger ideaStops = new AtomicInteger();
    String owner = "claude"; // the real owner of every fake process, as the kernel would say
    boolean everythingLive = false;
    List<Process> started = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        denied = System.getProperty(ProcessCommandRunner.DENY_PROPERTY);
        System.clearProperty(ProcessCommandRunner.DENY_PROPERTY);
        assumeThat(Files.isExecutable(SCRIPT) && Files.isExecutable(Path.of("/usr/bin/python3"))).isTrue();
        home = tmp.resolve("claude");
        inbox = tmp.resolve("inbox-sessions");
        audit = tmp.resolve("audit/audit.jsonl");
        Files.createDirectories(home.resolve(".claude/sessions"));
        Files.createDirectories(home.resolve(".claude/projects/-srv-x"));
        Files.createDirectories(inbox);
        runs = new RunRecords(tmp.resolve("runs"), clock, id -> Files.exists(transcript(id)));
    }

    /** Built after the files exist; {@code everythingLive} makes the backend's own liveness check say yes (for a reused pid). */
    void build() {
        sessions = new Sessions(home, inbox, runs, clock, everythingLive ? (pid, start) -> true : Sessions.PROC);
        control = new SessionControl(sessions,
                new KittRuns(runs,
                        (session, prompt, act, conversation) -> continued.add(session + "|" + prompt + "|" + act + "|" + conversation),
                        () -> {
                            ideaStops.incrementAndGet();
                            return java.util.Map.of();
                        }),
                new SessionScript(new ProcessCommandRunner(1), List.of("env", "KITT_ASSIST_HOME=" + home,
                        "KITT_SESSION_CLAUDE=" + fakeClaude(), "python3", SCRIPT.toString())),
                new SessionUser("claude", pid -> owner), mayAct::get, discord::add, new SessionAudit(audit, clock));
    }

    @AfterEach
    void cleanUp() {
        started.forEach(p -> {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
        });
        for (String f : List.of("pids")) {
            try {
                for (String l : Files.readAllLines(tmp.resolve(f))) {
                    ProcessHandle.of(Long.parseLong(l.strip())).ifPresent(ProcessHandle::destroyForcibly);
                }
            } catch (IOException | RuntimeException e) {
                // nothing left to clean
            }
        }
        if (denied != null) {
            System.setProperty(ProcessCommandRunner.DENY_PROPERTY, denied);
        }
    }

    Path transcript(String id) {
        return home.resolve(".claude/projects/-srv-x/" + id + ".jsonl");
    }

    /** A fake Claude for resume: records its folder, arguments and prompt, writes its session file and stays running. */
    Path fakeClaude() {
        Path f = tmp.resolve("fake-claude");
        try {
            Files.writeString(f, "#!/bin/sh\n"
                    + "id=$3\n"
                    + "pwd > \"" + tmp + "/resume-cwd\"\n"
                    + "echo \"$@\" > \"" + tmp + "/resume-args\"\n"
                    + "cat > \"" + tmp + "/resume-prompt\"\n"
                    + "start=$(sed 's/.*) //' /proc/$$/stat | cut -d' ' -f20)\n"
                    + "echo \"{\\\"pid\\\":$$,\\\"sessionId\\\":\\\"$id\\\",\\\"cwd\\\":\\\"$(pwd)\\\",\\\"startedAt\\\":1,\\\"procStart\\\":\\\"$start\\\","
                    + "\\\"kind\\\":\\\"interactive\\\",\\\"entrypoint\\\":\\\"sdk-cli\\\",\\\"status\\\":\\\"busy\\\"}\" > \"" + home
                    + "/.claude/sessions/$$.json\"\n"
                    + "echo $$ > \"" + tmp + "/resume-pid\"\n"
                    + "sleep 300 &\nwait\n");
            Files.setPosixFilePermissions(f, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return f;
    }

    /** A fake Claude process with three children, one of which ignores SIGTERM and one of which starts its own session. */
    long fakeSession(String id, String folder, String kind, Path dir) throws Exception {
        String script = "sleep 300 & echo $! >> '" + tmp + "/pids'; "
                + "(trap '' TERM; exec sleep 300) & echo $! >> '" + tmp + "/pids'; "
                + "if command -v setsid >/dev/null; then setsid sleep 300 & echo $! >> '" + tmp + "/pids'; fi; "
                + "echo ready >> '" + tmp + "/ready'; wait";
        Process p = new ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        started.add(p);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!Files.exists(tmp.resolve("ready")) && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(tmp.resolve("ready")).exists();
        Thread.sleep(100);
        sessionFile(dir, p.pid(), id, folder, kind, procStart(p.pid()));
        return p.pid();
    }

    void sessionFile(Path dir, long pid, String id, String folder, String kind, String procStart) throws IOException {
        Files.writeString(dir.resolve(pid + ".json"), "{\"pid\":" + pid + ",\"sessionId\":\"" + id + "\",\"cwd\":\"" + folder
                + "\",\"startedAt\":1000,\"procStart\":\"" + procStart + "\",\"kind\":\"" + kind + "\",\"entrypoint\":\""
                + ("interactive".equals(kind) ? "cli" : "sdk-cli") + "\",\"status\":\"busy\"}");
    }

    static String procStart(long pid) throws IOException {
        String stat = Files.readString(Path.of("/proc", String.valueOf(pid), "stat"));
        return stat.substring(stat.lastIndexOf(')') + 2).split(" ")[19];
    }

    List<Long> pids() throws IOException {
        List<Long> out = new ArrayList<>();
        for (String l : Files.readAllLines(tmp.resolve("pids"))) {
            out.add(Long.parseLong(l.strip()));
        }
        return out;
    }

    static boolean psSees(long pid) throws Exception {
        Process ps = new ProcessBuilder("ps", "-o", "stat=", "-p", String.valueOf(pid)).start();
        String out = new String(ps.getInputStream().readAllBytes()).strip();
        ps.waitFor();
        return !out.isEmpty() && !out.startsWith("Z"); // a zombie is dead, only not yet reaped
    }

    boolean anyLeft(long root) throws Exception {
        if (psSees(root)) {
            return true;
        }
        for (long pid : pids()) {
            if (psSees(pid)) {
                return true;
            }
        }
        return false;
    }

    List<String> auditLines() throws IOException {
        return Files.exists(audit) ? Files.readAllLines(audit) : List.of();
    }

    // --- stop -----------------------------------------------------------------------------------------------------

    @Test
    void stopTakesTheClaudeProcessAndEveryChildGoneWithinFiveSeconds() throws Exception {
        long pid = fakeSession(S1, "/srv/x", "background", home.resolve(".claude/sessions"));
        build();
        long t = System.nanoTime();
        Reply r = control.stop(Caller.CHRIS, S1, null);
        long seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t);
        assertThat(r.status()).isEqualTo(200);
        assertThat(seconds).isLessThan(5);
        assertThat(anyLeft(pid)).as("a process of the session is left").isFalse();
        assertThat(pids()).hasSizeGreaterThanOrEqualTo(2); // the child that ignores SIGTERM was among them
    }

    @Test
    void aStoppedKittRunHasOutcomeStoppedAndANewlyFinishedRunDoesNotOverwriteIt() throws Exception {
        RunRecords.Run run = runs.start(S1, "lookup", "act", "7", 300);
        long pid = fakeSession(S1, "/home/claude/kitt-assist", "background", home.resolve(".claude/sessions"));
        build();
        assertThat(control.stop(Caller.CHRIS, S1, null).status()).isEqualTo(200);
        assertThat(anyLeft(pid)).isFalse();
        assertThat(runs.get(run.id()).orElseThrow().outcome()).isEqualTo("stopped");
        runs.finish(run.id(), "failed", "exit 143"); // the run's own end arrives after the stop
        assertThat(runs.get(run.id()).orElseThrow().outcome()).isEqualTo("stopped");
    }

    @Test
    void stoppingAnInteractiveSessionWarnsOnDiscordNamingSessionAndFolderButABackgroundOneDoesNot() throws Exception {
        fakeSession(S1, "/home/claude/dev/kitt", "interactive", home.resolve(".claude/sessions"));
        build();
        assertThat(control.stop(Caller.CHRIS, S1, null).status()).isEqualTo(200);
        assertThat(discord).hasSize(1);
        assertThat(discord.get(0)).contains(S1).contains("/home/claude/dev/kitt");
        discord.clear();
        Files.deleteIfExists(tmp.resolve("ready"));
        fakeSession(S2, "/srv/x", "background", home.resolve(".claude/sessions"));
        assertThat(control.stop(Caller.CHRIS, S2, null).status()).isEqualTo(200);
        assertThat(discord).isEmpty();
    }

    @Test
    void aReusedPidIsNotKilled() throws Exception {
        long pid = fakeSession(S1, "/srv/x", "background", home.resolve(".claude/sessions"));
        sessionFile(home.resolve(".claude/sessions"), pid, S1, "/srv/x", "background", "1"); // not this process's start time
        everythingLive = true;
        build();
        Reply r = control.stop(Caller.CHRIS, S1, null);
        assertThat(r.status()).isEqualTo(409);
        assertThat(psSees(pid)).as("the process was killed").isTrue();
    }

    @Test
    void aSessionOfAnotherUserIsRefusedAndKeepsRunning() throws Exception {
        long pid = fakeSession(S1, "/srv/x", "background", inbox); // an inbox build session file
        build();
        Reply stop = control.stop(Caller.CHRIS, S1, null);
        Reply resume = control.resume(Caller.CHRIS, S1, "go on");
        assertThat(stop.status()).isEqualTo(403);
        assertThat(resume.status()).isEqualTo(403);
        assertThat(psSees(pid)).isTrue();
        // the real owner of the process counts too, whatever the session file says
        long other = fakeSession(S2, "/srv/x", "background", home.resolve(".claude/sessions"));
        owner = "someone-else";
        assertThat(control.stop(Caller.CHRIS, S2, null).status()).isEqualTo(403);
        assertThat(psSees(other)).isTrue();
    }

    @Test
    void aRequestWithoutIdentityIsRefusedAndAudited() throws Exception {
        long pid = fakeSession(S1, "/srv/x", "background", home.resolve(".claude/sessions"));
        build();
        assertThat(control.stop(null, S1, null).status()).isEqualTo(403);
        assertThat(control.resume(null, S1, "x").status()).isEqualTo(403);
        assertThat(psSees(pid)).isTrue();
        assertThat(auditLines()).hasSize(2).allSatisfy(l -> assertThat(l).contains("\"who\":\"unknown\"").contains("refused"));
    }

    @Test
    void theLookupIsRefusedWhileKittsLookupMayActIsOff() throws Exception {
        long pid = fakeSession(S1, "/srv/x", "background", home.resolve(".claude/sessions"));
        build();
        mayAct.set(false);
        assertThat(control.stop(Caller.KITT_LOOKUP, S1, null).status()).isEqualTo(403);
        assertThat(psSees(pid)).isTrue();
        mayAct.set(true);
        assertThat(control.stop(Caller.KITT_LOOKUP, S1, null).status()).isEqualTo(200);
        assertThat(anyLeft(pid)).isFalse();
    }

    @Test
    void aLookupRunCannotStopItselfAndKeepsRunning() throws Exception {
        runs.start(S1, "lookup", "act", "7", 300);
        long pid = fakeSession(S1, "/home/claude/kitt-assist", "background", home.resolve(".claude/sessions"));
        build();
        Reply r = control.stop(Caller.KITT_LOOKUP, S1, S1);
        assertThat(r.status()).isEqualTo(403);
        assertThat(r.body().get("error").toString()).contains("can't stop itself");
        assertThat(psSees(pid)).isTrue();
        assertThat(runs.list().get(0).outcome()).isEqualTo("running");
    }

    @Test
    void everyActionWritesOneAuditLineWithWhoWhenAndWhichSession() throws Exception {
        fakeSession(S1, "/srv/x", "background", home.resolve(".claude/sessions"));
        build();
        control.stop(Caller.KITT_LOOKUP, S1, "99999999-9999-4999-8999-999999999999");
        control.stop(Caller.CHRIS, S1, null); // already stopped: refused, logged too
        List<String> lines = auditLines();
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0)).contains("\"who\":\"kitt-lookup\"").contains("\"at\":\"2026-12-15T10:00:00Z\"")
                .contains("\"session\":\"" + S1 + "\"").contains("\"action\":\"stop\"").contains("\"result\":\"ok\"");
        assertThat(lines.get(1)).contains("\"who\":\"chris\"").contains("\"result\":\"refused\"");
    }

    @Test
    void anIdeaRunIsStoppedThroughTheIdeaControl() throws Exception {
        RunRecords.Run run = runs.start(null, "idea", "read", null, 600);
        build();
        assertThat(control.stop(Caller.CHRIS, run.id(), null).status()).isEqualTo(200);
        assertThat(ideaStops).hasValue(1);
        assertThat(runs.get(run.id()).orElseThrow().outcome()).isEqualTo("stopped");
    }

    // --- resume ---------------------------------------------------------------------------------------------------

    @Test
    void aFinishedSessionResumesInItsOwnFolderWithThePromptAndShowsAsLiveAgain() throws Exception {
        Path folder = Files.createDirectory(tmp.resolve("project"));
        Files.writeString(transcript(S3), "{\"type\":\"user\",\"cwd\":\"" + folder + "\",\"timestamp\":\"2026-12-14T10:00:00Z\"}\n");
        build();
        assertThat(sessions.find(S3).orElseThrow().live()).isFalse();
        Reply r = control.resume(Caller.CHRIS, S3, "keep going; $(touch /tmp/pwned) \"quoted\"");
        assertThat(r.status()).isEqualTo(200);
        assertThat(Files.readString(tmp.resolve("resume-cwd")).strip()).isEqualTo(folder.toRealPath().toString());
        assertThat(Files.readString(tmp.resolve("resume-args")).strip()).isEqualTo("-p --resume " + S3 + " --permission-mode auto");
        assertThat(Files.readString(tmp.resolve("resume-prompt"))).isEqualTo("keep going; $(touch /tmp/pwned) \"quoted\"");
        long pid = Long.parseLong(Files.readString(tmp.resolve("resume-pid")).strip());
        try {
            assertThat(sessions.find(S3).orElseThrow().live()).isTrue();
            assertThat(sessions.list().stream().filter(s -> S3.equals(s.get("id"))).findFirst().orElseThrow()).containsEntry("live", true);
            assertThat(control.resume(Caller.CHRIS, S3, "again").status()).isEqualTo(409); // running now
        } finally {
            ProcessHandle.of(pid).ifPresent(h -> {
                h.descendants().forEach(ProcessHandle::destroyForcibly);
                h.destroyForcibly();
            });
        }
    }

    @Test
    void aTimedOutOrStoppedKittRunContinuesWithoutAPromptAsANewKittRun() throws Exception {
        RunRecords.Run run = runs.start(S1, "lookup", "act", "7", 300);
        runs.finish(run.id(), "timed out", "too slow");
        Files.writeString(transcript(S1), "{}\n");
        build();
        assertThat(control.resume(Caller.CHRIS, S1, null).status()).isEqualTo(202);
        assertThat(continued).containsExactly(S1 + "|" + SessionControl.DEFAULT_CONTINUE + "|true|7");
        RunRecords.Run second = runs.start(S2, "lookup", "read", "8", 300);
        runs.markOutcome(second.id(), "stopped");
        Files.writeString(transcript(S2), "{}\n");
        assertThat(control.resume(Caller.CHRIS, S2, "").status()).isEqualTo(202);
        assertThat(continued.get(1)).endsWith("|false|8");
        // a finished run that was not cut off needs a prompt
        RunRecords.Run done = runs.start(S3, "lookup", "act", "9", 300);
        runs.finish(done.id(), "done", "ok");
        Files.writeString(transcript(S3), "{}\n");
        assertThat(control.resume(Caller.CHRIS, S3, " ").status()).isEqualTo(400);
        assertThat(control.resume(Caller.CHRIS, S3, "and now?").status()).isEqualTo(202);
    }

    @Test
    void resumeWithoutIdentityOrWithTheSwitchOffIsRefused() throws Exception {
        Files.writeString(transcript(S3), "{}\n");
        build();
        mayAct.set(false);
        assertThat(control.resume(Caller.KITT_LOOKUP, S3, "x").status()).isEqualTo(403);
        assertThat(control.resume(null, S3, "x").status()).isEqualTo(403);
        assertThat(Files.exists(tmp.resolve("resume-cwd"))).isFalse();
    }
}
