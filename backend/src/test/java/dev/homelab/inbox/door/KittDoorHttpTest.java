package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.CoreFixture;
import dev.homelab.inbox.frontdoor.Csrf;
import dev.homelab.inbox.frontdoor.TailnetAccess;
import dev.homelab.inbox.frontdoor.Tailscale;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The kitt door over real HTTP with the front door on (H-028 W4b), the HTTP half of {@code tests/test_inbox_kitt.py}'s
 * {@code Door}: the real {@link ProcPeers} reads the kernel's socket table for the test's own connection, so the peer
 * check is the production one; only the passwd file (kitt's account) and the owner's login are the test's. The routes
 * have their own tests ({@link KittDoorTest}).
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT,
        properties = {"backend.secret=test-secret", "inbox.front-door.enabled=true", "push.keep-alive-seconds=1",
                "limit.accounts=${user.name}"})
class KittDoorHttpTest {

    static final Path DIR;
    static final Path TOKENS;
    static final Path PASSWD;
    static final String OWNER = "chris@example.com";

    static {
        try {
            DIR = Files.createTempDirectory("kitt-door-http");
            PASSWD = DIR.resolve("passwd");
            Files.createDirectories(DIR.resolve("config"));
            Files.writeString(DIR.resolve("config/inbox.conf"), "RUNNER_HOME=\"" + DIR.resolve("home") + "\"\n");
            Files.writeString(DIR.resolve("config/clients.json"), KittDoorTest.clients(KittDoorTest.ALL));
            Files.writeString(PASSWD, "root:x:0:0:root:/root:/bin/bash\n");
            TOKENS = Files.createDirectories(DIR.resolve("tokens"));
            Files.writeString(TOKENS.resolve("chat-discord-token"), "tok-discord\n");
            Files.writeString(TOKENS.resolve("chat-reader-token"), "tok-reader\n");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> {
            try {
                return CoreFixture.url();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        r.add("spring.datasource.username", () -> {
            try {
                return CoreFixture.user();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        r.add("inbox.config-dir", () -> DIR.resolve("config").toString());
    }

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        Csrf csrf() {
            return new Csrf(DIR.resolve("csrf-secret"));
        }

        /** Everyone is the owner here: the chat door does not use the owner check, the front door's tests cover it. */
        @Bean
        @Primary
        TailnetAccess tailnet() {
            Tailscale none = new Tailscale() {
                @Override
                public String status() throws IOException {
                    throw new IOException("no tailscale in tests");
                }

                @Override
                public String whois(String ip) throws IOException {
                    throw new IOException("no tailscale in tests");
                }
            };
            return new TailnetAccess(none, JsonMapper.builder().build(), System::nanoTime, true);
        }

        @Bean
        @Primary
        DoorSettings tokenSettings() {
            return new DoorSettings(300, 10, "http://homelab:8105", "kitt-test", TOKENS, ZoneId.of("UTC"),
                    new DoorSettings.Gate("http://127.0.0.1:8122", "", 8121, "", ""));
        }

        /** The production peer check, on the real /proc/net and a passwd file the test writes. */
        @Bean
        @Primary
        Ports.Peers peers() {
            return new ProcPeers(Path.of("/proc/net"), PASSWD, "kitt-test");
        }

        /** The voice service is not running in tests: a clip's bytes are what was said, speech is the text as bytes. */
        @Bean
        @Primary
        dev.homelab.inbox.voice.VoiceClient fakeVoiceClient() {
            return new dev.homelab.inbox.voice.VoiceClient() {
                @Override
                public Transcript transcribe(byte[] audio, String contentType) {
                    return new Transcript(true, new String(audio, java.nio.charset.StandardCharsets.UTF_8), "", "");
                }

                @Override
                public byte[] speak(String text, String voice) {
                    return ("WAV:" + text).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                }
            };
        }

        @Bean
        @Primary
        Ports.OwnerCheck owner() {
            return new Ports.OwnerCheck() {
                @Override
                public String owner() {
                    return OWNER;
                }

                @Override
                public Ports.Verdict allowed(String ip) {
                    throw new UnsupportedOperationException("not used by the kitt door");
                }
            };
        }
    }

    @Value("${local.server.port}")
    int port;

    @Autowired
    KittDoorFilter filter;

    final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach
    void imported() throws Exception {
        try (var c = CoreFixture.db().open(); var st = c.createStatement()) {
            st.execute("INSERT INTO kv (key, value) VALUES ('" + ConversationStore.MARKER
                    + "', 'imported') ON CONFLICT (key) DO NOTHING");
        }
        account(ownUid());
    }

    static long ownUid() throws IOException {
        return ((Number) Files.getAttribute(Path.of("/proc/self"), "unix:uid")).longValue();
    }

    static void account(long uid) throws IOException {
        Files.writeString(PASSWD, "root:x:0:0:root:/root:/bin/bash\nkitt-test:x:" + uid + ":" + uid + "::/:/usr/sbin/nologin\n");
    }

    HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET();
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theAccountThatOwnsTheConnectionActingForChrisIsLetIn() throws Exception {
        HttpResponse<String> r = get("/api/clients/kitt", "X-Homelab-Client", "kitt", "Tailscale-User-Login", OWNER);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.headers().firstValue("Content-Type")).contains("application/json;charset=utf-8");
        assertThat(r.headers().firstValue("X-Frame-Options")).contains("DENY");
        assertThat(json.readTree(r.body()).path("enabled").isBoolean()).isTrue();
        HttpResponse<String> health = get("/api/health", "X-Homelab-Client", "kitt", "Tailscale-User-Login", OWNER);
        assertThat(health.statusCode()).as(health.body()).isNotEqualTo(403);
        HttpResponse<String> unknown = get("/api/nope", "X-Homelab-Client", "kitt", "Tailscale-User-Login", OWNER);
        assertThat(unknown.statusCode()).isEqualTo(404);
    }

    /** HL-7: the box's own services get in by the account that owns their connection, before the front door refuses the box. */
    @Test
    void aServiceOfTheBoxReportsAndReadsTheUsageLimit() throws Exception {
        URI limit = URI.create("http://127.0.0.1:" + port + "/api/local/limit");
        HttpResponse<String> told = HttpClient.newHttpClient().send(HttpRequest.newBuilder(limit)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(
                        "{\"source\":\"router\",\"stdout\":\"usage limit reached|4102444800\",\"exit\":1}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(told.statusCode()).as(told.body()).isEqualTo(200);
        JsonNode state = json.readTree(get("/api/local/limit").body());
        assertThat(state.path("state").asString()).isEqualTo("reached");
        assertThat(state.path("resets_at").asString()).isEqualTo("2100-01-01T00:00:00Z");
        HttpResponse<String> kitt = get("/api/own/limit", "X-Homelab-Client", "kitt", "Tailscale-User-Login", OWNER);
        assertThat(json.readTree(kitt.body()).path("reached").asBoolean(false)).as(kitt.body()).isTrue();
        try (var c = CoreFixture.db().open(); var st = c.createStatement()) { // other tests share the database
            assertThat(st.executeUpdate("DELETE FROM kv WHERE key = 'claude:limit'")).isEqualTo(1);
        }
    }

    @Test
    void anotherAccountOnTheSameMachineIsRefusedByTheSocketOwner() throws Exception {
        account(ownUid() + 1); // kitt's account is not the one that owns this connection
        HttpResponse<String> r = get("/api/clients/kitt", "X-Homelab-Client", "kitt", "Tailscale-User-Login", OWNER);
        assertThat(r.statusCode()).isEqualTo(403);
        assertThat(json.readTree(r.body()).path("error").asString()).isEqualTo("refused: not from kitt's service account");
        Files.writeString(PASSWD, "root:x:0:0:root:/root:/bin/bash\n"); // the unit is not running: no account
        assertThat(get("/api/clients/kitt", "X-Homelab-Client", "kitt", "Tailscale-User-Login", OWNER).statusCode())
                .isEqualTo(403);
    }

    @Test
    void theClientHeaderAndChrisIdentityAreChecked() throws Exception {
        assertThat(get("/api/clients/kitt", "X-Homelab-Client", "other", "Tailscale-User-Login", OWNER).statusCode())
                .isEqualTo(403);
        HttpResponse<String> r = get("/api/clients/kitt", "X-Homelab-Client", "kitt", "Tailscale-User-Login", "x@y");
        assertThat(r.statusCode()).isEqualTo(403);
        assertThat(json.readTree(r.body()).path("error").asString()).isEqualTo("refused: not Chris at the app");
        assertThat(get("/api/clients/kitt", "X-Homelab-Client", "kitt").statusCode()).isEqualTo(403);
    }

    @Test
    void anAddressThatIsNotLoopbackIsRefusedEvenWithEveryHeader() throws Exception {
        for (String ip : new String[] {"100.85.70.34", "192.168.1.20", "10.0.0.1", "2001:db8::1"}) {
            MockHttpServletRequest in = new MockHttpServletRequest("GET", "/api/clients/kitt");
            in.setRemoteAddr(ip);
            in.setRemotePort(50000);
            in.setLocalPort(8105);
            in.addHeader("X-Homelab-Client", "kitt");
            in.addHeader("Tailscale-User-Login", OWNER);
            MockHttpServletResponse out = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(in, out, chain);
            assertThat(out.getStatus()).as(ip).isEqualTo(403);
            assertThat(json.readTree(out.getContentAsString()).path("error").asString())
                    .isEqualTo("refused: not from kitt's service account");
            assertThat(chain.getRequest()).as("not passed on: " + ip).isNull();
        }
    }

    @Test
    void aCallWithoutTheClientHeaderGoesOnToTheNormalChecks() throws Exception {
        MockHttpServletRequest in = new MockHttpServletRequest("GET", "/api/clients/kitt");
        in.setRemoteAddr("127.0.0.1");
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(in, new MockHttpServletResponse(), chain);
        assertThat(chain.getRequest()).isNotNull();
    }

    // --- voice (H-033) ---------------------------------------------------------------------------------------------

    HttpResponse<String> post(String path, byte[] body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void aVoiceUploadNeedsTheSamePeerCheckAndIsAnsweredWithATurnNumber() throws Exception {
        byte[] clip = "how is the box".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(post("/api/voice/turn", clip, "X-Homelab-Client", "kitt").statusCode()).isEqualTo(403);
        assertThat(post("/api/voice/turn", clip, "X-Homelab-Client", "kitt", "Tailscale-User-Login", "x@y").statusCode())
                .isEqualTo(403);
        assertThat(get("/api/voice/audio/1/0", "X-Homelab-Client", "kitt").statusCode()).isEqualTo(403);
        HttpResponse<String> ok = post("/api/voice/turn", clip, "X-Homelab-Client", "kitt", "Tailscale-User-Login", OWNER,
                "Content-Type", "audio/webm");
        assertThat(ok.statusCode()).as(ok.body()).isEqualTo(202);
        assertThat(json.readTree(ok.body()).path("turn").asInt()).isPositive();
        HttpResponse<String> state = get("/api/clients/kitt", "X-Homelab-Client", "kitt", "Tailscale-User-Login", OWNER);
        assertThat(json.readTree(state.body()).path("voice").path("enabled").asBoolean()).isTrue();
        // voice off: the upload is refused
        store.setVoiceSetting("enabled", "off");
        try {
            assertThat(post("/api/voice/turn", clip, "X-Homelab-Client", "kitt", "Tailscale-User-Login", OWNER).statusCode())
                    .isEqualTo(403);
        } finally {
            store.setVoiceSetting("enabled", "on");
        }
    }

    @Test
    void kittsVoiceCallsAreAnsweredForKittsAccountAndRefusedForAnotherOne() throws Exception {
        String[] kitt = {"X-Homelab-Client", "kitt", "Tailscale-User-Login", OWNER};
        HttpResponse<String> state = get("/api/voice/state", kitt);
        assertThat(state.statusCode()).as(state.body()).isEqualTo(200);
        assertThat(json.readTree(state.body()).path("enabled").asBoolean()).isTrue();
        // the list answers 200 whether or not a voice service listens on the default loopback port; the sample is
        // audio or a 502 from the missing service, never a refusal
        HttpResponse<String> list = get("/api/voice/voices", kitt);
        assertThat(list.statusCode()).as(list.body()).isEqualTo(200);
        assertThat(json.readTree(list.body()).path("voices").isArray()).isTrue();
        assertThat(get("/api/voice/voices/en_US-ryan-medium/sample", kitt).statusCode()).isIn(200, 502);
        // /api/voice is only the homelab page's list: with kitt's header it no longer returns the state
        assertThat(get("/api/voice", kitt).body()).isNotEqualTo(state.body());
        account(ownUid() + 1); // another account owns this connection: every voice route refuses
        try {
            for (String path : new String[] {"/api/voice/state", "/api/voice/voices",
                    "/api/voice/voices/en_US-ryan-medium/sample"}) {
                HttpResponse<String> r = get(path, kitt);
                assertThat(r.statusCode()).as(path).isEqualTo(403);
                assertThat(json.readTree(r.body()).path("error").asString())
                        .isEqualTo("refused: not from kitt's service account");
            }
        } finally {
            account(ownUid());
        }
    }

    // --- the streams (H-032) ---------------------------------------------------------------------------------------

    @Autowired
    ConversationStore store;

    int openStreams() throws Exception {
        return json.readTree(get("/api/clients/kitt", "X-Homelab-Client", "kitt", "Tailscale-User-Login", OWNER).body())
                .path("streams").asInt(-1);
    }

    HttpResponse<java.io.InputStream> stream(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET();
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    static String readEvent(java.io.BufferedReader in) throws IOException {
        StringBuilder b = new StringBuilder();
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isEmpty()) {
                return b.toString();
            }
            b.append(line).append('\n');
        }
        return null;
    }

    @Test
    void theStreamsRefuseWhatTheOtherKittRoutesRefuse() throws Exception {
        for (String path : new String[] {"/api/home/stream", "/api/chat/stream", "/api/logs/stream"}) {
            HttpResponse<String> noLogin = get(path, "X-Homelab-Client", "kitt");
            assertThat(noLogin.statusCode()).as(path).isEqualTo(403);
            assertThat(noLogin.headers().firstValue("Content-Type").orElse("")).doesNotContain("event-stream");
            assertThat(get(path, "X-Homelab-Client", "kitt", "Tailscale-User-Login", "x@y").statusCode()).as(path).isEqualTo(403);
            assertThat(get(path, "X-Homelab-Client", "other", "Tailscale-User-Login", OWNER).statusCode()).as(path).isEqualTo(403);
            account(ownUid() + 1);
            assertThat(get(path, "X-Homelab-Client", "kitt", "Tailscale-User-Login", OWNER).statusCode()).as(path).isEqualTo(403);
            account(ownUid());
        }
        assertThat(openStreams()).isZero();
    }

    @Test
    void aChatStreamStartsWithTheSnapshotDeliversAMessageAndIsFreedWhenTheClientCloses() throws Exception {
        int before = openStreams();
        HttpResponse<java.io.InputStream> r = stream("/api/chat/stream", "X-Homelab-Client", "kitt",
                "Tailscale-User-Login", OWNER);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
        java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(r.body()));
        assertThat(readEvent(in)).isEqualTo("retry: 3000\n");
        assertThat(readEvent(in)).startsWith("event: snapshot\ndata: ").contains("\"entries\"");
        assertThat(openStreams()).isEqualTo(before + 1);

        store.append("chris", "discord", "question", "hello from Discord", null, null);
        String update = readEvent(in);
        while (update != null && update.startsWith(":")) {
            update = readEvent(in);  // a heartbeat may come first
        }
        assertThat(update).startsWith("event: update\nid: ").contains("hello from Discord");

        in.close();  // the browser closes the screen
        long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (openStreams() > before && System.nanoTime() < end) {
            Thread.sleep(100);
        }
        assertThat(openStreams()).isEqualTo(before);
    }
}
