package dev.homelab.inbox.voice;

import dev.homelab.inbox.core.Effects.ConversationNotes;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** What a voice turn gives back: the progress events, the answer in the conversation, and the spoken sentences. */
final class TurnReplies {

    private static final String CLIENT = "kitt";
    private static final Logger LOG = LoggerFactory.getLogger(TurnReplies.class);

    private final SentenceClips clips;
    private final VoiceSettings settings;
    private final ConversationNotes notes;
    private final Consumer<Map<String, Object>> progress;
    /** The language of the latest spoken request: what a reply is read in when its own text does not say. */
    private volatile String language = Languages.EN;

    TurnReplies(SentenceClips clips, VoiceSettings settings, ConversationNotes notes, Consumer<Map<String, Object>> progress) {
        this.clips = clips;
        this.settings = settings;
        this.notes = notes;
        this.progress = progress;
    }

    long nextTurn() {
        return clips.nextTurn();
    }

    void language(String l) {
        this.language = l;
    }

    /** The answer text goes to the conversation (kitt shows its own answers; Discord relays them) and is then spoken. */
    void reply(long turn, String text, String spoken) {
        notes.note("box", CLIENT, "answer", text, null, null);
        emit(turn, "answering", "text", text);
        speak(turn, spoken != null ? spoken : text);
    }

    /** Speaks a turn's reply sentence by sentence: each is made and announced before the next is made. */
    void speak(long turn, String text) {
        List<String> sentences = Sentences.split(text);
        String voiceId = settings.voice(Languages.speak(text, language));  // Dutch text always gets the Dutch voice
        for (int i = 0; i < sentences.size(); i++) {
            String url;
            try {
                url = clips.make(turn, i, sentences.get(i), voiceId);
            } catch (IOException | RuntimeException e) {
                LOG.warn("voice turn {}: speech failed: {}", turn, e.toString());
                emit(turn, "speech_failed", "message", "The answer is in the conversation; I could not speak it.");
                return;
            }
            emit(turn, "audio", "index", i, "text", sentences.get(i), "url", url, "last", i == sentences.size() - 1);
        }
    }

    /**
     * One {@code voice} event for kitt: {@code turn}, {@code stage} and the stage's fields. Stages, in the order of a turn:
     * {@code transcribing}; {@code not_understood} ({@code reason}, {@code message}); {@code heard} ({@code text});
     * {@code thinking}; {@code confirming} ({@code brief}, {@code title}, {@code expires_in}); {@code answering}
     * ({@code text}: the answer starts, the text is in the conversation); {@code audio} ({@code index}, {@code text},
     * {@code url}, {@code last}: one per sentence); {@code speech_failed}; {@code cancelled} ({@code reason}); {@code failed}
     * ({@code message}); and last {@code done} ({@code outcome}).
     */
    void emit(long turn, String stage, Object... fields) {
        try {
            progress.accept(event(turn, stage, fields));
        } catch (RuntimeException ex) {
            LOG.warn("voice turn {}: a progress event was not delivered: {}", turn, ex.toString());
        }
    }

    /** The fields of one {@code voice} event. */
    static Map<String, Object> event(long turn, String stage, Object... fields) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("turn", turn);
        e.put("stage", stage);
        for (int i = 0; i + 1 < fields.length; i += 2) {
            e.put((String) fields[i], fields[i + 1]);
        }
        return e;
    }
}
