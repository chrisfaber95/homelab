package dev.homelab.inbox.core;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Starts the scheduled jobs: calls {@link JobEngine#tick()} every {@code core.jobs.tick-seconds}. A clock is all there is to
 * react to, so this is a timer and not a push. It has a thread of its own, because a tick may gather the data of a held run,
 * and that must not keep the tasks of {@link SchedulerLoop} waiting. That loop also refuses to start with shadow effects.
 */
@Component
@ConditionalOnProperty(name = "core.scheduler.enabled", havingValue = "true")
class JobLoop {

    private static final Logger log = LoggerFactory.getLogger(JobLoop.class);
    private final JobEngine engine;
    private final InterruptedRuns interrupted;
    private final long seconds;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();

    JobLoop(JobEngine engine, InterruptedRuns interrupted, @Value("${core.jobs.tick-seconds:30}") long seconds) {
        this.engine = engine;
        this.interrupted = interrupted;
        this.seconds = seconds;
    }

    @PostConstruct
    void start() {
        String startedAt = engine.now();
        timer.execute(() -> guarded(() -> interrupted.close(startedAt)));
        timer.scheduleWithFixedDelay(() -> guarded(engine::tick), seconds, seconds, TimeUnit.SECONDS);
    }

    /** An exception would end the timer: one bad pass may not stop all later ones. */
    private static void guarded(Runnable step) {
        try {
            step.run();
        } catch (RuntimeException e) {
            log.error("jobs: {}", e.toString());
        }
    }

    @PreDestroy
    void stop() {
        timer.shutdownNow();
    }
}
