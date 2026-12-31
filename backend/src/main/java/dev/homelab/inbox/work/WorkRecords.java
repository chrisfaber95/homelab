package dev.homelab.inbox.work;

import dev.homelab.inbox.conversation.ConversationSessions.LookupSession;
import dev.homelab.inbox.core.RunRecords;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The run record of each busy period ({@link RunRecords}): the live card on the Sessions tab. A failure is only logged. */
final class WorkRecords {

    private static final Logger LOG = LoggerFactory.getLogger(WorkingSessions.class);

    private final RunRecords runs;
    private volatile long stopWaitMillis = 3000;

    WorkRecords(RunRecords runs) {
        this.runs = runs;
    }

    void stopWait(long millis) {
        this.stopWaitMillis = millis;
    }

    RunRecords.Run start(LookupSession s, boolean act) {
        return runs.start(s.session(), "lookup", act ? "act" : "read", String.valueOf(s.conversation()), 0);
    }

    void finish(Work w, RunRecords.Run run, String outcome, String text) {
        try {
            runs.finish(run.id(), outcome, text);
        } catch (RuntimeException e) {
            LOG.error("kitt work {}: the run record could not be finished", w.conv, e);
        }
    }

    void markStopped(Work w, RunRecords.Run run) {
        try {
            runs.markOutcome(run.id(), RunRecords.STOPPED);
        } catch (RuntimeException e) {
            LOG.error("kitt work {}: the run record could not be marked", w.conv, e);
        }
    }

    /** H-040's Stop signals the process first and marks the record after: give it a moment before calling an exit a crash. */
    boolean waitForStop(RunRecords.Run run) {
        if (run == null) {
            return false;
        }
        long until = System.nanoTime() + stopWaitMillis * 1_000_000L;
        do {
            try {
                if (runs.get(run.id()).map(r -> RunRecords.STOPPED.equals(r.outcome())).orElse(false)) {
                    return true;
                }
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (RuntimeException e) {
                LOG.error("kitt work: the run record could not be read", e);
                return false;
            }
        } while (System.nanoTime() < until);
        return false;
    }
}
