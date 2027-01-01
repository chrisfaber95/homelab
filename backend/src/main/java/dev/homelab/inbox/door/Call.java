package dev.homelab.inbox.door;

import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** One call that reached a route of kitt's door: the values of the path's parts, the query and the JSON body. */
record Call(String method, String path, List<String> parts, Map<String, String> query, JsonNode body) {

    /** What answers a call; null when the part of the box behind it is not wired, which the door answers as 404. */
    interface Handler {
        Result answer(Call call);
    }

    boolean get() {
        return method.equals("GET");
    }

    String part(int i) {
        return parts.get(i);
    }

    /** A field of the body as text; null when it is missing or null. */
    String text(String key) {
        JsonNode v = body.get(key);
        return v == null || v.isNull() ? null : v.isString() ? v.stringValue() : v.toString();
    }

    /** A number in the query; anything that is not one counts as 0. */
    long number(String key) {
        try {
            String v = query.get(key);
            return v == null || v.isEmpty() ? 0 : Long.parseLong(v.strip().replaceFirst("^\\+", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
