package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.voice.VoiceTurns;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Kitt's voice turn (H-033) end to end below the HTTP layer: the real turn, settings, conversation, approvals, home
 * intent and answerer on the throwaway database; fakes only for the voice service, the local model, Home Assistant, Claude,
 * the private search and ntfy. {@code voice/phrases.json} holds the recorded English phrases and what each must lead to.
 */
class VoiceTurnTest extends VoiceTurnSetup {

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

    /** The fixed sentences of the turn, named once. */
    interface VoiceTurnsText {
        String NO_ANSWER = "Sorry, I could not get an answer just now.";
    }
}
