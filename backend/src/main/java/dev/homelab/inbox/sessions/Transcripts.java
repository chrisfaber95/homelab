package dev.homelab.inbox.sessions;

import dev.homelab.inbox.conversation.ConversationStore;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The transcripts of the sessions, {@code <projects>/<folder>/<session id>.jsonl}. Only the first lines of a file are cached. */
final class Transcripts {

    private static final int TRANSCRIPT_ENTRIES = 1000;
    private static final int TRANSCRIPT_TEXT = 4000;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Where a session ran and when it started. */
    record Info(String folder, Instant started) {}

    private record Cached(long mtime, Info info) {}

    private final Path projects;
    private final Map<Path, Cached> headers = new ConcurrentHashMap<>();

    Transcripts(Path projects) {
        this.projects = projects;
    }

    /** session id to transcript file, over every folder of {@code projects}. */
    Map<String, Path> index() {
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
                        if (Sessions.ID.matcher(id).matches()) {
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

    /** The transcript of a session as a list of {@code {role, time, text}} entries (the last 1000), scrubbed; empty if there is none. */
    Optional<List<Map<String, Object>>> read(String id) {
        if (id == null || !Sessions.ID.matcher(id).matches()) {
            return Optional.empty();
        }
        Path file = index().get(id);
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

    /** Folder and start of a finished session from the first lines of its transcript; cached while the file is unchanged. */
    Info header(Path file) {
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

    static Instant mtime(Path p) {
        try {
            return Files.getLastModifiedTime(p).toInstant();
        } catch (IOException e) {
            return Instant.EPOCH;
        }
    }
}
