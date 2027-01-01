package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The voice settings and the voice routes of kitt's door (H-033). */
class VoiceDoorTest extends VoiceTurnSetup {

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
    void aTextThatIsTooLargeToSpeakIsRefusedOnceKittMayAsk() throws Exception {
        VoiceDoor door = new CheckedVoiceDoor(kitt, turns, settings, DoorFixture.JSON);
        byte[] large = new byte[Req.MAX_BODY + 1];
        assertThat(door.handle("POST", "/api/voice/speak", large, "application/json").status()).isEqualTo(413);
        f.setClients(KittDoorTest.clients(List.of("read")));
        assertThat(door.handle("POST", "/api/voice/speak", large, "application/json").status()).isEqualTo(403);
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
}
