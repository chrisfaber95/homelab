package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.read.Jobs.Job;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What the lock of {@link JobEngine} covers (HL-10): the daily cap, and not the time it takes to gather a job's data. */
class JobEngineLockTest {

    private JobRuns runs;
    private TaskStore store;

    @BeforeEach
    void setUp() throws Exception {
        ConnectionSource db = CoreFixture.db();
        JobFixture.clean(db);
        runs = new JobRuns(db);
        store = new TaskStore(db, new CoreFixture.MutableClock("2026-11-18T10:00:00Z"));
    }

    private JobEngine engine(int cap, JobFixture.Recorder fx) {
        return new JobEngine(runs, store, JobFixture.ON, JobFixture.SETTINGS.withDailyCap(cap), Map::of,
                new JobEngine.Outside(fx, fx, fx, fx), new CoreRuntime(new Cancellations(), Runnable::run,
                        new CoreFixture.MutableClock("2026-11-18T10:00:00Z"), "http://h"));
    }

    private static Job boxReport(String name) throws IOException {
        return JobFixture.parse(name, "---\nschedule: \"0 7 * * *\"\nkind: box-report\nmodel: claude\n---\nReport.\n");
    }

    private long queued(Job job) {
        return runs.insertRun(job.name(), job.kind(), job.model(), "x", store.now(), "queued", false, null, job.mode(), null, null);
    }

    private Object status(long run) {
        return runs.run(run).orElseThrow().get("status");
    }

    /** A box overview that takes as long as {@code pause}. */
    private static JobFixture.Recorder slow(Pause pause) {
        return new JobFixture.Recorder() {
            @Override
            public String boxOverview() {
                try {
                    pause.await();
                    return "overview";
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        };
    }

    private interface Pause {
        void await() throws Exception;
    }

    @Test
    void anotherJobStartsWhileASlowSourceIsBeingRead() throws Exception {
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        JobEngine engine = engine(10, slow(() -> {
            reading.countDown();
            assertThat(answer.await(30, TimeUnit.SECONDS)).isTrue();
        }));
        Job slow = boxReport("slow");
        long slowRun = queued(slow);
        CompletableFuture<Void> gathering = CompletableFuture.runAsync(() -> engine.startClaude(slowRun, slow));
        assertThat(reading.await(10, TimeUnit.SECONDS)).isTrue();

        Job other = JobFixture.research("");
        long otherRun = queued(other);
        CompletableFuture.runAsync(() -> engine.startClaude(otherRun, other)).get(10, TimeUnit.SECONDS);
        assertThat(CompletableFuture.supplyAsync(() -> engine.askResearch("q?", "quick", null).code()).get(10, TimeUnit.SECONDS))
                .isEqualTo(200);
        assertThat(status(otherRun)).isEqualTo("claude");
        assertThat(status(slowRun)).as("still gathering").isEqualTo("queued");

        answer.countDown();
        gathering.get(10, TimeUnit.SECONDS);
        assertThat(status(slowRun)).isEqualTo("claude");
    }

    @Test
    void twoQuestionsAtOnceDoNotPassTheCapTogether() throws Exception {
        for (int round = 1; round <= 10; round++) { // one place left each round
            JobEngine engine = engine(round, new JobFixture.Recorder());
            CyclicBarrier together = new CyclicBarrier(2);
            List<CompletableFuture<Integer>> asked = IntStream.range(0, 2).mapToObj(i -> CompletableFuture.supplyAsync(() -> {
                try {
                    together.await(10, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                return engine.askResearch("question " + i, "quick", null).code();
            })).toList();
            assertThat(List.of(asked.get(0).get(10, TimeUnit.SECONDS), asked.get(1).get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 429);
            assertThat(engine.claudeRunsToday()).isEqualTo(round);
        }
    }

    @Test
    void twoJobsThatGatherAtOnceDoNotPassTheCapTogether() throws Exception {
        CyclicBarrier bothReading = new CyclicBarrier(2);
        JobEngine engine = engine(1, slow(() -> bothReading.await(10, TimeUnit.SECONDS)));
        Job a = boxReport("a");
        Job b = boxReport("b");
        long runA = queued(a);
        long runB = queued(b);
        CompletableFuture.allOf(CompletableFuture.runAsync(() -> engine.startClaude(runA, a)),
                CompletableFuture.runAsync(() -> engine.startClaude(runB, b))).get(20, TimeUnit.SECONDS);
        assertThat(List.of(status(runA), status(runB))).containsExactlyInAnyOrder("claude", "held");
    }
}
