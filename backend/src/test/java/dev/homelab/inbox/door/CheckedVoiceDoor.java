package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.voice.VoiceSettings;
import dev.homelab.inbox.voice.VoiceTurns;
import tools.jackson.databind.json.JsonMapper;

/** Kitt's voice routes as the tests use them: every JSON answer must be what {@code openapi.yaml} says. */
class CheckedVoiceDoor extends VoiceDoor {

    private final JsonMapper json;

    CheckedVoiceDoor(KittDoor door, VoiceTurns turns, VoiceSettings settings, JsonMapper json) {
        super(door, turns, settings, json);
        this.json = json;
    }

    @Override
    public Reply handle(String method, String path, byte[] body, String contentType, String language) {
        Reply r = super.handle(method, path, body, contentType, language);
        if (r.contentType().startsWith("application/json")) {
            assertThat(Contract.file().violations("kitt door", method, path, r.status(), json.readTree(r.body()))).isEmpty();
        }
        return r;
    }
}
