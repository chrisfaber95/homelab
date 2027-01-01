package dev.homelab.inbox.read;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Reading and making JSON values, shared by the read routes. */
final class JsonFiles {

    private JsonFiles() {}

    /** helpers.read_json with a null default: the parsed JSON (Map, List, ...), or null when the file is missing or broken. */
    static Object readJson(JsonMapper json, Path file) {
        try {
            return json.readValue(Files.readString(file), Object.class);
        } catch (IOException | JacksonException e) {
            return null;
        }
    }

    /** A JSON object with its fields in this order: {@code map("name", value, ...)}. */
    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    /** The value as an object; an empty one when it is something else. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object o) {
        return o instanceof Map<?, ?> ? (Map<String, Object>) o : new LinkedHashMap<>();
    }
}
