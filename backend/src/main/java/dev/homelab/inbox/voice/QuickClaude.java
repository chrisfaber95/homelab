package dev.homelab.inbox.voice;

import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.core.Effects.RouteClaude;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Kitt's short questions to Claude, without tools. The runner reads its prompt from {@code share/r<id>}; the ids count up
 * from {@link #FIRST_ID}, far above the task numbers, so they do not meet a router run's folder.
 */
final class QuickClaude {

    private static final int FIRST_ID = 900_000;
    private static final int ID_SPAN = 99_999;
    private static final Logger LOG = LoggerFactory.getLogger(QuickClaude.class);

    private final RouteClaude claude;
    private final AtomicInteger next = new AtomicInteger();

    QuickClaude(RouteClaude claude) {
        this.claude = claude;
    }

    long nextId() {
        return FIRST_ID + Math.floorMod(next.getAndIncrement(), ID_SPAN);
    }

    /** Claude's words, or null when it gave none; {@code what} names the question in the log. */
    String ask(long id, String what, String system, String prompt) {
        RouteAnswer a;
        try {
            a = claude.answer(id, system, prompt);  // ANSWER_MODEL: quick
        } catch (RuntimeException e) {
            LOG.warn("kitt {} {}: the Claude call failed: {}", what, id, e.toString());
            return null;
        }
        if (a == null || a.error() || a.text() == null || a.text().isBlank()) {
            LOG.warn("kitt {} {}: Claude gave no answer ({})", what, id, a == null ? "null" : a.stderr());
            return null;
        }
        return a.text().strip();
    }
}
