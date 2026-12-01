package dev.homelab.inbox.home;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.read.Settings;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** The websocket to Home Assistant against a minimal fake server: auth, subscribe, only ticked items, no polling. */
class HaEventsTest {

    static void send(OutputStream out, String text) throws IOException {
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        out.write(0x81);
        out.write(b.length); // fake messages are under 126 bytes
        out.write(b);
        out.flush();
    }

    static String receive(DataInputStream in) throws IOException {
        in.readByte();
        int len = in.readByte() & 0x7f;
        byte[] mask = new byte[4];
        in.readFully(mask);
        byte[] b = new byte[len];
        in.readFully(b);
        for (int i = 0; i < len; i++) {
            b[i] ^= mask[i % 4];
        }
        return new String(b, StandardCharsets.UTF_8);
    }

    @Test
    void anEventOfATickedItemTriggersOneReadAndOthersDoNot(@TempDir Path tmp) throws Exception {
        List<String> received = new CopyOnWriteArrayList<>();
        try (ServerSocket server = new ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress())) {
            Thread fake = Thread.ofVirtual().start(() -> {
                try (Socket s = server.accept()) {
                    InputStream raw = s.getInputStream();
                    StringBuilder head = new StringBuilder();
                    while (!head.toString().endsWith("\r\n\r\n")) {
                        head.append((char) raw.read());
                    }
                    String key = head.toString().lines().filter(l -> l.toLowerCase().startsWith("sec-websocket-key:"))
                            .findFirst().orElseThrow().split(":", 2)[1].strip();
                    String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                            .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.UTF_8)));
                    OutputStream out = s.getOutputStream();
                    out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                            + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                    send(out, "{\"type\":\"auth_required\"}");
                    DataInputStream in = new DataInputStream(raw);
                    received.add(receive(in));
                    send(out, "{\"type\":\"auth_ok\"}");
                    received.add(receive(in));
                    send(out, "{\"type\":\"event\",\"event\":{\"data\":{\"entity_id\":\"light.other\"}}}");
                    send(out, "{\"type\":\"event\",\"event\":{\"data\":{\"entity_id\":\"light.desk\"}}}");
                    send(out, "{\"type\":\"event\",\"event\":{\"data\":{\"entity_id\":\"light.desk\"}}}");
                    Thread.sleep(1000);
                } catch (Exception e) {
                    received.add("fake server failed: " + e);
                }
            });
            Path conf = tmp.resolve("conf");
            Files.createDirectories(conf);
            Files.writeString(conf.resolve("inbox.conf"), "HOME_URL=\"http://127.0.0.1:" + server.getLocalPort() + "\"\n");
            Path token = tmp.resolve("token");
            Files.writeString(token, "tok-123");
            Settings settings = new Settings(conf, Map.of("HOME_TOKEN_FILE", token.toString()));
            AtomicInteger changes = new AtomicInteger();
            HaEvents events = new HaEvents(settings, JsonMapper.builder().build(), id -> id.equals("light.desk"),
                    changes::incrementAndGet, 50, 100);
            events.start();
            fake.join(5000);
            Thread.sleep(300);
            events.shutdown();
            assertThat(received).hasSize(2);
            assertThat(received.get(0)).contains("\"type\":\"auth\"").contains("tok-123");
            assertThat(received.get(1)).contains("subscribe_events").contains("state_changed");
            // one read after auth_ok, and one for the two merged events of the ticked item; light.other is ignored
            assertThat(changes.get()).isBetween(2, 3);
        }
    }

    @Test
    void whenTheConnectionFailsTheListenerIsToldAndItRetries(@TempDir Path tmp) throws Exception {
        Path conf = tmp.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("inbox.conf"), "HOME_URL=\"http://127.0.0.1:9\"\n");
        AtomicInteger changes = new AtomicInteger();
        HaEvents events = new HaEvents(new Settings(conf, Map.of("HOME_TOKEN_FILE", tmp.resolve("none").toString())),
                JsonMapper.builder().build(), id -> true, changes::incrementAndGet, 20, 50);
        events.start();
        Thread.sleep(600);
        events.shutdown();
        assertThat(changes.get()).isGreaterThanOrEqualTo(2);
    }
}
