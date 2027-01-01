package dev.homelab.inbox.core;

import dev.homelab.inbox.core.CommandRunner.Command;
import dev.homelab.inbox.core.CommandRunner.Finished;
import dev.homelab.inbox.core.Effects.Sessions.Outcome;
import dev.homelab.inbox.read.Settings;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * One Claude run of a task ({@code runner/round.py}) on the calling thread: its events go to the task and its log, and a
 * watchdog stops it when the task is cancelled.
 */
final class ClaudeRound {

    private static final Logger log = LoggerFactory.getLogger(ClaudeRound.class);
    private static final long WATCH_MILLIS = 2000;

    private final CommandRunner commands;
    private final InboxTaskCli cli;
    private final TaskStore store;
    private final Effects.TaskLog taskLog;
    private final Cancellations cancellations;
    private final CoreSettings core;
    private final Settings conf;

    ClaudeRound(CommandRunner commands, InboxTaskCli cli, TaskStore store, Effects.TaskLog taskLog,
                Cancellations cancellations, CoreSettings core, Settings conf) {
        this.commands = commands;
        this.cli = cli;
        this.store = store;
        this.taskLog = taskLog;
        this.cancellations = cancellations;
        this.core = core;
        this.conf = conf;
    }

    /** {@code mode} is {@code new} or {@code resume}; a quick research run has its own small limits. */
    Outcome run(Task t, String mode, Optional<Effects.ResearchRun> research) {
        boolean quick = research.isPresent() && "quick".equals(research.get().mode());
        int minutes = quick ? conf.confInt("RESEARCH_QUICK_MINUTES", 6) : core.maxMinutes();
        int maxTurns = quick ? conf.confInt("RESEARCH_QUICK_TURNS", 25) : core.maxTurns();
        List<String> cmd = new ArrayList<>(List.of("python3", "-I", cli.runnerDir().resolve("round.py").toString(),
                String.valueOf(t.id()), t.str("session"), mode));
        if (research.isPresent()) {
            cmd.add("research");
        }
        RoundLimits limits = new RoundLimits(t.num("turns"), maxTurns, minutes, Instant.now(),
                turns -> store.update(t.id(), TaskStore.fields("turns", turns)), () -> stop(t.id()));
        AtomicReference<JsonNode> result = new AtomicReference<>();
        Thread watchdog = watchdog(t.id());
        Finished done;
        try {
            done = commands.run(Command.of(cmd).withEnv(cli.env()).withTimeout(Duration.ofMinutes(minutes))
                    .withOnLine(line -> event(t.id(), line, limits, result)));
        } finally {
            watchdog.interrupt();
        }
        if (done.timedOut()) {
            limits.timedOut();
        }
        return outcome(t.id(), limits, result.get(), done.stderr());
    }

    private void event(long taskId, String line, RoundLimits limits, AtomicReference<JsonNode> result) {
        JsonNode ev;
        try {
            ev = Gh.JSON.readTree(line);
        } catch (RuntimeException e) {
            return; // not JSON: not an event
        }
        switch (ev.path("event").asString("")) {
            case "log" -> taskLog.line("t" + taskId, ev.path("kind").asString("info"), ev.path("text").asString(""));
            case "model" -> store.update(taskId, TaskStore.fields("model", ev.path("model").asString("")));
            case "turn" -> limits.onTurn(ev.path("turns").asInt());
            case "result" -> result.set(ev.path("raw"));
            default -> { }
        }
    }

    private Outcome outcome(long taskId, RoundLimits limits, JsonNode result, String stderr) {
        boolean cancelled = cancellations.requested(taskId);
        store.update(taskId, TaskStore.fields("turns", limits.turns()));
        String err = stderr.length() > 300 ? stderr.substring(stderr.length() - 300) : stderr;
        JsonNode raw = result == null || result.isMissingNode() || result.isNull() ? null : result;
        String text = raw == null ? null : raw.path("result").asString("");
        try {
            limits.checkEnded(text, raw != null && raw.path("is_error").asBoolean(false), err, cancelled);
        } catch (IllegalStateException e) {
            if (text != null) {
                taskLog.line("t" + taskId, "error",
                        ("round without turns: " + (text.length() > 200 ? text.substring(0, 200) : text) + " " + err).strip());
            }
            throw e;
        }
        return new Outcome(text, raw == null ? 0 : raw.path("permission_denials").size(), limits.capped(cancelled));
    }

    /** Stops the round when the task is cancelled; interrupted when the round ends. */
    private Thread watchdog(long taskId) {
        Thread t = new Thread(() -> {
            try {
                while (!cancellations.requested(taskId)) {
                    Thread.sleep(WATCH_MILLIS);
                }
                stop(taskId);
            } catch (InterruptedException e) {
                // the round ended
            }
        }, "round-watch-" + taskId);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private void stop(long taskId) {
        try {
            cli.kill(taskId);
        } catch (RuntimeException e) {
            log.warn("task {}: stop: {}", taskId, e.toString());
        }
    }
}
