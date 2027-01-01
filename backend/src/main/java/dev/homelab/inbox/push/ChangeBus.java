package dev.homelab.inbox.push;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Where the backend says "this changed" (H-031). The code that writes a task, a job run, a draft, a job file, a brief or a
 * task log line calls {@link #publish} right after the write; the push streams ({@link PushStreams}) are the only
 * listeners. Nothing reads a database or a log file on a timer to find changes.
 */
public class ChangeBus {

    public enum Kind {
        /** A row of {@code tasks} was inserted or updated; the key is the task id. */
        TASK,
        /** A row of {@code job_runs} was inserted, updated or deleted; the key is the run id. */
        RUN,
        /** A row of {@code drafts} was inserted or updated; the key is the draft id. */
        DRAFT,
        /** A job file was saved, paused, resumed or deleted; the key is the job name. */
        JOB,
        /** A brief changed status on main of the product repo; the key is the brief id. */
        BRIEF,
        /** A line was appended to a task or run log; the key is the log key ({@code t12}, {@code r7}, forge's {@code f1}). */
        LOG,
        /** A conversation entry was appended; the key is the entry id. */
        ENTRY,
        /** A client switch ({@code discord}, {@code discord_approvals}, {@code kitt}) was set; the key is its name. */
        SWITCH,
        /** A box event was stored (H-035, {@code events.BoxEvents}); the key is the event id. */
        EVENT,
        /** What the box knows of Claude's usage limit changed (HL-7); the key is the new state. */
        LIMIT,
        /** Forge's state changed, or forge can or can't be reached any more ({@code forge.ForgeFeed}). */
        FORGE
    }

    public record Change(Kind kind, String key) {}

    /** A bus nobody listens to: what the stores use until the service wires the real one. */
    public static final ChangeBus NONE = new ChangeBus();

    private static final Logger LOG = LoggerFactory.getLogger(ChangeBus.class);

    private final List<Consumer<Change>> listeners = new CopyOnWriteArrayList<>();

    public void listen(Consumer<Change> listener) {
        listeners.add(listener);
    }

    public void publish(Kind kind, Object key) {
        Change change = new Change(kind, String.valueOf(key));
        for (Consumer<Change> l : listeners) {
            try {
                l.accept(change);
            } catch (RuntimeException e) {
                LOG.warn("push: a listener failed for {} {} ({})", kind, key, e.toString());
            }
        }
    }
}
