package dev.homelab.inbox.core;

import dev.homelab.inbox.core.CommandRunner.Command;
import dev.homelab.inbox.core.CommandRunner.Finished;
import dev.homelab.inbox.read.Settings;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Runs {@code homelab-inbox-task} (the task account's side of a round) and knows where it and the runner scripts live. */
final class InboxTaskCli {

    private static final String DEFAULT_TASK_CMD = "sudo -n -u inbox /usr/local/lib/homelab/bin/homelab-inbox-task";
    private static final Duration TIMEOUT = Duration.ofMinutes(10);
    private static final Duration KILL_TIMEOUT = Duration.ofSeconds(30);

    private final CommandRunner commands;
    private final Settings conf;

    InboxTaskCli(CommandRunner commands, Settings conf) {
        this.commands = commands;
        this.conf = conf;
    }

    private List<String> base() {
        String c = conf.env("TASK_CMD");
        return List.of((c == null || c.isBlank() ? DEFAULT_TASK_CMD : c).strip().split("\\s+"));
    }

    /** The runner scripts start {@code homelab-inbox-task} themselves: this tells them how. */
    Map<String, String> env() {
        return Map.of("TASK_CMD", String.join(" ", base()));
    }

    /** The directory of the runner scripts ({@code runner/*.py}). */
    Path runnerDir() {
        String d = conf.env("RUNNER_DIR");
        return Path.of(d == null || d.isBlank() ? "/usr/local/lib/homelab/runner" : d);
    }

    /** The bundle with a task's commits, as {@code homelab-inbox-task bundle} leaves it. */
    Path bundle(long taskId) {
        String d = conf.env("INBOX_TASK_HOME");
        return Path.of(d == null || d.isBlank() ? conf.conf("TASK_HOME", "/var/lib/inbox") : d)
                .resolve("out").resolve(taskId + ".bundle");
    }

    /** Runs one action to the end; the output is stdout plus stderr, stripped. */
    Effects.Result run(Duration timeout, Object... args) {
        List<String> cmd = new ArrayList<>(base());
        for (Object a : args) {
            cmd.add(String.valueOf(a));
        }
        Finished o = commands.run(Command.of(cmd).withTimeout(timeout));
        return new Effects.Result(o.code(), o.combined());
    }

    Effects.Result run(Object... args) {
        return run(TIMEOUT, args);
    }

    /** Stops the session of a task ({@code 7}) or the script of a job run ({@code j12}). */
    void kill(Object id) {
        run(KILL_TIMEOUT, "kill", id);
    }
}
