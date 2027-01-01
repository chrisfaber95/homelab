package dev.homelab.inbox.sessions;

import dev.homelab.inbox.core.RunRecords;
import dev.homelab.inbox.sessions.SessionFiles.SessionFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Every Claude session on the box, read by the backend itself (H-040, docs/kitt-sessions.md; claude-dashboard is not
 * called): the session files of user {@code claude} ({@code <claude home>/.claude/sessions/<pid>.json}), the inbox's
 * copied session files (read-only), kitt's run records ({@link RunRecords}) and the transcripts under
 * {@code <claude home>/.claude/projects/*}. Nothing is cached except the first lines of finished transcripts, so each
 * call shows the box as it is now. The {@code <pid>.<hash>.key} files in the sessions folder are never read.
 */
public final class Sessions {

    /** Whether the process of a session file still exists and is the same process (its start time matches). */
    public interface Liveness {
        boolean alive(long pid, String procStart);
    }

    /** Checks {@code /proc/<pid>/stat}: the process exists and its start time (field 22) is the file's {@code procStart}. */
    public static final Liveness PROC = (pid, procStart) -> {
        try {
            String stat = Files.readString(Path.of("/proc", String.valueOf(pid), "stat"));
            if (procStart == null || procStart.isEmpty()) {
                return true;
            }
            String[] rest = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
            return rest.length > 19 && rest[19].equals(procStart);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    };

    static final Pattern ID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final int FINISHED_OTHER_MAX = 100;

    private final SessionFiles claudeFiles;
    private final SessionFiles inboxFiles;
    private final Transcripts transcripts;
    private final RunRecords runs;
    private final Clock clock;

    /**
     * @param claudeHome   home of user {@code claude}; its {@code .claude/sessions} and {@code .claude/projects} are read
     * @param inboxSessions the inbox's copied session folder ({@code /var/lib/inbox-sessions/sessions})
     */
    public Sessions(Path claudeHome, Path inboxSessions, RunRecords runs, Clock clock, Liveness liveness) {
        Path claude = claudeHome.resolve(".claude");
        this.claudeFiles = new SessionFiles(claude.resolve("sessions"), liveness);
        this.inboxFiles = new SessionFiles(inboxSessions, liveness);
        this.transcripts = new Transcripts(claude.resolve("projects"));
        this.runs = runs;
        this.clock = clock;
    }

    /** All sessions: live ones first, then finished ones, newest first. */
    public List<Map<String, Object>> list() {
        Map<String, Path> index = transcripts.index();
        List<SessionFile> claude = claudeFiles.read();
        Set<String> seen = new HashSet<>();
        List<Map<String, Object>> out = new ArrayList<>();
        addKittRuns(out, seen, claude, index);
        addClaude(out, seen, claude, index);
        for (SessionFile f : inboxFiles.read()) {
            if (f.live() && f.sessionId() != null && seen.add(f.sessionId())) {
                out.add(base(f.sessionId(), "inbox", "inbox", f.shownKind(), f.cwd(), f.started(), null, true,
                        f.statusOr("busy"), false));
            }
        }
        addFinished(out, seen, index);
        out.sort(Comparator.comparing((Map<String, Object> m) -> !Boolean.TRUE.equals(m.get("live")))
                .thenComparing(m -> {
                    Object when = m.get("ended_at") != null ? m.get("ended_at") : m.get("started_at");
                    return when == null ? "" : when.toString();
                }, Comparator.reverseOrder()));
        return out;
    }

    private void addKittRuns(List<Map<String, Object>> out, Set<String> seen, List<SessionFile> claude, Map<String, Path> index) {
        Map<String, SessionFile> bySession = new HashMap<>();
        for (SessionFile f : claude) {
            if (f.sessionId() != null) {
                bySession.merge(f.sessionId(), f, (a, b) -> a.live() ? a : b);
            }
        }
        for (RunRecords.Run r : runs.list()) {
            SessionFile f = r.sessionId() == null ? null : bySession.get(r.sessionId());
            String id = r.sessionId() != null ? r.sessionId() : r.id();
            if (!seen.add(id)) {
                continue;  // an older run of a session that was continued: the newest record stands for it
            }
            boolean live = RunRecords.RUNNING.equals(r.outcome());
            boolean transcript = r.sessionId() != null && index.containsKey(r.sessionId());
            Map<String, Object> s = base(id, "kitt", "claude", r.kind(), f == null ? null : f.cwd(), r.startedAt(),
                    r.endedAt(), live, live ? "running" : r.outcome(), transcript);
            s.put("mode", r.mode());
            s.put("conversation", r.conversation());
            s.put("limit_seconds", r.limitSeconds());
            s.put("summary", r.summary());
            s.put("prs", r.prs());
            out.add(s);
        }
    }

    private static void addClaude(List<Map<String, Object>> out, Set<String> seen, List<SessionFile> claude, Map<String, Path> index) {
        for (SessionFile f : claude) {
            if (f.sessionId() == null || !seen.add(f.sessionId())) {
                continue;
            }
            boolean transcript = index.containsKey(f.sessionId());
            Instant ended = f.live() ? null : f.updated() != null ? f.updated() : f.started();
            out.add(base(f.sessionId(), "claude", "claude", f.shownKind(), f.cwd(), f.started(), ended, f.live(),
                    f.live() ? f.statusOr("busy") : "finished", transcript));
        }
    }

    /** Sessions of which only the transcript is left, the newest {@link #FINISHED_OTHER_MAX} within the retention of the run records. */
    private void addFinished(List<Map<String, Object>> out, Set<String> seen, Map<String, Path> index) {
        Instant cutoff = clock.instant().minus(RunRecords.RETENTION);
        record Left(String id, Path file, Instant ended) {}
        index.entrySet().stream().filter(e -> !seen.contains(e.getKey()))
                .map(e -> new Left(e.getKey(), e.getValue(), Transcripts.mtime(e.getValue())))
                .filter(l -> l.ended().isAfter(cutoff))
                .sorted(Comparator.comparing(Left::ended).reversed()).limit(FINISHED_OTHER_MAX)
                .forEach(l -> {
                    Transcripts.Info i = transcripts.header(l.file());
                    out.add(base(l.id(), "claude", "claude", null, i.folder(), i.started(), l.ended(), false, "finished", true));
                });
    }

    /**
     * What stop and resume need to know about one session (H-040, {@link SessionControl}). {@code pid} and
     * {@code procStart} come from the session file (null for a run without one); {@code run} is the newest kitt run
     * record of the session, if kitt started it.
     */
    public record Target(String id, String source, String user, String kind, String folder, boolean live, Long pid,
                         String procStart, boolean transcript, RunRecords.Run run) {}

    /** The session with this id (a Claude session id, or the record id of a kitt run that has none); empty if unknown. */
    public Optional<Target> find(String id) {
        if (id == null || !ID.matcher(id).matches()) {
            return Optional.empty();
        }
        Map<String, Path> index = transcripts.index();
        boolean transcript = index.containsKey(id);
        RunRecords.Run run = runs.list().stream()
                .filter(r -> id.equals(r.sessionId()) || (r.sessionId() == null && id.equals(r.id()))).findFirst().orElse(null);
        SessionFile claude = claudeFiles.read().stream().filter(f -> id.equals(f.sessionId()))
                .reduce((a, b) -> a.live() ? a : b).orElse(null);
        if (run != null) {
            boolean live = RunRecords.RUNNING.equals(run.outcome());
            return Optional.of(new Target(id, "kitt", "claude", run.kind(), claude == null ? null : claude.cwd(), live,
                    claude == null || !claude.live() ? null : claude.pid(), claude == null ? null : claude.procStart(),
                    transcript, run));
        }
        if (claude != null) {
            return Optional.of(new Target(id, "claude", "claude", claude.shownKind(), claude.cwd(), claude.live(),
                    claude.live() ? claude.pid() : null, claude.procStart(), transcript, null));
        }
        SessionFile inbox = inboxFiles.read().stream().filter(f -> id.equals(f.sessionId())).findFirst().orElse(null);
        if (inbox != null) {
            return Optional.of(new Target(id, "inbox", "inbox", inbox.shownKind(), inbox.cwd(), inbox.live(), inbox.pid(),
                    inbox.procStart(), false, null));
        }
        if (transcript) {  // finished, with no session file: the folder is in the transcript
            return Optional.of(new Target(id, "claude", "claude", null, transcripts.header(index.get(id)).folder(), false, null, null, true, null));
        }
        return Optional.empty();
    }

    /** The transcript of a session as a list of {@code {role, time, text}} entries (the last 1000), scrubbed; empty if there is none. */
    public Optional<List<Map<String, Object>>> transcript(String id) {
        return transcripts.read(id);
    }

    private static Map<String, Object> base(String id, String source, String user, String kind, String folder,
                                            Instant started, Instant ended, boolean live, String status,
                                            boolean transcript) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("id", id);
        s.put("source", source);
        s.put("user", user);
        s.put("kind", kind);
        s.put("mode", null);
        s.put("conversation", null);
        s.put("folder", folder);
        s.put("started_at", started == null ? null : started.toString());
        s.put("ended_at", ended == null ? null : ended.toString());
        s.put("limit_seconds", null);
        s.put("live", live);
        s.put("status", status);
        s.put("summary", null);
        s.put("prs", List.of());
        s.put("transcript", transcript);
        boolean claude = "claude".equals(user);
        s.put("can_stop", claude && live);
        s.put("can_resume", claude && !live && transcript);
        return s;
    }
}
