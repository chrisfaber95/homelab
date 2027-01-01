package dev.homelab.inbox.sessions;

import dev.homelab.inbox.core.CommandRunner;
import dev.homelab.inbox.core.CommandRunner.Command;
import dev.homelab.inbox.core.CommandRunner.Finished;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** {@code bin/homelab-kitt-session}, run as {@code claude}: it signals and starts the processes the backend can't. */
public final class SessionScript {

    private static final Duration LIMIT = Duration.ofSeconds(20);

    private final CommandRunner commands;
    private final List<String> line;

    /** @param line the command that runs the script (the sudo line) */
    public SessionScript(CommandRunner commands, List<String> line) {
        this.commands = commands;
        this.line = List.copyOf(line);
    }

    Finished stop(long pid, String procStart) {
        return commands.run(with("stop", String.valueOf(pid), procStart == null ? "" : procStart).withTimeout(LIMIT));
    }

    Finished resume(String id, String folder, String prompt) {
        return commands.run(with("resume", id, folder).withStdin(prompt).withTimeout(LIMIT));
    }

    private Command with(String... more) {
        List<String> all = new ArrayList<>(line);
        all.addAll(List.of(more));
        return Command.of(all);
    }
}
