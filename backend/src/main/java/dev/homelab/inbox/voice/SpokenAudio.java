package dev.homelab.inbox.voice;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The speech kitt plays, kept in memory for a few minutes and never written to a file (H-033, docs/voice.md). It holds
 * what the box says (one clip per sentence), not what Chris says: his recording is dropped as soon as it is transcribed.
 */
public class SpokenAudio {

    private record Clip(byte[] wav, Instant at) {}

    static final Duration KEEP = Duration.ofMinutes(5);
    static final int MAX_CLIPS = 100;

    private final Map<String, Clip> clips = new ConcurrentHashMap<>();
    private final Clock clock;

    public SpokenAudio(Clock clock) {
        this.clock = clock;
    }

    static String key(long turn, int index) {
        return turn + "/" + index;
    }

    public void put(long turn, int index, byte[] wav) {
        Instant now = clock.instant();
        clips.values().removeIf(c -> c.at().plus(KEEP).isBefore(now));
        while (clips.size() >= MAX_CLIPS) {
            clips.entrySet().stream().min(java.util.Comparator.comparing(e -> e.getValue().at()))
                    .ifPresent(e -> clips.remove(e.getKey()));
        }
        clips.put(key(turn, index), new Clip(wav, now));
    }

    /** The WAV of one sentence, or null when it is unknown or older than five minutes. */
    public byte[] get(long turn, int index) {
        Clip c = clips.get(key(turn, index));
        return c == null || c.at().plus(KEEP).isBefore(clock.instant()) ? null : c.wav();
    }

    int size() {
        return clips.size();
    }
}
