package dev.homelab.inbox.home;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import dev.homelab.inbox.home.HomeAssistant.Unreachable;
import dev.homelab.inbox.read.Settings;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** The Home Assistant client against a fake server: the token goes in the header and nowhere else. */
class HaClientTest {

    @Test
    void sendsTheTokenAsBearerAndNeverLeaksItInAnError(@TempDir Path tmp) throws Exception {
        List<String> auth = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/states", ex -> {
            auth.add(String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
            byte[] body = "[{\"entity_id\":\"light.a\",\"state\":\"on\",\"attributes\":{}}]".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/api/services/light/turn_on", ex -> {
            ex.sendResponseHeaders(401, -1);
            ex.close();
        });
        server.start();
        try {
            Path token = tmp.resolve("home-token");
            Files.writeString(token, "s3cret-token\n");
            Path conf = tmp.resolve("conf");
            Files.createDirectories(conf);
            Files.writeString(conf.resolve("inbox.conf"), "HOME_URL=\"http://127.0.0.1:" + server.getAddress().getPort() + "\"\n");
            Settings settings = new Settings(conf, Map.of("HOME_TOKEN_FILE", token.toString()));
            HaClient client = new HaClient(settings, JsonMapper.builder().build());
            assertThat(client.states()).extracting(HomeAssistant.Entity::id).containsExactly("light.a");
            assertThat(auth).containsExactly("Bearer s3cret-token");
            assertThatThrownBy(() -> client.call("light", "turn_on", Map.of("entity_id", "light.a")))
                    .isInstanceOf(Unreachable.class).hasMessageNotContaining("s3cret-token");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aMissingTokenOrADeadServerIsUnreachable(@TempDir Path tmp) throws Exception {
        Path conf = tmp.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("inbox.conf"), "HOME_URL=\"http://127.0.0.1:9\"\n");
        HaClient noToken = new HaClient(new Settings(conf, Map.of("HOME_TOKEN_FILE", tmp.resolve("none").toString())),
                JsonMapper.builder().build());
        assertThatThrownBy(noToken::states).isInstanceOf(Unreachable.class);
        Path token = tmp.resolve("t");
        Files.writeString(token, "x");
        HaClient dead = new HaClient(new Settings(conf, Map.of("HOME_TOKEN_FILE", token.toString())), JsonMapper.builder().build());
        assertThatThrownBy(dead::states).isInstanceOf(Unreachable.class);
    }
}
