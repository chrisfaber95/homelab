package dev.homelab.inbox.proxy;

import dev.homelab.inbox.conversation.ConversationDb;
import dev.homelab.inbox.proxy.Upstream.Answer;
import dev.homelab.inbox.proxy.Upstream.Reply;
import dev.homelab.inbox.read.Settings;
import dev.homelab.inbox.voice.Languages;
import dev.homelab.inbox.voice.VoiceSettings;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The voice section of the homelab page (H-033): kitt's voice switches, the English and Dutch voices of the loopback
 * voice service ({@code GET /api/voice}), a sample of one ({@code GET /api/voice/<id>/sample}) and the choice
 * ({@code POST /api/voice/choose}). The choice is kept per language (H-035), as the kv keys {@code voice:en} and
 * {@code voice:nl}; speech reads it, and the two switches, every time, so nothing needs a restart. The page never talks to
 * the voice service itself.
 */
@RestController
public class VoiceController {

    static final String UNREACHABLE = "The voice service is not reachable (is homelab-voice running?).";
    private static final Logger LOG = LoggerFactory.getLogger(VoiceController.class);
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private final Settings settings;
    private final VoiceSettings voice;

    public VoiceController(Settings settings, VoiceSettings voice) {
        this.settings = settings;
        this.voice = voice;
    }

    @GetMapping("/api/voice")
    public void state(HttpServletResponse out) throws IOException {
        Upstream.write(out, state());
    }

    /** The page's voice view ({@code GET /api/voice}); kitt's door serves the same list at {@code /api/voice/voices}. */
    public Answer state() {
        ObjectNode view = Upstream.JSON.createObjectNode();
        boolean enabled = true;
        boolean approve = false;
        Map<String, String> chosen = null;
        try {
            enabled = voice.voiceEnabled();
            approve = voice.approveByVoice();
            chosen = voice.voices();
        } catch (ConversationDb.Unavailable e) {
            LOG.warn("voice settings: {}", e.getMessage());  // the page still shows the defaults and the voices
            chosen = Map.of(Languages.EN, VoiceSettings.DEFAULT_EN, Languages.NL, VoiceSettings.DEFAULT_NL);
        }
        view.put("enabled", enabled);
        view.put("approve", approve);
        ArrayNode voices = view.putArray("voices");
        ObjectNode chosenView = view.putObject("chosen");
        Reply reply = Upstream.call(settings.voiceUrl() + "/v1/voices", null, 5);
        if (reply.status() == 200 && reply.body().path("voices").isArray()) {
            for (JsonNode v : reply.body().get("voices")) {
                if (Languages.of(v.path("language").asString("")) != null) {
                    ObjectNode one = voices.addObject();
                    String id = v.path("id").asString("");
                    one.put("id", id);
                    one.put("name", v.path("name").asString(id));
                    one.put("language", v.path("language").asString(""));
                    one.put("description", v.path("description").asString(""));
                    one.put("sample_url", "/api/voice/" + id + "/sample");
                }
            }
            for (String lang : Languages.SPOKEN) {
                String id = chosen == null ? null : chosen.get(lang);
                if (id == null || !listedIn(voices, id, lang)) {
                    id = firstOf(voices, lang);  // the chosen voice was removed from the service
                }
                chosenView.put(lang, id == null ? "" : id);
            }
            view.put("reachable", true);
        } else {
            view.put("reachable", false);
            view.put("error", UNREACHABLE);
        }
        view.put("voice", chosenView.path("en").asString(""));  // the English voice, as before there was one per language
        return Upstream.respond(200, view);
    }

    private static String firstOf(ArrayNode voices, String lang) {
        for (JsonNode v : voices) {
            if (lang.equals(Languages.of(v.path("language").asString("")))) {
                return v.path("id").asString("");
            }
        }
        return null;
    }

    private static boolean listedIn(ArrayNode voices, String id, String lang) {
        for (JsonNode v : voices) {
            if (v.path("id").asString("").equals(id) && lang.equals(Languages.of(v.path("language").asString("")))) {
                return true;
            }
        }
        return false;
    }

    /** The language ({@code en} or {@code nl}) of a listed voice, or null when the id is not listed. */
    private static String languageOf(ArrayNode voices, String id) {
        for (JsonNode v : voices) {
            if (v.path("id").asString("").equals(id)) {
                return Languages.of(v.path("language").asString(""));
            }
        }
        return null;
    }

    /** A sample as the voice service made it: audio, or the refusal as JSON text with its status. */
    public record Sample(int status, byte[] audio, String error) {}

    /** The voice saying its fixed sample line, as the voice service made it (audio/wav, kept in its memory). */
    public Sample sampleOf(String id) {
        if (!id.matches("[A-Za-z0-9_-]{1,60}")) {
            return new Sample(404, null, "Not found.");
        }
        try {
            HttpResponse<byte[]> r = CLIENT.send(HttpRequest.newBuilder(
                    URI.create(settings.voiceUrl() + "/v1/voices/" + id + "/sample")).timeout(Duration.ofSeconds(30)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (r.statusCode() != 200) {
                return r.statusCode() == 404 ? new Sample(404, null, "Unknown voice.") : new Sample(502, null, UNREACHABLE);
            }
            return new Sample(200, r.body(), null);
        } catch (IOException e) {
            return new Sample(502, null, UNREACHABLE);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Sample(502, null, UNREACHABLE);
        }
    }

    @GetMapping("/api/voice/{id}/sample")
    public void sample(@PathVariable String id, HttpServletResponse out) throws IOException {
        Sample s = sampleOf(id);
        if (s.audio() == null) {
            Upstream.write(out, Upstream.plainError(s.status(), s.error()));
            return;
        }
        out.setStatus(200);
        out.setHeader("Content-Type", "audio/wav");
        out.setHeader("Cache-Control", "no-store");
        out.setContentLength(s.audio().length);
        out.getOutputStream().write(s.audio());
    }

    @PostMapping("/api/voice/choose")
    public void choose(@RequestParam Map<String, String> form, @RequestHeader(value = "X-Inbox-Who", defaultValue = "?") String who,
                       HttpServletResponse out) throws IOException {
        String id = form.getOrDefault("voice", "");
        Answer current = state();
        JsonNode view = Upstream.JSON.readTree(current.json());
        if (!view.path("reachable").asBoolean(false)) {
            Upstream.write(out, Upstream.plainError(502, UNREACHABLE));
            return;
        }
        String lang = languageOf((ArrayNode) view.get("voices"), id);
        if (lang == null) {
            Upstream.write(out, Upstream.plainError(400, "Unknown voice: pick one of the English or Dutch voices on the list."));
            return;
        }
        try {
            voice.setVoice(lang, id);
        } catch (ConversationDb.Unavailable e) {
            Upstream.write(out, Upstream.plainError(503, "The store is not available: " + e.getMessage()));
            return;
        }
        LOG.info("kitt {} voice {} by {}", lang, id, who);
        Upstream.write(out, state());
    }
}
