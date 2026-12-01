package dev.homelab.inbox.home;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turns a plain chat message into at most one allowed home action (H-019, docs/conversation.md). The local model reads the
 * message with the ticked items as its only choices and answers JSON: a command, "ask" or "none". Nothing the model says
 * is trusted: the item must be a ticked one, the action one of the fixed set for that kind, the value in range, and the
 * colour a name from {@link #COLOURS}. Anything that does not hold becomes "ask" or "not a home command", never an action.
 * The action itself goes through {@link HomeService#act}, which checks the picked list and the client's permission again
 * and logs it. Only {@link LocalModel} interprets; there is no other way out of this class.
 */
public class HomeIntent {

    /** What came of a message. */
    public enum Kind {
        /** Not a home command: the caller answers from private search. */
        NOT_HOME,
        /** The local model is unavailable: the caller says so and still answers from private search. */
        MODEL_DOWN,
        /** One action was tried; the reply says what was done (or why not). */
        DONE,
        /** Unclear or more than one item matches: the reply asks which, nothing changed. */
        ASK
    }

    public record Outcome(Kind kind, String reply) {
        /** The conversation answers this itself (no search). */
        public boolean handled() {
            return kind == Kind.DONE || kind == Kind.ASK;
        }
    }

    public static final String MODEL_DOWN_REPLY = "Home commands are off for now: the local model is not available. Nothing was changed.";

    static final Map<String, Set<String>> ACTIONS = Map.of(
            "light", Set.of("on", "off", "brightness", "colour"),
            "switch", Set.of("on", "off"),
            "scene", Set.of("start"),
            "automation", Set.of("on", "off", "run"));

    /** Colour names, English and Dutch, to rgb. The model names a colour, it never writes numbers. */
    static final Map<String, List<Integer>> COLOURS = Map.ofEntries(
            Map.entry("red", List.of(255, 0, 0)), Map.entry("rood", List.of(255, 0, 0)),
            Map.entry("green", List.of(0, 255, 0)), Map.entry("groen", List.of(0, 255, 0)),
            Map.entry("blue", List.of(0, 0, 255)), Map.entry("blauw", List.of(0, 0, 255)),
            Map.entry("yellow", List.of(255, 255, 0)), Map.entry("geel", List.of(255, 255, 0)),
            Map.entry("orange", List.of(255, 128, 0)), Map.entry("oranje", List.of(255, 128, 0)),
            Map.entry("purple", List.of(128, 0, 255)), Map.entry("paars", List.of(128, 0, 255)),
            Map.entry("pink", List.of(255, 105, 180)), Map.entry("roze", List.of(255, 105, 180)),
            Map.entry("cyan", List.of(0, 255, 255)), Map.entry("turquoise", List.of(0, 255, 255)),
            Map.entry("white", List.of(255, 255, 255)), Map.entry("wit", List.of(255, 255, 255)));

    private static final Logger LOG = LoggerFactory.getLogger(HomeIntent.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_MESSAGE = 500;

    static final String SYSTEM = """
            You turn one chat message into a home command, or decide it is not one. The message may be English or Dutch.
            You get a list of items (id, name, kind, area) and the message. Answer ONLY with one JSON object:
            {"result": "command" | "ask" | "none", "item": "<an id from the list>", "action": "on" | "off" | "brightness" | "colour" | "start" | "run", "value": <0 to 100>, "colour": "<colour name>", "candidates": ["<id>", ...]}
            Rules:
            - "command": the message clearly asks to change exactly one item in the list. "item" is that id; "action" is one of:
              light: on, off, brightness (also "value" 0 to 100), colour (also "colour", an English colour name);
              switch: on, off; scene: start; automation: on, off, run (run it once).
            - "ask": it is a home command but unclear, or it fits more than one item (for example "all lights", or two
              items with a similar name), or a value or colour is missing. Put the possible ids in "candidates". Never guess.
            - "none": anything else. A question, a statement or a request about something other than switching an item
              in the list is "none", even when it mentions lights, scenes or the home. Examples: "why did the lights brief
              get parked?", "what is the status of the home card?", "welke lamp is stuk?".
            - Only use ids from the list. Never invent an item, an action or a value.
            Examples (items: light.desk "Desk lamp", light.sofa "Sofa lamp", scene.movie "Movie", automation.night "Night mode"):
            "desk lamp red" -> {"result":"command","item":"light.desk","action":"colour","colour":"red"}
            "bureaulamp uit" -> {"result":"command","item":"light.desk","action":"off"}
            "sofa lamp 30%" -> {"result":"command","item":"light.sofa","action":"brightness","value":30}
            "movie scene" -> {"result":"command","item":"scene.movie","action":"start"}
            "run night mode" -> {"result":"command","item":"automation.night","action":"run"}
            "lamp aan" -> {"result":"ask","candidates":["light.desk","light.sofa"]}
            "why did the lights brief get parked?" -> {"result":"none"}
            """;

    private final HomeService home;
    private final LocalModel model;

    public HomeIntent(HomeService home, LocalModel model) {
        this.home = home;
        this.model = model;
    }

    /** Reads one plain message from {@code client} and carries out the home command in it, if it is one. */
    public Outcome interpret(String client, String message) {
        String text = message == null ? "" : message.strip();
        if (text.isEmpty()) {
            return new Outcome(Kind.NOT_HOME, null);
        }
        if (text.length() > MAX_MESSAGE) {
            text = text.substring(0, MAX_MESSAGE);
        }
        List<Map<String, Object>> items = choices();
        if (items.isEmpty()) { // nothing ticked or Home Assistant unreachable: nothing a message could act on
            return new Outcome(Kind.NOT_HOME, null);
        }
        String raw;
        try {
            raw = model.completeJson(SYSTEM, list(items) + "\nMessage: " + text);
        } catch (IOException | RuntimeException e) {
            LOG.warn("home intent: the local model is not available: {}", e.toString());
            return new Outcome(Kind.MODEL_DOWN, MODEL_DOWN_REPLY);
        }
        return decide(client, items, text, raw);
    }

    /** The ticked items an action can be chosen on (sensors are read only). */
    private List<Map<String, Object>> choices() {
        Map<String, Object> snapshot = home.snapshot();
        List<Map<String, Object>> out = new ArrayList<>();
        if (Boolean.TRUE.equals(snapshot.get("reachable")) && snapshot.get("items") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m && ACTIONS.containsKey(String.valueOf(m.get("kind")))) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> item = (Map<String, Object>) m;
                    out.add(item);
                }
            }
        }
        return out;
    }

    private static String list(List<Map<String, Object>> items) {
        StringBuilder sb = new StringBuilder("Items:\n");
        for (Map<String, Object> i : items) {
            sb.append("- ").append(i.get("id")).append(" \"").append(i.get("name")).append("\" ").append(i.get("kind"));
            if (!String.valueOf(i.get("area")).isEmpty()) {
                sb.append(" (").append(i.get("area")).append(')');
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /** Validates what the model said; the only place an action can come from. Package-private for the tests. */
    Outcome decide(String client, List<Map<String, Object>> items, String message, String raw) {
        JsonNode out;
        try {
            out = JSON.readTree(raw);
        } catch (RuntimeException e) {
            return new Outcome(Kind.NOT_HOME, null);
        }
        if (out == null || !out.isObject()) {
            return new Outcome(Kind.NOT_HOME, null);
        }
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        items.forEach(i -> byId.put(String.valueOf(i.get("id")), i));
        String result = out.path("result").asString("");
        if (result.equals("none")) {
            return new Outcome(Kind.NOT_HOME, null);
        }
        if (result.equals("ask")) {
            return ask(byId, strings(out.path("candidates")));
        }
        if (!result.equals("command")) {
            return new Outcome(Kind.NOT_HOME, null);
        }
        Map<String, Object> item = byId.get(out.path("item").asString(""));
        String action = out.path("action").asString("");
        if (item == null) { // it wanted to act but named nothing we know: ask, never guess
            return ask(byId, strings(out.path("candidates")));
        }
        String kind = String.valueOf(item.get("kind"));
        if (kind.equals("scene") && action.equals("on")) { // "dinner scene on": a scene can only be started
            action = "start";
        }
        if (!ACTIONS.get(kind).contains(action)) {
            return ask(byId, List.of(String.valueOf(item.get("id"))));
        }
        String name = String.valueOf(item.get("name"));
        List<String> twins = byId.values().stream()
                .filter(o -> String.valueOf(o.get("name")).equalsIgnoreCase(name) && String.valueOf(o.get("kind")).equals(kind))
                .map(o -> String.valueOf(o.get("id"))).collect(Collectors.toList());
        if (twins.size() > 1) { // two items with the same name: the message cannot say which
            return ask(byId, twins);
        }
        List<String> peers = byId.values().stream().filter(o -> String.valueOf(o.get("kind")).equals(kind))
                .map(o -> String.valueOf(o.get("id"))).collect(Collectors.toList());
        if (peers.size() > 1 && !names(item, byId, peers, message)) { // several of this kind and the message names none of them
            return ask(byId, peers);
        }
        Map<String, Object> params = new LinkedHashMap<>();
        String what;
        switch (action) {
            case "on", "off" -> what = kind.equals("automation") ? "Turned automation " + name + " " + action + "."
                    : "Turned " + name + " " + action + ".";
            case "start" -> what = "Started scene " + name + ".";
            case "run" -> what = "Ran automation " + name + " once.";
            case "brightness" -> {
                JsonNode v = out.path("value");
                if (!v.isNumber() || v.asDouble() != Math.rint(v.asDouble()) || v.asInt() < 0 || v.asInt() > 100) {
                    return new Outcome(Kind.ASK, "How bright should " + name + " be, from 0 to 100%? Nothing was changed.");
                }
                params.put("value", v.asInt());
                what = "Set " + name + " brightness to " + v.asInt() + "%.";
            }
            case "colour" -> {
                String colour = out.path("colour").asString("").strip().toLowerCase(Locale.ROOT);
                List<Integer> rgb = COLOURS.get(colour);
                if (rgb == null) {
                    return new Outcome(Kind.ASK, "Which colour should " + name + " be? Nothing was changed.");
                }
                params.put("rgb", rgb);
                what = "Set " + name + " to " + colour + ".";
            }
            default -> throw new IllegalStateException(action);
        }
        HomeService.Result r = home.act(client, String.valueOf(item.get("id")), action, JSON.valueToTree(params));
        if (r.status() == 200) {
            return new Outcome(Kind.DONE, what);
        }
        String why = String.valueOf(r.body().get("error"));
        if (why.equals(HomeService.CONTROL_OFF)) {
            return new Outcome(Kind.DONE, "Home control is off.");
        }
        return new Outcome(Kind.DONE, "Not done: " + why + ". Nothing was changed.");
    }

    /**
     * Whether the message holds a word that tells this item from the others of its kind (a word of its name or area that
     * the others do not have). The model alone is not trusted to pick one of several lights: "lights red" with two lights
     * must ask.
     */
    private static boolean names(Map<String, Object> item, Map<String, Map<String, Object>> byId, List<String> peers,
                                 String message) {
        String said = message.toLowerCase(Locale.ROOT);
        Set<String> others = new java.util.HashSet<>();
        for (String id : peers) {
            if (!id.equals(item.get("id"))) {
                others.addAll(words(byId.get(id).get("name") + " " + byId.get(id).get("area")));
            }
        }
        for (String w : words(item.get("name") + " " + item.get("area"))) {
            if (!others.contains(w) && said.contains(w)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> words(String text) {
        Set<String> out = new java.util.LinkedHashSet<>();
        for (String w : text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            if (w.length() >= 3) {
                out.add(w);
            }
        }
        return out;
    }

    private static Outcome ask(Map<String, Map<String, Object>> byId, List<String> candidates) {
        List<String> names = candidates.stream().filter(byId::containsKey).distinct()
                .map(id -> String.valueOf(byId.get(id).get("name"))).collect(Collectors.toList());
        String which = names.size() > 1 ? "Which one do you mean: " + String.join(", ", names) + "?"
                : "I could not tell which item or what to do. Which one do you mean?";
        return new Outcome(Kind.ASK, which + " Nothing was changed.");
    }

    private static List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        if (array.isArray()) {
            array.forEach(n -> out.add(n.asString("")));
        }
        return out;
    }
}
