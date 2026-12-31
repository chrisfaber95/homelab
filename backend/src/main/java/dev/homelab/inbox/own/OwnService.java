package dev.homelab.inbox.own;

import dev.homelab.inbox.home.HomeAssistant;
import dev.homelab.inbox.home.HomeAssistant.Entity;
import dev.homelab.inbox.limit.ClaudeLimit;
import dev.homelab.inbox.limit.LimitState;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * What kitt's own actions need from the box (H-036), in one place for the homelab page and for kitt's door: the switch,
 * the setup values, the usage-limit status and, for the setup form, the entities Home Assistant offers for "Chris is home".
 */
public class OwnService {

    private final OwnSettings settings;
    private final ClaudeLimit limit;
    private final HomeAssistant ha;

    public OwnService(OwnSettings settings, ClaudeLimit limit, HomeAssistant ha) {
        this.settings = settings;
        this.limit = limit;
        this.ha = ha;
    }

    public OwnSettings settings() {
        return settings;
    }

    public Map<String, Object> limit() {
        return limit.now().toMap();
    }

    /** The same after one tiny Claude call when no recent answer says how it is. */
    public Map<String, Object> checkLimit() {
        return limit.check().toMap();
    }

    /**
     * Everything kitt reads: {@code enabled} (the switch), the setup ({@code presence_entities}, {@code dark},
     * {@code setup_done}) and {@code usage_limit}. {@code may_start_tasks} is false while the limit is reached;
     * an unknown limit does not stop a start, because the start is what finds out.
     */
    public Map<String, Object> state() {
        LimitState now = limit.now();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", settings.enabled());
        m.put("switch", settings.switchedOn());
        m.putAll(settings.setup());
        m.put("usage_limit", now.toMap());
        m.put("may_start_tasks", !now.reached());
        return m;
    }

    /** Validates and stores the given setup keys, and returns the new state. Throws {@link OwnSettings.Invalid}. */
    public Map<String, Object> apply(JsonNode body) {
        settings.apply(body);
        return state();
    }

    /** The entities that can say who is home, by name; empty with {@code reachable: false} when Home Assistant is down. */
    public Map<String, Object> candidates() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Entity> states;
        try {
            states = ha.states();
        } catch (HomeAssistant.Unreachable e) {
            out.put("reachable", false);
            out.put("entities", List.of());
            return out;
        }
        List<Map<String, Object>> list = new ArrayList<>();
        for (Entity e : states) {
            if (!OwnSettings.PRESENCE_KINDS.contains(e.kind()) || !presenceLike(e)) {
                continue;
            }
            JsonNode name = e.attributes() == null ? null : e.attributes().get("friendly_name");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", e.id());
            item.put("name", name != null && name.isString() ? name.stringValue() : e.id());
            item.put("kind", e.kind());
            item.put("state", e.state());
            list.add(item);
        }
        list.sort(Comparator.comparing((Map<String, Object> i) -> String.valueOf(i.get("kind")))
                .thenComparing(i -> String.valueOf(i.get("name")), String.CASE_INSENSITIVE_ORDER));
        out.put("reachable", true);
        out.put("entities", list);
        return out;
    }

    /** A binary sensor says who is home only when it is a presence or occupancy sensor; the other kinds always may. */
    private static boolean presenceLike(Entity e) {
        if (!e.kind().equals("binary_sensor")) {
            return true;
        }
        JsonNode dc = e.attributes() == null ? null : e.attributes().get("device_class");
        return dc != null && dc.isString() && List.of("presence", "occupancy").contains(dc.stringValue());
    }
}
