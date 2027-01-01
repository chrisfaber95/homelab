package dev.homelab.inbox.core;

import java.util.Map;

/**
 * Local job runs that a restart of the inbox cut off: nothing works on them any more, so they would stay "running" for ever.
 * They are not started again, because a script may have done half its work. A Claude run is a task and comes back through
 * {@link Recovery}.
 */
public class InterruptedRuns {

    private final JobRuns runs;
    private final JobEngine.Outside outside;
    private final String pageBase;

    public InterruptedRuns(JobRuns runs, JobEngine.Outside outside, String pageBase) {
        this.runs = runs;
        this.outside = outside;
        this.pageBase = pageBase;
    }

    /** Ends every run that was busy before {@code startedAt}, and tells Chris. */
    public void close(String startedAt) {
        for (Map<String, Object> run : runs.busyWithoutTaskBefore(startedAt)) {
            long id = ((Number) run.get("id")).longValue();
            if ("script".equals(run.get("kind"))) {
                outside.io().killScript(id);
            }
            runs.updateRun(id, TaskStore.fields("status", "failed", "ended", startedAt, "note", "interrupted by a restart"));
            outside.log().line("r" + id, "error", "interrupted by a restart of the inbox");
            outside.notifier().notify("Job " + run.get("job") + " failed", "A restart of the inbox interrupted it. "
                    + "It runs again at its next time, or start it on the page.", pageBase + "/run/" + id);
        }
    }
}
