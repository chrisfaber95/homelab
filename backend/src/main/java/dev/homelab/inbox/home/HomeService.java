package dev.homelab.inbox.home;

import dev.homelab.inbox.home.HomeAssistant.Entity;
import dev.homelab.inbox.home.HomeAssistant.Unreachable;
import dev.homelab.inbox.home.HomeStore.Pick;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import tools.jackson.databind.JsonNode;

/**
 * The home module (H-019): the picked list, the state of the picked items and the few actions allowed on them. Every rule
 * is enforced here on every request: only ticked items, only the fixed set of actions, the client's home permission.
 * Locks, alarm panels, garage doors, covers and cameras are not in {@link #KINDS}, so they cannot be listed or ticked.
 */
public class HomeService {

    public static final List<String> KINDS = List.of("light", "switch", "scene", "automation", "sensor");
    public static final String CONTROL_OFF = "home control is off";
    static final String UNTICKED = "this item is not on the picked list";
    static final String UNREACHABLE = "Home Assistant is unreachable";
    private static final Set<String> COLOUR_MODES = Set.of("hs", "xy", "rgb", "rgbw", "rgbww");
    private static final Set<String> BRIGHTNESS_MODES = Set.of("brightness", "color_temp", "white", "hs", "xy", "rgb", "rgbw", "rgbww");
    private static final long AREA_TTL_MS = 60_000;

    /** An answer: an HTTP status and a body. */
    public record Result(int status, Map<String, Object> body) {}

    private final HomeAssistant ha;
    private final HomeStore store;
    private final HomePolicy policy;
    private final Clock clock;
    private Map<String, String> areas = Map.of();
    private long areasAt = Long.MIN_VALUE;

    public HomeService(HomeAssistant ha, HomeStore store, HomePolicy policy, Clock clock) {
        this.ha = ha;
        this.store = store;
        this.policy = policy;
        this.clock = clock;
    }

    private static Result error(int status, String text) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", text);
        return new Result(status, body);
    }

    private static Result refused(String text) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", text);
        body.put("refused", true);
        return new Result(403, body);
    }

    private synchronized Map<String, String> areas(boolean force) {
        long now = clock.millis();
        if (force || areasAt == Long.MIN_VALUE || now - areasAt > AREA_TTL_MS) {
            areas = ha.areas();
            areasAt = now;
        }
        return areas;
    }

    private static String name(Entity e) {
        String friendly = e.attributes().path("friendly_name").asString("");
        return friendly.isEmpty() ? e.id() : friendly;
    }

    static boolean available(Entity e) {
        return !e.state().equals("unavailable") && !e.state().equals("unknown");
    }

    private static Set<String> colourModes(Entity e) {
        Set<String> modes = new java.util.HashSet<>();
        for (JsonNode m : e.attributes().path("supported_color_modes")) {
            modes.add(m.asString(""));
        }
        return modes;
    }

    // --- state --------------------------------------------------------------------------------------------------------

    /**
     * The state of the ticked items, the same for every client: whether Home Assistant is reachable, the items (missing
     * ones are left out), how many ticked lights are on and which ticked devices are unavailable.
     */
    public Map<String, Object> snapshot() {
        Map<String, Pick> picked = store.picked();
        Map<String, Object> out = new LinkedHashMap<>();
        List<Entity> states;
        try {
            states = ha.states();
        } catch (Unreachable e) {
            out.put("reachable", false);
            out.put("lights_on", 0);
            out.put("unavailable", List.of());
            out.put("items", List.of());
            return out;
        }
        Map<String, String> area = areas(false);
        Map<String, Entity> byId = new LinkedHashMap<>();
        states.forEach(s -> byId.put(s.id(), s));
        List<Map<String, Object>> items = new ArrayList<>();
        List<String> unavailable = new ArrayList<>();
        int lightsOn = 0;
        for (var p : picked.entrySet()) {
            Entity e = byId.get(p.getKey());
            if (e == null || !KINDS.contains(e.kind())) {
                continue;  // missing items show in the edit listing only
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", e.id());
            item.put("name", name(e));
            item.put("kind", e.kind());
            item.put("area", area.getOrDefault(e.id(), ""));
            item.put("card", p.getValue().card());
            item.put("state", e.state());
            item.put("available", available(e));
            if (!available(e)) {
                unavailable.add(e.id());
            }
            if (e.kind().equals("light") || e.kind().equals("switch") || e.kind().equals("automation")) {
                item.put("on", e.state().equals("on"));
            }
            if (e.kind().equals("light")) {
                Set<String> modes = colourModes(e);
                item.put("supports_brightness", modes.stream().anyMatch(BRIGHTNESS_MODES::contains));
                item.put("supports_colour", modes.stream().anyMatch(COLOUR_MODES::contains));
                JsonNode b = e.attributes().path("brightness");
                item.put("brightness", b.isNumber() ? (int) Math.round(b.asDouble() * 100 / 255) : null);
                item.put("rgb", e.attributes().path("rgb_color").isArray() ? e.attributes().path("rgb_color") : null);
                if (e.state().equals("on")) {
                    lightsOn++;
                }
            }
            if (e.kind().equals("sensor")) {
                item.put("unit", e.attributes().path("unit_of_measurement").asString(""));
            }
            items.add(item);
        }
        out.put("reachable", true);
        out.put("lights_on", lightsOn);
        out.put("unavailable", unavailable);
        out.put("items", items);
        return out;
    }

    /** The snapshot for one client: with whether that client's controls are on. */
    public Map<String, Object> state(String client, Map<String, Object> snapshot) {
        Map<String, Object> out = new LinkedHashMap<>(snapshot);
        out.put("home_control", policy.homeControl(client));
        if (!policy.homeControl(client)) {
            out.put("home_control_message", CONTROL_OFF);
        }
        return out;
    }

    public Result state(String client) {
        if (!policy.known(client)) {
            return error(400, "unknown client");
        }
        return new Result(200, state(client, snapshot()));
    }

    // --- edit mode ----------------------------------------------------------------------------------------------------

    /** Everything Home Assistant knows of the five kinds, by area, with the ticks, and the ticked items it no longer knows. */
    public Result items(String client) {
        if (!policy.known(client)) {
            return error(400, "unknown client");
        }
        Map<String, Pick> picked = store.picked();
        List<Entity> states;
        try {
            states = ha.states();
        } catch (Unreachable e) {
            Map<String, Object> down = new LinkedHashMap<>(Map.of("reachable", false, "areas", List.of(), "missing", List.of()));
            down.put("clients", clientSwitches());
            return new Result(200, down);
        }
        Map<String, String> area = areas(true);
        Map<String, List<Map<String, Object>>> byArea = new TreeMap<>();
        Set<String> seen = new java.util.HashSet<>();
        for (Entity e : states) {
            if (!KINDS.contains(e.kind())) {
                continue;
            }
            seen.add(e.id());
            Pick p = picked.get(e.id());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", e.id());
            item.put("name", name(e));
            item.put("kind", e.kind());
            item.put("shown", p != null);
            item.put("card", p != null && p.card());
            byArea.computeIfAbsent(area.getOrDefault(e.id(), ""), k -> new ArrayList<>()).add(item);
        }
        List<Map<String, Object>> areaList = new ArrayList<>();
        byArea.forEach((k, v) -> {
            v.sort((a, b) -> String.valueOf(a.get("name")).compareToIgnoreCase(String.valueOf(b.get("name"))));
            areaList.add(new LinkedHashMap<>(Map.of("area", k, "items", v)));
        });
        List<Map<String, Object>> missing = new ArrayList<>();
        picked.forEach((id, p) -> {
            if (!seen.contains(id)) {
                missing.add(new LinkedHashMap<>(Map.of("id", id, "kind", id.substring(0, Math.max(0, id.indexOf('.'))),
                        "shown", true, "card", p.card(), "missing", true)));
            }
        });
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("reachable", true);
        body.put("areas", areaList);
        body.put("missing", missing);
        body.put("home_control", policy.homeControl(client));
        body.put("clients", clientSwitches());
        return new Result(200, body);
    }

    /** Per client (kitt, homelab, discord) the runtime switch and whether its home control is on, for the switches on the homelab page. */
    private Map<String, Object> clientSwitches() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String c : List.of("kitt", "homelab", "discord")) {
            if (policy.known(c)) {
                out.put(c, new LinkedHashMap<>(Map.of("switch", store.switchOn(c), "home_control", policy.homeControl(c))));
            }
        }
        return out;
    }

    /** Ticks or unticks an item. Only the five kinds, and only items Home Assistant knows (unticking always works). */
    public Result pick(String client, String id, boolean shown, boolean card) {
        if (!policy.known(client)) {
            return error(400, "unknown client");
        }
        if (id == null || id.indexOf('.') < 1) {
            return error(400, "item is required");
        }
        String kind = id.substring(0, id.indexOf('.'));
        if (!KINDS.contains(kind)) {
            return error(400, "this kind of item cannot be picked");
        }
        if (shown || card) {
            try {
                if (ha.states().stream().noneMatch(e -> e.id().equals(id))) {
                    return error(404, "Home Assistant does not know this item");
                }
            } catch (Unreachable e) {
                return error(502, UNREACHABLE);
            }
        }
        store.setPick(id, new Pick(shown || card, shown || card ? card : false));
        return new Result(200, new LinkedHashMap<>(Map.of("id", id, "shown", shown || card, "card", card)));
    }

    // --- actions ------------------------------------------------------------------------------------------------------

    /**
     * One action on one item from one client. {@code action} is on, off, brightness (value 0..100), colour (rgb
     * [r,g,b]), start, or run (automations). Refused ones are logged like the others.
     */
    public Result act(String client, String id, String action, JsonNode params) {
        String shownId = id == null ? "" : id;
        String shownAction = action == null ? "" : action;
        if (!policy.known(client)) {
            store.log(String.valueOf(client), shownId, shownAction, "refused: unknown client");
            return error(400, "unknown client");
        }
        if (!policy.homeControl(client)) {
            store.log(client, shownId, shownAction, "refused: " + CONTROL_OFF);
            return refused(CONTROL_OFF);
        }
        if (!store.picked().containsKey(shownId)) {
            store.log(client, shownId, shownAction, "refused: " + UNTICKED);
            return refused(UNTICKED);
        }
        String kind = shownId.substring(0, shownId.indexOf('.'));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("entity_id", shownId);
        String domain = kind;
        String service;
        switch (kind + ":" + shownAction) {
            case "light:on", "switch:on", "automation:on" -> service = "turn_on";
            case "light:off", "switch:off", "automation:off" -> service = "turn_off";
            case "scene:start" -> service = "turn_on";
            case "automation:run" -> service = "trigger";
            case "light:brightness" -> {
                JsonNode v = params == null ? null : params.get("value");
                if (v == null || !v.isInt() || v.asInt() < 0 || v.asInt() > 100) {
                    return refusedLogged(client, shownId, shownAction, "refused: brightness is a whole number from 0 to 100");
                }
                service = "turn_on";
                data.put("brightness_pct", v.asInt());
            }
            case "light:colour" -> {
                JsonNode rgb = params == null ? null : params.get("rgb");
                if (rgb == null || !rgb.isArray() || rgb.size() != 3
                        || !java.util.stream.StreamSupport.stream(rgb.spliterator(), false)
                                .allMatch(c -> c.isInt() && c.asInt() >= 0 && c.asInt() <= 255)) {
                    return refusedLogged(client, shownId, shownAction, "refused: colour is rgb [r, g, b] from 0 to 255");
                }
                service = "turn_on";
                data.put("rgb_color", List.of(rgb.get(0).asInt(), rgb.get(1).asInt(), rgb.get(2).asInt()));
            }
            default -> {
                return refusedLogged(client, shownId, shownAction, "refused: this action is not allowed on a " + kind);
            }
        }
        if (shownAction.equals("brightness") || shownAction.equals("colour")) {
            String why = unsupported(shownId, shownAction);
            if (why != null) {
                return refusedLogged(client, shownId, shownAction, "refused: " + why);
            }
        }
        try {
            ha.call(domain, service, data);
        } catch (Unreachable e) {
            store.log(client, shownId, shownAction, "failed: " + UNREACHABLE);
            return error(502, UNREACHABLE);
        }
        store.log(client, shownId, shownAction, "ok");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("item", shownId);
        body.put("action", shownAction);
        return new Result(200, body);
    }

    private Result refusedLogged(String client, String id, String action, String result) {
        store.log(client, id, action, result);
        return refused(result.substring("refused: ".length()));
    }

    /** Null when the light does what is asked; else why it cannot. Unreachable lets the call itself report it. */
    private String unsupported(String id, String action) {
        try {
            for (Entity e : ha.states()) {
                if (e.id().equals(id)) {
                    Set<String> modes = colourModes(e);
                    boolean ok = action.equals("colour")
                            ? modes.stream().anyMatch(COLOUR_MODES::contains)
                            : modes.stream().anyMatch(BRIGHTNESS_MODES::contains);
                    return ok ? null : "this light does not support " + action;
                }
            }
            return "Home Assistant does not know this item";
        } catch (Unreachable e) {
            return null;
        }
    }

    /** Turns one client's home control on or off at runtime (the switch on the homelab page). */
    public Result setSwitch(String client, boolean on) {
        if (!policy.known(client)) {
            return error(400, "unknown client");
        }
        store.setSwitch(client, on);
        store.log(client, "", "switch " + (on ? "on" : "off"), "ok");
        return new Result(200, new LinkedHashMap<>(Map.of("client", client, "on", on, "home_control", policy.homeControl(client))));
    }
}
