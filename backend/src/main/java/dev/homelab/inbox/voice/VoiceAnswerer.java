package dev.homelab.inbox.voice;

/** Answers a spoken request that is not a home command (H-033). Only the transcript text goes in; audio never does. */
public interface VoiceAnswerer {

    /** The answer as plain text for speaking, or null when none could be made (the turn then says so). */
    String answer(String transcript);

    /** A spoken version of {@code text} in at most 3 sentences (H-037), or null when none could be made. */
    default String shorten(String text) {
        return null;
    }

    /** The same, calling {@code lookingUp} first when the answer needs a lookup run (it takes longer). */
    default String answer(String transcript, Runnable lookingUp) {
        return answer(transcript);
    }
}
