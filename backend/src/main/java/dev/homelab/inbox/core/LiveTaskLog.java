package dev.homelab.inbox.core;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.push.ChangeBus;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** {@code helpers.log_line}: one JSON line per line of text in {@code logs/<key>.log}; what looks like a secret is hidden. */
final class LiveTaskLog implements Effects.TaskLog {

    private static final Logger log = LoggerFactory.getLogger(LiveTaskLog.class);
    private static final int MAX_CHARS = 600;

    private final Path dir;
    private final ChangeBus changes;

    /** {@code changes}: where a written line says so (the push streams listen). */
    LiveTaskLog(Path dir, ChangeBus changes) {
        this.dir = dir;
        this.changes = changes;
    }

    @Override
    public void line(String key, String kind, String text) {
        String clean = ConversationStore.SECRET.matcher(String.valueOf(text)).replaceAll("[verborgen]");
        List<String> lines = "out".equals(kind) ? clean.lines().toList()
                : List.of(String.join(" ", clean.strip().split("\\s+")));
        StringBuilder b = new StringBuilder();
        for (String l : lines.isEmpty() ? List.of("") : lines) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("at", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString().replace("Z", "+00:00"));
            o.put("kind", kind);
            o.put("text", l.length() > MAX_CHARS ? l.substring(0, MAX_CHARS) : l);
            b.append(Gh.JSON.writeValueAsString(o)).append('\n');
        }
        try {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(key + ".log"), b.toString(), StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
            changes.publish(ChangeBus.Kind.LOG, key);
        } catch (IOException e) {
            log.warn("log {}: {}", key, e.toString());
        }
    }
}
