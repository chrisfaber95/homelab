package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.home.HomeAssistant;
import dev.homelab.inbox.home.HomeAssistant.Entity;
import dev.homelab.inbox.home.HomeIntent;
import dev.homelab.inbox.home.HomePolicy;
import dev.homelab.inbox.home.HomeService;
import dev.homelab.inbox.home.HomeStore;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Plain messages in the conversation (H-019): a home command is done and answered, anything else goes to the search. */
class HomeChatTest {

    static final String CLIENTS = "{\"clients\": {"
            + "\"discord\": {\"permissions\": [\"read\",\"write\",\"ask\"]},"
            + "\"kitt\": {\"permissions\": [\"read\",\"write\",\"ask\"]},"
            + "\"quiet\": {\"permissions\": [\"read\",\"write\"]}}}";

    DoorFixture f;
    final List<String> calls = new ArrayList<>();
    String answer;
    boolean modelDown;
    ChatActions chat;
    KittDoor kitt;

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset(CLIENTS);
        HomeAssistant ha = new HomeAssistant() {
            public List<Entity> states() {
                return List.of(new Entity("light.desk", "on", DoorFixture.JSON.readTree("{\"friendly_name\":\"Desk lamp\",\"supported_color_modes\":[\"rgb\"]}")));
            }

            public Map<String, String> areas() {
                return Map.of();
            }

            public void call(String domain, String service, Map<String, Object> data) {
                calls.add(domain + "." + service);
            }
        };
        HomeStore store = new HomeStore(Files.createTempDirectory("home-chat"), DoorFixture.JSON);
        store.setPick("light.desk", new HomeStore.Pick(true, false));
        HomePolicy policy = new HomePolicy() {
            public boolean known(String c) {
                return Set.of("kitt", "discord").contains(c);
            }

            public boolean homeControl(String c) {
                return known(c) && !c.equals("discord");
            }
        };
        HomeIntent intent = new HomeIntent(new HomeService(ha, store, policy, Clock.systemUTC()), (s, u) -> {
            if (modelDown) {
                throw new IOException("down");
            }
            return answer;
        });
        chat = new ChatActions(f.tasks, f.taskActions, f.store, f.clients, f.notes, f.notified, f.briefs, f.jobs,
                () -> Set.of("homelab"), f.db, f.clock, f.door, intent);
        kitt = new CheckedKittDoor(chat, f.store, f.clients, f.notes, f.tasks, f.briefs, f.jobs, f.search, () -> Map.of(),
                (key, start) -> new Ports.Chunk(List.of(), 0), f.owner, f.peers, f.background::add, f.clock, f.door,
                DoorFixture.JSON, null);
    }

    List<Map<String, Object>> entries() {
        return f.store.read(0, 20);
    }

    @Test
    void kittsHomeCommandIsDoneAndAnsweredInTheConversationWithoutTheSearch() {
        answer = "{\"result\":\"command\",\"item\":\"light.desk\",\"action\":\"off\"}";
                kitt.answerQuestion("desk lamp off");
        assertThat(calls).containsExactly("light.turn_off");
        Map<String, Object> e = entries().get(0);
        assertThat(e.get("text")).isEqualTo("Turned Desk lamp off.");
        assertThat(e.get("client")).isEqualTo("kitt");
        assertThat(e.get("kind")).isEqualTo("answer");
        assertThat(entries()).hasSize(1);
        assertThat(f.search.asked).isEmpty();
    }

    @Test
    void kittsOtherMessageGoesToTheSearch() {
        answer = "{\"result\":\"none\"}";
        f.search.answer = Result.of(200, "found", true, "answer", "Port 8105.", "citations", List.of());
        kitt.answerQuestion("why did the lights brief get parked?");
        assertThat(calls).isEmpty();
        assertThat(entries().get(0).get("text").toString()).contains("Port 8105.");
    }

    @Test
    void withClaudeAnsweringTheSearchIsNotAskedAndAnEmptyClaudeFallsBackToIt() {
        answer = "{\"result\":\"none\"}";
        f.search.answer = Result.of(200, "found", true, "answer", "Port 8105.", "citations", List.of());
        kitt.answerWith((q, lookingUp) -> "Claude says 8105.");
        kitt.answerQuestion("which port?");
        assertThat(entries().get(0).get("text")).isEqualTo("Claude says 8105.");
        assertThat(f.search.asked).isEmpty();
        kitt.answerWith((q, lookingUp) -> null);
        kitt.answerQuestion("which port?");
        assertThat(entries().get(1).get("text").toString()).contains("Port 8105.");
    }

    @Test
    void aLookupShowsLookingItUpFirstThenTheAnswerAndTheSearchIsNotAsked() {
        answer = "{\"result\":\"none\"}";
        kitt.answerWith((q, lookingUp) -> {
            lookingUp.run();
            return "The voice service failed at 06:57: port 8130 refused.";
        });
        kitt.answerQuestion("show me the last logs of the voice service");
        assertThat(entries()).hasSize(2);
        assertThat(entries().get(0).get("kind")).isEqualTo("notification");
        assertThat(entries().get(0).get("text")).isEqualTo("Looking it up\u2026");
        assertThat(entries().get(1).get("kind")).isEqualTo("answer");
        assertThat(entries().get(1).get("text").toString()).contains("port 8130");
        assertThat(f.search.asked).isEmpty();
    }

    @Test
    void withKittUsesClaudeOffTheSearchAnswersAndClaudeIsNotAsked() {
        answer = "{\"result\":\"none\"}";
        f.search.answer = Result.of(200, "found", true, "answer", "Port 8105.", "citations", List.of());
        List<String> asked = new ArrayList<>();
        kitt.answerWith((q, lookingUp) -> { asked.add(q); return "Claude says 8105."; });
        f.store.setSwitch("kitt_claude", false);
        kitt.answerQuestion("which port?");
        assertThat(asked).isEmpty();
        assertThat(entries().get(0).get("text").toString()).contains("Port 8105.");
        f.store.setSwitch("kitt_claude", true);
        kitt.answerQuestion("which port?");
        assertThat(entries().get(1).get("text")).isEqualTo("Claude says 8105.");
    }

    @Test
    void withTheLocalModelDownKittSaysSoAndStillAnswersFromTheSearch() {
        modelDown = true;
        f.search.answer = Result.of(200, "found", true, "answer", "Port 8105.", "citations", List.of());
        kitt.answerQuestion("lights on");
        assertThat(calls).isEmpty();
        assertThat(entries().get(0).get("text").toString()).startsWith("Home commands are off for now");
        assertThat(entries().get(1).get("text").toString()).contains("Port 8105.");
    }

    @Test
    void discordsMessageActionReturnsTheReplyAndWritesItToTheConversationAsClientDiscord() {
        answer = "{\"result\":\"command\",\"item\":\"light.desk\",\"action\":\"on\"}";
        var r = chat.message("kitt", "desk lamp on");
        assertThat(r.get("handled")).isEqualTo(true);
        assertThat(r.get("reply")).isEqualTo("Turned Desk lamp on.");
        // discord's switch for home control is off in this policy: the same message from discord is refused and says so
        var d = chat.message("discord", "desk lamp on");
        assertThat(d.get("reply")).isEqualTo("Home control is off.");
        assertThat(calls).hasSize(1);
        assertThat(entries()).extracting(e -> e.get("client")).containsExactly("kitt", "discord");
        assertThat(entries().get(1).get("kind")).isEqualTo("message"); // Discord's relay skips its own client's messages
    }

    @Test
    void aNotHomeMessageIsNotHandledAndLeavesNoEntry() {
        answer = "{\"result\":\"none\"}";
        var r = chat.message("discord", "which port?");
        assertThat(r.get("handled")).isEqualTo(false);
        assertThat(r.get("home_off")).isEqualTo(false);
        assertThat(entries()).isEmpty();
    }

    @Test
    void theMessageActionNeedsTheAskPermissionAndAText() {
        assertThat(chat.message("quiet", "lights on").status()).isEqualTo(403);
        assertThat(chat.message("discord", "  ").status()).isEqualTo(400);
        assertThat(calls).isEmpty();
    }
}
