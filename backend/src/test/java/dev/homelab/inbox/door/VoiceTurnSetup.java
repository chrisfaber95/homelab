package dev.homelab.inbox.door;

import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.home.HomeAssistant;
import dev.homelab.inbox.home.HomeAssistant.Entity;
import dev.homelab.inbox.home.HomeIntent;
import dev.homelab.inbox.home.HomePolicy;
import dev.homelab.inbox.home.HomeService;
import dev.homelab.inbox.home.HomeStore;
import dev.homelab.inbox.voice.ClaudeVoiceAnswerer;
import dev.homelab.inbox.voice.SpokenAudio;
import dev.homelab.inbox.voice.TurnTalk;
import dev.homelab.inbox.voice.TurnTiming;
import dev.homelab.inbox.voice.VoiceClient;
import dev.homelab.inbox.voice.VoiceSettings;
import dev.homelab.inbox.voice.VoiceTurns;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import tools.jackson.databind.JsonNode;

/**
 * A voice turn (H-033) below the HTTP layer: the real turn, settings, conversation, approvals, home intent and answerer on
 * the throwaway database; fakes only for the voice service, the local model, Home Assistant, Claude, the private search and
 * ntfy.
 */
abstract class VoiceTurnSetup {

    static final String CLIENTS = "{\"clients\": {"
            + "\"discord\": {\"permissions\": [\"read\",\"write\",\"ask\"]},"
            + "\"kitt\": {\"permissions\": [\"read\",\"write\",\"ask\",\"approve\"], \"home\": true}}}";

    DoorFixture f;
    VoiceTurns turns;
    VoiceSettings settings;
    ScheduledExecutorService timers;
    ChatActions chat;
    KittDoor kitt;
    final List<String> homeCalls = Collections.synchronizedList(new ArrayList<>());
    final List<Map<String, Object>> events = Collections.synchronizedList(new ArrayList<>());
    final List<String> timeline = Collections.synchronizedList(new ArrayList<>());
    final List<String> claudePrompts = new ArrayList<>();
    final List<String> spokenWith = new ArrayList<>();
    final Map<String, String> modelAnswers = new java.util.HashMap<>();
    String claudeAnswer = "Fine.";
    boolean claudeFails;
    boolean speechFails;
    boolean transcribeFails;

    /** The voice service: the clip's bytes are the phrase, so a test "records" by saying it. */
    final List<String> languages = new ArrayList<>();

    final VoiceClient voice = new VoiceClient() {
        @Override
        public Transcript transcribe(byte[] audio, String contentType, String language) throws IOException {
            languages.add(String.valueOf(language));
            return transcribe(audio, contentType);
        }

        @Override
        public Transcript transcribe(byte[] audio, String contentType) throws IOException {
            if (transcribeFails) {
                throw new IOException("the voice service is down");
            }
            String say = new String(audio, StandardCharsets.UTF_8);
            return switch (say) {
                case "<silence>" -> new Transcript(false, "", "silence", "I did not hear anything.");
                case "<noise>" -> new Transcript(false, "", "noise", "I only heard noise.");
                case "<too_short>" -> new Transcript(false, "", "too_short", "That was too short.");
                default -> new Transcript(true, say, "", "");
            };
        }

        @Override
        public byte[] speak(String text, String chosen) throws IOException {
            if (speechFails) {
                throw new IOException("no speech");
            }
            timeline.add("speak:" + text);
            spokenWith.add(String.valueOf(chosen));
            return ("WAV:" + text).getBytes(StandardCharsets.UTF_8);
        }
    };

    @BeforeEach
    void setUp() throws Exception {
        homeCalls.clear();
        events.clear();
        timeline.clear();
        claudePrompts.clear();
        spokenWith.clear();
        modelAnswers.clear();
        f = new DoorFixture();
        f.reset(CLIENTS);
        HomeAssistant ha = new HomeAssistant() {
            public List<Entity> states() {
                try {
                    return List.of(
                            new Entity("light.desk", "on", DoorFixture.JSON.readTree(
                                    "{\"friendly_name\":\"Desk lamp\",\"supported_color_modes\":[\"rgb\"]}")),
                            new Entity("scene.movie", "scening", DoorFixture.JSON.readTree("{\"friendly_name\":\"Movie\"}")),
                            new Entity("automation.night", "on", DoorFixture.JSON.readTree("{\"friendly_name\":\"Night mode\"}")));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }

            public Map<String, String> areas() {
                return Map.of();
            }

            public void call(String domain, String service, Map<String, Object> data) {
                homeCalls.add(domain + "." + service);
            }
        };
        HomeStore store = new HomeStore(Files.createTempDirectory("voice-home"), DoorFixture.JSON);
        for (String id : List.of("light.desk", "scene.movie", "automation.night")) {
            store.setPick(id, new HomeStore.Pick(true, false));
        }
        HomePolicy policy = new HomePolicy() {
            public boolean known(String c) {
                return c.equals("kitt");
            }

            public boolean homeControl(String c) {
                return c.equals("kitt");
            }
        };
        HomeIntent intent = new HomeIntent(new HomeService(ha, store, policy, Clock.systemUTC()), (system, user) -> {
            String message = user.substring(user.lastIndexOf("Message: ") + "Message: ".length());
            String answer = modelAnswers.get(message);
            if (answer == null) {
                throw new AssertionError("the local model must not be asked about: " + message);
            }
            return answer;
        });
        chat = f.chatWith(Set.of("homelab"), intent);
        kitt = f.kittWith(chat, null);
        f.checks.put("disk", Map.of("status", "OK", "text", "40% used"));
        f.briefs.briefs.put("H-016", new Ports.Brief("H-016", "Chat", "draft"));
        settings = new VoiceSettings(f.store);
        RouteClaude claude = (id, system, prompt) -> {
            claudePrompts.add(prompt);
            return claudeFails ? new RouteAnswer("", true, "no claude") : new RouteAnswer(claudeAnswer, false, "");
        };
        timers = Executors.newSingleThreadScheduledExecutor();
        turns = new VoiceTurns(voice, settings, new ClaudeVoiceAnswerer(claude, () -> f.checks, chat, f.search),
                new TurnTalk(chat, f.store, f.notes), new TurnTiming(Runnable::run, timers, f.clock), e -> {
                    events.add(Contract.sent("VoiceEvent", e));
                    timeline.add("event:" + e.get("stage") + (e.containsKey("index") ? ":" + e.get("index") : ""));
                }, new SpokenAudio(f.clock));
    }

    @AfterEach
    void tearDown() {
        timers.shutdownNow();
    }

    // --- helpers ----------------------------------------------------------------------------------------------------

    /** "approve H-016": the local model says none, Claude reads it as an approval order. */
    void sayApprove() {
        modelAnswers.put("approve H-016", "{\"result\":\"none\"}");
        claudeAnswer = "APPROVE H-016";
        say("approve H-016");
    }

    Result say(String phrase) {
        return turns.accept(phrase.getBytes(StandardCharsets.UTF_8), "audio/webm");
    }

    Map<String, Object> last(String stage) {
        synchronized (events) {
            for (int i = events.size() - 1; i >= 0; i--) {
                if (stage.equals(events.get(i).get("stage"))) {
                    return events.get(i);
                }
            }
        }
        return null;
    }

    String outcome() {
        return String.valueOf(last("done").get("outcome"));
    }

    List<Map<String, Object>> entries() {
        return f.store.read(0, 100);
    }

    /** The newest conversation entry's text of kind answer. */
    String answerText() {
        List<Map<String, Object>> answers = entries().stream().filter(e -> "answer".equals(e.get("kind"))).toList();
        return answers.isEmpty() ? null : String.valueOf(answers.get(answers.size() - 1).get("text"));
    }

    void settle(JsonNode turn) {
        String say = turn.path("say").asString("");
        if (turn.has("model")) {
            modelAnswers.put(say, turn.get("model").toString());
        }
        if (turn.has("claude")) {
            claudeAnswer = turn.get("claude").asString();
        }
        if (turn.has("search")) {
            f.search.answer = Result.of(200, "found", true, "answer", turn.get("search").asString(), "citations", List.of());
        }
    }

    static JsonNode phrases() throws Exception {
        try (var in = VoiceTurnTest.class.getResourceAsStream("/voice/phrases.json")) {
            return DoorFixture.JSON.readTree(in);
        }
    }
}
