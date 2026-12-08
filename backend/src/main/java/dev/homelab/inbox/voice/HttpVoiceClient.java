package dev.homelab.inbox.voice;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Talks to the voice service over HTTP. The address must be a loopback address: audio never leaves the box, and the
 * client refuses to be built for anything else (the service itself exits on any other host).
 */
public class HttpVoiceClient implements VoiceClient {

    private final URI base;
    private final HttpClient http;
    private final JsonMapper json;
    private final Duration timeout;

    public HttpVoiceClient(String url, JsonMapper json, Duration timeout) {
        this.base = URI.create(url.endsWith("/") ? url.substring(0, url.length() - 1) : url);
        this.json = json;
        this.timeout = timeout;
        try {
            if (base.getHost() == null || !InetAddress.getByName(base.getHost()).isLoopbackAddress()) {
                throw new IllegalArgumentException("VOICE_URL must be a loopback address, not " + url);
            }
        } catch (java.net.UnknownHostException e) {
            throw new IllegalArgumentException("VOICE_URL has no usable host: " + url, e);
        }
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).proxy(java.net.ProxySelector.of(null))
                .build();
    }

    @Override
    public Transcript transcribe(byte[] audio, String contentType) throws IOException {
        return transcribe(audio, contentType, null);
    }

    @Override
    public Transcript transcribe(byte[] audio, String contentType, String language) throws IOException {
        // only a checked language code reaches the query (VoiceTurns.LANGUAGES), so nothing needs escaping
        String path = language == null ? "/v1/transcribe" : "/v1/transcribe?language=" + language;
        HttpRequest req = HttpRequest.newBuilder(base.resolve(path)).timeout(timeout)
                .header("Content-Type", contentType == null || contentType.isBlank() ? "application/octet-stream" : contentType)
                .POST(HttpRequest.BodyPublishers.ofByteArray(audio)).build();
        HttpResponse<byte[]> r = send(req);
        JsonNode body;
        try {
            body = json.readTree(r.body());
        } catch (RuntimeException e) {
            throw new IOException("the voice service answered with something that is not JSON (HTTP " + r.statusCode() + ")");
        }
        if (r.statusCode() != 200 && r.statusCode() != 500) {
            throw new IOException("the voice service refused the clip: HTTP " + r.statusCode());
        }
        boolean understood = body.path("understood").asBoolean(false);
        if (r.statusCode() == 500) {
            throw new IOException("the voice service failed on the clip: " + body.path("error").asString(""));
        }
        return new Transcript(understood, body.path("text").asString("").strip(), body.path("reason").asString(""),
                body.path("message").asString(""), Languages.of(body.path("language").asString("")));
    }

    @Override
    public byte[] speak(String text, String voice) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("text", text);
        if (voice != null && !voice.isBlank()) {
            body.put("voice", voice);
        }
        HttpRequest req = HttpRequest.newBuilder(base.resolve("/v1/speak")).timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        HttpResponse<byte[]> r = send(req);
        if (r.statusCode() != 200) {
            throw new IOException("the voice service could not speak: HTTP " + r.statusCode());
        }
        return r.body();
    }

    private HttpResponse<byte[]> send(HttpRequest req) throws IOException {
        try {
            return http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while waiting for the voice service", e);
        }
    }
}
