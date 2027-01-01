package dev.homelab.inbox.sessions;

import dev.homelab.inbox.sessions.Sessions.Target;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

/** The audit file of {@link SessionControl}: one JSON object per line for every call, a refused one included. */
public final class SessionAudit {

    private static final Logger LOG = LoggerFactory.getLogger(SessionControl.class);

    private final Path file;
    private final Clock clock;
    private final JsonMapper json = JsonMapper.builder().build();

    public SessionAudit(Path file, Clock clock) {
        this.file = file;
        this.clock = clock;
    }

    /** {@code caller} is null without an identity, {@code t} when the session was not looked up, {@code detail} when it went well. */
    void write(SessionControl.Caller caller, String action, String id, Target t, String result, String detail) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("at", clock.instant().toString());
        line.put("who", caller == null ? "unknown" : caller.label());
        line.put("action", action);
        line.put("session", id == null ? "" : id.length() > 64 ? id.substring(0, 64) : id);
        line.put("result", result);
        if (t != null) {
            line.put("user", t.user());
            line.put("folder", t.folder());
        }
        if (detail != null) {
            line.put("detail", detail);
        }
        append(line);
    }

    private synchronized void append(Map<String, Object> line) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, json.writeValueAsString(line) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException e) {
            LOG.warn("session audit line not written: {} ({})", e.toString(), line);
        }
        LOG.info("session control: {}", line);
    }
}
