package dev.homelab.inbox.voice;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Speaks the answer to a typed question (H-037), in the kitt tab it was typed in. */
final class TypedSpeech {

    private static final Logger LOG = LoggerFactory.getLogger(TypedSpeech.class);

    /** An answer over this many sentences or words is spoken in a short version. */
    private static final int LONG_SENTENCES = 5;
    private static final int LONG_WORDS = 60;
    private static final int SHORT_SENTENCES = 3;

    private final SentenceClips clips;
    private final VoiceSettings settings;
    private final VoiceAnswerer answerer;
    private volatile BiConsumer<String, Map<String, Object>> tabProgress = (tab, e) -> { };
    private volatile BooleanSupplier silenced = () -> false;

    TypedSpeech(SentenceClips clips, VoiceSettings settings, VoiceAnswerer answerer) {
        this.clips = clips;
        this.settings = settings;
        this.answerer = answerer;
    }

    void attach(BiConsumer<String, Map<String, Object>> toTab, BooleanSupplier silenced) {
        this.tabProgress = toTab;
        this.silenced = silenced;
    }

    /**
     * The spoken part of a typed answer: the answer itself, or when it is longer than {@link #LONG_SENTENCES} sentences or
     * {@link #LONG_WORDS} words a short version of at most {@link #SHORT_SENTENCES} sentences made by Claude in kitt's
     * character (the answerer; its first three sentences when Claude gives nothing usable). The screen always has the full text.
     */
    private String spokenVersion(String answer) {
        List<String> sentences = Sentences.split(answer);
        int words = answer.strip().isEmpty() ? 0 : answer.strip().split("\\s+").length;
        if (sentences.size() <= LONG_SENTENCES && words <= LONG_WORDS) {
            return answer;
        }
        String shorter = null;
        try {
            shorter = answerer.shorten(answer);
        } catch (RuntimeException e) {
            LOG.warn("voice: the short version could not be made: {}", e.toString());
        }
        if (shorter != null && !shorter.isBlank() && Sentences.split(shorter).size() <= SHORT_SENTENCES) {
            return shorter;
        }
        return String.join(" ", sentences.subList(0, Math.min(SHORT_SENTENCES, sentences.size())));
    }

    /**
     * Speaks the answer to a question typed in kitt tab {@code tab}: only with voice on, only when not silenced, and only
     * to that tab as {@code voice} events ({@code audio} per sentence like a spoken turn's, with {@code typed: true}, then
     * {@code done}). Nothing goes to any other tab, to Discord, or into the conversation. A failure leaves the text answer.
     */
    void speak(String tab, String answer) {
        if (tab == null || tab.isBlank() || answer == null || answer.isBlank() || !settings.enabled() || silenced.getAsBoolean()) {
            return;
        }
        long turn = clips.nextTurn();
        try {
            String text = spokenVersion(answer);
            List<String> sentences = Sentences.split(text);
            String voiceId = settings.voice(Languages.speak(text, null));
            for (int i = 0; i < sentences.size(); i++) {
                String url = clips.make(turn, i, sentences.get(i), voiceId);
                send(tab, turn, "audio", "index", i, "text", sentences.get(i), "url", url, "last", i == sentences.size() - 1);
            }
            send(tab, turn, "done", "outcome", "spoken");
        } catch (IOException | RuntimeException e) {
            LOG.warn("voice: a typed answer could not be spoken: {}", e.toString());
            send(tab, turn, "speech_failed", "message", "The answer is on the screen; I could not speak it.");
        }
    }

    private void send(String tab, long turn, String stage, Object... fields) {
        Map<String, Object> e = TurnReplies.event(turn, stage, fields);
        e.put("typed", true);
        try {
            tabProgress.accept(tab, e);
        } catch (RuntimeException ex) {
            LOG.warn("voice: a typed-answer event was not delivered: {}", ex.toString());
        }
    }
}
