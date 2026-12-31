package dev.homelab.inbox.core;

import dev.homelab.inbox.core.Effects.JobIo;
import dev.homelab.inbox.read.Jobs.Job;
import java.io.IOException;
import java.time.Clock;
import java.util.List;

/** Collects the text a job works with: the box overview, web pages, the activity of a repo or the output of a script. */
final class JobGatherer {

    private static final List<String> CLAUDE_KINDS = List.of("box-report", "digest", "repo-watch");

    private final JobIo io;
    private final JobRuns runs;
    private final JobSettings settings;
    private final Clock clock;

    JobGatherer(JobIo io, JobRuns runs, JobSettings settings, Clock clock) {
        this.io = io;
        this.runs = runs;
        this.settings = settings;
        this.clock = clock;
    }

    /** Whether a Claude job of this kind gets its data in the prompt; the others find their own. */
    static boolean claudeNeeds(Job job) {
        return CLAUDE_KINDS.contains(job.kind());
    }

    /** The text for a run; an {@link IllegalStateException} says why there is none. */
    String gather(Job job, long runId) {
        try {
            return switch (job.kind()) {
                case "box-report" -> io.boxOverview();
                case "digest" -> digest(job);
                case "repo-watch" -> repoActivity(job, runId);
                case "script" -> scriptOutput(job, runId);
                default -> throw new IllegalStateException("a " + job.kind() + " doesn't run locally");
            };
        } catch (IOException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    private String digest(Job job) {
        int per = settings.localMaxChars() / job.sources().size();
        return joined(job.sources().stream().map(s -> SourceReader.fetchSource(io, s, clock.instant()))
                .map(s -> s.length() > per ? s.substring(0, per) : s).toList(), "source");
    }

    private String repoActivity(Job job, long runId) {
        String since = JobText.sinceDay(runs.previousRunTime(job.name(), runId).orElse(null), clock.instant(),
                settings.tz(), 31);
        return joined(job.sources().stream()
                .map(s -> SourceReader.watchRepo(io, s.substring("github:".length()), since)).toList(), "repo");
    }

    private static String joined(List<String> parts, String what) {
        if (parts.stream().allMatch(p -> p.contains(SourceReader.FETCH_FAILED))) {
            throw new IllegalStateException("not a single " + what + " could be fetched");
        }
        return String.join("\n\n", parts);
    }

    private String scriptOutput(Job job, long runId) throws IOException {
        Effects.ScriptResult r = io.runScript(job.repo(), job.script(), job.args(), runId);
        if (r.code() == 65) { // repo or path invalid, the script did not run
            String o = r.output();
            throw new IllegalStateException(o.length() > 300 ? o.substring(o.length() - 300) : o);
        }
        return "$ " + job.script() + " " + String.join(" ", job.args()) + "\n(exitcode " + r.code() + ")\n\n" + r.output();
    }
}
