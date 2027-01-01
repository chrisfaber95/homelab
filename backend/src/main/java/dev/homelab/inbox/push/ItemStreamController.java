package dev.homelab.inbox.push;

import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * {@code GET /api/stream/job/{name}}, {@code /draft/{id}}, {@code /run/{id}} and {@code /research}: the data of that page,
 * pushed ({@link ItemStreams}). Under {@code /api/}, so the front door's owner check covers them like the pages.
 */
@RestController
public class ItemStreamController {

    private final ItemStreams streams;

    public ItemStreamController(ItemStreams streams) {
        this.streams = streams;
    }

    @GetMapping("/api/stream/job/{name:[a-z0-9-]+}")
    public ResponseEntity<?> job(@PathVariable String name) {
        return answer(streams.open("job", name));
    }

    @GetMapping("/api/stream/{view:draft|run}/{id:\\d{1,18}}")
    public ResponseEntity<?> row(@PathVariable String view, @PathVariable String id) {
        return answer(streams.open(view, id));
    }

    @GetMapping("/api/stream/research")
    public ResponseEntity<?> research() {
        return answer(streams.open("research", ""));
    }

    private static ResponseEntity<?> answer(Optional<SseEmitter> stream) {
        if (stream.isEmpty()) {
            return ResponseEntity.status(404).header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .contentType(MediaType.APPLICATION_JSON).body(Map.of("error", "Not found."));
        }
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).body(stream.get());
    }
}
