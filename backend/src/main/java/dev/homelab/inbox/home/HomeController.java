package dev.homelab.inbox.home;

import dev.homelab.inbox.home.HomeService.Result;
import dev.homelab.inbox.read.Settings;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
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
 *       whenever Home Assistant reports a change of a ticked item (its websocket, {@link HaEvents}; open only while
 *       someone listens, no polling).</li>
 *   <li>{@code GET /api/home/items?client=} edit mode: everything pickable by area, with the ticks and the missing items.</li>
 *   <li>{@code POST /api/home/pick} {@code {client, item, shown, card}}.</li>
 *   <li>{@code POST /api/home/action} {@code {client, item, action, value | rgb}}.</li>
 *   <li>{@code POST /api/home/switch} {@code {client, on}}: the runtime switch of a client's home control.</li>
 * </ul>
 */
@RestController
public class HomeController implements HomeFeed {

    private static final Logger LOG = LoggerFactory.getLogger(HomeController.class);

    private interface Sink {
        void send(Result state) throws IOException;
    }

    private record Listener(String client, Sink sink) {}

    private final HomeService service;
    private final JsonMapper json;
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final HaEvents events;
    private String last = "";

    @Autowired
    public HomeController(HomeService service, Settings settings, JsonMapper json, HomeStoreHolder store) {
        this(service, json, onChange -> new HaEvents(settings, json, id -> store.get().picked().containsKey(id), onChange));
    }

    /** {@code eventsFor} makes the source of changes from the callback to run on one (a fake in tests). */
    HomeController(HomeService service, JsonMapper json, Function<Runnable, HaEvents> eventsFor) {
        this.service = service;
        this.json = json;
        this.events = eventsFor.apply(() -> push(false));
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
        Runnable leave = join(client, r -> {
            if (r.status() != 200) {
                emitter.send(SseEmitter.event().name("error").data(json.writeValueAsString(r.body())));
                emitter.complete();
            } else {
                emitter.send(SseEmitter.event().name("state").data(json.writeValueAsString(r.body())));
            }
        });
        emitter.onCompletion(leave);
        emitter.onTimeout(leave);
        emitter.onError(e -> leave.run());
        return emitter;
    }

    @Override
    public Runnable listen(String client, Consumer<Result> sink) {
        return join(client, r -> sink.accept(r));
    }

    private synchronized Runnable join(String client, Sink sink) {
        // synchronized like push(): a change cannot slip in between the first state and the registration
        Result first = service.state(client);
        try {
            sink.send(first);
        } catch (IOException | IllegalStateException e) {
            return () -> { };
        }
        if (first.status() != 200) {
            return () -> { };
        }
        Listener l = new Listener(client, sink);
        listeners.add(l);
        events.start();
        return () -> left(l);
    }

    private void left(Listener l) {
        listeners.remove(l);
        if (listeners.isEmpty()) {
            events.stop();  // nobody listens: no websocket to Home Assistant either
        }
    }

    private void refreshSoon() {
        if (!listeners.isEmpty()) {
            push(true);
        }
    }

    /** Reads the state; sends it to every listener when it changed (or when {@code force}). */
    synchronized void push(boolean force) {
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
                    l.sink().send(new Result(200, service.state(l.client(), snapshot)));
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
        events.shutdown();
        listeners.clear();
    }
}
