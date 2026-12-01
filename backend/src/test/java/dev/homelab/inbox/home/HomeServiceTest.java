package dev.homelab.inbox.home;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.home.HomeAssistant.Entity;
import dev.homelab.inbox.home.HomeAssistant.Unreachable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The rules of the home module (H-019) against a fake Home Assistant: no network, no real token. */
class HomeServiceTest {

    static final JsonMapper JSON = JsonMapper.builder().build();

    static class FakeHa implements HomeAssistant {
        final List<Entity> entities = new ArrayList<>();
        final List<String> calls = new ArrayList<>();
        boolean down;

        void add(String id, String state, String attrs) {
            entities.add(new Entity(id, state, JSON.readTree(attrs)));
        }

        @Override
        public List<Entity> states() {
            if (down) {
                throw new Unreachable("down");
            }
            return entities;
        }

        @Override
        public Map<String, String> areas() {
            return Map.of("light.desk", "Study", "scene.movie", "Living room");
        }

        @Override
        public void call(String domain, String service, Map<String, Object> data) {
            if (down) {
                throw new Unreachable("down");
            }
            calls.add(domain + "." + service + " " + data);
        }
    }

    final Set<String> off = new HashSet<>();
    FakeHa ha;
    HomeStore store;
    HomeService service;
    Path dir;

    @BeforeEach
    void setUp(@TempDir Path tmp) {
        dir = tmp;
        ha = new FakeHa();
        ha.add("light.desk", "on", "{\"friendly_name\":\"Desk\",\"brightness\":128,\"supported_color_modes\":[\"rgb\"]}");
        ha.add("light.plain", "off", "{\"supported_color_modes\":[\"onoff\"]}");
        ha.add("switch.fan", "unavailable", "{}");
        ha.add("scene.movie", "scening", "{}");
        ha.add("automation.night", "on", "{}");
        ha.add("sensor.temp", "21.5", "{\"unit_of_measurement\":\"C\"}");
        ha.add("lock.front", "locked", "{}");
        ha.add("cover.garage", "closed", "{}");
        store = new HomeStore(tmp, JSON);
        HomePolicy policy = new HomePolicy() {
            public boolean known(String c) {
                return Set.of("kitt", "homelab", "discord").contains(c);
            }

            public boolean homeControl(String c) {
                return known(c) && !off.contains(c) && store.switchOn(c);
            }
        };
        service = new HomeService(ha, store, policy, Clock.systemUTC());
    }

    String log() throws Exception {
        return Files.readString(dir.resolve("actions.jsonl"));
    }

    JsonNode params(String json) {
        return JSON.readTree(json);
    }

    @Test
    void anUntickedItemIsRefusedAndLoggedWhicheverClientSent() throws Exception {
        for (String client : List.of("kitt", "homelab", "discord")) {
            var r = service.act(client, "light.desk", "on", params("{}"));
            assertThat(r.status()).isEqualTo(403);
            assertThat(r.body().get("error").toString()).contains("not on the picked list");
        }
        assertThat(ha.calls).isEmpty();
        String log = log();
        assertThat(log.lines().count()).isEqualTo(3);
        assertThat(log).contains("\"client\":\"discord\"", "\"item\":\"light.desk\"", "refused: this item is not on the picked list", "\"time\"");
    }

    @Test
    void aTickedItemTakesTheAllowedActionsOnly() throws Exception {
        for (String id : List.of("light.desk", "scene.movie", "automation.night", "switch.fan")) {
            service.pick("kitt", id, true, false);
        }
        assertThat(service.act("kitt", "light.desk", "on", params("{}")).status()).isEqualTo(200);
        assertThat(service.act("kitt", "light.desk", "brightness", params("{\"value\":40}")).status()).isEqualTo(200);
        assertThat(service.act("kitt", "light.desk", "colour", params("{\"rgb\":[255,0,0]}")).status()).isEqualTo(200);
        assertThat(service.act("kitt", "scene.movie", "start", params("{}")).status()).isEqualTo(200);
        assertThat(service.act("kitt", "automation.night", "run", params("{}")).status()).isEqualTo(200);
        assertThat(service.act("kitt", "automation.night", "off", params("{}")).status()).isEqualTo(200);
        assertThat(ha.calls).containsExactly(
                "light.turn_on {entity_id=light.desk}",
                "light.turn_on {entity_id=light.desk, brightness_pct=40}",
                "light.turn_on {entity_id=light.desk, rgb_color=[255, 0, 0]}",
                "scene.turn_on {entity_id=scene.movie}",
                "automation.trigger {entity_id=automation.night}",
                "automation.turn_off {entity_id=automation.night}");
        ha.calls.clear();
        // not allowed: wrong kind for the action, and out of range values
        for (String[] bad : new String[][] {
                {"scene.movie", "off", "{}"}, {"scene.movie", "on", "{}"}, {"switch.fan", "brightness", "{\"value\":5}"},
                {"switch.fan", "run", "{}"}, {"automation.night", "start", "{}"}, {"light.desk", "delete", "{}"},
                {"light.desk", "brightness", "{\"value\":101}"}, {"light.desk", "colour", "{\"rgb\":[1,2]}"},
                {"light.desk", "toggle", "{}"}}) {
            var r = service.act("kitt", bad[0], bad[1], params(bad[2]));
            assertThat(r.status()).as(bad[0] + " " + bad[1]).isEqualTo(403);
        }
        assertThat(ha.calls).isEmpty();
        assertThat(log()).contains("refused: this action is not allowed on a scene");
    }

    @Test
    void aLightWithoutColourRefusesColourAndBrightness() {
        service.pick("kitt", "light.plain", true, false);
        assertThat(service.act("kitt", "light.plain", "colour", params("{\"rgb\":[1,2,3]}")).status()).isEqualTo(403);
        assertThat(service.act("kitt", "light.plain", "brightness", params("{\"value\":3}")).status()).isEqualTo(403);
        assertThat(service.act("kitt", "light.plain", "on", params("{}")).status()).isEqualTo(200);
    }

    @Test
    void lockAlarmGarageCoverAndCameraCannotBeTickedOrListed() {
        for (String id : List.of("lock.front", "cover.garage", "camera.door", "alarm_control_panel.home")) {
            assertThat(service.pick("kitt", id, true, false).status()).isEqualTo(400);
            assertThat(service.act("kitt", id, "on", params("{}")).status()).isEqualTo(403);
        }
        String listing = service.items("kitt").body().toString();
        assertThat(listing).doesNotContain("lock.front", "cover.garage");
        assertThat(store.picked()).isEmpty();
    }

    @Test
    void theOffSwitchOfOneClientRefusesItsActionsButKeepsTheState() throws Exception {
        service.pick("kitt", "light.desk", true, false);
        off.add("discord");  // the permission in the config
        var refused = service.act("discord", "light.desk", "off", params("{}"));
        assertThat(refused.status()).isEqualTo(403);
        assertThat(refused.body().get("error")).isEqualTo("home control is off");
        var state = service.state("discord");
        assertThat(state.status()).isEqualTo(200);
        assertThat(state.body().get("home_control")).isEqualTo(false);
        assertThat((List<?>) state.body().get("items")).hasSize(1);
        assertThat(service.act("kitt", "light.desk", "off", params("{}")).status()).isEqualTo(200);
        // the runtime switch, no restart
        service.setSwitch("kitt", false);
        assertThat(service.act("kitt", "light.desk", "on", params("{}")).body().get("error")).isEqualTo("home control is off");
        assertThat(service.state("kitt").body().get("home_control")).isEqualTo(false);
        service.setSwitch("kitt", true);
        assertThat(service.act("kitt", "light.desk", "on", params("{}")).status()).isEqualTo(200);
        assertThat(log()).contains("\"client\":\"discord\"", "refused: home control is off");
    }

    @Test
    void aTickedItemHomeAssistantNoLongerKnowsIsMissingInEditModeOnly() {
        service.pick("kitt", "light.desk", true, true);
        service.pick("kitt", "scene.movie", true, false);
        ha.entities.removeIf(e -> e.id().equals("scene.movie"));
        var edit = service.items("homelab").body();
        assertThat(edit.get("missing").toString()).contains("scene.movie", "missing=true");
        var state = service.state("kitt").body();
        assertThat(state.toString()).doesNotContain("scene.movie");
        assertThat((List<?>) state.get("items")).hasSize(1);
        // the tick stays: it comes back when Home Assistant knows it again
        assertThat(store.picked()).containsKey("scene.movie");
    }

    @Test
    void editModeReportsTheSwitchOfEveryClient() {
        service.setSwitch("discord", false);
        var clients = (java.util.Map<?, ?>) service.items("homelab").body().get("clients");
        assertThat(clients.get("discord").toString()).contains("switch=false", "home_control=false");
        assertThat(clients.get("kitt").toString()).contains("switch=true");
    }

    @Test
    void theStateHasTheHeaderAndTheCapabilities() {
        service.pick("kitt", "light.desk", true, true);
        service.pick("kitt", "light.plain", true, false);
        service.pick("kitt", "switch.fan", true, false);
        var state = service.state("kitt").body();
        assertThat(state.get("reachable")).isEqualTo(true);
        assertThat(state.get("lights_on")).isEqualTo(1);
        assertThat(state.get("unavailable")).isEqualTo(List.of("switch.fan"));
        @SuppressWarnings("unchecked")
        var desk = ((List<Map<String, Object>>) state.get("items")).get(0);
        assertThat(desk).containsEntry("supports_colour", true).containsEntry("supports_brightness", true)
                .containsEntry("brightness", 50).containsEntry("area", "Study").containsEntry("card", true);
        assertThat(service.state("nobody").status()).isEqualTo(400);
    }

    @Test
    void whenHomeAssistantIsDownItIsReportedUnreachable() {
        service.pick("kitt", "light.desk", true, false);
        ha.down = true;
        assertThat(service.state("kitt").body()).containsEntry("reachable", false);
        assertThat(service.items("kitt").body()).containsEntry("reachable", false);
        assertThat(service.act("kitt", "light.desk", "on", params("{}")).status()).isEqualTo(502);
        assertThat(store.picked()).containsKey("light.desk");  // the list survives
    }
}
