package dev.homelab.inbox.voice;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

/** Makes the audio of one sentence with the voice service and keeps it for kitt to fetch, under the number of a turn. */
final class SentenceClips {

    private final VoiceClient voice;
    private final SpokenAudio audio;
    private final AtomicLong turns = new AtomicLong();

    SentenceClips(VoiceClient voice, SpokenAudio audio) {
        this.voice = voice;
        this.audio = audio;
    }

    /** A new number: of a turn, or of something kitt says outside one. */
    long nextTurn() {
        return turns.incrementAndGet();
    }

    /** Where kitt fetches sentence {@code index} of {@code turn}. */
    String make(long turn, int index, String sentence, String voiceId) throws IOException {
        audio.put(turn, index, voice.speak(sentence, voiceId));
        return "/api/voice/audio/" + turn + "/" + index;
    }
}
