package dev.homelab.inbox.voice;

import java.util.Set;

/** Whether something Chris said is a yes. */
public final class SpokenYes {

    /** The whole answer must be one of these: a longer sentence that merely contains "yes" is not a yes. */
    private static final Set<String> YES = Set.of("yes", "yeah", "yep", "yup", "yes please", "yes i do", "yes approve",
            "yes approve it", "yes do it", "yes go ahead", "yes confirm", "confirm", "confirmed", "do it", "go ahead",
            "approve", "approve it", "correct");

    private SpokenYes() {}

    public static boolean isYes(String transcript) {
        return YES.contains(transcript.toLowerCase().replaceAll("[^a-z' ]", " ").replaceAll("\\s+", " ").strip());
    }
}
