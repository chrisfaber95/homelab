package dev.homelab.inbox.voice;

/** Answers a spoken request that is not a home command (H-033). Only the transcript text goes in; audio never does. */
public interface VoiceAnswerer {

    /** The answer as plain text for speaking, or null when none could be made (the turn then says so). */
    String answer(String transcript);
}
