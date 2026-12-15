package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** kitt's run records: on disk, kept across a reload, removed after 30 days. */
class RunRecordsTest {

    @TempDir
    Path dir;

    /** A clock the tests move by hand. */
    static final class Now extends Clock {
        Instant now = Instant.parse("2026-12-15T10:00:00Z");

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId z) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    final Now clock = new Now();

    RunRecords store() {
        return new RunRecords(dir, clock, id -> id.startsWith("aaaa"));
    }

    @Test
    void aRecordIsWrittenAtStartAndCompletedAtTheEnd() {
        RunRecords s = store();
        RunRecords.Run r = s.start("aaaaaaaa-0000-0000-0000-000000000000", "lookup", "act", "kitt", 300);
        assertThat(s.get(r.id()).orElseThrow().outcome()).isEqualTo("running");
        assertThat(s.get(r.id()).orElseThrow().endedAt()).isNull();

        clock.now = clock.now.plusSeconds(42);
        s.finish(r.id(), RunRecords.DONE, "Merged https://github.com/chrisfaber95/homelab/pull/12 and "
                + "https://github.com/chrisfaber95/kitt/pull/7, and again https://github.com/chrisfaber95/homelab/pull/12.");
        RunRecords.Run done = s.get(r.id()).orElseThrow();
        assertThat(done.outcome()).isEqualTo("done");
        assertThat(done.kind()).isEqualTo("lookup");
        assertThat(done.mode()).isEqualTo("act");
        assertThat(done.conversation()).isEqualTo("kitt");
        assertThat(done.limitSeconds()).isEqualTo(300);
        assertThat(done.durationSeconds()).isEqualTo(42);
        assertThat(done.transcript()).isTrue();
        assertThat(done.prs()).containsExactly("https://github.com/chrisfaber95/homelab/pull/12",
                "https://github.com/chrisfaber95/kitt/pull/7");
        assertThat(done.summary()).startsWith("Merged https://github.com");
    }

    @Test
    void recordsSurviveAReload() {
        RunRecords first = store();
        RunRecords.Run a = first.start(null, "idea", "read", "kitt", 600);
        RunRecords.Run b = first.start("bbbbbbbb-0000-0000-0000-000000000000", "lookup", "read", "kitt", 300);
        first.finish(b.id(), RunRecords.TIMED_OUT, "the lookup took longer than 300 s");

        RunRecords reloaded = store();
        assertThat(reloaded.list()).extracting(RunRecords.Run::id).containsExactlyInAnyOrder(a.id(), b.id());
        assertThat(reloaded.get(b.id()).orElseThrow().outcome()).isEqualTo("timed out");
        assertThat(reloaded.get(b.id()).orElseThrow().transcript()).isFalse();
        assertThat(reloaded.get(a.id()).orElseThrow().kind()).isEqualTo("idea");
    }

    @Test
    void recordsOlderThan30DaysAreGoneAndYoungerOnesKept() {
        RunRecords s = store();
        RunRecords.Run old = s.start(null, "lookup", "read", "kitt", 300);
        s.finish(old.id(), RunRecords.DONE, "old");
        clock.now = clock.now.plus(Duration.ofDays(20));
        RunRecords.Run mid = s.start(null, "lookup", "read", "kitt", 300);
        s.finish(mid.id(), RunRecords.DONE, "mid");

        clock.now = old.startedAt().plus(Duration.ofDays(30)).minusSeconds(1);
        assertThat(store().list()).extracting(RunRecords.Run::id).containsExactly(mid.id(), old.id());

        clock.now = old.startedAt().plus(Duration.ofDays(30)).plusSeconds(1);
        assertThat(store().list()).extracting(RunRecords.Run::id).containsExactly(mid.id());
        assertThat(store().get(old.id())).isEmpty();
        assertThat(dir.toFile().list((d, n) -> n.equals(old.id() + ".json"))).isEmpty();

        clock.now = mid.startedAt().plus(Duration.ofDays(31));
        assertThat(store().list()).isEmpty();
    }

    @Test
    void markOutcomeSetsStoppedAndRejectsUnknownOutcomes() {
        RunRecords s = store();
        RunRecords.Run r = s.start(null, "lookup", "act", "kitt", 300);
        clock.now = clock.now.plusSeconds(5);
        assertThat(s.markOutcome(r.id(), RunRecords.STOPPED).endedAt()).isEqualTo(clock.now);
        assertThat(store().get(r.id()).orElseThrow().outcome()).isEqualTo("stopped");
        assertThatThrownBy(() -> s.markOutcome(r.id(), "vanished")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> s.markOutcome("../x", RunRecords.DONE)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aRunLeftRunningByARestartIsMarkedFailed() {
        RunRecords s = store();
        RunRecords.Run r = s.start(null, "lookup", "read", "kitt", 300);
        List<String> before = new ArrayList<>(List.of(r.id()));
        assertThat(store().failInterrupted()).isEqualTo(1);
        assertThat(store().get(before.get(0)).orElseThrow().outcome()).isEqualTo("failed");
        assertThat(store().failInterrupted()).isZero();
    }
}
