package dev.homelab.inbox.home;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Ollama's {@code /api/chat} on loopback, asked for JSON at temperature 0. It talks to Ollama directly, not through the
 * router, so no tier table can ever send a message to Claude.
 */
public class OllamaModel implements LocalModel {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final String url;
    private final String model;
    private final int numCtx;
    private final Duration timeout;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public OllamaModel(String url, String model, int numCtx, Duration timeout) {
        this.url = url;
        this.model = model;
        this.numCtx = numCtx;
        this.timeout = timeout;
    }

    @Override
    public String completeJson(String system, String user) throws IOException {
        Map<String, Object> body = Map.of("model", model, "stream", false, "format", "json",
                "options", Map.of("temperature", 0, "num_ctx", numCtx, "num_predict", 200),
                "messages", List.of(Map.of("role", "system", "content", system), Map.of("role", "user", "content", user)));
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url + "/api/chat")).timeout(timeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IOException("Ollama answered " + response.statusCode());
            }
            return JSON.readTree(response.body()).path("message").path("content").asString("");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        } catch (JacksonException | IllegalArgumentException e) {
            throw new IOException("no valid answer from Ollama", e);
        }
    }
}
