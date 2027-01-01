package dev.homelab.inbox.push;

import dev.homelab.inbox.limit.ClaudeLimit;
import dev.homelab.inbox.read.Forge;
import dev.homelab.inbox.read.OverviewService;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * What the overview's stream carries: the live list, plus {@code usage_limit} and {@code forge} (null when it can't be
 * reached) for their cards, because a tab holds only one stream.
 */
@Component
class OverviewState {

    private final OverviewService overview;
    private final ClaudeLimit limit;
    private final Forge forge;

    OverviewState(OverviewService overview, ClaudeLimit limit, Forge forge) {
        this.overview = overview;
        this.limit = limit;
        this.forge = forge;
    }

    Map<String, Object> body() {
        Map<String, Object> body = new LinkedHashMap<>(overview.liveBody());
        body.put("usage_limit", limit.now().toMap());
        body.put("forge", forge.status().orElse(null));
        return body;
    }
}
