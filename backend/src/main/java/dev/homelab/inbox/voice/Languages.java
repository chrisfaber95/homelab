package dev.homelab.inbox.voice;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The two languages kitt speaks (H-035): English and Dutch, each with its own voice ({@link VoiceSettings}). A reply in
 * Dutch always gets the Dutch voice, so the language of the text decides first, and the language of the turn only when the
 * text does not say (a short reply with none of the telltale words).
 */
public final class Languages {

    public static final String EN = "en";
    public static final String NL = "nl";
    public static final List<String> SPOKEN = List.of(EN, NL);

    /** Frequent function words that are Dutch and not English, and the other way round. */
    private static final Set<String> DUTCH = Set.of("de", "het", "een", "en", "niet", "ik", "u", "uw", "je", "van", "voor", "met",
            "dat", "zijn", "er", "maar", "ook", "naar", "wordt", "heeft", "geen", "nog", "wel", "dit", "kan", "deze", "hij",
            "wij", "ze", "zo", "bij", "als", "om", "klaar", "goedemorgen", "goedenavond");
    private static final Set<String> ENGLISH = Set.of("the", "and", "to", "of", "you", "it", "that", "for", "with", "not",
            "are", "have", "this", "nothing", "i", "your", "has", "been", "from", "or", "on", "at", "good", "morning");

    private Languages() {
    }

    /** {@code en} or {@code nl} for a language code such as {@code nl}, {@code nl_NL}, {@code en-GB}; null for anything else. */
    public static String of(String code) {
        if (code == null) {
            return null;
        }
        String c = code.strip().toLowerCase(Locale.ROOT);
        for (String l : SPOKEN) {
            if (c.equals(l) || c.startsWith(l + "_") || c.startsWith(l + "-")) {
                return l;
            }
        }
        return null;
    }

    /**
     * The language to speak {@code text} in: Dutch when it has more Dutch than English function words, English when the
     * other way round, and {@code fallback} (the turn's language; English when null) when it cannot tell.
     */
    public static String speak(String text, String fallback) {
        int nl = 0;
        int en = 0;
        for (String w : text.toLowerCase(Locale.ROOT).split("[^\\p{L}']+")) {
            if (DUTCH.contains(w)) {
                nl++;
            }
            if (ENGLISH.contains(w)) {
                en++;
            }
        }
        if (nl != en) {
            return nl > en ? NL : EN;
        }
        String f = of(fallback);
        return f == null ? EN : f;
    }
}
