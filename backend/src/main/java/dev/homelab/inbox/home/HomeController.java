package dev.homelab.inbox.home;

import dev.homelab.inbox.home.HomeService.Result;
import dev.homelab.inbox.read.Settings;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The home API (H-019), served by the existing backend on its existing port: no new listening port. Every request names its
 * client ({@code client}: kitt, homelab or discord) in the query or body; the permission of that client is checked here on
 * every call. Who may reach the backend at all is the front door's job (tailnet owner check, CSRF), as for every route.
 * <ul>
 *   <li>{@code GET /api/home/state?client=} the ticked items and the header (reachable, lights on, unavailable).</li>
 *   <li>{@code GET /api/home/events?client=} the same as server-sent events: one {@code state} event at once and one
 *       whenever something changes in Home Assistant (checked every {@code HOME_POLL_MS}, 1 s; only while someone listens).</li>
 *   <li>{@code GET /api/home/items?client=} edit mode: everything pickable by area, with the ticks and the missing items.</li>
 *   <li>{@code POST /api/home/pick} {@code {client, item, shown, card}}.</li>
 *   <li>{@code POST /api/home/action} {@code {client, item, action, value | rgb}}.</li>
 *   <li>{@code POST /api/home/switch} {@code {client, on}}: the runtime switch of a client's home control.</li>
 * </ul>
 */
@RestController
public class HomeController {

    private static final Logger LOG = LoggerFactory.getLogger(HomeController.class);

    private record Listener(String client, SseEmitter emitter) {}

    private final HomeService service;
    private final Settings settings;
    private final JsonMapper json;
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private ScheduledExecutorService poller;
    private String last = "";

    public HomeController(HomeService service, Settings settings, JsonMapper json) {
        this.service = service;
        this.settings = settings;
        this.json = json;
    }

    private ResponseEntity<Object> answer(Result r) {
        return ResponseEntity.status(r.status()).header("Cache-Control", "no-store").body(r.body());
    }

    @GetMapping("/api/home/state")
    public ResponseEntity<Object> state(@RequestParam(value = "client", defaultValue = "") String client) {
        return answer(service.state(client));
    }

    @GetMapping("/api/home/items")
    public ResponseEntity<Object> items(@RequestParam(value = "client", defaultValue = "") String client) {
        return answer(service.items(client));
    }

    @PostMapping("/api/home/pick")
    public ResponseEntity<Object> pick(@RequestBody JsonNode b) {
        return answer(service.pick(b.path("client").asString(""), b.path("item").asString(""),
                b.path("shown").asBoolean(false), b.path("card").asBoolean(false)));
    }

    @PostMapping("/api/home/action")
    public ResponseEntity<Object> action(@RequestBody JsonNode b) {
        Result r = service.act(b.path("client").asString(""), b.path("item").asString(""), b.path("action").asString(""), b);
        refreshSoon();
        return answer(r);
    }

    @PostMapping("/api/home/switch")
    public ResponseEntity<Object> switchControl(@RequestBody JsonNode b) {
        if (!b.path("on").isBoolean()) {
            return answer(new Result(400, Map.of("error", "bad request: {\"client\": ..., \"on\": true|false}")));
        }
        Result r = service.setSwitch(b.path("client").asString(""), b.get("on").booleanValue());
        refreshSoon();
        return answer(r);
    }

    @GetMapping(value = "/api/home/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@RequestParam(value = "client", defaultValue = "") String client) throws IOException {
        SseEmitter emitter = new SseEmitter(0L);
        Result first = service.state(client);
        if (first.status() != 200) {
            emitter.send(SseEmitter.event().name("error").data(json.writeValueAsString(first.body())));
            emitter.complete();
            return emitter;
        }
        Listener l = new Listener(client, emitter);
        emitter.onCompletion(() -> listeners.remove(l));
        emitter.onTimeout(() -> listeners.remove(l));
        emitter.onError(e -> listeners.remove(l));
        emitter.send(SseEmitter.event().name("state").data(json.writeValueAsString(first.body())));
        listeners.add(l);
        startPoller();
        return emitter;
    }

    private synchronized void startPoller() {
        if (poller == null) {
            poller = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "home-poller");
                t.setDaemon(true);
                return t;
            });
            poller.scheduleWithFixedDelay(() -> tick(false), settings.homePollMs(), settings.homePollMs(), TimeUnit.MILLISECONDS);
        }
    }

    private void refreshSoon() {
        if (poller != null && !listeners.isEmpty()) {
            poller.execute(() -> tick(true));
        }
    }

    /** Asks for the state; sends it to every listener when it changed (or when {@code force}). */
    synchronized void tick(boolean force) {
        if (listeners.isEmpty()) {
            return;
        }
        try {
            Map<String, Object> snapshot = service.snapshot();
            String now = json.writeValueAsString(snapshot);
            if (!force && now.equals(last)) {
                return;
            }
            last = now;
            for (Listener l : listeners) {
                try {
                    l.emitter().send(SseEmitter.event().name("state")
                            .data(json.writeValueAsString(service.state(l.client(), snapshot))));
                } catch (IOException | IllegalStateException e) {
                    listeners.remove(l);
                }
            }
        } catch (RuntimeException e) {
            LOG.warn("home: the state poll failed ({})", e.toString());
        }
    }

    @PreDestroy
    void stop() {
        if (poller != null) {
            poller.shutdownNow();
        }
        listeners.forEach(l -> l.emitter().complete());
    }
}
