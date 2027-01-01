package dev.homelab.inbox.forge;

import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.push.ChangeBus.Kind;
import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Forge's state and log as they are now, kept up to date over one connection for the whole backend. Every change goes on
 * the {@link ChangeBus}, from where the page's own streams take it further. The connection opens at the first question and
 * stays; when it is lost it is made again after 1 s, 2 s, 4 s ... up to 30 s, and until then forge counts as not reachable.
 */
public class ForgeFeed implements AutoCloseable {

    /** The key of forge's log on the bus. */
    public static final String LOG_KEY = "f1";

    /** How long it waits before it tries again, and for forge's last log line after a stop. */
    record Delays(Duration first, Duration most, Duration poll, Duration lastLine) {
        /** An older forge can't push, so it is asked; the stream is tried first each time. */
        static final Delays NORMAL = new Delays(
                Duration.ofSeconds(1), Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofSeconds(1));

        Duration after(int failures) {
            Duration wait = first.multipliedBy(1L << Math.min(failures, 10));
            return wait.compareTo(most) > 0 ? most : wait;
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(ForgeFeed.class);
    private static final long FIRST_ANSWER_SECONDS = 3;

    private final ForgeClient client;
    private final ChangeBus bus;
    private final Delays delays;
    private final ForgeLog log = new ForgeLog();
    private final CountDownLatch answered = new CountDownLatch(1);
    private final Object pause = new Object();
    private Thread thread;
    private boolean again;
    private int failures;
    private List<Object> lastWord;
    private volatile boolean closed;
    private volatile Map<String, Object> state;

    ForgeFeed(ForgeClient client, ChangeBus bus, Delays delays) {
        this.client = client;
        this.bus = bus;
        this.delays = delays;
    }

    /** The fields of forge's {@code /api/state}, or empty while forge can't be reached. */
    public Optional<Map<String, Object>> state() {
        start();
        return Optional.ofNullable(state);
    }

    /** At most {@code limit} log lines from number {@code from} on, or empty while forge can't be reached. */
    public Optional<ForgeLog.Part> log(long from, int limit) {
        return state().map(s -> log.since(from, limit));
    }

    /** Somebody just reached forge: don't wait for the next try. */
    public void retryNow() {
        synchronized (pause) {
            again = true;
            pause.notifyAll();
        }
    }

    @Override
    public void close() {
        closed = true;
        client.stop();
        retryNow();
    }

    /** Starts the connection at the first question, and lets that one wait for the answer. */
    private void start() {
        synchronized (this) {
            if (thread == null && !closed) {
                thread = new Thread(this::run, "forge-feed");
                thread.setDaemon(true);
                thread.start();
            }
        }
        try {
            answered.await(FIRST_ANSWER_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void run() {
        while (!closed) {
            Duration wait = round();
            answered.countDown();
            sleep(wait);
        }
    }

    /** One connection from start to end. Returns how long to wait before the next. */
    private Duration round() {
        try {
            client.follow(log.next(), this::event);
            LOG.info("forge: the stream ended");
        } catch (ForgeClient.NoStream e) {
            try {
                client.poll(log.next(), this::event);
                return delays.poll();
            } catch (IOException | RuntimeException failed) {
                LOG.debug("forge: {}", failed.toString());
            }
        } catch (IOException | RuntimeException e) {
            LOG.debug("forge: {}", e.toString());
        }
        if (state != null) {
            state = null;
            bus.publish(Kind.FORGE, "state");
        }
        return delays.after(failures++);
    }

    private void event(String name, Map<String, Object> data) {
        failures = 0;
        switch (name) {
            case "state" -> changed(data);
            case "change" -> {
                Map<String, Object> now = state == null ? new LinkedHashMap<>() : new LinkedHashMap<>(state);
                now.putAll(data);
                changed(now);
            }
            case "log" -> {
                if (data.get("lines") instanceof List<?> lines && data.get("from") instanceof Number from && !lines.isEmpty()) {
                    log.add(lines, from.longValue());
                    bus.publish(Kind.LOG, LOG_KEY);
                }
            }
            default -> { }  // something a newer forge tells
        }
    }

    private void changed(Map<String, Object> now) {
        state = now;
        bus.publish(Kind.FORGE, "state");
        answered.countDown();
        List<Object> word = word(now);
        if (lastWord != null && !lastWord.equals(word)) {
            // An open log is done when forge stops, also when no line follows. A line that does follow goes first.
            CompletableFuture.delayedExecutor(delays.lastLine().toMillis(), TimeUnit.MILLISECONDS)
                    .execute(() -> bus.publish(Kind.LOG, LOG_KEY));
        }
        lastWord = word;
    }

    /** What forge says about running or stopped, in the field it uses for that. */
    private static List<Object> word(Map<String, Object> state) {
        return Arrays.asList(state.get("running"), state.get("status"), state.get("state"));
    }

    private void sleep(Duration wait) {
        long until = System.nanoTime() + wait.toNanos();
        synchronized (pause) {
            try {
                for (long left = wait.toMillis(); left > 0 && !again && !closed; left = (until - System.nanoTime()) / 1_000_000) {
                    pause.wait(left);
                }
            } catch (InterruptedException e) {
                closed = true;
            }
            again = false;
        }
    }
}
