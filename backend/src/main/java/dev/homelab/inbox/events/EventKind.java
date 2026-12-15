package dev.homelab.inbox.events;

import java.util.Arrays;
import java.util.Optional;

/** The things kitt has to talk about (H-035). The wire name is what consumers and the fake feed use. */
public enum EventKind {
    PR_MERGED("pr_merged"),
    TASK_DONE("task_done"),
    TASK_FAILED("task_failed"),
    DEPLOY_OK("deploy_ok"),
    DEPLOY_FAILED("deploy_failed"),
    HEALTH_RED("health_red"),
    HEALTH_GREEN("health_green"),
    BRIEF_WAITING("brief_waiting"),
    JOB_FAILED("job_failed"),
    /** A task kitt started opened a PR (H-041, {@code results.ResultFollowups}). */
    PR_OPENED("pr_opened"),
    /** CI finished on a PR that kitt or its task opened, green or red (H-041). */
    CI_GREEN("ci_green"),
    CI_RED("ci_red");

    private final String wire;

    EventKind(String wire) {
        this.wire = wire;
    }

    public String wire() {
        return wire;
    }

    public static Optional<EventKind> fromWire(String name) {
        return Arrays.stream(values()).filter(k -> k.wire.equals(name)).findFirst();
    }
}
