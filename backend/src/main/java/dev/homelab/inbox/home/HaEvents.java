package dev.homelab.inbox.home;

import dev.homelab.inbox.read.Settings;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Home Assistant's websocket API ({@code /api/websocket}): authenticates with the home token, subscribes to
 * {@code state_changed} and calls {@code onChange} (debounced) when an item {@code interesting} to us changed, so nothing
 * polls. It also calls it after every (re)connect and when the connection drops, so a listener re-reads the state and sees
 * what it missed or that Home Assistant is gone. While running it reconnects with a growing pause (2 s up to 30 s).
 * The token goes only into the auth message; it is never logged.
 */
public class HaEvents {

    private static final Logger LOG = LoggerFactory.getLogger(HaEvents.class);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    private final Settings settings;
    private final JsonMapper json;
    private final Predicate<String> interesting;
    private final Runnable onChange;
    private final long debounceMs;
    private final long firstRetryMs;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "home-events");
        t.setDaemon(true);
        return t;
    });
    private boolean running;
    private WebSocket socket;
    private long retryMs;
    private ScheduledFuture<?> pending;

    public HaEvents(Settings settings, JsonMapper json, Predicate<String> interesting, Runnable onChange) {
        this(settings, json, interesting, onChange, 100, 2000);
    }

    HaEvents(Settings settings, JsonMapper json, Predicate<String> interesting, Runnable onChange, long debounceMs, long firstRetryMs) {
        this.settings = settings;
        this.json = json;
        this.interesting = interesting;
        this.onChange = onChange;
        this.debounceMs = debounceMs;
        this.firstRetryMs = firstRetryMs;
        this.retryMs = firstRetryMs;
    }

    public synchronized void start() {
        if (!running) {
            running = true;
            retryMs = firstRetryMs;
            timer.execute(this::connect);
        }
    }

    public synchronized void stop() {
        running = false;
        if (socket != null) {
            socket.abort();
            socket = null;
        }
    }

    public void shutdown() {
        stop();
        timer.shutdownNow();
    }

    private synchronized boolean isRunning() {
        return running;
    }

    private void changed() {
        synchronized (this) {
            if (pending != null && !pending.isDone()) {
                return;
            }
            pending = timer.schedule(onChange, debounceMs, TimeUnit.MILLISECONDS);
        }
    }

    private void connect() {
        if (!isRunning()) {
            return;
        }
        String url = settings.homeUrl().replaceFirst("^http", "ws") + "/api/websocket";
        HTTP.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(3)).buildAsync(URI.create(url), new Listener())
                .whenComplete((ws, error) -> {
                    if (error != null) {
                        lost("Home Assistant's websocket is not reachable");
                    } else {
                        synchronized (this) {
                            if (running) {
                                socket = ws;
                            } else {
                                ws.abort();
                            }
                        }
                    }
                });
    }

    private void lost(String why) {
        synchronized (this) {
            socket = null;
            if (!running) {
                return;
            }
            long wait = retryMs;
            retryMs = Math.min(retryMs * 2, 30_000);
            LOG.info("home: {}; trying again in {} ms", why, wait);
            timer.schedule(this::connect, wait, TimeUnit.MILLISECONDS);
        }
        changed();  // the listeners look again: Home Assistant may be down
    }

    private class Listener implements WebSocket.Listener {
        private final StringBuilder text = new StringBuilder();

        @Override
        public void onOpen(WebSocket ws) {
            ws.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            text.append(data);
            if (last) {
                String message = text.toString();
                text.setLength(0);
                try {
                    handle(ws, json.readTree(message));
                } catch (RuntimeException e) {
                    LOG.warn("home: a websocket message could not be handled ({})", e.getClass().getSimpleName());
                }
            }
            ws.request(1);
            return null;
        }

        private void handle(WebSocket ws, JsonNode m) {
            switch (m.path("type").asString("")) {
                case "auth_required" -> {
                    try {
                        String token = Files.readString(settings.homeTokenFile()).strip();
                        ws.sendText(json.writeValueAsString(java.util.Map.of("type", "auth", "access_token", token)), true);
                    } catch (java.io.IOException e) {
                        ws.abort();
                        lost("the Home Assistant token file cannot be read");
                    }
                }
                case "auth_ok" -> {
                    synchronized (HaEvents.this) {
                        retryMs = firstRetryMs;
                    }
                    ws.sendText("{\"id\":1,\"type\":\"subscribe_events\",\"event_type\":\"state_changed\"}", true);
                    changed();  // read the state once more: events between the last read and now are lost
                }
                case "auth_invalid" -> {
                    ws.abort();
                    lost("Home Assistant refused the token");
                }
                case "event" -> {
                    String id = m.path("event").path("data").path("entity_id").asString("");
                    if (interesting.test(id)) {
                        changed();
                    }
                }
                default -> { }
            }
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            lost("Home Assistant closed the websocket");
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            lost("the websocket to Home Assistant failed");
        }
    }
}
