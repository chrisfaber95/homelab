package dev.homelab.inbox.door;

import dev.homelab.inbox.door.KittStreams.Out;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

/** One open stream of kitt: its frames and its end. Everything is written from the one sender thread of {@link KittStreams}. */
abstract class KittStream {

    /** What a snapshot holds at most of a long list. */
    static final int RECENT = 200;
    private static final Logger LOG = LoggerFactory.getLogger(KittStreams.class);

    /** What every stream needs: where its frames go, how they are written, and who is told when it ends. */
    record Wire(Out out, JsonMapper json, Consumer<KittStream> ended) {}

    private final String kind;
    private final Wire wire;
    private final AtomicBoolean closed = new AtomicBoolean();
    /** Set once the snapshot was sent: an update before it is skipped, the snapshot already holds it. */
    private volatile boolean ready;

    KittStream(String kind, Wire wire) {
        this.kind = kind;
        this.wire = wire;
    }

    final String kind() {
        return kind;
    }

    /** The stream is registered: send the first state from {@code sender}, and the changes after it. */
    abstract void begin(Executor sender);

    /** The stream ended: let go of what it listened to. */
    void release() {}

    final boolean closed() {
        return closed.get();
    }

    /** Whether a change may be sent: open, and the snapshot is out. */
    final boolean live() {
        return !closed.get() && ready;
    }

    /** Ends the stream; the second time nothing happens. */
    final void close() {
        if (closed.compareAndSet(false, true)) {
            wire.ended().accept(this);
            wire.out().end();
        }
    }

    final boolean write(String frame) {
        if (closed.get()) {
            return false;
        }
        try {
            wire.out().write(frame);
            return true;
        } catch (IOException | RuntimeException e) {
            close();  // the client is gone
            return false;
        }
    }

    final boolean event(String name, String id, Object data) {
        StringBuilder b = new StringBuilder("event: ").append(name).append('\n');
        if (id != null) {
            b.append("id: ").append(id).append('\n');
        }
        b.append("data: ").append(text(data)).append("\n\n");
        return write(b.toString());
    }

    final String text(Object data) {
        return wire.json().writeValueAsString(data);
    }

    /** Sends the first state; from then on changes go out. */
    final void first(Runnable snapshot) {
        guarded(() -> {
            snapshot.run();
            ready = true;
        });
    }

    /** A failure while sending ends the stream with an {@code error} event; the client connects again. */
    final void guarded(Runnable send) {
        try {
            send.run();
        } catch (RuntimeException e) {
            LOG.warn("kitt {} stream: {}", kind, e.toString());
            event("error", null, Map.of("error", "the stream could not be read; see the inbox journal"));
            close();
        }
    }
}
