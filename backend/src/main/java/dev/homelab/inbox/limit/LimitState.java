package dev.homelab.inbox.limit;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What the box knows about Chris's Claude usage limit at one moment (HL-7).
 *
 * @param resetsAt when the limit lifts, as Claude said it; null when it gave no time (or the limit is not reached)
 * @param since    when the limit was hit, or when Claude last answered; null when unknown
 * @param source   which kind of Claude run said so, for example {@code inbox task}; null when unknown
 */
public record LimitState(Kind kind, Instant resetsAt, Instant since, String source) {

    /** {@code UNKNOWN}: no Claude run said anything recently. It never reads as "not reached". */
    public enum Kind { REACHED, NOT_REACHED, UNKNOWN }

    public static final LimitState UNKNOWN = new LimitState(Kind.UNKNOWN, null, null, null);

    public boolean reached() {
        return kind == Kind.REACHED;
    }

    /** The JSON of every route that gives the limit. {@code reached} is null, not false, when it is unknown. */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("state", kind.name().toLowerCase(java.util.Locale.ROOT));
        m.put("reached", kind == Kind.UNKNOWN ? null : reached());
        m.put("known", kind != Kind.UNKNOWN);
        m.put("resets_at", resetsAt == null ? null : resetsAt.toString());
        m.put("since", since == null ? null : since.toString());
        m.put("source", source);
        return m;
    }
}
