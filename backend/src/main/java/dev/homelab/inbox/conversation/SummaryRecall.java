package dev.homelab.inbox.conversation;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Which saved summaries an answer may use for a question. */
final class SummaryRecall {

    private static final int MAX_FOR_ANSWERS = 10;
    /** Words that point at an earlier, ended conversation (English and Dutch). */
    private static final Pattern REFERS_BACK = Pattern.compile("(?i)\\b(last time|earlier conversation|previous conversation|"
            + "last conversation|(we|you|i) (decide|decided|discuss|discussed|talked|agreed|said|mentioned|spoke)|remember when|"
            + "yesterday|the other day|vorige keer|laatste keer|eerder gesprek|vorig gesprek|vorige gesprek|"
            + "(we|jij|ik) (besloten|bespraken|spraken|zeiden|spraken af|hebben besproken|hadden besproken)|"
            + "afgesproken|gisteren|laatst)\\b");
    private static final Set<String> STOP = Set.of("what", "that", "this", "with", "from", "have", "about",
            "which", "when", "where", "does", "were", "your", "they", "them", "then", "than", "will", "would", "could", "should",
            "there", "their", "time", "last", "kitt", "chris", "said", "like", "some", "into", "just", "also", "been",
            "wat", "het", "een", "van", "voor", "met", "niet", "maar", "zijn", "heeft", "hebben", "deze", "naar", "over",
            "ook", "dat", "die", "dit", "wij", "ons", "onze", "waar", "wanneer", "welke");
    private static final int MIN_SHARED_WORDS = 2;
    private static final int FALLBACK_COUNT = 3;

    private SummaryRecall() {
    }

    /** True when the question points back at an earlier conversation ("last time", "what did we decide", "vorige keer"). */
    static boolean refersToEarlier(String question) {
        return question != null && REFERS_BACK.matcher(question).find();
    }

    /** The distinctive words of a text: lower case, four letters or more, no stop words, a plural "s" dropped. */
    static Set<String> words(String text) {
        Set<String> out = new LinkedHashSet<>();
        if (text == null) {
            return out;
        }
        for (String w : text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            if (w.length() >= 4 && !STOP.contains(w)) {
                out.add(w.length() > 4 && w.endsWith("s") ? w.substring(0, w.length() - 1) : w);
            }
        }
        return out;
    }

    /**
     * What an answer may use for this question, as one block for a prompt, empty when nothing applies. A question that
     * neither points back at an earlier conversation nor shares at least two distinctive words with a saved summary gets
     * nothing. One that points back gets the summaries that share a word (best first, at most 10); when none does, the
     * newest few, so the answer can say whether they hold it. One on the subject of a summary gets that summary.
     */
    static String promptBlock(List<SummaryRecords.Rec> done, String question) {
        if (done.isEmpty() || question == null || question.isBlank()) {
            return "";
        }
        List<SummaryRecords.Rec> chosen = choose(done, words(question), refersToEarlier(question));
        if (chosen.isEmpty()) {
            return "";
        }
        StringBuilder b = new StringBuilder("Summaries of earlier conversations that fit the question. They are from conversations that"
                + " have ended: if your answer uses one, say it comes from an earlier conversation.\n");
        for (int i = 0; i < chosen.size() && i < MAX_FOR_ANSWERS; i++) {
            b.append("\n--- earlier conversation of ").append(chosen.get(i).date).append('\n').append(chosen.get(i).text).append('\n');
        }
        return b.toString();
    }

    /** The summaries for the prompt, best first; {@code done} is oldest first. */
    private static List<SummaryRecords.Rec> choose(List<SummaryRecords.Rec> done, Set<String> asked, boolean refers) {
        int need = refers ? 1 : MIN_SHARED_WORDS;
        List<SummaryRecords.Rec> chosen = new ArrayList<>();
        List<Integer> scores = new ArrayList<>();
        for (int i = done.size() - 1; i >= 0; i--) {  // newest first; the stable sort below keeps that order on ties
            Set<String> shared = words(done.get(i).text);
            shared.retainAll(asked);
            if (shared.size() >= need) {
                int at = 0;
                while (at < scores.size() && scores.get(at) >= shared.size()) {
                    at++;
                }
                chosen.add(at, done.get(i));
                scores.add(at, shared.size());
            }
        }
        if (chosen.isEmpty() && refers) {
            for (int i = done.size() - 1; i >= 0 && chosen.size() < FALLBACK_COUNT; i--) {
                chosen.add(done.get(i));
            }
        }
        return chosen;
    }
}
