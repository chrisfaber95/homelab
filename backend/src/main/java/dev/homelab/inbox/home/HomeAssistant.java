package dev.homelab.inbox.home;

import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** What the home module needs from Home Assistant (H-019). The one place that talks to it is {@link HaClient}. */
public interface HomeAssistant {

    /** Home Assistant cannot be reached, or refuses the token. The message never holds the token. */
    class Unreachable extends RuntimeException {
        public Unreachable(String message) {
            super(message);
        }
    }

    /** One entity as Home Assistant reports it. */
    record Entity(String id, String state, JsonNode attributes) {
        public String kind() {
            int dot = id.indexOf('.');
            return dot < 0 ? id : id.substring(0, dot);
        }
    }

    /** Every entity. */
    List<Entity> states();

    /** entity id to area name, for the entities that have an area. */
    Map<String, String> areas();

    /** Calls a service such as {@code light.turn_on}. */
    void call(String domain, String service, Map<String, Object> data);
}
