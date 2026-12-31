package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.door.DoorFixture.Reply;
import dev.homelab.inbox.home.HomeAssistant;
import dev.homelab.inbox.limit.LimitBox;
import dev.homelab.inbox.own.OwnService;
import dev.homelab.inbox.own.OwnSettings;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Kitt's own actions (H-036), the box side: the switch "Kitt acts on its own" (off by default, read live, never set from
 * kitt's door), the first-time setup (presence entities, what "after dark" means: kitt reads and writes it) and the
 * usage-limit status, all over kitt's door.
 */
class OwnActionsTest {

    DoorFixture f;
    DoorHttp http;
    OwnSettings settings;
    OwnService own;
    LimitBox limit;
    final List<HomeAssistant.Entity> entities = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset(KittDoorTest.clients(KittDoorTest.ALL));
        settings = new OwnSettings(f.store, DoorFixture.JSON);
        limit = new LimitBox(new LimitBox.At("2026-12-09T10:00:00Z"));
        HomeAssistant ha = new HomeAssistant() {
            @Override
            public List<Entity> states() {
                return entities;
            }

            @Override
            public Map<String, String> areas() {
                return Map.of();
            }

            @Override
            public void call(String domain, String service, Map<String, Object> data) {
                throw new AssertionError("setting up kitt's own actions never acts on the home");
            }
        };
        own = new OwnService(settings, limit.memory, ha);
        f.kitt.attachOwn(own);
        http = new DoorHttp(f.kitt, f.chatDoor, DoorFixture.JSON);
    }

    @AfterEach
    void tearDown() {
        http.close();
    }

    Reply call(String method, String path, String body) throws Exception {
        Map<String, String> h = new HashMap<>(Map.of("X-Homelab-Client", "kitt", "Tailscale-User-Login", DoorFixture.OWNER,
                "Content-Type", "application/json"));
        return DoorFixture.call(http.port(), method, path, body, h);
    }

    JsonNode own() throws Exception {
        Reply r = call("GET", "/api/own", null);
        assertThat(r.status()).isEqualTo(200);
        return r.body();
    }

    // --- the switch ---------------------------------------------------------------------------------------------------

    @Test
    void switchIsOffByDefaultAndWhenNothingIsStored() throws Exception {
        assertThat(settings.enabled()).isFalse();
        assertThat(own().path("enabled").asBoolean(true)).isFalse();
        assertThat(own().path("switch").asBoolean(true)).isFalse();
        f.store.setOwnSetting("enabled", "garbage"); // anything but "on" is off
        assertThat(settings.enabled()).isFalse();
    }

    @Test
    void switchIsReadLiveWithoutARestart() throws Exception {
        f.store.setOwnSetting("enabled", "on");
        assertThat(own().path("enabled").asBoolean(false)).isTrue();
        f.store.setOwnSetting("enabled", "off");
        assertThat(own().path("enabled").asBoolean(true)).isFalse();
        f.store.setOwnSetting("enabled", "on");
        assertThat(own().path("enabled").asBoolean(false)).isTrue();
    }

    @Test
    void switchStaysStoredButActsOnNothingWhileKittItselfIsOff() throws Exception {
        f.store.setOwnSetting("enabled", "on");
        f.store.setSwitch("kitt", false);
        assertThat(settings.enabled()).isFalse();
        assertThat(settings.switchedOn()).isTrue(); // what was learned and chosen is kept
        f.store.setSwitch("kitt", true);
        assertThat(settings.enabled()).isTrue();
    }

    @Test
    void kittCannotTurnTheSwitchOn() throws Exception {
        assertThat(call("POST", "/api/own/setup", "{\"enabled\": true}").status()).isEqualTo(403);
        assertThat(call("POST", "/api/own/setup", "{\"switch\": true, \"dark_mode\": \"sunset\"}").status()).isEqualTo(403);
        assertThat(settings.enabled()).isFalse();
        assertThat(f.store.ownSetting("dark_mode")).isNull(); // the refused call stored nothing
    }

    // --- the setup ----------------------------------------------------------------------------------------------------

    @Test
    void setupStartsWithSunsetAndNoPresenceEntities() throws Exception {
        JsonNode s = own();
        assertThat(s.path("setup_done").asBoolean(true)).isFalse();
        assertThat(s.path("presence_entities")).isEmpty();
        assertThat(s.path("dark").path("mode").asString()).isEqualTo("sunset");
    }

    @Test
    void setupIsStoredAndReadBack() throws Exception {
        Reply r = call("POST", "/api/own/setup",
                "{\"presence_entities\": [\"person.chris\", \"device_tracker.phone\", \"person.chris\"], \"dark_mode\": \"time\", \"dark_time\": \"21:30\"}");
        assertThat(r.status()).isEqualTo(200);
        JsonNode s = own();
        assertThat(s.path("setup_done").asBoolean(false)).isTrue();
        assertThat(s.path("presence_entities").valueStream().map(JsonNode::asString)).containsExactly("person.chris", "device_tracker.phone");
        assertThat(s.path("dark").path("mode").asString()).isEqualTo("time");
        assertThat(s.path("dark").path("time").asString()).isEqualTo("21:30");
        // kitt applies a better value Chris said yes to: a partial write changes only what it names
        assertThat(call("POST", "/api/own/setup", "{\"dark_mode\": \"sunset\"}").status()).isEqualTo(200);
        s = own();
        assertThat(s.path("dark").path("mode").asString()).isEqualTo("sunset");
        assertThat(s.path("presence_entities")).hasSize(2);
        assertThat(settings.enabled()).isFalse(); // setting up never turns the switch on
    }

    @Test
    void badSetupValuesAreRefusedAndNothingIsStored() throws Exception {
        for (String body : List.of("{\"presence_entities\": []}", "{\"presence_entities\": [\"lock.front_door\"]}",
                "{\"presence_entities\": \"person.chris\"}", "{\"presence_entities\": [\"person.chris\"], \"dark_mode\": \"midnight\"}",
                "{\"dark_mode\": \"time\"}", "{\"dark_mode\": \"time\", \"dark_time\": \"25:99\"}", "{\"dark_time\": \"dusk\"}")) {
            assertThat(call("POST", "/api/own/setup", body).status()).as(body).isEqualTo(400);
        }
        assertThat(f.store.ownSetting("presence_entities")).isNull();
        assertThat(f.store.ownSetting("dark_mode")).isNull();
        assertThat(f.store.ownSetting("dark_time")).isNull();
    }

    @Test
    void readingNeedsReadAndWritingNeedsWrite() throws Exception {
        f.reset(KittDoorTest.clients(List.of("read")));
        assertThat(call("GET", "/api/own", null).status()).isEqualTo(200);
        assertThat(call("POST", "/api/own/setup", "{\"dark_mode\": \"sunset\"}").status()).isEqualTo(403);
        f.reset(KittDoorTest.clients(List.of("write")));
        assertThat(call("GET", "/api/own", null).status()).isEqualTo(403);
    }

    @Test
    void presenceCandidatesComeFromHomeAssistant() {
        var mapper = DoorFixture.JSON;
        entities.add(new HomeAssistant.Entity("person.chris", "home", mapper.createObjectNode().put("friendly_name", "Chris")));
        entities.add(new HomeAssistant.Entity("light.hall", "on", mapper.createObjectNode()));
        entities.add(new HomeAssistant.Entity("binary_sensor.door", "off", mapper.createObjectNode().put("device_class", "door")));
        entities.add(new HomeAssistant.Entity("binary_sensor.hall_motion", "on", mapper.createObjectNode().put("device_class", "occupancy")));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) own.candidates().get("entities");
        assertThat(list.stream().map(m -> m.get("id"))).containsExactly("binary_sensor.hall_motion", "person.chris");
    }

    // --- the usage limit ----------------------------------------------------------------------------------------------

    @Test
    void aReachedLimitStopsKittFromStartingTasks() throws Exception {
        limit.memory.answered("inbox task");
        assertThat(own().path("usage_limit").path("reached").asBoolean(true)).isFalse();
        assertThat(own().path("may_start_tasks").asBoolean(false)).isTrue();
        limit.memory.reached("inbox task", java.time.Instant.parse("2026-12-09T14:00:00Z"));
        JsonNode s = own();
        assertThat(s.path("usage_limit").path("reached").asBoolean(false)).isTrue();
        assertThat(s.path("usage_limit").path("resets_at").asString()).isEqualTo("2026-12-09T14:00:00Z");
        assertThat(s.path("may_start_tasks").asBoolean(true)).isFalse();
        assertThat(call("GET", "/api/own/limit", null).body().path("reached").asBoolean(false)).isTrue();
    }

    @Test
    void onlyThePostSpendsAClaudeCall() throws Exception {
        own();
        call("GET", "/api/own/limit", null);
        call("GET", "/api/own/limit?check=1", null);
        assertThat(limit.probes()).isZero();
        assertThat(call("POST", "/api/own/limit/check", "{}").status()).isEqualTo(200);
        assertThat(limit.probes()).isEqualTo(1);
    }

    @Test
    void anUnknownLimitReadsAsUnknownAndDoesNotStopAStart() throws Exception {
        JsonNode lim = call("GET", "/api/own/limit", null).body();
        assertThat(lim.path("state").asString()).isEqualTo("unknown");
        assertThat(lim.path("reached").isNull()).isTrue();
        assertThat(own().path("may_start_tasks").asBoolean(false)).isTrue();
    }

    // --- the routes kitt's act loop calls ---------------------------------------------------------------------------

    @Test
    void kittReadsTheSwitchAndTheSetupOnTheRoutesItCalls() throws Exception {
        assertThat(call("GET", "/api/kitt/acts-on-its-own", null).body().path("enabled").asBoolean(true)).isFalse();
        f.store.setOwnSetting("enabled", "on");
        assertThat(call("GET", "/api/kitt/acts-on-its-own", null).body().path("enabled").asBoolean(false)).isTrue();
        JsonNode before = call("GET", "/api/kitt/own-setup", null).body();
        assertThat(before.path("presence_entities")).isEmpty();
        assertThat(before.path("after_dark").isNull()).isTrue();
        assertThat(call("POST", "/api/own/setup", "{\"presence_entities\":[\"person.a\"],\"dark_mode\":\"sunset\"}").status()).isEqualTo(200);
        JsonNode after = call("GET", "/api/kitt/own-setup", null).body();
        assertThat(after.path("presence_entities").get(0).asString()).isEqualTo("person.a");
        assertThat(after.path("after_dark").path("mode").asString()).isEqualTo("sunset");
    }
}
