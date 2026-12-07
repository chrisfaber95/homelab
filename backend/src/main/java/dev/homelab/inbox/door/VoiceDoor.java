package dev.homelab.inbox.door;

import dev.homelab.inbox.voice.VoiceSettings;
import dev.homelab.inbox.voice.VoiceTurns;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.json.JsonMapper;

/**
 * Kitt's voice routes (H-033), behind the same peer check as every kitt route ({@link KittDoor#identify}, done by
 * {@link KittDoorFilter} before anything here is called):
 * <ul>
 * <li>{@code POST /api/voice/turn}: the body is one audio recording; answers 202 with {@code {"turn": n}} and the turn's
 *     progress arrives as {@code voice} events on {@code /api/chat/stream}. 403 when voice is off or kitt may not ask,
 *     413 over {@link #MAX_AUDIO} bytes (the voice service's own limit).</li>
 * <li>{@code GET /api/voice/audio/<turn>/<n>}: one spoken sentence as WAV, from memory, for five minutes.</li>
 * <li>{@code GET /api/voice/state}: the voice settings kitt needs ({@code enabled}, {@code voice}); the same object is
 *     {@code voice} in {@code /api/clients/kitt}.</li>
 * </ul>
 */
public class VoiceDoor {

    /** What the voice service accepts (8 MB). */
    public static final int MAX_AUDIO = 8 * 1024 * 1024;
    private static final Pattern AUDIO_PATH = Pattern.compile("/api/voice/audio/([0-9]+)/([0-9]+)");

    /** An answer that is not always JSON: a WAV goes out as it is. */
    public record Reply(int status, String contentType, byte[] body) {}

    private final KittDoor door;
    private final VoiceTurns turns;
    private final VoiceSettings settings;
    private final JsonMapper json;

    public VoiceDoor(KittDoor door, VoiceTurns turns, VoiceSettings settings, JsonMapper json) {
        this.door = door;
        this.turns = turns;
        this.settings = settings;
        this.json = json;
        door.attachVoice(settings);
    }

    public Reply handle(String method, String path, byte[] body, String contentType) {
        boolean get = method.equals("GET");
        if (path.equals("/api/voice/turn") && method.equals("POST")) {
            if (body.length > MAX_AUDIO) {
                return json(Result.error(413, "the recording is over " + MAX_AUDIO / (1024 * 1024) + " MB"));
            }
            return json(turns.accept(body, contentType));
        }
        // kitt as deployed asks for /api/voice (the name of the homelab page's voice list); both give the state
        if ((path.equals("/api/voice/state") || path.equals("/api/voice")) && get) {
            Result r = door.need("read");
            return json(r != null ? r : new Result(200, settings.state()));
        }
        Matcher m = AUDIO_PATH.matcher(path);
        if (m.matches() && get) {
            Result r = door.need("ask");
            if (r != null) {
                return json(r);
            }
            byte[] wav;
            try {
                wav = turns.audio().get(Long.parseLong(m.group(1)), Integer.parseInt(m.group(2)));
            } catch (NumberFormatException e) {
                wav = null;
            }
            return wav == null ? json(Result.error(404, "no such audio (it is kept for five minutes)"))
                    : new Reply(200, "audio/wav", wav);
        }
        return json(Result.error(404, "not a call kitt may make"));
    }

    private Reply json(Result r) {
        return new Reply(r.status(), "application/json; charset=utf-8", json.writeValueAsString(r.body())
                .getBytes(StandardCharsets.UTF_8));
    }
}
