package dev.homelab.inbox.announce;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Which kitt tabs have an announcement stream open (H-035). A stream is open from the moment its response starts until the
 * connection ends; a closed tab is noticed at the next heartbeat (10 s), so for up to that long a tab that is gone still
 * counts as open and an announcement in that gap goes to kitt, not to Discord (it is in the conversation either way).
 */
public class Presence {

    private final Map<String, Long> open = new LinkedHashMap<>();
    private long seq;

    /** Registers a stream; its token is what {@link #closed} and the speaker choice use. */
    public synchronized String opened() {
        String token = "s" + (++seq);
        open.put(token, seq);
        return token;
    }

    /** Returns true when this was the last open stream. */
    public synchronized boolean closed(String token) {
        return open.remove(token) != null && open.isEmpty();
    }

    public synchronized int count() {
        return open.size();
    }

    /** The stream opened last: the one that speaks, so several tabs never speak the same line. Null when none is open. */
    public synchronized String speaker() {
        List<String> tokens = new ArrayList<>(open.keySet());
        return tokens.isEmpty() ? null : tokens.get(tokens.size() - 1);
    }
}
