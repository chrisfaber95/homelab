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
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.springframework.mock.web.MockFilterChain;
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
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

/**
 * The conversation entry stream for chat clients (H-031) over real HTTP with the front door on: the token check, the loopback
 * check, the current state on connect, resume without loss or duplicates, and the switch stopping an open stream.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT,
        properties = {"backend.secret=test-secret", "inbox.front-door.enabled=true"})
class ChatStreamHttpTest {

    static final Path DIR;
    static final Path TOKENS;

    static {
        try {
            DIR = Files.createTempDirectory("chat-stream-http");
            Files.createDirectories(DIR.resolve("config"));
            Files.writeString(DIR.resolve("config/inbox.conf"), "RUNNER_HOME=\"" + DIR.resolve("home") + "\"\n");
            Files.writeString(DIR.resolve("config/clients.json"), ChatActionsTest.CLIENTS);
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
            return new DoorSettings(300, 10, "http://homelab:8105", "homelab-app-kitt", TOKENS, ZoneId.of("UTC"),
                    new DoorSettings.Gate("http://127.0.0.1:8122", "", 8121, "", ""));
        }
    }

    @Value("${local.server.port}")
    int port;

    @Autowired
    ChatEntriesFilter filter;

    @Autowired
    ConversationStore store;

    final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach
    void fresh() throws Exception {
        try (var c = CoreFixture.db().open(); var st = c.createStatement()) {
            st.execute("INSERT INTO kv (key, value) VALUES ('" + ConversationStore.MARKER
                    + "', 'imported') ON CONFLICT (key) DO NOTHING");
            st.execute("TRUNCATE conversation RESTART IDENTITY");
            st.execute("DELETE FROM kv WHERE key LIKE 'switch:%'");
        }
    }

    record Event(String name, String id, String data) {}

    /** An open stream: its events (not the comments) arrive on a queue. */
    final class Stream implements AutoCloseable {
        final BlockingQueue<Event> events = new LinkedBlockingQueue<>();
        final java.io.InputStream in;

        Stream(java.io.InputStream in) {
            this.in = in;
            Thread t = new Thread(this::read);
            t.setDaemon(true);
            t.start();
        }

        void read() {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(in))) {
                String name = null;
                String id = null;
                StringBuilder data = new StringBuilder();
                for (String line = r.readLine(); line != null; line = r.readLine()) {
                    if (line.isEmpty()) {
                        if (name != null) {
                            events.add(new Event(name, id, data.toString()));
                        }
                        name = null;
                        id = null;
                        data.setLength(0);
                    } else if (line.startsWith("event:")) {
                        name = line.substring(6).strip();
                    } else if (line.startsWith("id:")) {
                        id = line.substring(3).strip();
                    } else if (line.startsWith("data:")) {
                        data.append(line.substring(5).strip());
                    }
                }
            } catch (java.io.IOException e) {
                // closed
            }
        }

        Event next() throws InterruptedException {
            return events.poll(5, TimeUnit.SECONDS);
        }

        /** True when nothing arrives for a second. */
        boolean quiet() throws InterruptedException {
            return events.poll(1, TimeUnit.SECONDS) == null;
        }

        @Override
        public void close() throws java.io.IOException {
            in.close();
        }
    }

    HttpResponse<String> getPlain(String authorization) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/chat/stream")).GET();
        if (authorization != null) {
            b.header("Authorization", authorization);
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    Stream open(String lastEventId) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/chat/stream"))
                .header("Authorization", "Bearer tok-discord").GET();
        if (lastEventId != null) {
            b.header("Last-Event-ID", lastEventId);
        }
        HttpResponse<java.io.InputStream> r = HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
        return new Stream(r.body());
    }

    int append(String text) {
        return (Integer) store.append("chris", "discord", "message", text, null, null).get("id");
    }

    @Test
    void theStreamIsRefusedWithoutItsToken() throws Exception {
        for (String header : new String[] {null, "", "Bearer ", "Bearer wrong", "Bearer tok-discord-x"}) {
            HttpResponse<String> r = getPlain(header);
            assertThat(r.statusCode()).as("header " + header).isEqualTo(401);
            assertThat(json.readTree(r.body()).path("error").asString()).isEqualTo("unknown client or token");
        }
    }

    @Test
    void theStreamIsRefusedFromAnAddressThatIsNotLoopback() throws Exception {
        for (String ip : new String[] {"100.85.70.34", "192.168.1.20", "10.0.0.1", "2001:db8::1"}) {
            MockHttpServletRequest in = new MockHttpServletRequest("GET", "/api/chat/stream");
            in.setRemoteAddr(ip);
            in.addHeader("Authorization", "Bearer tok-discord");
            MockHttpServletResponse out = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(in, out, chain);
            assertThat(out.getStatus()).as(ip).isEqualTo(403);
            assertThat(json.readTree(out.getContentAsString()).path("error").asString()).isEqualTo("loopback only");
            assertThat(chain.getRequest()).as("the request went no further from " + ip).isNull();
        }
        for (String ip : new String[] {"127.0.0.1", "::1", "::ffff:127.0.0.1"}) {
            MockHttpServletRequest in = new MockHttpServletRequest("GET", "/api/chat/stream");
            in.setRemoteAddr(ip);
            in.addHeader("Authorization", "Bearer tok-discord");
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(in, new MockHttpServletResponse(), chain);
            assertThat(chain.getRequest()).as(ip).isNotNull();
        }
    }

    @Test
    void aFirstConnectSendsTheCurrentStateAndNoHistory() throws Exception {
        append("one");
        int two = append("two");
        try (Stream s = open(null)) {
            Event state = s.next();
            assertThat(state.name()).isEqualTo("state");
            assertThat(state.id()).isNull();
            var d = json.readTree(state.data());
            assertThat(d.path("discord").asBoolean()).isTrue();
            assertThat(d.path("delivering").asBoolean()).isTrue();
            assertThat(d.path("last").asInt()).isEqualTo(two);
            assertThat(s.quiet()).as("no entry of the history").isTrue();
            int three = append("three");
            Event e = s.next();
            assertThat(e.name()).isEqualTo("entry");
            assertThat(e.id()).isEqualTo(String.valueOf(three));
            assertThat(json.readTree(e.data()).path("text").asString()).isEqualTo("three");
        }
    }

    @Test
    void aResumeGetsEveryLaterEntryOnceAndInOrder() throws Exception {
        int one = append("one");
        int two = append("two");
        int three = append("three");
        try (Stream s = open(String.valueOf(one))) {
            assertThat(s.next().name()).isEqualTo("state");
            assertThat(s.next().id()).isEqualTo(String.valueOf(two));
            assertThat(s.next().id()).isEqualTo(String.valueOf(three));
            assertThat(s.quiet()).as("nothing twice").isTrue();
        }
        int four = append("four");  // written while no stream is open
        try (Stream s = open(String.valueOf(three))) {
            assertThat(s.next().name()).isEqualTo("state");
            assertThat(s.next().id()).isEqualTo(String.valueOf(four));
            assertThat(s.quiet()).as("nothing twice").isTrue();
            int five = append("five");
            assertThat(s.next().id()).isEqualTo(String.valueOf(five));
            assertThat(s.quiet()).isTrue();
        }
    }

    @Test
    void switchingDiscordOffStopsAnOpenStreamAndOnResumesFromTheCursor() throws Exception {
        int one = append("one");
        try (Stream s = open(String.valueOf(one))) {
            assertThat(json.readTree(s.next().data()).path("delivering").asBoolean()).isTrue();
            store.setSwitch("discord", false);
            Event off = s.next();
            assertThat(off.name()).isEqualTo("state");
            assertThat(json.readTree(off.data()).path("delivering").asBoolean()).isFalse();
            assertThat(json.readTree(off.data()).path("discord").asBoolean()).isFalse();
            int two = append("two");
            assertThat(s.quiet()).as("nothing is delivered while Discord is off").isTrue();
            store.setSwitch("discord", true);
            Event on = s.next();
            assertThat(on.name()).isEqualTo("state");
            assertThat(json.readTree(on.data()).path("delivering").asBoolean()).isTrue();
            Event e = s.next();
            assertThat(e.id()).isEqualTo(String.valueOf(two));
            assertThat(s.quiet()).isTrue();
        }
    }

    @Test
    void aStreamOpenedWhileDiscordIsOffIsRefused() throws Exception {
        store.setSwitch("discord", false);
        HttpResponse<String> r = getPlain("Bearer tok-discord");
        assertThat(r.statusCode()).isEqualTo(403);
    }
}
