package dev.homelab.inbox.voice;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What an idea run is told besides the question (H-038): a short description per project and the titles of what is
 * planned or built. Read from {@code config/idea-context.json} on every run; a file that is missing or broken gives
 * empty lists, so a run starts without them rather than not at all.
 */
public interface IdeaContext {

    Map<String, String> described();

    List<String> planned();

    static IdeaContext fromJson(Supplier<String> text, JsonMapper json) {
        Logger log = LoggerFactory.getLogger(IdeaContext.class);
        return new IdeaContext() {
            private JsonNode read() {
                try {
                    String t = text.get();
                    return t == null ? json.createObjectNode() : json.readTree(t);
                } catch (RuntimeException e) {
                    log.warn("idea run: config/idea-context.json could not be read: {}", e.toString());
                    return json.createObjectNode();
                }
            }

            @Override
            public Map<String, String> described() {
                Map<String, String> out = new java.util.LinkedHashMap<>();
                read().path("described").properties().forEach(e -> out.put(e.getKey(), e.getValue().asString("")));
                return out;
            }

            @Override
            public List<String> planned() {
                List<String> out = new java.util.ArrayList<>();
                read().path("planned").forEach(n -> out.add(n.asString("")));
                return out;
            }
        };
    }
}
