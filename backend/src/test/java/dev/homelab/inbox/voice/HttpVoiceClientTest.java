package dev.homelab.inbox.voice;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** The chosen language reaches the voice service as {@code ?language=}; without one the service picks its default. */
class HttpVoiceClientTest {

    HttpServer server;
    final List<String> asked = new ArrayList<>();
    HttpVoiceClient client;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/transcribe", ex -> {
            asked.add(ex.getRequestURI().toString());
            ex.getRequestBody().readAllBytes();
            byte[] body = "{\"understood\": true, \"text\": \" hoe gaat het \"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        client = new HttpVoiceClient("http://127.0.0.1:" + server.getAddress().getPort(), JsonMapper.builder().build(),
                Duration.ofSeconds(5));
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void theLanguageIsSentAsAQueryParameter() throws Exception {
        byte[] clip = {1, 2, 3};
        assertThat(client.transcribe(clip, "audio/webm", "nl").text()).isEqualTo("hoe gaat het");
        client.transcribe(clip, "audio/webm", "auto");
        client.transcribe(clip, "audio/webm", null);
        client.transcribe(clip, "audio/webm");
        assertThat(asked).containsExactly("/v1/transcribe?language=nl", "/v1/transcribe?language=auto", "/v1/transcribe",
                "/v1/transcribe");
    }
}
