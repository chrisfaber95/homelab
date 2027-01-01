package dev.homelab.inbox.core;

import dev.homelab.inbox.core.Effects.TaskLog;
import dev.homelab.inbox.core.Effects.WorkingCopies;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.Set;

/** The sweep of old working copies ({@code sweep_capped} of {@code queue.py}). */
public class CappedSweep {

    private final TaskStore store;
    private final CoreSettings settings;
    private final WorkingCopies copies;
    private final TaskLog taskLog;
    private final Clock clock;
    private final Set<Long> swept = new HashSet<>();

    public CappedSweep(TaskStore store, CoreSettings settings, WorkingCopies copies, TaskLog taskLog, Clock clock) {
        this.store = store;
        this.settings = settings;
        this.copies = copies;
        this.taskLog = taskLog;
        this.clock = clock;
    }

    /**
     * Remove the working copy of a task that stopped at the limit and wasn't continued for {@code cappedKeepDays}. Its
     * commits are on inbox/id, so a later Continue rebuilds the copy from those; only uncommitted work is gone. Once per
     * task per process. With the scheduler off nothing is touched.
     */
    public synchronized void sweepCapped() {
        if (!settings.schedulerEnabled()) {
            return;
        }
        Instant limit = clock.instant().minus(Duration.ofDays(settings.cappedKeepDays()));
        for (Task t : store.tasks(200)) {
            if (!t.status().equals("capped") || t.has("pr_number") || swept.contains(t.id()) || !t.has("ended")
                    || OffsetDateTime.parse(t.str("ended")).toInstant().isAfter(limit)) {
                continue;
            }
            swept.add(t.id());
            if (!copies.has(t.id())) {
                continue;
            }
            copies.cleanup(t.id());
            taskLog.line("t" + t.id(), "info", "working copy removed: not continued since it stopped at the limit");
            if (store.get(t.id()).map(Task::status).orElse("").equals("queued")) { // continued in the same moment
                store.update(t.id(), TaskStore.fields("reprepare", 1));
            }
        }
    }
}
