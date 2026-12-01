package dev.homelab.inbox.home;

import dev.homelab.inbox.read.Settings;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Home Assistant's REST API with the long-lived token of this feature (H-019). The token is read from the file
 * {@code HOME_TOKEN_FILE} (default {@code /etc/homelab/home-token}) on every call and only goes into the Authorization
 * header of a request to {@code HOME_URL}: it is never logged, put in an error message or returned to a client.
 */
@Component
public class HaClient implements HomeAssistant {

    static final List<String> KINDS = List.of("light", "switch", "scene", "automation", "sensor");

    private static final HttpClient HTTP =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();

    private final Settings settings;
    private final JsonMapper json;

    public HaClient(Settings settings, JsonMapper json) {
        this.settings = settings;
        this.json = json;
    }

    private String token() {
        try {
            String token = Files.readString(settings.homeTokenFile()).strip();
            if (token.isEmpty()) {
                throw new Unreachable("the Home Assistant token file is empty");
            }
            return token;
        } catch (IOException e) {
            throw new Unreachable("the Home Assistant token file cannot be read");
        }
    }

    private JsonNode send(String method, String path, String body) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(settings.homeUrl() + path))
                    .timeout(Duration.ofSeconds(4)).header("Authorization", "Bearer " + token())
                    .header("Content-Type", "application/json");
            request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
            HttpResponse<byte[]> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            int status = response.statusCode();
            if (status == 401 || status == 403) {
                throw new Unreachable("Home Assistant refused the token");
            }
            if (status >= 300) {
                throw new Unreachable("Home Assistant answered HTTP " + status);
            }
            String text = new String(response.body(), StandardCharsets.UTF_8);
            try {
                return json.readTree(text);
            } catch (RuntimeException notJson) {
                return json.valueToTree(text);  // /api/template answers plain text
            }
        } catch (IOException | RuntimeException e) {
            if (e instanceof Unreachable u) {
                throw u;
            }
            throw new Unreachable("Home Assistant is not reachable");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unreachable("Home Assistant is not reachable");
        }
    }

    @Override
    public List<Entity> states() {
        JsonNode all = send("GET", "/api/states", null);
        List<Entity> out = new ArrayList<>();
        for (JsonNode s : all) {
            out.add(new Entity(s.path("entity_id").asString(""), s.path("state").asString(""), s.path("attributes")));
        }
        return out;
    }

    @Override
    public Map<String, String> areas() {
        String template = "{% for s in states if s.domain in " + KINDS.stream().map(k -> "'" + k + "'").toList()
                + " %}{{ s.entity_id }}|{{ area_name(s.entity_id) or '' }}\n{% endfor %}";
        Map<String, String> out = new LinkedHashMap<>();
        try {
            JsonNode answer = send("POST", "/api/template", json.writeValueAsString(Map.of("template", template)));
            for (String line : answer.asString("").split("\n")) {
                int bar = line.indexOf('|');
                if (bar > 0 && bar < line.length() - 1) {
                    out.put(line.substring(0, bar).strip(), line.substring(bar + 1).strip());
                }
            }
        } catch (Unreachable e) {
            // areas are a nicety: without them the items are listed without one
        }
        return out;
    }

    @Override
    public void call(String domain, String service, Map<String, Object> data) {
        send("POST", "/api/services/" + domain + "/" + service, json.writeValueAsString(data));
    }
}
