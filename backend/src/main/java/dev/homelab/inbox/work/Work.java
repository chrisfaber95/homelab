package dev.homelab.inbox.work;

import dev.homelab.inbox.core.RunRecords;
import dev.homelab.inbox.limit.LimitMessage;
import dev.homelab.inbox.work.WorkingSessions.Prompter;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.function.Consumer;

/** The session of one conversation: its process, what it is doing and what waits for it. Its own lock guards every field. */
final class Work {

    enum State { IDLE, BUSY, PAUSED }

    /** A Discord message that came while a run was busy: its prompt is built when its turn comes. */
    record Queued(boolean act, Prompter prompter) { }

    final long conv;
    private final Consumer<Work> changed;
    private volatile State state = State.IDLE;

    String session;
    WorkProc proc;
    /** Counts the processes: a line or an exit of an earlier one is ignored. */
    int gen;
    boolean act;
    boolean runWork = true;

    RunRecords.Run run;
    int outstanding;
    String tab;
    Prompter lastPrompter;
    boolean interrupted;
    boolean ending;
    boolean retried;
    final ArrayDeque<Queued> queue = new ArrayDeque<>();

    /** When the usage limit lifts; null when the CLI gave no time. */
    Instant resets;
    /** A rejected rate-limit event of this turn. */
    LimitMessage.Hit limitSeen;

    /** {@code changed}: told when the state changes, with the lock held. */
    Work(long conv, Consumer<Work> changed) {
        this.conv = conv;
        this.changed = changed;
    }

    State state() {
        return state;
    }

    void state(State s) {
        if (state != s) {
            state = s;
            changed.accept(this);
        }
    }

    boolean up() {
        return proc != null && proc.alive();
    }

    /** Ends the busy period: its record, for the caller to finish outside the lock. */
    RunRecords.Run takeRun() {
        RunRecords.Run r = run;
        run = null;
        return r;
    }
}
