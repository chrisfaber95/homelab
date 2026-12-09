package dev.homelab.inbox.own;

import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * The homelab page's side of kitt's own actions (H-036; docs/dashboard.md). Who may reach it is the front door's job
 * (tailnet owner check, CSRF). The switch itself is turned on and off with the other switches
 * ({@code POST /discord/kitt_acts/on|off}).
 * <ul>
 *   <li>{@code GET /api/own} the switch, the setup values and the usage-limit status.</li>
 *   <li>{@code GET /api/own/candidates} what Home Assistant offers for "Chris is home".</li>
 *   <li>{@code POST /api/own/setup} {@code {presence_entities?, dark_mode?, dark_time?}}.</li>
 * </ul>
 */
@RestController
public class OwnController {

    private final OwnService own;

    public OwnController(OwnService own) {
        this.own = own;
    }

    private static ResponseEntity<Object> ok(Object body) {
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(body);
    }

    @GetMapping("/api/own")
    public ResponseEntity<Object> state() {
        return ok(own.state());
    }

    @GetMapping("/api/own/candidates")
    public ResponseEntity<Object> candidates() {
        return ok(own.candidates());
    }

    @PostMapping("/api/own/setup")
    public ResponseEntity<Object> setup(@RequestBody JsonNode body) {
        try {
            return ok(own.apply(body));
        } catch (OwnSettings.Invalid e) {
            return ResponseEntity.badRequest().header("Cache-Control", "no-store").body(Map.of("error", e.getMessage()));
        }
    }
}
