package dev.homelab.inbox.sessions;

import dev.homelab.inbox.core.RunRecords;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Kitt's own runs, which are stopped and continued in their own way.
 *
 * @param continuer starts the continued run
 * @param stopIdea  stops the running idea run (it has no session file to find a process by)
 */
public record KittRuns(RunRecords records, ContinueRun continuer, Supplier<Map<String, Object>> stopIdea) {

    /** Continues a kitt run as a new kitt run (fresh limit); returns at once, the run goes on in the background. */
    public interface ContinueRun {
        void start(String sessionId, String prompt, boolean act, String conversation);
    }
}
