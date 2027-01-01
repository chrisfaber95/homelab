package dev.homelab.inbox.door;

import dev.homelab.inbox.voice.VoiceSettings;
import dev.homelab.inbox.voice.VoiceTurns;
import dev.homelab.inbox.proxy.Upstream.Answer;
import dev.homelab.inbox.proxy.VoiceController;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Kitt's voice routes (H-033), behind the same peer check as every kitt route ({@link KittDoor#identify}, done by
 * {@link KittDoorFilter} before anything here is called):
 * <ul>
 * <li>{@code POST /api/voice/turn}: the body is one audio recording; answers 202 with {@code {"turn": n}} and the turn's
 *     progress arrives as {@code voice} events on {@code /api/chat/stream}. 403 when voice is off or kitt may not ask,
 *     413 over {@link #MAX_AUDIO} bytes (the voice service's own limit).</li>
 * <li>{@code GET /api/voice/audio/<turn>/<n>}: one spoken sentence as WAV, from memory, for five minutes.</li>
 * <li>{@code GET /api/voice/voices} and {@code /api/voice/voices/<id>/sample}: the voice list and a sample, as the
 * homelab page gets them, for the deployed voice check.</li>
 * <li>{@code POST /api/voice/speak}: speech outside a voice turn (H-035), for announcements, the greeting and the
 *     briefing. JSON body {@code {"text": "...", "language": "en|nl"}} ({@code language} optional: the text's own);
 *     answers 200 with {@code {"speech": id, "language", "voice", "clips": [{index, text, url, last}]}}, each clip fetched
 *     from {@code /api/voice/audio/<id>/<n>} like a turn's. 403 when voice is off or kitt may not ask.</li>
 * <li>{@code GET /api/voice/state}: the voice settings kitt needs ({@code enabled}, {@code voice}); the same object is
 *     {@code voice} in {@code /api/clients/kitt}.</li>
 * </ul>
 */
public class VoiceDoor {

    /** What the voice service accepts (8 MB). */
    public static final int MAX_AUDIO = 8 * 1024 * 1024;

    /** An answer that is not always JSON: a WAV goes out as it is. */
    public record Reply(int status, String contentType, byte[] body) {}

    private final KittDoor door;
    private final VoiceTurns turns;
    private final VoiceSettings settings;
    private final JsonMapper json;

    private final VoiceController catalogue;

    public VoiceDoor(KittDoor door, VoiceTurns turns, VoiceSettings settings, JsonMapper json) {
        this(door, turns, settings, json, null);
    }

    /** {@code catalogue} is the homelab page's voice list and samples, for kitt's door (the deployed voice check). */
    public VoiceDoor(KittDoor door, VoiceTurns turns, VoiceSettings settings, JsonMapper json,
                     VoiceController catalogue) {
        this.catalogue = catalogue;
        this.door = door;
        this.turns = turns;
        this.settings = settings;
        this.json = json;
        door.attachVoice(settings);
    }

    public Reply handle(String method, String path, byte[] body, String contentType) {
        return handle(method, path, body, contentType, null);
    }

    /** One call to a voice route: the values of the path's parts, the body as it came and the query's language. */
    private record VoiceCall(List<String> parts, byte[] body, String contentType, String language) {}

    private interface Handler {
        /** Null when it is not wired, which is answered as an unknown call. */
        Reply answer(VoiceCall call);
    }

    private final List<Route<Handler>> routes = List.of(
            Route.post("/api/voice/turn", this::turn),
            Route.post("/api/voice/speak", c -> json(speak(c.body()))),
            Route.get("/api/voice/state", c -> state()),
            Route.get("/api/voice/voices", c -> voices()),
            Route.get("/api/voice/voices/{id}/sample", c -> sample(c.parts().get(0)), "[A-Za-z0-9_-]{1,60}"),
            Route.get("/api/voice/audio/{turn}/{n}", c -> audio(c.parts().get(0), c.parts().get(1)), "[0-9]+", "[0-9]+"));

    List<? extends Route<?>> routes() {
        return routes;
    }

    /** {@code language}: the {@code ?language=} of a voice turn (en, nl or auto), null for the service's default. */
    public Reply handle(String method, String path, byte[] body, String contentType, String language) {
        for (Route<Handler> r : routes) {
            Optional<List<String>> parts = r.match(method, path);
            Reply reply = parts.isEmpty() ? null : r.handler().answer(new VoiceCall(parts.get(), body, contentType, language));
            if (reply != null) {
                return reply;
            }
        }
        return json(Result.error(404, "not a call kitt may make"));
    }

    private Reply turn(VoiceCall c) {
        if (c.body().length > MAX_AUDIO) {
            return json(Result.error(413, "the recording is over " + MAX_AUDIO / (1024 * 1024) + " MB"));
        }
        return json(turns.accept(c.body(), c.contentType(), c.language()));
    }

    private Reply state() {
        Result r = door.need("read");
        return json(r != null ? r : new Result(200, settings.state()));
    }

    /** The voice list as the homelab page gets it, for the deployed check (never the choice). */
    private Reply voices() {
        if (catalogue == null) {
            return null;
        }
        Result r = door.need("read");
        if (r != null) {
            return json(r);
        }
        Answer a = catalogue.state();
        return new Reply(a.status(), "application/json; charset=utf-8", a.json().getBytes(StandardCharsets.UTF_8));
    }

    private Reply sample(String id) {
        if (catalogue == null) {
            return null;
        }
        Result r = door.need("read");
        if (r != null) {
            return json(r);
        }
        VoiceController.Sample s = catalogue.sampleOf(id);
        return s.audio() != null ? new Reply(200, "audio/wav", s.audio()) : json(Result.error(s.status(), s.error()));
    }

    private Reply audio(String turn, String n) {
        Result r = door.need("ask");
        if (r != null) {
            return json(r);
        }
        byte[] wav;
        try {
            wav = turns.audio().get(Long.parseLong(turn), Integer.parseInt(n));
        } catch (NumberFormatException e) {
            wav = null;
        }
        return wav == null ? json(Result.error(404, "no such audio (it is kept for five minutes)"))
                : new Reply(200, "audio/wav", wav);
    }

    private Result speak(byte[] body) {
        Result refused = door.need("ask");
        if (refused != null) {
            return refused;
        }
        if (!settings.enabled()) {
            return Result.error(403, "voice is off for kitt");
        }
        Result tooLarge = Req.refusedBody(body);
        if (tooLarge != null) {
            return tooLarge;
        }
        String text;
        String language;
        try {
            tools.jackson.databind.JsonNode in = json.readTree(body);
            text = in.path("text").asString("").strip();
            language = in.path("language").isMissingNode() || in.path("language").isNull() ? null : in.path("language").asString("");
        } catch (RuntimeException e) {
            return Result.error(400, "send JSON: {\"text\": \"...\", \"language\": \"en\" or \"nl\"}");
        }
        if (language != null && !language.isBlank() && dev.homelab.inbox.voice.Languages.of(language) == null) {
            return Result.error(400, "language must be en or nl");
        }
        try {
            VoiceTurns.Speech s = turns.say(text, language);
            return Result.of(200, "speech", s.id(), "language", s.language(), "voice", s.voice(), "clips", s.clips());
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (java.io.IOException | RuntimeException e) {
            return Result.error(502, "the voice service could not make that speech");
        }
    }

    private Reply json(Result r) {
        return new Reply(r.status(), "application/json; charset=utf-8", json.writeValueAsString(r.body())
                .getBytes(StandardCharsets.UTF_8));
    }
}
