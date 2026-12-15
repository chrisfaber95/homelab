package dev.homelab.inbox.sessions;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.RunRecords;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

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
    private static final Pattern SESSION_FILE = Pattern.compile("[0-9]+\\.json");
    private static final int FINISHED_OTHER_MAX = 100;
    private static final int TRANSCRIPT_ENTRIES = 1000;
    private static final int TRANSCRIPT_TEXT = 4000;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private record Info(String folder, Instant started) {}

    private record Cached(long mtime, Info info) {}

    /** A parsed session file. */
    private record File(long pid, String sessionId, String cwd, Instant started, Instant updated, String kind,
                        String entrypoint, String status, String procStart, boolean live) {}

    private final Path claudeSessions;
    private final Path inboxSessions;
    private final Path projects;
    private final RunRecords runs;
    private final Clock clock;
    private final Liveness liveness;
    private final Map<Path, Cached> headers = new ConcurrentHashMap<>();

    /**
     * @param claudeHome   home of user {@code claude}; its {@code .claude/sessions} and {@code .claude/projects} are read
     * @param inboxSessions the inbox's copied session folder ({@code /var/lib/inbox-sessions/sessions})
     */
    public Sessions(Path claudeHome, Path inboxSessions, RunRecords runs, Clock clock, Liveness liveness) {
        this.claudeSessions = claudeHome.resolve(".claude").resolve("sessions");
        this.inboxSessions = inboxSessions;
        this.projects = claudeHome.resolve(".claude").resolve("projects");
        this.runs = runs;
        this.clock = clock;
        this.liveness = liveness;
    }

    /** All sessions: live ones first, then finished ones, newest first. */
    public List<Map<String, Object>> list() {
        Map<String, Path> transcripts = transcriptIndex();
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        List<File> claude = files(claudeSessions);
        Map<String, File> bySession = new HashMap<>();
        for (File f : claude) {
            if (f.sessionId() != null) {
                bySession.merge(f.sessionId(), f, (a, b) -> a.live() ? a : b);
            }
        }
        for (RunRecords.Run r : runs.list()) {
            File f = r.sessionId() == null ? null : bySession.get(r.sessionId());
            String id = r.sessionId() != null ? r.sessionId() : r.id();
            if (!seen.add(id)) {
                continue;  // an older run of a session that was continued: the newest record stands for it
            }
            boolean live = RunRecords.RUNNING.equals(r.outcome());
            boolean transcript = r.sessionId() != null && transcripts.containsKey(r.sessionId());
            Map<String, Object> s = base(id, "kitt", "claude", r.kind(), f == null ? null : f.cwd(), r.startedAt(),
                    r.endedAt(), live, live ? "running" : r.outcome(), transcript);
            s.put("mode", r.mode());
            s.put("conversation", r.conversation());
            s.put("limit_seconds", r.limitSeconds());
            s.put("summary", r.summary());
            s.put("prs", r.prs());
            out.add(s);
        }
        for (File f : claude) {
            if (f.sessionId() == null || !seen.add(f.sessionId())) {
                continue;
            }
            boolean transcript = transcripts.containsKey(f.sessionId());
            Instant ended = f.live() ? null : f.updated() != null ? f.updated() : f.started();
            out.add(base(f.sessionId(), "claude", "claude", kind(f), f.cwd(), f.started(), ended, f.live(),
                    f.live() ? orElse(f.status(), "busy") : "finished", transcript));
        }
        for (File f : files(inboxSessions)) {
            if (f.live() && f.sessionId() != null && seen.add(f.sessionId())) {
                out.add(base(f.sessionId(), "inbox", "inbox", kind(f), f.cwd(), f.started(), null, true,
                        orElse(f.status(), "busy"), false));
            }
        }
        Instant cutoff = clock.instant().minus(RunRecords.RETENTION);
        List<Map<String, Object>> others = new ArrayList<>();
        transcripts.entrySet().stream().filter(e -> !seen.contains(e.getKey())).map(e -> Map.entry(e.getKey(), e.getValue()))
                .map(e -> new Object[] {e.getKey(), e.getValue(), mtime(e.getValue())})
                .filter(a -> ((Instant) a[2]).isAfter(cutoff))
                .sorted(Comparator.comparing((Object[] a) -> (Instant) a[2]).reversed()).limit(FINISHED_OTHER_MAX)
                .forEach(a -> {
                    Info i = header((Path) a[1]);
                    others.add(base((String) a[0], "claude", "claude", null, i.folder(), i.started(), (Instant) a[2],
                            false, "finished", true));
                });
        out.addAll(others);
        out.sort(Comparator.comparing((Map<String, Object> m) -> !Boolean.TRUE.equals(m.get("live")))
                .thenComparing(m -> {
                    Object when = m.get("ended_at") != null ? m.get("ended_at") : m.get("started_at");
                    return when == null ? "" : when.toString();
                }, Comparator.reverseOrder()));
        return out;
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
        boolean transcript = transcriptIndex().containsKey(id);
        RunRecords.Run run = runs.list().stream()
                .filter(r -> id.equals(r.sessionId()) || (r.sessionId() == null && id.equals(r.id()))).findFirst().orElse(null);
        File claude = files(claudeSessions).stream().filter(f -> id.equals(f.sessionId()))
                .reduce((a, b) -> a.live() ? a : b).orElse(null);
        if (run != null) {
            boolean live = RunRecords.RUNNING.equals(run.outcome());
            return Optional.of(new Target(id, "kitt", "claude", run.kind(), claude == null ? null : claude.cwd(), live,
                    claude == null || !claude.live() ? null : claude.pid(), claude == null ? null : procStart(claude),
                    transcript, run));
        }
        if (claude != null) {
            return Optional.of(new Target(id, "claude", "claude", kind(claude), claude.cwd(), claude.live(),
                    claude.live() ? claude.pid() : null, procStart(claude), transcript, null));
        }
        File inbox = files(inboxSessions).stream().filter(f -> id.equals(f.sessionId())).findFirst().orElse(null);
        if (inbox != null) {
            return Optional.of(new Target(id, "inbox", "inbox", kind(inbox), inbox.cwd(), inbox.live(), inbox.pid(),
                    procStart(inbox), false, null));
        }
        if (transcript) {  // finished, with no session file: the folder is in the transcript
            Path file = transcriptIndex().get(id);
            return Optional.of(new Target(id, "claude", "claude", null, header(file).folder(), false, null, null, true, null));
        }
        return Optional.empty();
    }

    private static String procStart(File f) {
        return f.procStart();
    }

    /** The transcript of a session as a list of {@code {role, time, text}} entries (the last 1000), scrubbed; empty if there is none. */
    public Optional<List<Map<String, Object>>> transcript(String id) {
        if (id == null || !ID.matcher(id).matches()) {
            return Optional.empty();
        }
        Path file = transcriptIndex().get(id);
        if (file == null) {
            return Optional.empty();
        }
        Deque<Map<String, Object>> entries = new ArrayDeque<>();
        try (BufferedReader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = in.readLine()) != null) {
                Map<String, Object> e = entry(line);
                if (e != null) {
                    entries.addLast(e);
                    if (entries.size() > TRANSCRIPT_ENTRIES) {
                        entries.removeFirst();
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
        return Optional.of(new ArrayList<>(entries));
    }

    // --- building blocks ----------------------------------------------------------------------------------------------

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

    private static String orElse(String v, String d) {
        return v == null || v.isEmpty() ? d : v;
    }

    /** Interactive only for a session a person works in; an SDK or print run is background. */
    private static String kind(File f) {
        boolean sdk = f.entrypoint() != null && f.entrypoint().startsWith("sdk");
        return "interactive".equals(f.kind()) && !sdk ? "interactive" : "background";
    }

    private List<File> files(Path dir) {
        List<File> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir)) {
            for (Path p : s) {
                if (!SESSION_FILE.matcher(p.getFileName().toString()).matches()) {
                    continue;  // also never the <pid>.<hash>.key files
                }
                File f = parse(p);
                if (f != null) {
                    out.add(f);
                }
            }
        } catch (IOException e) {
            // an unreadable folder shows no sessions
        }
        return out;
    }

    private File parse(Path p) {
        try {
            JsonNode n = JSON.readTree(Files.readString(p, StandardCharsets.UTF_8));
            long pid = n.path("pid").asLong(-1);
            if (pid < 0) {
                return null;
            }
            String sid = n.path("sessionId").asString("");
            String procStart = n.path("procStart").asString("");
            Instant started = n.has("startedAt") ? Instant.ofEpochMilli(n.path("startedAt").asLong()) : null;
            Instant updated = n.has("updatedAt") ? Instant.ofEpochMilli(n.path("updatedAt").asLong()) : mtime(p);
            return new File(pid, ID.matcher(sid).matches() ? sid : null, n.path("cwd").asString(null), started, updated,
                    n.path("kind").asString(null), n.path("entrypoint").asString(null), n.path("status").asString(null),
                    procStart.isEmpty() ? null : procStart, liveness.alive(pid, procStart));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static Instant mtime(Path p) {
        try {
            return Files.getLastModifiedTime(p).toInstant();
        } catch (IOException e) {
            return Instant.EPOCH;
        }
    }

    /** session id to transcript file, over every folder of {@code projects}. */
    private Map<String, Path> transcriptIndex() {
        Map<String, Path> out = new HashMap<>();
        if (!Files.isDirectory(projects)) {
            return out;
        }
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(projects)) {
            for (Path d : dirs) {
                if (!Files.isDirectory(d)) {
                    continue;
                }
                try (DirectoryStream<Path> fs = Files.newDirectoryStream(d, "*.jsonl")) {
                    for (Path f : fs) {
                        String name = f.getFileName().toString();
                        String id = name.substring(0, name.length() - ".jsonl".length());
                        if (ID.matcher(id).matches()) {
                            out.put(id, f);
                        }
                    }
                } catch (IOException e) {
                    // one unreadable folder
                }
            }
        } catch (IOException e) {
            // not readable from here: no transcripts
        }
        return out;
    }

    /** Folder and start of a finished session from the first lines of its transcript; cached while the file is unchanged. */
    private Info header(Path file) {
        long m = mtime(file).toEpochMilli();
        Cached c = headers.get(file);
        if (c != null && c.mtime() == m) {
            return c.info();
        }
        String folder = null;
        Instant started = null;
        try (BufferedReader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            for (int i = 0; i < 50 && (line = in.readLine()) != null && (folder == null || started == null); i++) {
                if (line.length() > 200_000) {
                    continue;
                }
                JsonNode n = JSON.readTree(line);
                if (folder == null && n.hasNonNull("cwd")) {
                    folder = n.path("cwd").asString();
                }
                if (started == null && n.hasNonNull("timestamp")) {
                    try {
                        started = Instant.parse(n.path("timestamp").asString());
                    } catch (RuntimeException e) {
                        // not a time
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            // what was read is kept
        }
        Info info = new Info(folder, started);
        headers.put(file, new Cached(m, info));
        return info;
    }

    private static Map<String, Object> entry(String line) {
        JsonNode n = JSON.readTree(line);
        String type = n.path("type").asString("");
        if (!type.equals("user") && !type.equals("assistant")) {
            return null;
        }
        JsonNode content = n.path("message").path("content");
        List<String> parts = new ArrayList<>();
        String role = type;
        if (content.isString()) {
            parts.add(content.asString());
        } else if (content.isArray()) {
            for (JsonNode b : content) {
                switch (b.path("type").asString("")) {
                    case "text" -> parts.add(b.path("text").asString(""));
                    case "tool_use" -> {
                        role = "tool";
                        parts.add(b.path("name").asString("tool") + " " + b.path("input").toString());
                    }
                    case "tool_result" -> {
                        role = "tool";
                        JsonNode r = b.path("content");
                        parts.add(r.isString() ? r.asString() : r.toString());
                    }
                    default -> { }
                }
            }
        }
        String text = String.join("\n", parts).strip();
        if (text.isEmpty()) {
            return null;
        }
        text = ConversationStore.scrub(text);
        if (text.length() > TRANSCRIPT_TEXT) {
            text = text.substring(0, TRANSCRIPT_TEXT) + "…";
        }
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("role", role);
        e.put("time", n.hasNonNull("timestamp") ? n.path("timestamp").asString() : null);
        e.put("text", text);
        return e;
    }
}
