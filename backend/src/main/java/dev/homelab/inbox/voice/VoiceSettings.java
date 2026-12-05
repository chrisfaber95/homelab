package dev.homelab.inbox.voice;

import dev.homelab.inbox.conversation.ConversationStore;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The three voice settings of kitt (H-033), stored in {@code kv} as {@code voice:enabled}, {@code voice:approve} and
 * {@code voice:voice}. Every call reads the store, so a change on the homelab page takes effect on the next turn
 * without a restart.
 * <ul>
 * <li>{@code enabled}: voice for kitt. On unless set to {@code off}; kitt's own switch off also turns voice off.</li>
 * <li>{@code approve}: approving a brief by voice. Off unless set to {@code on}.</li>
 * <li>{@code voice}: the id of the chosen Piper voice, empty for the voice service's default.</li>
 * </ul>
 */
public class VoiceSettings {

    private final ConversationStore store;

    public VoiceSettings(ConversationStore store) {
        this.store = store;
    }

    public boolean enabled() {
        return store.switchOn("kitt") && !"off".equals(store.voiceSetting("enabled"));
    }

    /** Kitt's own voice switch alone (what the page's Voice switch shows), without the kitt switch. */
    public boolean voiceEnabled() {
        return !"off".equals(store.voiceSetting("enabled"));
    }

    public boolean approveByVoice() {
        return "on".equals(store.voiceSetting("approve"));
    }

    /** The chosen voice id, or null when none was chosen (the voice service then uses its default). */
    public String voice() {
        String v = store.voiceSetting("voice");
        return v == null || v.isBlank() ? null : v.strip();
    }

    public void setEnabled(boolean on) {
        store.setVoiceSetting("enabled", on ? "on" : "off");
    }

    public void setApproveByVoice(boolean on) {
        store.setVoiceSetting("approve", on ? "on" : "off");
    }

    public void setVoice(String id) {
        store.setVoiceSetting("voice", id == null ? "" : id.strip());
    }

    /** What kitt is told in its client state: whether to show the mic and the voice it will hear. */
    public Map<String, Object> state() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", enabled());
        m.put("voice", voice());
        return m;
    }
}
