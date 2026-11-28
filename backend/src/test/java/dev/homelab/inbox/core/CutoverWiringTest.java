package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.InboxBackendApplication;
import dev.homelab.inbox.frontdoor.Csrf;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The whole application starts with the settings of the cut-over drop-in (changes/0011-inbox-java-cutover,
 * 10-cutover.conf): a real web server, the front door on, live effects, the kitt gate on, the scheduler still off (as in
 * the first restart of apply.sh). No bean is replaced by a test double except the command runner, so a bean that Spring
 * cannot build in that configuration fails here, not on the box. On 2026-11-28 the cut-over crashed seven times on
 * {@code Csrf} ("No default constructor found"): every other test replaced that bean, and {@link EffectsSwitchTest}
 * starts without a web server, so the front door's beans were never built by Spring. It also checks what the
 * cut-over's apply.sh needs from the box: GET /api/backend/health on loopback answers 200 with the front door on (it was
 * 403: the owner check refuses the box itself), and nothing else does. The tailnet connector
 * ({@code inbox.public.port}) and the kitt gate run on lo here; sharing 8105 with the tailnet address is only possible on
 * the box (PublicConnectorTest checks that configuration).
 */
class CutoverWiringTest {

    private static int freePort() throws java.io.IOException {
        try (var s = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        }
    }

    @Test
    void theApplicationStartsWithTheCutoverSettings(@TempDir Path tmp) throws Exception {
        Path config = Files.createDirectories(tmp.resolve("config"));
        int publicPort = freePort();
        int gatePort = freePort();
        // The kitt gate as on the box, but on loopback (KITT_GATE_HOST is the tailnet address there).
        Files.writeString(config.resolve("inbox.conf"), "KITT_GATE_HOST=\"127.0.0.1\"\nKITT_GATE_PORT=" + gatePort + "\n");
        List<String> commands = new CopyOnWriteArrayList<>();
        CommandRunner fake = c -> {
            commands.add(String.join(" ", c.args()));
            return new CommandRunner.Finished(1, "", "fake", false);
        };
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(InboxBackendApplication.class)
                .web(WebApplicationType.SERVLET)
                .initializers(c -> ((org.springframework.context.support.GenericApplicationContext) c).getBeanFactory()
                        .registerSingleton("commandRunner", fake))
                // arguments, not .properties() defaults: application.properties sets server.port from BACKEND_PORT and
                // inbox.config-dir from INBOX_CONFIG_DIR, and on the box those defaults are the live ones
                .run("--backend.secret=x", "--inbox.config-dir=" + config,
                        "--spring.datasource.url=" + CoreFixture.url(), "--spring.datasource.username=" + CoreFixture.user(),
                        "--server.address=127.0.0.1", "--server.port=0", "--inbox.front-door.enabled=true", "--core.effects=live", "--kitt.gate.enabled=true",
                        "--core.scheduler.enabled=false",
                        // the tailnet connector and PublicPortGuard, on lo instead of tailscale0 (a port of its own: lo's
                        // only IPv4 address is the main address, so it cannot share the port as on the box)
                        "--inbox.public.port=" + publicPort, "--inbox.public.interface=lo",
                        "--inbox.public.cidr=127.0.0.0/8")) {
            assertThat(ctx.getBean(Csrf.class)).as("built by Spring, not by a test").isExactlyInstanceOf(Csrf.class);
            assertThat(ctx.getBean(Effects.RoundRunner.class)).isExactlyInstanceOf(LiveEffects.class);
            assertThat(ctx.getBeanNamesForType(SchedulerLoop.class)).isEmpty();
            int port = ((WebServerApplicationContext) ctx).getWebServer().getPort();
            HttpResponse<String> health = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/backend/health")).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(health.statusCode()).isEqualTo(200);
            assertThat(health.body()).contains("\"status\":\"ok\"");
            // Only health: any other route is still refused from the box itself (the owner check).
            HttpResponse<String> other = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/overview")).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(other.statusCode()).isEqualTo(403);
            HttpResponse<String> post = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/backend/health")).POST(HttpRequest.BodyPublishers.noBody())
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertThat(post.statusCode()).as("only GET skips the owner check").isEqualTo(403);
            // The second connector answers, and PublicPortGuard keeps the chat door refused on it.
            HttpResponse<String> chat = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + publicPort + "/api/chat/action")).POST(HttpRequest.BodyPublishers.noBody())
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertThat(chat.statusCode()).isEqualTo(403);
            assertThat(chat.body()).contains("loopback only");
            // The kitt gate binds (it keeps trying in the background, so wait for it a little).
            boolean gate = false;
            for (int i = 0; i < 50 && !gate; i++) {
                try (var socket = new java.net.Socket("127.0.0.1", gatePort)) {
                    gate = true;
                } catch (java.io.IOException e) {
                    Thread.sleep(100);
                }
            }
            assertThat(gate).as("the kitt gate listens on " + gatePort).isTrue();
        }
    }
}
