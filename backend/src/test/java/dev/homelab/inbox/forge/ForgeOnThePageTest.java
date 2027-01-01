package dev.homelab.inbox.forge;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.CoreFixture;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** From forge's stream to the page's: the Forge card and forge's log go over the streams the page already has. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "backend.secret=test-secret")
class ForgeOnThePageTest {

    static final FakeForge FORGE = start();

    @Value("${local.server.port}")
    int port;

    static FakeForge start() {
        try {
            return new FakeForge();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) throws Exception {
        Path dir = Files.createTempDirectory("forge-page");
        Files.createDirectories(dir.resolve("home/logs"));
        Files.writeString(dir.resolve("inbox.conf"),
                "FORGE_URL=\"" + FORGE.url() + "\"\nRUNNER_HOME=\"" + dir.resolve("home") + "\"\n");
        String url = CoreFixture.url();
        String user = CoreFixture.user();
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> user);
        registry.add("inbox.config-dir", dir::toString);
    }

    @AfterAll
    static void stop() {
        FORGE.close();
    }

    /** One of the page's streams, read event by event. */
    class Stream implements AutoCloseable {
        final HttpURLConnection connection;
        final BufferedReader in;

        Stream(String path) throws IOException {
            connection = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + path).toURL().openConnection();
            connection.setRequestProperty("X-Inbox-Facade", "test-secret");
            connection.setReadTimeout(10_000);
            in = new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8));
        }

        /** Reads on until an event {@code name} whose data has {@code text}. */
        String next(String name, String text) throws IOException {
            String event = "";
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                if (line.startsWith("event:")) {
                    event = line.substring(6);
                } else if (line.startsWith("data:") && event.equals(name) && line.contains(text)) {
                    return line.substring(5);
                }
            }
            throw new AssertionError("the stream ended without " + name + " with " + text);
        }

        @Override
        public void close() {
            connection.disconnect();
        }
    }

    @BeforeEach
    void stopped() throws IOException {
        FORGE.push(FakeForge.event("change", "{\"status\":\"stopped\",\"step\":null,\"fault\":null}"));
    }

    @Test
    void theOverviewStreamCarriesTheForgeCardAndItsRow() throws Exception {
        try (Stream page = new Stream("/api/stream/overview")) {
            assertThat(page.next("state", "\"forge\":{\"running\":false")).doesNotContain("\"key\":\"f1\"");
            FORGE.push(FakeForge.event("change", "{\"status\":\"running\",\"step\":\"build\",\"project\":\"ashfall\"}"));
            assertThat(page.next("state", "\"forge\":{\"running\":true")).contains("\"step\":\"build\",\"project\":\"ashfall\"")
                    .contains("\"key\":\"f1\"");
            FORGE.push(FakeForge.event("change", "{\"fault\":\"no gitleaks\"}"));
            page.next("state", "\"fault\":\"no gitleaks\"");
        }
        assertThat(FORGE.connections()).isEqualTo(1);
    }

    @Test
    void forgesLogIsPushedUntilForgeStops() throws Exception {
        try (Stream first = new Stream("/api/stream/overview")) {
            first.next("state", "\"forge\":{");
            FORGE.push(FakeForge.event("change", "{\"status\":\"running\"}") + FakeForge.lines(0, "started"));
            first.next("state", "\"running\":true");
        }
        try (Stream log = new Stream("/api/stream/log/f1")) {
            assertThat(log.next("lines", "started")).contains("\"next\":1");
            FORGE.push(FakeForge.lines(1, "Bash: ls"));
            assertThat(log.next("lines", "Bash: ls")).contains("\"kind\":\"tool\"").contains("\"next\":2");
            FORGE.push(FakeForge.event("change", "{\"status\":\"stopped\"}") + FakeForge.lines(2, "stopped"));
            log.next("lines", "stopped");
            log.next("done", "\"next\":3");
        }
    }

    private JsonNode get(String path) throws IOException {
        HttpURLConnection c = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + path).toURL().openConnection();
        c.setRequestProperty("X-Inbox-Facade", "test-secret");
        assertThat(c.getResponseCode()).isEqualTo(200);
        return JsonMapper.builder().build().readTree(c.getInputStream());
    }

    @Test
    void theLiveListAndTheLogOfForgeCanAlsoBeRead() throws Exception {
        try (Stream page = new Stream("/api/stream/overview")) {
            page.next("state", "\"forge\":{\"running\":false");
            assertThat(get("/api/live").path("items")).noneMatch(i -> i.path("key").asString().equals("f1"));
            FORGE.push(FakeForge.event("change", "{\"status\":\"running\",\"step\":\"build\"}") + FakeForge.lines(0, "first", "Bash: ls"));
            page.next("state", "\"forge\":{\"running\":true");
        }
        assertThat(get("/api/live").path("items")).anyMatch(i -> i.path("key").asString().equals("f1"));
        try (Stream log = new Stream("/api/stream/log/f1")) { // the log comes after the state: wait until it is there
            log.next("lines", "Bash: ls");
        }
        JsonNode part = get("/api/log/f1?from=1");
        assertThat(part.path("lines")).hasSize(1);
        assertThat(part.path("next").asInt()).isEqualTo(2);
        assertThat(part.path("done").asBoolean()).isFalse();
    }

    @Test
    void forgesLogEndsAlsoWhenTheStopComesAfterTheLastLine() throws Exception {
        try (Stream page = new Stream("/api/stream/overview")) {
            page.next("state", "\"forge\":{");
            FORGE.push(FakeForge.lines(0, "started") + FakeForge.event("change", "{\"status\":\"running\"}"));
            page.next("state", "\"running\":true");
        }
        try (Stream log = new Stream("/api/stream/log/f1")) {
            FORGE.push(FakeForge.lines(1, "the last line"));
            log.next("lines", "the last line");
            FORGE.push(FakeForge.event("change", "{\"status\":\"stopped\"}"));
            log.next("done", "\"next\":2");
        }
    }
}
