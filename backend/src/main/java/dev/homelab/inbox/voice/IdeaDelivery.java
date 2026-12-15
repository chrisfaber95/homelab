package dev.homelab.inbox.voice;

import dev.homelab.inbox.announce.Announcer;
import dev.homelab.inbox.conversation.ConversationStore;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Delivers the result of a finished idea run (H-038). Nothing here runs a model or a clock: {@code VoiceConfig} hangs
 * {@link #deliver(IdeaRuns.Status)} on {@link IdeaRuns#onEnd}, so every run that ends comes here with what it ended with.
 * <ul>
 *   <li>The conversation gets the full text as one answer entry (client {@code kitt}, ref {@code idea:<run>}). It is
 *       a said entry, so a follow-up ("tell me more about the second one") and the end-of-conversation summary both see
 *       it. It is not an announcer entry: the Discord bot relays it (split over several messages when long, an
 *       attachment when very long, whatever the quiet hours or the quiet control say).</li>
 *   <li>A run cut short keeps its mark: the first line of the entry says so, so it survives the store's length bound.</li>
 *   <li>With a kitt tab open, voice on and outside quiet hours and the quiet control, kitt speaks a short version
 *       ({@link Announcer#speakIdea}).</li>
 *   <li>A stopped run delivers nothing, not even what it had found.</li>
 * </ul>
 * A run that fails is not delivered here: the runner says why in kitt.
 */
public class IdeaDelivery {

    /** How a run ended. */
    public enum End { COMPLETE, CUT_SHORT, STOPPED }

    /** What the delivery did: nothing at all (stopped, or no text), or the entry and whether it was spoken. */
    public record Outcome(boolean delivered, Object entryId, boolean spoken) { }

    public static final String CUT_SHORT_EN = "Cut short: the time ran out, so this is what the run had found so far.";
    public static final String CUT_SHORT_NL = "Afgebroken: de tijd was om, dit is wat de run tot dan toe had gevonden.";
    static final int SPOKEN_WORDS = 55;
    static final int SPOKEN_SENTENCES = 3;

    private static final Logger LOG = LoggerFactory.getLogger(IdeaDelivery.class);

    private final ConversationStore conversation;
    private final Announcer announcer;
    private final Function<String, String> shorten;
    private final Supplier<String> language;

    /**
     * @param shorten  a short spoken version of a text (the answerer's {@code shorten}); null or a failure gives the
     *                 deterministic short version
     * @param language {@code en} or {@code nl}: kitt's picker
     */
    public IdeaDelivery(ConversationStore conversation, Announcer announcer, Function<String, String> shorten,
                        Supplier<String> language) {
        this.conversation = conversation;
        this.announcer = announcer;
        this.shorten = shorten;
        this.language = language;
    }

    /**
     * A run as {@link IdeaRuns} ended it: done is delivered whole, cut short with its mark; stopped delivers nothing, and
     * neither does failed ({@link IdeaRuns} has kitt say why).
     */
    public Outcome deliver(IdeaRuns.Status s) {
        if (s == null) {
            return new Outcome(false, null, false);
        }
        End end = switch (s.state()) {
            case DONE -> End.COMPLETE;
            case CUT_SHORT -> End.CUT_SHORT;
            case STOPPED -> End.STOPPED;
            case RUNNING, FAILED -> null;
        };
        if (end == null) {
            return new Outcome(false, null, false);
        }
        // The run counter starts again when the backend restarts: the start time keeps the ref unique.
        Outcome o = deliver(s.startedAt().toEpochMilli() + "-" + s.id(), end, s.result());
        LOG.info("idea run {}: ended {}, delivered {}, spoken {}", s.id(), s.state(), o.delivered(), o.spoken());
        return o;
    }

    public Outcome deliver(String runId, End end, String text) {
        if (end == End.STOPPED || text == null || text.isBlank()) {
            return new Outcome(false, null, false);
        }
        boolean cut = end == End.CUT_SHORT;
        String lang = lang();
        String full = ConversationStore.scrub(text.strip());
        String shown = cut ? ("nl".equals(lang) ? CUT_SHORT_NL : CUT_SHORT_EN) + "\n\n" + full : full;
        Object entry = conversation.append("claude", "kitt", "answer", shown, null, "idea:" + runId).get("id");
        boolean spoken = false;
        try {
            spoken = announcer.speakIdea(runId, spokenVersion(full, cut, lang), lang, cut);
        } catch (RuntimeException e) {
            LOG.warn("idea run {}: the result is in the conversation but could not be spoken: {}", runId, e.toString());
        }
        return new Outcome(true, entry, spoken);
    }

    private String lang() {
        try {
            return "nl".equals(language.get()) ? "nl" : "en";
        } catch (RuntimeException e) {
            return "en";
        }
    }

    private String spokenVersion(String full, boolean cut, String lang) {
        String said = null;
        if (shorten != null) {
            try {
                said = shorten.apply(full);
            } catch (RuntimeException e) {
                LOG.warn("idea run: the short version failed, using the first sentences: {}", e.toString());
            }
        }
        if (said == null || said.isBlank()) {
            said = firstSentences(full);
        }
        return ConversationStore.scrub(said.strip()) + (cut ? ("nl".equals(lang) ? " De tijd was om, dit is het deel dat klaar was." : " The time ran out, so this is only part of it.") : "")
                + ("nl".equals(lang) ? " De hele tekst staat in de chat." : " The full text is in the chat.");
    }

    /** The first sentences of the text without markdown, at most {@link #SPOKEN_SENTENCES} and {@link #SPOKEN_WORDS} words. */
    static String firstSentences(String text) {
        String plain = text.replaceAll("(?m)^\\s*(?:#+|[-*]|\\d+[.)])\\s*", "").replaceAll("[*_`]", "").replaceAll("\\s+", " ").strip();
        List<String> sentences = List.of(plain.split("(?<=[.!?])\\s+"));
        StringBuilder b = new StringBuilder();
        int words = 0;
        for (int i = 0; i < Math.min(SPOKEN_SENTENCES, sentences.size()); i++) {
            int w = sentences.get(i).split(" ").length;
            if (i > 0 && words + w > SPOKEN_WORDS) {
                break;
            }
            b.append(i > 0 ? " " : "").append(sentences.get(i));
            words += w;
        }
        String out = b.toString();
        if (out.split(" ").length > SPOKEN_WORDS) {
            String[] all = out.split(" ");
            out = String.join(" ", java.util.Arrays.copyOf(all, SPOKEN_WORDS)) + "…";
        }
        return out.isEmpty() ? plain : out;
    }
}
