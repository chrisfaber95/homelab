package dev.homelab.inbox.voice;

import java.io.IOException;

/** The loopback voice service (docs/voice.md): speech-to-text and speech. The audio of a turn passes through here only. */
public interface VoiceClient {

    /**
     * What the recogniser made of a clip. {@code understood} is false for silence, noise, too short and unreadable
     * audio; {@code message} is then a sentence kitt can say.
     */
    record Transcript(boolean understood, String text, String reason, String message) {}

    /** The clip as one transcript. Throws when the service cannot be reached or crashed: the turn then fails. */
    Transcript transcribe(byte[] audio, String contentType) throws IOException;

    /** One piece of text as WAV audio; {@code voice} null for the service's default voice. */
    byte[] speak(String text, String voice) throws IOException;
}
