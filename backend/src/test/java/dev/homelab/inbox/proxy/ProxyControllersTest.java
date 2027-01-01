package dev.homelab.inbox.proxy;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The forge and search proxies (H-024 M3) against a fake upstream: same bodies, statuses and errors as the Python inbox. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "backend.secret=test-secret")
class ProxyControllersTest {

    record Canned(int status, String body) {}

    static final Map<String, Canned> ANSWERS = new java.util.concurrent.ConcurrentHashMap<>();
    static final List<String> SEEN = new CopyOnWriteArrayList<>();
    static HttpServer upstream;

    static {
        try {
            upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        upstream.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String path = exchange.getRequestURI().getRawPath();
            SEEN.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + (body.isEmpty() ? "" : " " + body));
            Canned c = ANSWERS.getOrDefault(path, new Canned(404, "{\"error\":\"no such route\"}"));
            byte[] data = c.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(c.status(), data.length == 0 ? -1 : data.length);
            if (data.length > 0) {
                exchange.getResponseBody().write(data);
            }
            exchange.close();
        });
        upstream.start();
    }

    /** A config directory whose inbox.conf names the upstreams (the backend reads them like the Python inbox does). */
    static String configDir(String forge, String search, String router) {
        try {
            java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("inbox-conf");
            java.nio.file.Files.writeString(dir.resolve("inbox.conf"),
                    "FORGE_URL=\"" + forge + "\"\nVOICE_URL=\"" + forge + "\"\nSEARCH_URL=\"" + search + "\"\nROUTER_URL=\"" + router + "\"\n");
            return dir.toString();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void upstreams(DynamicPropertyRegistry registry) {
        String base = "http://127.0.0.1:" + upstream.getAddress().getPort();
        registry.add("inbox.config-dir", () -> configDir(base, base, base));
    }

    @AfterAll
    static void stop() {
        upstream.stop(0);
    }

    @Value("${local.server.port}")
    int port;

    @BeforeEach
    void reset() {
        SEEN.clear();
        ANSWERS.clear();
        ANSWERS.put("/api/state", new Canned(200, "{\"running\":true,\"step\":2,\"project\":\"demo\",\"activity\":\"Edit: a.py\","
                + "\"started_at\":\"2026-11-16T10:00:00+00:00\",\"paused\":false}"));
        ANSWERS.put("/api/log", new Canned(200, "{\"lines\":[\"2026-11-16T10:00:01+00:00 Bash: ls\",\"plain line\"],\"next\":2,\"running\":false}"));
        ANSWERS.put("/v1/voices", new Canned(200, "{\"default\":\"en_US-lessac-medium\",\"voices\":["
                + "{\"id\":\"en_US-lessac-medium\",\"name\":\"Lessac\",\"language\":\"en_US\",\"description\":\"a\"},"
                + "{\"id\":\"en_GB-alan-medium\",\"name\":\"Alan\",\"language\":\"en_GB\",\"description\":\"b\"},"
                + "{\"id\":\"en_GB-alba-medium\",\"name\":\"Alba\",\"language\":\"en_GB\",\"description\":\"c\"},"
                + "{\"id\":\"nl_NL-pim-medium\",\"name\":\"Pim\",\"language\":\"nl_NL\",\"description\":\"d\"},"
                + "{\"id\":\"nl_NL-ronnie-medium\",\"name\":\"Ronnie\",\"language\":\"nl_NL\",\"description\":\"e\"},"
                + "{\"id\":\"fr_FR-x-medium\",\"name\":\"French\",\"language\":\"fr_FR\",\"description\":\"f\"}]}"));
        ANSWERS.put("/v1/voices/en_GB-alan-medium/sample", new Canned(200, "RIFFwav"));
        ANSWERS.put("/api/start", new Canned(200, "{}"));
        ANSWERS.put("/api/stop", new Canned(200, "{}"));
        ANSWERS.put("/v1/filters", new Canned(200, "{\"projects\":[\"homelab\"],\"types\":[\"doc\"]}"));
        ANSWERS.put("/v1/search", new Canned(200, "{\"query\":\"x\",\"results\":[]}"));
        ANSWERS.put("/v1/ask", new Canned(200, "{\"found\":false}"));
        ANSWERS.put("/v1/feedback", new Canned(200, "{\"ok\":true}"));
    }

    private HttpResponse<String> send(String method, String path, String form) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Inbox-Facade", "test-secret")
                .method(method, form == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(form));
        if (form != null) {
            b.header("Content-Type", "application/x-www-form-urlencoded");
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void assertJson(HttpResponse<String> r, int status, String body) {
        assertThat(r.statusCode()).isEqualTo(status);
        assertThat(r.headers().firstValue("Content-Type").orElse("").replace(" ", "")).isEqualTo("application/json;charset=utf-8");
        assertThat(r.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(r.body()).isEqualTo(body);
    }

    @Test
    void forgeState() throws Exception {
        assertJson(send("GET", "/api/forge", null), 200, "{\"running\":true,\"step\":2,\"project\":\"demo\",\"activity\":\"Edit: a.py\","
                + "\"started\":\"2026-11-16T10:00:00+00:00\",\"paused\":false,\"pause_reason\":null,\"paused_until\":null,\"fault\":null}");
    }

    @Test
    void forgeStateSaysWhyForgeCannotGoOn() throws Exception {
        ANSWERS.put("/api/state", new Canned(200, "{\"status\":\"running\",\"paused\":true,\"fault\":\"no gitleaks\"}"));
        assertThat(send("GET", "/api/forge", null).body()).endsWith("\"fault\":\"no gitleaks\"}");
    }

    @Test
    void forgeStateReadsAStatusWordAndUnreachableIs502() throws Exception {
        ANSWERS.put("/api/state", new Canned(200, "{\"status\":\"Running\",\"paused\":1}"));
        assertThat(send("GET", "/api/forge", null).body()).startsWith("{\"running\":true,").contains("\"paused\":true");
        ANSWERS.put("/api/state", new Canned(500, "{}"));
        assertJson(send("GET", "/api/forge", null), 502, "{\"error\":\"Forge is not reachable (is homelab-app-forge running?).\"}");
    }

    @Test
    void forgeControl() throws Exception {
        HttpResponse<String> r = send("POST", "/api/forge/stop", "");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("\"running\":true");
        assertThat(SEEN).contains("POST /api/stop {}");
        ANSWERS.put("/api/start", new Canned(409, "{\"error\":\"busy\"}"));
        assertJson(send("POST", "/api/forge/start", ""), 502, "{\"error\":\"Forge refused start (HTTP 409): busy\"}");
        ANSWERS.put("/api/start", new Canned(409, "{\"error\":{\"message\":\"nested\"}}"));
        assertJson(send("POST", "/api/forge/start", ""), 502, "{\"error\":\"Forge refused start (HTTP 409): nested\"}");
        ANSWERS.put("/api/start", new Canned(500, "{}"));
        assertJson(send("POST", "/api/forge/start", ""), 502, "{\"error\":\"Forge refused start (HTTP 500): no reason given\"}");
    }

    @Test
    void unknownActionsAndWrongMethodsAre404() throws Exception {
        assertJson(send("POST", "/api/forge/restart", ""), 404, "{\"error\":\"Not found.\"}");
        assertJson(send("GET", "/api/forge/start", null), 404, "{\"error\":\"Not found.\"}");
        assertThat(SEEN).isEmpty();
    }

    @Test
    void searchFiltersAndResultsPassThrough() throws Exception {
        assertJson(send("GET", "/api/search/filters", null), 200, "{\"projects\":[\"homelab\"],\"types\":[\"doc\"]}");
        send("GET", "/api/search/results?q=ports&project=homelab&type=&junk=1", null);
        send("GET", "/api/search/results", null);
        send("GET", "/api/search/results?q=a%20b~*&source=x", null);
        assertThat(SEEN).containsExactly("GET /v1/filters", "GET /v1/search?q=ports&project=homelab", "GET /v1/search?q=",
                "GET /v1/search?q=a+b~%2A&source=x");
    }

    @Test
    void searchErrorsAreFlattenedAndUpstreamTroubleIs502() throws Exception {
        ANSWERS.put("/v1/filters", new Canned(503, "{\"error\":{\"message\":\"index is locked\",\"request_id\":\"abc123\"}}"));
        assertJson(send("GET", "/api/search/filters", null), 503, "{\"request_id\":\"abc123\",\"error\":\"index is locked\"}");
        ANSWERS.put("/v1/filters", new Canned(500, "not json"));
        assertJson(send("GET", "/api/search/filters", null), 500, "{\"error\":\"Upstream answered HTTP 500.\"}");
        ANSWERS.put("/v1/filters", new Canned(200, "not json"));
        HttpResponse<String> r = send("GET", "/api/search/filters", null);
        assertThat(r.statusCode()).isEqualTo(502);
        assertThat(r.body()).startsWith("{\"error\":\"The search service is unreachable: ");
    }

    @Test
    void searchAsk() throws Exception {
        send("POST", "/api/search/ask", "question=++which+port%3F++&project=homelab&type=&hard=on");
        assertThat(SEEN).containsExactly("POST /v1/ask {\"question\":\"which port?\",\"project\":\"homelab\",\"hard\":true}");
        assertJson(send("POST", "/api/search/ask", "question=+++"), 400, "{\"error\":\"Type a question first.\"}");
        assertJson(send("POST", "/api/search/ask", ""), 400, "{\"error\":\"Type a question first.\"}");
        SEEN.clear();
        send("POST", "/api/search/ask", "question=" + "x".repeat(2500) + "&hard=no");
        assertThat(SEEN.get(0)).isEqualTo("POST /v1/ask {\"question\":\"" + "x".repeat(2000) + "\"}");
    }

    @Test
    void searchFeedback() throws Exception {
        assertJson(send("POST", "/api/search/feedback", "request_id=req_12345&note=" + "n".repeat(2000)), 200, "{\"ok\":true}");
        assertThat(SEEN).containsExactly("POST /v1/feedback {\"request_id\":\"req_12345\",\"note\":\"" + "n".repeat(1000) + "\"}");
        SEEN.clear();
        send("POST", "/api/search/feedback", "request_id=req_12345");
        assertThat(SEEN).containsExactly("POST /v1/feedback {\"request_id\":\"req_12345\",\"note\":null}");
        for (String id : List.of("", "short", "bad+id%21", "x".repeat(65))) {
            assertJson(send("POST", "/api/search/feedback", "request_id=" + id), 400,
                    "{\"error\":\"That answer has no request id to mark.\"}");
        }
    }

    @Test
    void voiceListsEnglishAndDutchVoicesWithASampleEachAndAChoiceForBoth() throws Exception {
        HttpResponse<String> r = send("GET", "/api/voice", null);
        assertThat(r.statusCode()).isEqualTo(200);
        JsonNode v = new tools.jackson.databind.json.JsonMapper().readTree(r.body());
        assertThat(v.path("reachable").asBoolean()).isTrue();
        assertThat(v.path("voices")).hasSize(5);  // English and Dutch; no other language
        assertThat(v.path("voices").get(1).path("sample_url").asString()).isEqualTo("/api/voice/en_GB-alan-medium/sample");
        assertThat(v.path("voice").asString()).as("nothing chosen: Alan").isEqualTo("en_GB-alan-medium");
        assertThat(v.path("chosen").path("en").asString()).isEqualTo("en_GB-alan-medium");
        assertThat(v.path("chosen").path("nl").asString()).as("nothing chosen: the Dutch default").isEqualTo("nl_NL-pim-medium");
        assertThat(v.path("approve").asBoolean()).isFalse();
    }

    @Test
    void voiceSampleIsProxiedAsAudioAndAnUnknownVoiceIs404() throws Exception {
        HttpResponse<String> r = send("GET", "/api/voice/en_GB-alan-medium/sample", null);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.headers().firstValue("Content-Type")).contains("audio/wav");
        assertThat(r.body()).isEqualTo("RIFFwav");
        assertThat(send("GET", "/api/voice/nope/sample", null).statusCode()).isEqualTo(404);
    }

    @Test
    void voiceServiceDownIsReportedAsUnreachableNotAsNoVoices() throws Exception {
        ANSWERS.put("/v1/voices", new Canned(503, "down"));
        HttpResponse<String> r = send("GET", "/api/voice", null);
        assertThat(r.statusCode()).isEqualTo(200);
        JsonNode v = new tools.jackson.databind.json.JsonMapper().readTree(r.body());
        assertThat(v.path("reachable").asBoolean(true)).isFalse();
        assertThat(v.path("error").asString()).isEqualTo(VoiceController.UNREACHABLE);
        assertThat(v.path("voices")).isEmpty();
        ANSWERS.put("/v1/voices/en_GB-alan-medium/sample", new Canned(503, "down"));
        assertThat(send("GET", "/api/voice/en_GB-alan-medium/sample", null).statusCode()).isEqualTo(502);
    }

    @Test
    void pagesAllowAudioFromOwnOriginSoSamplesPlay() throws Exception {
        assertThat(send("GET", "/api/voice", null).headers().firstValue("Content-Security-Policy").orElse(""))
                .contains("media-src 'self'");
    }

    @Test
    void choosingAnUnlistedVoiceIsRefused() throws Exception {
        assertThat(send("POST", "/api/voice/choose", "voice=fr_FR-x-medium").statusCode()).isEqualTo(400);
        assertThat(send("POST", "/api/voice/choose", "").statusCode()).isEqualTo(400);
    }
}
