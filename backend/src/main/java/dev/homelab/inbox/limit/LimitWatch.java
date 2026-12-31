package dev.homelab.inbox.limit;

import dev.homelab.inbox.core.CommandRunner;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Runs commands as before and reports what every Claude run among them saw of the usage limit. All of the inbox's Claude
 * runs that are one process each go through the one {@link CommandRunner}, so this is the one place that has to look:
 * the rounds of tasks and jobs, the task router, the brief planner and reviewer, the drafts, kitt's lookups and the idea
 * runs. Kitt's working session is a process that stays, so it reports by itself.
 */
public class LimitWatch implements CommandRunner {

    /** The program that runs Claude, and what the state calls it. */
    private static final Map<String, String> SOURCES = Map.of(
            "round.py", "inbox task",
            "route.py", "task router",
            "review.py", "brief review",
            "draft.py", "job draft",
            "homelab-kitt-assist", "kitt's lookup",
            "homelab-kitt-idea", "idea run");
    private static final String PLANNER = "homelab-inbox-task";

    private final CommandRunner inner;
    private final LimitReports reports;

    public LimitWatch(CommandRunner inner, LimitReports reports) {
        this.inner = inner;
        this.reports = reports;
    }

    @Override
    public Finished run(Command command) {
        Finished done = inner.run(command);
        source(command.args()).ifPresent(source -> report(source, done));
        return done;
    }

    private void report(String source, Finished done) {
        ClaudeOutput out = ClaudeOutput.read(done.stdout(), done.stderr(), done.code());
        if (out.answered()) {
            reports.answered(source);
        } else {
            reports.failed(source, out.failure());
        }
    }

    /** What kind of Claude run this command is; empty for every other command (git, gh, curl, the task script's upkeep). */
    static Optional<String> source(List<String> args) {
        for (int i = 0; i < args.size(); i++) {
            String name = args.get(i).substring(args.get(i).lastIndexOf('/') + 1);
            if (SOURCES.containsKey(name)) {
                return Optional.of(SOURCES.get(name));
            }
            if (name.equals(PLANNER)) {
                return i + 1 < args.size() && args.get(i + 1).equals("plan") ? Optional.of("brief planner") : Optional.empty();
            }
        }
        return Optional.empty();
    }
}
