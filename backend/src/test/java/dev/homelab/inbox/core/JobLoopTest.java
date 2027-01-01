package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.read.Jobs.Job;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Scheduled jobs start by themselves, and a restart leaves no run that stays busy for ever. */
class JobLoopTest {

    private final JobFixture.Recorder fx = new JobFixture.Recorder();
    private final Map<String, Job> jobs = new HashMap<>();
    private final AtomicInteger reads = new AtomicInteger();
    private final CoreFixture.MutableClock clock = new CoreFixture.MutableClock("2026-11-18T10:00:00Z");
    private JobRuns runs;
    private TaskStore store;
    private JobLoop loop;

    @BeforeEach
    void setUp() throws Exception {
        ConnectionSource db = CoreFixture.db();
        JobFixture.clean(db);
        runs = new JobRuns(db);
        store = new TaskStore(db, clock);
    }

    @AfterEach
    void stop() {
        if (loop != null) {
            loop.stop();
        }
    }

    private void start(int failingReads) {
        JobEngine.Outside outside = new JobEngine.Outside(fx, fx, fx, fx);
        JobEngine engine = new JobEngine(runs, store, JobFixture.ON, JobFixture.SETTINGS, () -> {
            if (reads.incrementAndGet() <= failingReads) {
                throw new IllegalStateException("cannot read the job files");
            }
            return jobs;
        }, outside, new CoreRuntime(new Cancellations(), Runnable::run, clock, "http://h"));
        loop = new JobLoop(engine, new InterruptedRuns(runs, outside, "http://h"), 1);
        loop.start();
    }

    private static void await(BooleanSupplier done) throws InterruptedException {
        Instant end = Instant.now().plus(Duration.ofSeconds(20));
        while (!done.getAsBoolean() && Instant.now().isBefore(end)) {
            Thread.sleep(50);
        }
        assertThat(done.getAsBoolean()).isTrue();
    }

    private void dueJob() throws Exception {
        jobs.put("daily", JobFixture.local("daily", "page"));
        runs.setLastDue("daily", "2026-11-17T10:00:00+00:00");
    }

    private String status(long run) {
        return (String) runs.run(run).orElseThrow().get("status");
    }

    private long busy(String kind, String model, String created) {
        return runs.insertRun("daily", kind, model, "x", created, "running", false, null, null, null, null);
    }

    @Test
    void aJobThatIsDueStartsByItselfAndOnlyOnce() throws Exception {
        dueJob();
        start(0);
        await(() -> reads.get() >= 3);
        List<Map<String, Object>> made = runs.runs("daily", 10);
        assertThat(made).hasSize(1);
        assertThat(made.get(0)).containsEntry("status", "ok").containsEntry("manual", 0);
    }

    @Test
    void aFailedPassDoesNotEndTheLoop() throws Exception {
        dueJob();
        start(1);
        await(() -> !runs.runs("daily", 10).isEmpty());
        assertThat(reads.get()).isGreaterThan(1);
    }

    @Test
    void aRunCutOffByARestartFailsWithAMessageAndDoesNotStartAgain() throws Exception {
        long script = busy("script", "local", "2026-11-18T09:59:00+00:00");
        start(0);
        await(() -> "failed".equals(status(script)));
        await(() -> !fx.pushes.isEmpty());
        assertThat(runs.run(script).orElseThrow()).containsEntry("note", "interrupted by a restart");
        assertThat(fx.calls()).contains("killScript " + script);
        assertThat(fx.pushes).singleElement().satisfies(p -> {
            assertThat(p.title()).isEqualTo("Job daily failed");
            assertThat(p.url()).isEqualTo("http://h/run/" + script);
        });
        assertThat(runs.runs("daily", 10)).hasSize(1);
    }

    @Test
    void aRunWithATaskAndARunStartedSinceAreLeftAlone() throws Exception {
        long claude = busy("repo-chore", "claude", "2026-11-18T09:59:00+00:00");
        runs.updateRun(claude, TaskStore.fields("task_id", 7L));
        long fresh = busy("box-report", "local", "2026-11-18T10:00:00+00:00");
        start(0);
        await(() -> reads.get() >= 1);
        assertThat(List.of(status(claude), status(fresh))).containsExactly("running", "running");
        assertThat(fx.pushes).isEmpty();
    }
}
