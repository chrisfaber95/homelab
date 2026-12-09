package dev.homelab.inbox.own;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Whether Chris's own Claude usage limit is reached (H-036), as the router learned it (docs/router.md, "Usage limit").
 * Kitt starts no task by itself while it is. Only the subscription is involved: no API key is read or sent.
 */
public interface ClaudeLimit {

    /** {@code reached}, {@code resets_at} (ISO time or null when unknown), {@code since}, and {@code known}: false when the router could not be asked. */
    Map<String, Object> status(boolean check);

    /** The answer when the router cannot be asked: not reached as far as anyone knows, marked {@code known: false}. */
    static Map<String, Object> unknown(String why) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("reached", false);
        m.put("resets_at", null);
        m.put("since", null);
        m.put("known", false);
        m.put("error", why);
        return m;
    }
}
