package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.door.DoorFixture.Reply;
import dev.homelab.inbox.home.HomeAssistant;
import dev.homelab.inbox.home.HomeAssistant.Entity;
import dev.homelab.inbox.home.HomePolicy;
import dev.homelab.inbox.home.HomeService;
import dev.homelab.inbox.home.HomeStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Home through kitt's door (H-032): always client kitt, the same gate check, the home switch and the shared ticks. */
class KittHomeDoorTest {

    DoorFixture f;
    DoorHttp http;
    HomeStore store;
    Path dir;
    final List<String> calls = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset(KittDoorTest.clients(KittDoorTest.ALL));
        HomeAssistant ha = new HomeAssistant() {
            public List<Entity> states() {
                return List.of(
                        new Entity("light.desk", "on", DoorFixture.JSON.readTree("{\"friendly_name\":\"Desk\"}")),
                        new Entity("light.hall", "off", DoorFixture.JSON.readTree("{\"friendly_name\":\"Hall\"}")));
            }

            public Map<String, String> areas() {
                return Map.of();
            }

            public void call(String domain, String service, Map<String, Object> data) {
                calls.add(domain + "." + service + " " + data.get("entity_id"));
            }
        };
        dir = Files.createTempDirectory("home-door");
        store = new HomeStore(dir, DoorFixture.JSON);
        store.setPick("light.desk", new HomeStore.Pick(true, false));
        HomePolicy policy = new HomePolicy() {
            public boolean known(String c) {
                return Set.of("kitt", "homelab", "discord").contains(c);
            }

            public boolean homeControl(String c) {
                return known(c) && store.switchOn(c);
            }
        };
        HomeService home = new HomeService(ha, store, policy, Clock.systemUTC());
        KittDoor kitt = new CheckedKittDoor(f.chat, f.store, f.clients, f.notes, f.tasks, f.briefs, f.jobs, f.search,
                () -> Map.of(), (key, start) -> new Ports.Chunk(List.of(), 0), f.owner, f.peers, f.background::add,
                f.clock, f.door, DoorFixture.JSON, home);
        http = new DoorHttp(kitt, f.chatDoor, DoorFixture.JSON);
    }

    @AfterEach
    void tearDown() {
        http.close();
    }

    Reply call(String method, String path, String body, Map<String, String> extra) throws Exception {
        Map<String, String> h = new HashMap<>(Map.of("X-Homelab-Client", "kitt", "Tailscale-User-Login",
                DoorFixture.OWNER, "Content-Type", "application/json"));
        h.putAll(extra);
        return DoorFixture.call(http.port(), method, path, body, h);
    }

    Reply post(String path, String body) throws Exception {
        return call("POST", path, body, Map.of());
    }

    String actionsLog() throws Exception {
        return Files.readString(dir.resolve("actions.jsonl"));
    }

    @Test
    void aCallClaimingAnotherClientIsStillKitt() throws Exception {
        store.setSwitch("kitt", false);
        store.setSwitch("homelab", true);
        // the body names the homelab page, whose control is on: the door still acts as kitt, whose control is off
        Reply r = post("/api/home/action", "{\"client\":\"homelab\",\"item\":\"light.desk\",\"action\":\"on\"}");
        assertThat(r.status()).isEqualTo(403);
        assertThat(calls).isEmpty();
        assertThat(actionsLog()).contains("\"client\":\"kitt\"").doesNotContain("homelab");
        Reply s = call("GET", "/api/home/state?client=homelab", null, Map.of());
        assertThat(s.status()).isEqualTo(200);
        assertThat(s.body().path("home_control").asBoolean()).isFalse();
    }

    @Test
    void gateIdentityAndAccountAreCheckedForHome() throws Exception {
        assertThat(call("GET", "/api/home/state", null, Map.of()).status()).isEqualTo(200);
        assertThat(call("GET", "/api/home/state", null, Map.of("Tailscale-User-Login", "other@x")).status()).isEqualTo(403);
        assertThat(call("GET", "/api/home/items", null, Map.of("Tailscale-User-Login", "")).status()).isEqualTo(403);
        f.peers.peer = port -> OptionalLong.of(1000);
        assertThat(call("GET", "/api/home/state", null, Map.of()).status()).isEqualTo(403);
        assertThat(post("/api/home/action", "{\"item\":\"light.desk\",\"action\":\"on\"}").status()).isEqualTo(403);
        assertThat(post("/api/home/pick", "{\"item\":\"light.hall\",\"shown\":true}").status()).isEqualTo(403);
        assertThat(calls).isEmpty();
        assertThat(store.picked()).containsOnlyKeys("light.desk");
    }

    @Test
    void withTheSwitchOffStateIsReturnedAndActionsAreRefused() throws Exception {
        store.setSwitch("kitt", false);
        Reply s = call("GET", "/api/home/state", null, Map.of());
        assertThat(s.status()).isEqualTo(200);
        assertThat(s.body().path("home_control").asBoolean()).isFalse();
        assertThat(s.body().path("home_control_message").asString()).isEqualTo(HomeService.CONTROL_OFF);
        Reply a = post("/api/home/action", "{\"item\":\"light.desk\",\"action\":\"off\"}");
        assertThat(a.status()).isGreaterThanOrEqualTo(400);
        assertThat(a.body().toString()).contains(HomeService.CONTROL_OFF);
        assertThat(calls).isEmpty();
    }

    @Test
    void anActionOnAnUntickedItemIsRefusedAndLoggedAsKitt() throws Exception {
        Reply a = post("/api/home/action", "{\"item\":\"light.hall\",\"action\":\"on\"}");
        assertThat(a.status()).isGreaterThanOrEqualTo(400);
        assertThat(calls).isEmpty();
        assertThat(actionsLog()).contains("\"client\":\"kitt\"").contains("light.hall").contains("refused");
        // a ticked item works
        assertThat(post("/api/home/action", "{\"item\":\"light.desk\",\"action\":\"off\"}").status()).isEqualTo(200);
        assertThat(calls).containsExactly("light.turn_off light.desk");
    }

    @Test
    void ticksThroughTheDoorAreTheStoredChoiceOfThePage() throws Exception {
        assertThat(post("/api/home/pick", "{\"item\":\"light.hall\",\"shown\":true}").status()).isEqualTo(200);
        // a fresh store over the same directory is what the homelab page reads after a reload
        assertThat(new HomeStore(dir, DoorFixture.JSON).picked()).containsKeys("light.desk", "light.hall");
        store.setPick("light.desk", new HomeStore.Pick(false, false)); // the page unticks
        Reply items = call("GET", "/api/home/items", null, Map.of());
        assertThat(items.status()).isEqualTo(200);
        assertThat(items.body().toString()).contains("light.hall");
        assertThat(post("/api/home/pick", "{\"item\":\"light.hall\",\"shown\":false}").status()).isEqualTo(200);
        assertThat(new HomeStore(dir, DoorFixture.JSON).picked()).doesNotContainKey("light.hall");
    }
}
