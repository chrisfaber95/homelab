package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import dev.homelab.inbox.core.CommandRunner.Command;
import dev.homelab.inbox.core.CommandRunner.Finished;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The deadline of a run takes the whole process tree with it. The "Claude" here is a shell script that starts
 * children, as the sudo wrapper, Claude and its tools do: no real Claude, and the checks go through {@code ps}.
 */
class ProcessTreeKillTest {

    @TempDir
    Path dir;

    private String denied;

    @BeforeEach
    void allowRealProcesses() {
        denied = System.getProperty(ProcessCommandRunner.DENY_PROPERTY);
        System.clearProperty(ProcessCommandRunner.DENY_PROPERTY);
        assumeThat(Files.isExecutable(Path.of("/bin/sh")) && Files.isExecutable(Path.of("/bin/ps")) || Files.isExecutable(Path.of("/usr/bin/ps"))).isTrue();
    }

    @AfterEach
    void restore() {
        if (denied != null) {
            System.setProperty(ProcessCommandRunner.DENY_PROPERTY, denied);
        }
    }

    private List<Long> pids(String file) throws IOException {
        return Files.readAllLines(dir.resolve(file)).stream().filter(l -> !l.isBlank()).map(l -> Long.parseLong(l.strip())).toList();
    }

    private boolean psSeesAny(List<Long> pids) throws Exception {
        for (long pid : pids) {
            Process ps = new ProcessBuilder("ps", "-o", "stat=", "-p", String.valueOf(pid)).start();
            String out = new String(ps.getInputStream().readAllBytes()).strip();
            ps.waitFor();
            if (!out.isEmpty() && !out.startsWith("Z")) { // a zombie is already dead, only not yet reaped
                return true;
            }
        }
        return false;
    }

    private Finished runScript(String script, long limitMillis) {
        Path pidFile = dir.resolve("pids");
        return new ProcessCommandRunner(1).run(Command.of("/bin/sh", "-c", script, "fake-claude", pidFile.toString())
                .withTimeout(Duration.ofMillis(limitMillis)));
    }

    @Test
    void theLimitLeavesNoProcessOfTheRunBehind() throws Exception {
        // wrapper (sh) -> "claude" (sh) -> two tool children; each writes its pid
        String script = "echo $$ >> \"$1\"; sh -c 'echo $$ >> \"$0\"; sleep 300 & echo $! >> \"$0\"; sleep 300 & echo $! >> \"$0\"; wait' \"$1\" & wait";
        Finished f = runScript(script, 1500);
        assertThat(f.timedOut()).isTrue();
        List<Long> pids = pids("pids");
        assertThat(pids).hasSizeGreaterThanOrEqualTo(4);
        assertThat(psSeesAny(pids)).as("a process of the run is left").isFalse();
    }

    @Test
    void aChildThatIgnoresSigtermIsKilledToo() throws Exception {
        String script = "echo $$ >> \"$1\"; sh -c 'trap \"\" TERM; echo $$ >> \"$0\"; sleep 300 & echo $! >> \"$0\"; wait' \"$1\" & wait";
        long t = System.nanoTime();
        Finished f = runScript(script, 1000);
        assertThat(f.timedOut()).isTrue();
        assertThat(psSeesAny(pids("pids"))).isFalse();
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t)).isLessThan(15);
    }

    @Test
    void aGrandchildHoldingStdoutOpenDoesNotHangTheRunner() throws Exception {
        String script = "(sleep 300 & echo $! >> \"$1\"; wait) & wait";
        Finished f = runScript(script, 800);
        assertThat(f.timedOut()).isTrue();
        assertThat(psSeesAny(pids("pids"))).isFalse();
    }
}
