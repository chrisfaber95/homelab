package dev.homelab.inbox.door;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.frontdoor.FrontDoorFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigInteger;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code GET /api/chat/stream} (H-031): the push stream of conversation entries for a chat client. Like
 * {@code /api/chat/entries}, it is reached only through {@link ChatEntriesFilter} (loopback, the client's bearer token); the
 * client it names in {@code X-Inbox-Client} is trusted only on a request that passed the filter. The client needs the
 * {@code read} permission. See {@link ChatStreams} and {@code backend/openapi.yaml}.
 */
@RestController
public class ChatStreamController {

    public static final String PATH = "/api/chat/stream";

    private final ChatStreams streams;
    private final ConversationStore store;
    private final JsonMapper json;
    private final boolean frontDoor;

    public ChatStreamController(ChatStreams streams, ConversationStore store, JsonMapper json,
                                @Value("${inbox.front-door.enabled:false}") boolean frontDoor) {
        this.streams = streams;
        this.store = store;
        this.json = json;
        this.frontDoor = frontDoor;
    }

    @GetMapping(value = PATH, produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> stream(@RequestHeader(value = ChatEntriesFilter.CLIENT_HEADER, required = false) String client,
                                    HttpServletRequest in) {
        if (frontDoor && in.getAttribute(FrontDoorFilter.DOOR_PASSED) == null) {
            return error(403, "loopback only");
        }
        if (client == null || client.isBlank()) {
            return error(401, "unknown client or token");
        }
        Long after;
        try {
            after = cursor(in);
        } catch (NumberFormatException e) {
            return error(400, "Last-Event-ID and after are numbers");
        }
        String off = store.switchedOff(client, null);
        if (off != null) {
            return error(403, "refused: " + off);
        }
        if (!store.allowed(client, "read")) {
            return error(403, "refused: no permission 'read'");
        }
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                .header(HttpHeaders.CACHE_CONTROL, "no-store").body(streams.open(client, after));
    }

    /** The id of the last entry the client relayed: {@code Last-Event-ID}, or {@code ?after=}; null on a first connect. */
    private static Long cursor(HttpServletRequest request) {
        String raw = request.getHeader("Last-Event-ID");
        if (raw == null || raw.isBlank()) {
            raw = request.getParameter("after");
        }
        if (raw == null || raw.isBlank()) {
            return null;
        }
        BigInteger n = new BigInteger(raw.strip());
        return n.signum() < 0 ? 0 : n.min(BigInteger.valueOf(Long.MAX_VALUE / 2)).longValue();
    }

    private ResponseEntity<String> error(int status, String message) {
        return ResponseEntity.status(status).header(HttpHeaders.CONTENT_TYPE, "application/json; charset=utf-8")
                .header(HttpHeaders.CACHE_CONTROL, "no-store").body(json.writeValueAsString(Map.of("error", message)));
    }
}
