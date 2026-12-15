package dev.homelab.inbox.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.json.JsonMapper;

/**
 * kitt's run records (H-040, docs/kitt-runs.md): one JSON file per run in {@code <dir>}, written when the run starts
 * and rewritten when it ends. Nothing is cached, so a record is on disk the moment it is written and survives a restart
 * of the backend. Records whose run started more than {@link #RETENTION} ago are deleted whenever the store is touched.
 * This is the internal interface the sessions stream and the stop/resume work build on.
 */
public final class RunRecords {

    public static final Duration RETENTION = Duration.ofDays(30);

    public static final String RUNNING = "running";
    public static final String DONE = "done";
    public static final String TIMED_OUT = "timed out";
    /** Set by the stop work, not by the run itself. */
    public static final String STOPPED = "stopped";
    public static final String FAILED = "failed";

    private static final List<String> OUTCOMES = List.of(RUNNING, DONE, TIMED_OUT, STOPPED, FAILED);
    private static final Pattern PR = Pattern.compile("https://github\\.com/[\\w.-]+/[\\w.-]+/pull/\\d+");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** {@code kind}: lookup or idea; {@code mode}: act or read; {@code endedAt} null while running; {@code sessionId} may be null. */
    public record Run(String id, String sessionId, String kind, String mode, String conversation, Instant startedAt,
                      int limitSeconds, Instant endedAt, String outcome, String summary, List<String> prs,
                      boolean transcript) {

        public Run {
            prs = prs == null ? List.of() : List.copyOf(prs);
        }

        /** Seconds from start to end; null while the run is going. */
        public Long durationSeconds() {
            return endedAt == null ? null : Duration.between(startedAt, endedAt).toSeconds();
        }
    }

    private final Path dir;
    private final Clock clock;
    private final Predicate<String> transcripts;

    /** {@code transcripts}: whether a transcript exists for a Claude session id. */
    public RunRecords(Path dir, Clock clock, Predicate<String> transcripts) {
        this.dir = dir;
        this.clock = clock;
        this.transcripts = transcripts;
    }

    /** Writes the record of a run that starts now; the outcome is {@code running}. */
    public synchronized Run start(String sessionId, String kind, String mode, String conversation, int limitSeconds) {
        expire();
        Run r = new Run(UUID.randomUUID().toString(), sessionId, kind, mode, conversation, clock.instant(), limitSeconds,
                null, RUNNING, "", List.of(), false);
        write(r);
        return r;
    }

    /** The run is over: sets the outcome, the end time, the summary, the PR links in {@code text} and whether a transcript exists. */
    public synchronized Run finish(String id, String outcome, String text) {
        Run r = require(id);
        if (STOPPED.equals(r.outcome())) {
            outcome = STOPPED;  // the stop got here first: the run's own end (exit 143, "interrupted") is not the outcome
        }
        String summary = summarise(text);
        Run done = new Run(r.id(), r.sessionId(), r.kind(), r.mode(), r.conversation(), r.startedAt(), r.limitSeconds(),
                clock.instant(), check(outcome), summary, prs(text), r.sessionId() != null && transcripts.test(r.sessionId()));
        write(done);
        return done;
    }

    /** Changes only the outcome (the stop work sets {@code stopped}); an end time is set if there is none. */
    public synchronized Run markOutcome(String id, String outcome) {
        Run r = require(id);
        Run m = new Run(r.id(), r.sessionId(), r.kind(), r.mode(), r.conversation(), r.startedAt(), r.limitSeconds(),
                r.endedAt() == null && !RUNNING.equals(outcome) ? clock.instant() : r.endedAt(), check(outcome),
                r.summary(), r.prs(), r.transcript());
        write(m);
        return m;
    }

    public synchronized Optional<Run> get(String id) {
        expire();
        return Optional.ofNullable(read(file(id)));
    }

    /** Every record that is kept, newest start first. */
    public synchronized List<Run> list() {
        expire();
        List<Run> all = new ArrayList<>();
        for (Path f : files()) {
            Run r = read(f);
            if (r != null) {
                all.add(r);
            }
        }
        all.sort(Comparator.comparing(Run::startedAt).reversed());
        return all;
    }

    /** A run still marked running when the backend starts did not get to finish: it is marked failed. */
    public synchronized int failInterrupted() {
        int n = 0;
        for (Run r : list()) {
            if (RUNNING.equals(r.outcome())) {
                write(new Run(r.id(), r.sessionId(), r.kind(), r.mode(), r.conversation(), r.startedAt(), r.limitSeconds(),
                        clock.instant(), FAILED, "The box backend restarted during the run.", r.prs(), r.transcript()));
                n++;
            }
        }
        return n;
    }

    static String summarise(String text) {
        String t = text == null ? "" : dev.homelab.inbox.conversation.ConversationStore.scrub(text).strip().replaceAll("\\s+", " ");
        return t.length() > 300 ? t.substring(0, 300) + "…" : t;
    }

    static List<String> prs(String text) {
        List<String> found = new ArrayList<>();
        if (text != null) {
            Matcher m = PR.matcher(text);
            while (m.find()) {
                if (!found.contains(m.group())) {
                    found.add(m.group());
                }
            }
        }
        return found;
    }

    private static String check(String outcome) {
        if (!OUTCOMES.contains(outcome)) {
            throw new IllegalArgumentException("unknown outcome: " + outcome);
        }
        return outcome;
    }

    private Run require(String id) {
        Run r = read(file(id));
        if (r == null) {
            throw new IllegalArgumentException("no such run record: " + id);
        }
        return r;
    }

    private Path file(String id) {
        if (!id.matches("[0-9a-f-]{36}")) {
            throw new IllegalArgumentException("bad run id");
        }
        return dir.resolve(id + ".json");
    }

    private List<Path> files() {
        List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir, "*.json")) {
            s.forEach(out::add);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    private void expire() {
        Instant cutoff = clock.instant().minus(RETENTION);
        for (Path f : files()) {
            Run r = read(f);
            if (r != null && r.startedAt().isBefore(cutoff)) {
                try {
                    Files.deleteIfExists(f);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
    }

    private Run read(Path f) {
        try {
            if (!Files.isRegularFile(f)) {
                return null;
            }
            return JSON.readValue(Files.readString(f, StandardCharsets.UTF_8), Run.class);
        } catch (IOException | RuntimeException e) {
            return null; // a half-written or foreign file is not a record
        }
    }

    private void write(Run r) {
        try {
            Files.createDirectories(dir);
            Path tmp = Files.createTempFile(dir, "run", ".tmp");
            Files.writeString(tmp, JSON.writeValueAsString(r), StandardCharsets.UTF_8);
            Files.move(tmp, file(r.id()), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
