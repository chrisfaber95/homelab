package dev.homelab.inbox.sessions;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The session files {@code <pid>.json} of one folder, read anew on every call. */
final class SessionFiles {

    private static final Pattern SESSION_FILE = Pattern.compile("[0-9]+\\.json");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** A parsed session file. */
    record SessionFile(long pid, String sessionId, String cwd, Instant started, Instant updated, String kind,
                       String entrypoint, String status, String procStart, boolean live) {

        /** Interactive only for a session a person works in; an SDK or print run is background. */
        String shownKind() {
            boolean sdk = entrypoint != null && entrypoint.startsWith("sdk");
            return "interactive".equals(kind) && !sdk ? "interactive" : "background";
        }

        String statusOr(String fallback) {
            return status == null || status.isEmpty() ? fallback : status;
        }
    }

    private final Path dir;
    private final Sessions.Liveness liveness;

    SessionFiles(Path dir, Sessions.Liveness liveness) {
        this.dir = dir;
        this.liveness = liveness;
    }

    List<SessionFile> read() {
        List<SessionFile> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir)) {
            for (Path p : s) {
                if (!SESSION_FILE.matcher(p.getFileName().toString()).matches()) {
                    continue;  // also never the <pid>.<hash>.key files
                }
                SessionFile f = parse(p);
                if (f != null) {
                    out.add(f);
                }
            }
        } catch (IOException e) {
            // an unreadable folder shows no sessions
        }
        return out;
    }

    private SessionFile parse(Path p) {
        try {
            JsonNode n = JSON.readTree(Files.readString(p, StandardCharsets.UTF_8));
            long pid = n.path("pid").asLong(-1);
            if (pid < 0) {
                return null;
            }
            String sid = n.path("sessionId").asString("");
            String procStart = n.path("procStart").asString("");
            Instant started = n.has("startedAt") ? Instant.ofEpochMilli(n.path("startedAt").asLong()) : null;
            Instant updated = n.has("updatedAt") ? Instant.ofEpochMilli(n.path("updatedAt").asLong()) : Transcripts.mtime(p);
            return new SessionFile(pid, Sessions.ID.matcher(sid).matches() ? sid : null, n.path("cwd").asString(null), started, updated,
                    n.path("kind").asString(null), n.path("entrypoint").asString(null), n.path("status").asString(null),
                    procStart.isEmpty() ? null : procStart, liveness.alive(pid, procStart));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
