package dev.homelab.inbox.own;

import dev.homelab.inbox.conversation.ConversationStore;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The settings of kitt's own actions (H-036), kept in {@code kv} as {@code own:*} and read on every call, so a change needs
 * no restart. Three things:
 * <ul>
 *   <li>The switch "Kitt acts on its own" ({@code own:enabled}). It is off unless the string {@code on} is stored, so a
 *       missing row, a database that was just made or a rebuild never turns it on. Only the homelab page writes it
 *       ({@link OwnController}); kitt's door can read it and cannot set it.</li>
 *   <li>The first-time setup: which Home Assistant entities mean "Chris is home" and what "after dark" means (sunset, or a
 *       set time). Kitt reads them and may write them, to apply a better value Chris said yes to.</li>
 * </ul>
 */
public class OwnSettings {

    public static final String SWITCH = "enabled";
    public static final List<String> DARK_MODES = List.of("sunset", "time");
    public static final String DEFAULT_DARK_MODE = "sunset";
    public static final String DEFAULT_DARK_TIME = "20:00";
    /** The kinds that can say who is home. */
    public static final List<String> PRESENCE_KINDS = List.of("person", "device_tracker", "binary_sensor", "input_boolean");
    public static final int MAX_PRESENCE = 10;
    private static final Pattern ENTITY = Pattern.compile("[a-z_]+\\.[a-z0-9_]+");

    /** A refused value, with the reason. */
    public static class Invalid extends RuntimeException {
        public Invalid(String message) {
            super(message);
        }
    }

    private final ConversationStore conversation;
    private final JsonMapper json;

    public OwnSettings(ConversationStore conversation, JsonMapper json) {
        this.conversation = conversation;
        this.json = json;
    }

    /** "Kitt acts on its own": off unless it was turned on on the homelab page. Also off while kitt itself is off. */
    public boolean enabled() {
        return "on".equals(conversation.ownSetting(SWITCH)) && conversation.switchOn("kitt");
    }

    /** The raw switch, for the page: it stays as set while kitt itself is off. */
    public boolean switchedOn() {
        return "on".equals(conversation.ownSetting(SWITCH));
    }

    public void setSwitch(boolean on) {
        conversation.setOwnSetting(SWITCH, on ? "on" : "off");
    }

    /** The entity ids that mean "Chris is home"; empty until the setup is done. */
    public List<String> presenceEntities() {
        String v = conversation.ownSetting("presence_entities");
        if (v == null) {
            return List.of();
        }
        try {
            List<String> out = new ArrayList<>();
            json.readTree(v).forEach(n -> out.add(n.asString("")));
            return out;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** {@code sunset} (default) or {@code time}. */
    public String darkMode() {
        String v = conversation.ownSetting("dark_mode");
        return v != null && DARK_MODES.contains(v) ? v : DEFAULT_DARK_MODE;
    }

    /** The time "after dark" starts when the mode is {@code time}; 20:00 unless set. */
    public LocalTime darkTime() {
        String v = conversation.ownSetting("dark_time");
        try {
            return v == null ? LocalTime.parse(DEFAULT_DARK_TIME) : LocalTime.parse(v);
        } catch (RuntimeException e) {
            return LocalTime.parse(DEFAULT_DARK_TIME);
        }
    }

    /** The first-time setup is done once presence entities and the meaning of "after dark" were both saved. */
    public boolean setupDone() {
        return !presenceEntities().isEmpty() && conversation.ownSetting("dark_mode") != null;
    }

    /**
     * Applies the keys that are present in {@code body}: {@code presence_entities} (a list of entity ids, 1 to 10),
     * {@code dark_mode} ({@code sunset} or {@code time}) and {@code dark_time} ({@code HH:mm}). Nothing is stored when any of
     * them is refused. With mode {@code time} a time is needed, either given now or stored before.
     */
    public void apply(JsonNode body) {
        List<String> presence = null;
        if (body.has("presence_entities")) {
            JsonNode n = body.get("presence_entities");
            if (!n.isArray() || n.isEmpty() || n.size() > MAX_PRESENCE) {
                throw new Invalid("presence_entities is a list of 1 to " + MAX_PRESENCE + " entity ids");
            }
            presence = new ArrayList<>();
            for (JsonNode e : n) {
                String id = e.isString() ? e.stringValue() : "";
                if (!ENTITY.matcher(id).matches() || !PRESENCE_KINDS.contains(id.substring(0, id.indexOf('.')))) {
                    throw new Invalid("not an entity that can say who is home: " + id);
                }
                if (!presence.contains(id)) {
                    presence.add(id);
                }
            }
        }
        String mode = null;
        if (body.has("dark_mode")) {
            mode = body.get("dark_mode").isString() ? body.get("dark_mode").stringValue() : "";
            if (!DARK_MODES.contains(mode)) {
                throw new Invalid("dark_mode is sunset or time");
            }
        }
        String time = null;
        if (body.has("dark_time")) {
            try {
                time = LocalTime.parse(body.get("dark_time").asString("")).withSecond(0).withNano(0).toString();
            } catch (RuntimeException e) {
                throw new Invalid("dark_time is HH:mm");
            }
        }
        if ("time".equals(mode) && time == null && conversation.ownSetting("dark_time") == null) {
            throw new Invalid("dark_mode time needs a dark_time (HH:mm)");
        }
        if (presence != null) {
            conversation.setOwnSetting("presence_entities", json.writeValueAsString(presence));
        }
        if (mode != null) {
            conversation.setOwnSetting("dark_mode", mode);
        }
        if (time != null) {
            conversation.setOwnSetting("dark_time", time);
        }
    }

    public Map<String, Object> setup() {
        Map<String, Object> dark = new LinkedHashMap<>();
        dark.put("mode", darkMode());
        dark.put("time", darkTime().toString());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("presence_entities", presenceEntities());
        m.put("dark", dark);
        m.put("setup_done", setupDone());
        return m;
    }
}
