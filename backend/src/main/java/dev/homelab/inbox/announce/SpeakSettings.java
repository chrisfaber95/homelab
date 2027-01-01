package dev.homelab.inbox.announce;

import dev.homelab.inbox.voice.VoiceSettings;

/** What decides whether kitt speaks by itself: its announcement settings, and whether voice is on at all. */
public record SpeakSettings(AnnounceSettings announce, VoiceSettings voice) {}
