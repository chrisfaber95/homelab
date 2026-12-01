package dev.homelab.inbox.home;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.home.HomeAssistant.Entity;
import dev.homelab.inbox.home.HomeIntent.Kind;
import dev.homelab.inbox.home.HomeIntent.Outcome;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** What can and cannot come out of the model's answer (H-019): the validation, the permission and the log. */
class HomeIntentTest {

    static final JsonMapper JSON = JsonMapper.builder().build();

    final List<String> calls = new ArrayList<>();
    final Set<String> off = new java.util.HashSet<>();
    String answer = "{}";
    boolean modelDown;
    HomeStore store;
    HomeIntent intent;
    Path dir;

    @BeforeEach
    void setUp(@TempDir Path tmp) {
        dir = tmp;
        List<Entity> entities = List.of(
                new Entity("light.desk", "on", JSON.readTree("{\"friendly_name\":\"Desk lamp\",\"supported_color_modes\":[\"rgb\"]}")),
                new Entity("light.plain", "off", JSON.readTree("{\"friendly_name\":\"Hall\",\"supported_color_modes\":[\"onoff\"]}")),
                new Entity("scene.movie", "scening", JSON.readTree("{\"friendly_name\":\"Movie\"}")),
                new Entity("sensor.temp", "21", JSON.readTree("{\"friendly_name\":\"Temperature\"}")),
                new Entity("lock.front", "locked", JSON.readTree("{\"friendly_name\":\"Front door\"}")),
                new Entity("light.hidden", "off", JSON.readTree("{\"friendly_name\":\"Hidden\"}")));
        HomeAssistant ha = new HomeAssistant() {
            public List<Entity> states() {
                return entities;
            }

            public Map<String, String> areas() {
                return Map.of();
            }

            public void call(String domain, String service, Map<String, Object> data) {
                calls.add(domain + "." + service + " " + data);
            }
        };
        store = new HomeStore(tmp, JSON);
        for (String id : List.of("light.desk", "light.plain", "scene.movie", "sensor.temp")) {
            store.setPick(id, new HomeStore.Pick(true, false));
        }
        HomePolicy policy = new HomePolicy() {
            public boolean known(String c) {
                return Set.of("kitt", "discord").contains(c);
            }

            public boolean homeControl(String c) {
                return known(c) && !off.contains(c);
            }
        };
        HomeService service = new HomeService(ha, store, policy, Clock.systemUTC());
        intent = new HomeIntent(service, (s, u) -> {
            if (modelDown) {
                throw new IOException("connection refused");
            }
            return answer;
        });
    }

    Outcome say(String text) {
        return intent.interpret("kitt", text);
    }

    @Test
    void aCommandIsCarriedOutAndTheReplySaysWhatWasDoneToWhat() {
        answer = "{\"result\":\"command\",\"item\":\"light.desk\",\"action\":\"colour\",\"colour\":\"red\"}";
        Outcome o = say("desk lamp red");
        assertThat(o.kind()).isEqualTo(Kind.DONE);
        assertThat(o.reply()).isEqualTo("Set Desk lamp to red.");
        assertThat(calls).containsExactly("light.turn_on {entity_id=light.desk, rgb_color=[255, 0, 0]}");
    }

    @Test
    void theActionIsLoggedWithTheClientThatSentIt() throws Exception {
        answer = "{\"result\":\"command\",\"item\":\"scene.movie\",\"action\":\"start\"}";
        intent.interpret("discord", "movie scene");
        String log = Files.readString(dir.resolve("actions.jsonl"));
        assertThat(log).contains("\"client\":\"discord\"", "\"item\":\"scene.movie\"", "\"action\":\"start\"", "ok");
    }

    @Test
    void anUntickedLockOrUnknownItemNeverResultsInACall() {
        for (String item : List.of("light.hidden", "lock.front", "light.nope", "")) {
            calls.clear();
            answer = "{\"result\":\"command\",\"item\":\"" + item + "\",\"action\":\"on\"}";
            Outcome o = say("open the front door");
            assertThat(o.kind()).isEqualTo(Kind.ASK);
            assertThat(calls).isEmpty();
        }
    }

    @Test
    void anActionOutsideTheFixedSetOrForTheWrongKindNeverResultsInACall() {
        for (String body : List.of(
                "{\"result\":\"command\",\"item\":\"light.desk\",\"action\":\"toggle\"}",
                "{\"result\":\"command\",\"item\":\"light.desk\",\"action\":\"start\"}",
                "{\"result\":\"command\",\"item\":\"scene.movie\",\"action\":\"off\"}",
                "{\"result\":\"command\",\"item\":\"sensor.temp\",\"action\":\"on\"}",
                "{\"result\":\"command\",\"item\":\"light.desk\",\"action\":\"unlock\"}")) {
            answer = body;
            assertThat(say("desk lamp").handled()).isTrue();
            assertThat(calls).as(body).isEmpty();
        }
    }

    @Test
    void aBadValueOrColourAsksAndChangesNothing() {
        for (String body : List.of(
                "{\"result\":\"command\",\"item\":\"light.desk\",\"action\":\"brightness\",\"value\":150}",
                "{\"result\":\"command\",\"item\":\"light.desk\",\"action\":\"brightness\",\"value\":\"high\"}",
                "{\"result\":\"command\",\"item\":\"light.desk\",\"action\":\"brightness\"}",
                "{\"result\":\"command\",\"item\":\"light.desk\",\"action\":\"colour\",\"colour\":\"ultraviolet\"}",
                "{\"result\":\"command\",\"item\":\"light.desk\",\"action\":\"colour\",\"rgb\":[1,2,3]}")) {
            answer = body;
            Outcome o = say("desk lamp");
            assertThat(o.kind()).as(body).isEqualTo(Kind.ASK);
            assertThat(o.reply()).endsWith("Nothing was changed.");
        }
        assertThat(calls).isEmpty();
    }

    @Test
    void garbageFromTheModelIsNotAHomeCommand() {
        for (String body : List.of("", "not json", "[]", "{}", "{\"result\":\"delete everything\"}", "\"on\"")) {
            answer = body;
            assertThat(say("lights on").kind()).as(body).isEqualTo(Kind.NOT_HOME);
        }
        assertThat(calls).isEmpty();
    }

    @Test
    void severalOfAKindAndTheMessageNamesNoneMeansAsk() {
        answer = "{\"result\":\"command\",\"item\":\"light.desk\",\"action\":\"off\"}";
        Outcome o = say("lights off");
        assertThat(o.kind()).isEqualTo(Kind.ASK);
        assertThat(o.reply()).contains("Desk lamp", "Hall").endsWith("Nothing was changed.");
        assertThat(calls).isEmpty();
    }

    @Test
    void theModelAskingIsPassedOnWithTheItemsItNamed() {
        answer = "{\"result\":\"ask\",\"candidates\":[\"light.desk\",\"light.plain\",\"lock.front\"]}";
        Outcome o = say("lights");
        assertThat(o.reply()).isEqualTo("Which one do you mean: Desk lamp, Hall? Nothing was changed.");
        assertThat(calls).isEmpty();
    }

    @Test
    void aSceneThatTheModelCallsOnIsStarted() {
        answer = "{\"result\":\"command\",\"item\":\"scene.movie\",\"action\":\"on\"}";
        assertThat(say("movie scene on").reply()).isEqualTo("Started scene Movie.");
        assertThat(calls).hasSize(1);
    }

    @Test
    void anUnsupportedColourIsRefusedByTheServiceAndSaidSo() {
        answer = "{\"result\":\"command\",\"item\":\"light.plain\",\"action\":\"colour\",\"colour\":\"red\"}";
        Outcome o = say("hall red");
        assertThat(o.reply()).startsWith("Not done:").endsWith("Nothing was changed.");
        assertThat(calls).isEmpty();
    }

    @Test
    void homeControlOffRepliesSoAndChangesNothing() throws Exception {
        off.add("kitt");
        answer = "{\"result\":\"command\",\"item\":\"light.desk\",\"action\":\"off\"}";
        assertThat(say("desk lamp off").reply()).isEqualTo("Home control is off.");
        assertThat(calls).isEmpty();
        assertThat(Files.readString(dir.resolve("actions.jsonl"))).contains("refused: home control is off");
        assertThat(intent.interpret("discord", "desk lamp off").kind()).isEqualTo(Kind.DONE);
    }

    @Test
    void withTheLocalModelDownTheReplySaysSoAndNothingChanges() {
        modelDown = true;
        Outcome o = say("lights on");
        assertThat(o.kind()).isEqualTo(Kind.MODEL_DOWN);
        assertThat(o.reply()).startsWith("Home commands are off for now");
        assertThat(o.handled()).isFalse();
        assertThat(calls).isEmpty();
    }

    @Test
    void nothingTickedMeansNoModelCallAndNoHomeCommand() {
        for (String id : List.of("light.desk", "light.plain", "scene.movie", "sensor.temp")) {
            store.setPick(id, new HomeStore.Pick(false, false));
        }
        modelDown = true; // would be reported if it were asked
        assertThat(say("lights on").kind()).isEqualTo(Kind.NOT_HOME);
    }
}
