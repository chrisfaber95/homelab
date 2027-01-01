package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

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
import dev.homelab.inbox.voice.VoiceClient;
import dev.homelab.inbox.voice.VoiceSettings;
import dev.homelab.inbox.voice.VoiceTurns;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Kitt's voice turn (H-033) end to end below the HTTP layer: the real turn, settings, conversation, approvals, home
 * intent and answerer on the throwaway database; fakes only for the voice service, the local model, Home Assistant, Claude,
 * the private search and ntfy. {@code voice/phrases.json} holds the recorded English phrases and what each must lead to.
 */
class VoiceTurnTest {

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
        chat = new ChatActions(f.tasks, f.taskActions, f.store, f.clients, f.notes, f.notified, f.briefs, f.jobs,
                () -> Set.of("homelab"), f.db, f.clock, f.door, intent);
        kitt = new CheckedKittDoor(chat, f.store, f.clients, f.notes, f.tasks, f.briefs, f.jobs, f.search, () -> f.checks,
                (key, start) -> new Ports.Chunk(List.of(), 0), f.owner, f.peers, f.background::add, f.clock, f.door,
                DoorFixture.JSON, null);
        f.checks.put("disk", Map.of("status", "OK", "text", "40% used"));
        f.briefs.briefs.put("H-016", new Ports.Brief("H-016", "Chat", "draft"));
        settings = new VoiceSettings(f.store);
        RouteClaude claude = (id, system, prompt) -> {
            claudePrompts.add(prompt);
            return claudeFails ? new RouteAnswer("", true, "no claude") : new RouteAnswer(claudeAnswer, false, "");
        };
        timers = Executors.newSingleThreadScheduledExecutor();
        turns = new VoiceTurns(voice, settings, new ClaudeVoiceAnswerer(claude, () -> f.checks, chat, f.search), chat,
                f.store, f.notes, Runnable::run, timers, f.clock, e -> {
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

    // --- the recorded phrases ---------------------------------------------------------------------------------------

    @Test
    void everyRecordedPhraseLeadsToItsResult() throws Exception {
        JsonNode all = phrases().get("turns");
        assertThat(all.size()).isGreaterThanOrEqualTo(20);
        assertThat(all.valueStream().map(t -> t.get("group").asString()).distinct().toList())
                .containsExactlyInAnyOrder("home", "question", "status", "unclear");
        for (JsonNode p : all) {
            String id = p.get("id").asString();
            setUp();  // each phrase starts from a clean box
            f.reset(CLIENTS);
            f.briefs.briefs.put("H-016", new Ports.Brief("H-016", "Chat", "draft"));
            f.checks.put("disk", Map.of("status", "OK", "text", "40% used"));
            settle(p);
            settings.setApproveByVoice(true);  // on, to show that a question or a home command never uses it
            JsonNode expect = p.get("expect");

            Result accepted = say(p.get("say").asString());

            assertThat(accepted.status()).as(id).isEqualTo(202);
            assertThat(outcome()).as(id + " outcome").isEqualTo(expect.get("outcome").asString());
            assertThat(homeCalls).as(id + " home calls").containsExactlyElementsOf(
                    expect.get("calls").valueStream().map(JsonNode::asString).toList());
            assertThat(claudePrompts.isEmpty()).as(id + " claude not asked").isEqualTo(!expect.get("claude").asBoolean());
            if (expect.has("conversation")) {
                assertThat(entries()).as(id + " conversation").hasSize(expect.get("conversation").asInt());
            }
            if (expect.has("approvals")) {
                assertThat(f.count("SELECT count(*) FROM approvals")).as(id + " approvals").isEqualTo(expect.get("approvals").asInt());
            }
            if (expect.has("brief")) {
                assertThat(f.briefs.briefs.get("H-016").status()).as(id + " brief").isEqualTo(expect.get("brief").asString());
            }
            assertThat(f.briefs.commits).as(id + " nothing approved").isEmpty();
            assertThat(f.notified.calls()).as(id + " no ntfy").isEmpty();
            if (expect.has("promptHas")) {
                for (JsonNode part : expect.get("promptHas")) {
                    assertThat(claudePrompts.get(0)).as(id + " prompt").contains(part.asString());
                }
            }
            String said = expect.get("answer").asString();
            if (expect.get("outcome").asString().equals("not_understood")) {
                assertThat(last("not_understood").get("message")).as(id).isEqualTo(said);
                assertThat(entries()).as(id + " nothing recorded").isEmpty();
            } else {
                assertThat(answerText()).as(id + " answer in the conversation").isEqualTo(said);
                assertThat(entries().get(0).get("text")).as(id + " transcript").isEqualTo(p.get("say").asString());
                assertThat(entries().get(0).get("ref")).as(id + " marked as spoken").isEqualTo("voice");
                assertThat(entries().get(0).get("kind")).isEqualTo("question");
            }
            assertThat(timeline.stream().filter(t -> t.startsWith("speak:")).map(t -> t.substring(6)).toList())
                    .as(id + " spoken").isEqualTo(Sentences(said));
            tearDown();
        }
    }

    /** What the test expects kitt to speak: the answer cut at sentence ends (the answers in the file are plain). */
    static List<String> Sentences(String text) {
        return new ArrayList<>(List.of(text.split("(?<=[.!?])\\s+")));
    }

    // --- approving by voice -----------------------------------------------------------------------------------------

    @Test
    void everyApprovalDialogEndsWhereTheRailsSay() throws Exception {
        JsonNode dialogs = phrases().get("dialogs");
        assertThat(dialogs.size()).isGreaterThanOrEqualTo(10);
        for (JsonNode d : dialogs) {
            String id = d.get("id").asString();
            setUp();
            f.reset(CLIENTS);
            f.briefs.briefs.put("H-016", new Ports.Brief("H-016", "Chat", "draft"));
            settings.setApproveByVoice(d.get("approveByVoice").asBoolean());
            for (JsonNode step : d.get("steps")) {
                String label = id + " / " + step;
                if (step.has("approveByVoice")) {
                    settings.setApproveByVoice(step.get("approveByVoice").asBoolean());  // read per turn, no restart
                    continue;
                }
                if (step.has("waitSeconds")) {
                    f.clock.advance(Duration.ofSeconds(step.get("waitSeconds").asInt()));
                    if (!step.path("late").asBoolean(false)) {
                        turns.expireIfDue();  // the scheduled timer, driven by the test clock
                        assertThat(last("cancelled").get("reason")).as(label).isEqualTo(step.get("cancelledBy").asString());
                        assertThat(answerText()).as(label).contains(step.get("answerHas").asString());
                        assertThat(turns.waitingForAnswer()).as(label).isFalse();
                    }
                    continue;
                }
                settle(step);
                assertThat(say(step.get("say").asString()).status()).as(label).isEqualTo(202);
                assertThat(outcome()).as(label).isEqualTo(step.get("outcome").asString());
                if (step.get("say").asString().toLowerCase().startsWith("approve")) {
                    // the approval request goes to Claude as text, with the drafts waiting in its notes
                    assertThat(claudePrompts.get(claudePrompts.size() - 1)).as(label)
                            .startsWith("Chris asked: " + step.get("say").asString() + "\n").contains("H-016 Chat");
                }
                if (step.has("answerHas")) {
                    assertThat(answerText()).as(label).contains(step.get("answerHas").asString());
                }
                if (step.has("spokenHas")) {
                    assertThat(String.join(" ", timeline.stream().filter(t -> t.startsWith("speak:")).toList()))
                            .as(label).contains(step.get("spokenHas").asString());
                }
                if (step.has("waiting")) {
                    assertThat(turns.waitingForAnswer()).as(label).isEqualTo(step.get("waiting").asBoolean());
                }
            }
            JsonNode expect = d.get("expect");
            assertThat(f.briefs.commits).as(id + " commits").containsExactlyElementsOf(
                    expect.get("commits").valueStream().map(JsonNode::asString).toList());
            if (expect.has("brief")) {
                assertThat(f.briefs.briefs.get("H-016").status()).as(id + " brief").isEqualTo(expect.get("brief").asString());
            }
            if (expect.has("approvals")) {
                assertThat(f.count("SELECT count(*) FROM approvals")).as(id + " approvals").isEqualTo(expect.get("approvals").asInt());
            }
            if (expect.has("unattended")) {
                assertThat(f.count("SELECT count(*) FROM tasks WHERE unattended = " + expect.get("unattended").asInt()))
                        .as(id + " plain Approve & build, never without me").isEqualTo(1);
            }
            if (expect.has("ntfy")) {
                if (expect.get("ntfy").isNull()) {
                    assertThat(f.notified.calls()).as(id + " no ntfy").isEmpty();
                } else {
                    assertThat(f.notified.calls()).as(id + " ntfy").hasSize(1);
                    assertThat(f.notified.calls().get(0)).contains(expect.get("ntfy").asString());
                }
            }
            if (expect.has("waiting")) {
                assertThat(turns.waitingForAnswer()).as(id + " waiting").isEqualTo(expect.get("waiting").asBoolean());
            }
            if (expect.has("calls")) {
                assertThat(homeCalls).as(id + " home calls").isEmpty();
            }
            tearDown();
        }
    }

    @Test
    void aVoiceApprovalIsLoggedInTheConversationAsApprovedByVoice() throws Exception {
        settings.setApproveByVoice(true);
        sayApprove();
        say("yes");
        Map<String, Object> approval = entries().stream().filter(e -> "approval".equals(e.get("kind"))).findFirst().orElseThrow();
        assertThat(approval.get("text").toString()).isEqualTo("Approved H-016 from Kitt by voice and started the build");
        assertThat(approval.get("client")).isEqualTo("kitt");
        assertThat(entries().stream().map(e -> e.get("kind"))).contains("approval_request", "approval");
        assertThat(f.briefs.commits).containsExactly("approved by voice from kitt by Chris");
        assertThat(f.count("SELECT count(*) FROM approvals WHERE status = 'used'")).isEqualTo(1);
    }

    @Test
    void theApproveSettingIsReadOnEveryTurnWithoutARestart() {
        sayApprove();
        assertThat(outcome()).isEqualTo("approval_off");
        settings.setApproveByVoice(true);
        sayApprove();
        assertThat(outcome()).isEqualTo("approval_read_back");
        say("no");
        settings.setApproveByVoice(false);
        sayApprove();
        assertThat(outcome()).isEqualTo("approval_off");
        assertThat(f.briefs.commits).isEmpty();
    }

    @Test
    void theReadBackSaysTheIdAndTheTitleAndTheTurnTellsKittToWait() {
        settings.setApproveByVoice(true);
        sayApprove();
        Map<String, Object> confirming = last("confirming");
        assertThat(confirming).containsEntry("brief", "H-016").containsEntry("title", "Chat").containsEntry("expires_in", 30);
        assertThat(answerText()).startsWith("Approve and build H-016, Chat? Say yes to confirm.");
        assertThat(turns.waitingForAnswer()).isTrue();
    }

    @Test
    void anApprovalNeedsKittsOwnApprovePermissionToo() throws Exception {
        f.setClients("{\"clients\": {\"kitt\": {\"permissions\": [\"read\",\"write\",\"ask\"], \"home\": true}}}");
        settings.setApproveByVoice(true);
        sayApprove();
        assertThat(outcome()).isEqualTo("approval_refused");
        assertThat(turns.waitingForAnswer()).isFalse();
        assertThat(f.briefs.commits).isEmpty();
    }

    // --- understanding ----------------------------------------------------------------------------------------------

    @Test
    void claudeDecidesWhatIsAnApprovalRequestButOnlyARequestAndNeverTheApproval() {
        settings.setApproveByVoice(true);
        for (String phrase : List.of("should I approve H-016", "what happens if I approve H-016", "approve it")) {
            modelAnswers.put(phrase, "{\"result\":\"none\"}");
            claudeAnswer = "Say approve H-016 when you are ready.";  // a question is answered in words
            say(phrase);
            assertThat(turns.waitingForAnswer()).as(phrase).isFalse();
            assertThat(outcome()).as(phrase).isEqualTo("answered");
        }
        // Claude may start an approval on a voice request, but that is only the read-back: nothing is approved
        modelAnswers.put("go and approve the chat brief", "{\"result\":\"none\"}");
        claudeAnswer = "APPROVE H-016";
        say("go and approve the chat brief");
        assertThat(outcome()).isEqualTo("approval_read_back");
        assertThat(turns.waitingForAnswer()).isTrue();
        assertThat(f.briefs.commits).isEmpty();
        // a brief that is not a draft, named by Claude, is refused like any other
        say("no");
        claudeAnswer = "APPROVE H-999";
        say("go and approve the chat brief");
        assertThat(outcome()).isEqualTo("approval_refused");
        assertThat(f.briefs.commits).isEmpty();
    }

    @Test
    void onlyTheTranscriptTextGoesToClaudeAndTheAudioNeverDoes() {
        modelAnswers.put("how is the box", "{\"result\":\"none\"}");
        say("how is the box");
        assertThat(claudePrompts).hasSize(1);
        assertThat(claudePrompts.get(0)).startsWith("Chris asked: how is the box\n").doesNotContain("audio/webm");
    }

    @Test
    void whenClaudeCannotAnswerKittSaysSoAndChangesNothing() {
        modelAnswers.put("how is the box", "{\"result\":\"none\"}");
        claudeFails = true;
        say("how is the box");
        assertThat(outcome()).isEqualTo("failed");
        assertThat(answerText()).isEqualTo(VoiceTurnsText.NO_ANSWER);
        assertThat(homeCalls).isEmpty();
    }

    // --- speech and progress ----------------------------------------------------------------------------------------

    @Test
    void aLongAnswerStartsSpeakingAtItsFirstSentenceBeforeTheRestIsMade() {
        modelAnswers.put("what did the inbox do today", "{\"result\":\"none\"}");
        claudeAnswer = "The inbox finished two tasks. It opened one pull request. Nothing is waiting for you.";
        say("what did the inbox do today");
        List<String> order = timeline.stream().filter(t -> t.startsWith("speak:") || t.startsWith("event:audio")
                || t.equals("event:answering")).toList();
        assertThat(order).containsExactly("event:answering", "speak:The inbox finished two tasks.", "event:audio:0",
                "speak:It opened one pull request.", "event:audio:1", "speak:Nothing is waiting for you.", "event:audio:2");
        assertThat(last("audio")).containsEntry("last", true).containsEntry("index", 2);
        assertThat(events.stream().filter(e -> "audio".equals(e.get("stage"))).map(e -> e.get("url")).toList())
                .containsExactly("/api/voice/audio/1/0", "/api/voice/audio/1/1", "/api/voice/audio/1/2");
        assertThat(new String(turns.audio().get(1, 0), StandardCharsets.UTF_8)).isEqualTo("WAV:The inbox finished two tasks.");
    }

    @Test
    void theProgressEventsComeInTheOrderOfTheTurn() {
        modelAnswers.put("how is the box", "{\"result\":\"none\"}");
        say("how is the box");
        assertThat(events.stream().map(e -> e.get("stage")).toList())
                .containsExactly("transcribing", "heard", "thinking", "answering", "audio", "done");
        assertThat(events).allSatisfy(e -> assertThat(e.get("turn")).isEqualTo(1L));
        assertThat(events.get(1)).containsEntry("text", "how is the box");
    }

    @Test
    void speechThatIsNotUnderstoodSaysSoOutLoudAndChangesNothing() throws Exception {
        for (String clip : List.of("<silence>", "<noise>", "<too_short>")) {
            events.clear();
            say(clip);
            assertThat(events.stream().map(e -> e.get("stage")).toList())
                    .containsExactly("transcribing", "not_understood", "audio", "done");
        }
        assertThat(entries()).isEmpty();
        assertThat(homeCalls).isEmpty();
        assertThat(claudePrompts).isEmpty();
        assertThat(f.count("SELECT count(*) FROM tasks")).isZero();
    }

    @Test
    void theChosenVoiceIsReadOnEveryTurn() {
        modelAnswers.put("how is the box", "{\"result\":\"none\"}");
        say("how is the box");
        settings.setVoice("en", "en_US-ryan-medium");
        say("how is the box");
        settings.setVoice("en", "");
        say("how is the box");
        assertThat(spokenWith).containsExactly("en_GB-alan-medium", "en_US-ryan-medium", "en_GB-alan-medium");
    }

    @Test
    void aDutchReplyAlwaysUsesTheDutchVoice() {
        // the language of the text decides, whatever it was asked in
        try {
            turns.say("Goedemorgen, er is niets gebeurd en de box is gezond.", null);
            turns.say("Good morning, nothing happened.", null);
            turns.say("Goedemorgen, er is niets gebeurd.", null);
            settings.setVoice("nl", "nl_NL-ronnie-medium");
            turns.say("Klaar.", "nl");
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        assertThat(spokenWith).containsExactly("nl_NL-pim-medium", "en_GB-alan-medium", "nl_NL-pim-medium", "nl_NL-ronnie-medium");
    }

    @Test
    void speechOutsideATurnIsKeptInMemoryAndNeedsNoConversationEntry() throws Exception {
        VoiceTurns.Speech s = turns.say("Welcome back. All quiet.", "en");
        assertThat(s.voice()).isEqualTo("en_GB-alan-medium");
        assertThat(s.clips()).hasSize(2);
        assertThat(turns.audio().get(s.id(), 0)).isEqualTo("WAV:Welcome back.".getBytes(StandardCharsets.UTF_8));
        assertThat(entries()).isEmpty();
        VoiceDoor door = new CheckedVoiceDoor(kitt, turns, settings, DoorFixture.JSON);
        VoiceDoor.Reply ok = door.handle("POST", "/api/voice/speak",
                "{\"text\":\"Goedemorgen, u hebt niets gemist.\",\"language\":\"nl\"}".getBytes(StandardCharsets.UTF_8),
                "application/json");
        assertThat(ok.status()).isEqualTo(200);
        assertThat(new String(ok.body(), StandardCharsets.UTF_8)).contains("nl_NL-pim-medium").contains("/api/voice/audio/");
        assertThat(door.handle("POST", "/api/voice/speak", "{\"text\":\"x\",\"language\":\"fr\"}".getBytes(StandardCharsets.UTF_8),
                "application/json").status()).isEqualTo(400);
        assertThat(door.handle("POST", "/api/voice/speak", "{}".getBytes(StandardCharsets.UTF_8), "application/json").status())
                .isEqualTo(400);
        settings.setEnabled(false);
        assertThat(door.handle("POST", "/api/voice/speak", "{\"text\":\"x\"}".getBytes(StandardCharsets.UTF_8),
                "application/json").status()).isEqualTo(403);
        settings.setEnabled(true);
    }

    @Test
    void aDetectedDutchTurnReadsItsShortReplyInDutch() throws Exception {
        assertThat(VoiceTurns.replyLanguage("auto", "nl")).isEqualTo("nl");
        assertThat(VoiceTurns.replyLanguage("nl", null)).isEqualTo("nl");
        assertThat(VoiceTurns.replyLanguage(null, "en")).isEqualTo("en");
        assertThat(dev.homelab.inbox.voice.Languages.speak("Klaar.", "nl")).isEqualTo("nl");
        assertThat(dev.homelab.inbox.voice.Languages.speak("Done.", "nl")).as("no telltale words: the turn decides").isEqualTo("nl");
    }

    @Test
    void whenSpeechFailsTheAnswerStaysInTheConversation() {
        modelAnswers.put("how is the box", "{\"result\":\"none\"}");
        speechFails = true;
        say("how is the box");
        assertThat(answerText()).isEqualTo("Fine.");
        assertThat(last("speech_failed")).isNotNull();
        assertThat(outcome()).isEqualTo("answered");
    }

    @Test
    void whenTheVoiceServiceIsDownTheTurnFailsAndNothingIsRecorded() {
        transcribeFails = true;
        say("lights red");
        assertThat(last("failed").get("message")).isEqualTo("The voice service is not available.");
        assertThat(outcome()).isEqualTo("failed");
        assertThat(entries()).isEmpty();
        assertThat(homeCalls).isEmpty();
    }

    @Test
    void aTypedQuestionGetsTextOnlyAndNoVoiceEvent() {
        f.search.answer = Result.of(200, "found", true, "answer", "Port 8105.", "citations", List.of());
        modelAnswers.put("which port?", "{\"result\":\"none\"}");
        kitt.answerQuestion("which port?");
        assertThat(events).isEmpty();
        assertThat(timeline).isEmpty();
    }

    // --- the settings and the door ----------------------------------------------------------------------------------

    @Test
    void withVoiceOffAnUploadIsRefusedAndNothingRuns() {
        settings.setEnabled(false);
        Result r = say("lights red");
        assertThat(r.status()).isEqualTo(403);
        assertThat(r.error()).isEqualTo("voice is off for kitt");
        assertThat(events).isEmpty();
        settings.setEnabled(true);
        modelAnswers.put("how is the box", "{\"result\":\"none\"}");
        assertThat(say("how is the box").status()).isEqualTo(202);
    }

    @Test
    void kittsOwnSwitchOffAlsoTurnsVoiceOff() {
        f.store.setSwitch("kitt", false);
        assertThat(say("lights red").status()).isEqualTo(403);
        assertThat(settings.enabled()).isFalse();
        f.store.setSwitch("kitt", true);
    }

    @Test
    void theLanguageKittAsksForReachesTheVoiceService() {
        modelAnswers.put("hoe gaat het", "{\"result\":\"none\"}");
        VoiceDoor door = new CheckedVoiceDoor(kitt, turns, settings, DoorFixture.JSON);
        byte[] clip = "hoe gaat het".getBytes(StandardCharsets.UTF_8);
        assertThat(door.handle("POST", "/api/voice/turn", clip, "audio/webm", "nl").status()).isEqualTo(202);
        assertThat(door.handle("POST", "/api/voice/turn", clip, "audio/webm", "auto").status()).isEqualTo(202);
        assertThat(door.handle("POST", "/api/voice/turn", clip, "audio/webm", null).status()).isEqualTo(202);
        assertThat(door.handle("POST", "/api/voice/turn", clip, "audio/webm", " ").status()).isEqualTo(202);
        // null and blank leave the choice to the service's default_language
        assertThat(languages).containsExactly("nl", "auto", "null", "null");
    }

    @Test
    void anUnknownLanguageIsRefusedBeforeAnythingIsTranscribed() {
        VoiceDoor door = new CheckedVoiceDoor(kitt, turns, settings, DoorFixture.JSON);
        VoiceDoor.Reply r = door.handle("POST", "/api/voice/turn", "x".getBytes(StandardCharsets.UTF_8), "audio/webm",
                "de&x=1");
        assertThat(r.status()).isEqualTo(400);
        assertThat(new String(r.body(), StandardCharsets.UTF_8)).contains("language must be one of en, nl, auto");
        assertThat(languages).isEmpty();
    }

    @Test
    void anEmptyUploadIsRefused() {
        assertThat(turns.accept(new byte[0], "audio/webm").status()).isEqualTo(400);
    }

    @Test
    void kittIsToldTheVoiceSettingsInItsClientState() throws Exception {
        VoiceDoor door = new CheckedVoiceDoor(kitt, turns, settings, DoorFixture.JSON);
        settings.setVoice("en", "en_US-ryan-medium");
        Map<String, Object> voiceState = kitt.clientState().body().get("voice") instanceof Map<?, ?> m
                ? new java.util.LinkedHashMap<>((Map<String, Object>) m) : null;
        assertThat(voiceState).containsEntry("enabled", true).containsEntry("voice", "en_US-ryan-medium")
                .containsEntry("voices", Map.of("en", "en_US-ryan-medium", "nl", "nl_NL-pim-medium"));
        settings.setEnabled(false);
        assertThat(((Map<?, ?>) kitt.clientState().body().get("voice")).get("enabled")).isEqualTo(false);
        assertThat(door.handle("GET", "/api/voice/state", new byte[0], null).status()).isEqualTo(200);
    }

    @Test
    void theTranscriptIsMarkedAsSpokenForKittAndPlainForDiscord() {
        modelAnswers.put("how is the box", "{\"result\":\"none\"}");
        say("how is the box");
        Map<String, Object> transcript = entries().get(0);
        assertThat(kitt.entry(transcript)).containsEntry("spoken", true).containsEntry("kind", "question");
        assertThat(kitt.entry(entries().get(1))).doesNotContainKey("spoken");
        // the Discord relay shows every entry that did not come from Discord itself
        assertThat(entries()).allSatisfy(e -> assertThat(e.get("client")).isEqualTo("kitt"));
    }

    @Test
    void voiceAudioIsServedFromMemoryToKittOnly() {
        modelAnswers.put("how is the box", "{\"result\":\"none\"}");
        say("how is the box");
        VoiceDoor door = new CheckedVoiceDoor(kitt, turns, settings, DoorFixture.JSON);
        VoiceDoor.Reply ok = door.handle("GET", "/api/voice/audio/1/0", new byte[0], null);
        assertThat(ok.status()).isEqualTo(200);
        assertThat(ok.contentType()).isEqualTo("audio/wav");
        assertThat(new String(ok.body(), StandardCharsets.UTF_8)).isEqualTo("WAV:Fine.");
        assertThat(door.handle("GET", "/api/voice/audio/1/9", new byte[0], null).status()).isEqualTo(404);
        assertThat(door.handle("POST", "/api/voice/turn", new byte[VoiceDoor.MAX_AUDIO + 1], "audio/webm").status()).isEqualTo(413);
        f.clock.advance(Duration.ofMinutes(6));
        assertThat(door.handle("GET", "/api/voice/audio/1/0", new byte[0], null).status()).isEqualTo(404);
    }

    /** The fixed sentences of the turn, named once. */
    interface VoiceTurnsText {
        String NO_ANSWER = "Sorry, I could not get an answer just now.";
    }
}
