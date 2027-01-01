package dev.homelab.inbox.push;

import dev.homelab.inbox.read.Forge;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigInteger;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

/**
 * The push streams (H-031), all {@code GET} with {@code text/event-stream}. They sit under {@code /api/}, so the front door's
 * owner check (tailnet owner only, {@code FrontDoorFilter}) is the same check the pages and their JSON have: a caller who may
 * not open a page may not open its stream.
 * <ul>
 *   <li>{@code /api/stream/log/{key}}: lines of the log of a task ({@code t12}) or a job run ({@code r7}), or of forge ({@code f1}).</li>
 *   <li>{@code /api/stream/overview}, {@code /tasks}, {@code /jobs}, {@code /briefs}: the data of that page.</li>
 * </ul>
 * See {@code docs/dashboard.md} ("Push streams") and {@code backend/openapi.yaml}.
 */
@RestController
public class PushController {

    private static final Pattern LOG_KEY = Pattern.compile("([tr])([0-9]{1,18})");

    private final PushStreams streams;
    private final JsonMapper json;

    public PushController(PushStreams streams, JsonMapper json) {
        this.streams = streams;
        this.json = json;
    }

    private static final class Refused extends RuntimeException {
        final int status;

        Refused(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    @GetMapping(value = "/api/stream/log/{key}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter log(@PathVariable String key, HttpServletRequest request) {
        if (key.equals(Forge.LIVE_KEY)) {
            return streams.openLog('f', "1", resumeFrom(request));
        }
        Matcher m = LOG_KEY.matcher(key);
        if (!m.matches()) {
            throw new Refused(404, "Not found.");
        }
        return streams.openLog(m.group(1).charAt(0), m.group(2), resumeFrom(request));
    }

    @GetMapping(value = "/api/stream/{page:overview|tasks|jobs|briefs}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter page(@PathVariable String page) {
        return streams.openPage(page);
    }

    /** The id of the last event the client got ({@code Last-Event-ID}; {@code ?from=} for a client that cannot set it). */
    private static long resumeFrom(HttpServletRequest request) {
        String raw = request.getHeader("Last-Event-ID");
        if (raw == null || raw.isBlank()) {
            raw = request.getParameter("from");
        }
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        try {
            BigInteger n = new BigInteger(raw.strip());
            return n.signum() < 0 ? 0 : n.min(BigInteger.valueOf(Long.MAX_VALUE / 2)).longValue();
        } catch (NumberFormatException e) {
            throw new Refused(400, "Last-Event-ID must be a number");
        }
    }

    @ExceptionHandler(Refused.class)
    public ResponseEntity<String> refused(Refused e) {
        return ResponseEntity.status(e.status).header(HttpHeaders.CONTENT_TYPE, "application/json; charset=utf-8")
                .header(HttpHeaders.CACHE_CONTROL, "no-store").body(json.writeValueAsString(Map.of("error", e.getMessage())));
    }
}
