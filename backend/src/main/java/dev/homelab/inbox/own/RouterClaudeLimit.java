package dev.homelab.inbox.own;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Asks the LLM router's {@code GET /v1/limit}. {@code check} makes the router spend one tiny Claude call to find out. */
public class RouterClaudeLimit implements ClaudeLimit {

    private final URI base;
    private final HttpClient http;
    private final JsonMapper json;

    public RouterClaudeLimit(String routerUrl, JsonMapper json) {
        this.base = URI.create(routerUrl.endsWith("/") ? routerUrl.substring(0, routerUrl.length() - 1) : routerUrl);
        this.json = json;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).proxy(java.net.ProxySelector.of(null)).build();
    }

    @Override
    public Map<String, Object> status(boolean check) {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/v1/limit" + (check ? "?check=1" : "")))
                .timeout(Duration.ofSeconds(check ? 70 : 5)).GET().build();
        try {
            HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) {
                return ClaudeLimit.unknown("the router answered HTTP " + r.statusCode());
            }
            JsonNode n = json.readTree(r.body());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("reached", n.path("reached").asBoolean(false));
            m.put("resets_at", n.hasNonNull("resets_at") ? n.get("resets_at").asString() : null);
            m.put("since", n.hasNonNull("since") ? n.get("since").asString() : null);
            m.put("known", true);
            return m;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ClaudeLimit.unknown("interrupted");
        } catch (java.io.IOException | RuntimeException e) {
            return ClaudeLimit.unknown("the router could not be asked: " + e.getMessage());
        }
    }
}
