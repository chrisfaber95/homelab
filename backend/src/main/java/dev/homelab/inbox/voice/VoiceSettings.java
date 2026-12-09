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
 * <li>{@code voice:en} and {@code voice:nl} (H-035): the id of the chosen Piper voice per language, English and Dutch.
 * Unset, English is the configured default ({@link #DEFAULT_EN}, Alan, unless {@code VOICE_DEFAULT_EN} says otherwise) and Dutch is {@link #DEFAULT_NL}; kitt uses the same voice every time.
 * The earlier single {@code voice} key is read as the English choice until one is saved for English.</li>
 * </ul>
 */
public class VoiceSettings {

    /** Kitt's English voice: Alan, British English, calm. */
    public static final String DEFAULT_EN = "en_GB-alan-medium";
    /** Kitt's Dutch voice: the first stock nl_NL candidate played during the build of H-035. */
    public static final String DEFAULT_NL = "nl_NL-pim-medium";

    private final ConversationStore store;
    private final String defaultEn;

    public VoiceSettings(ConversationStore store) {
        this(store, DEFAULT_EN);
    }

    /** {@code defaultEn}: the English voice while none is chosen ({@code VOICE_DEFAULT_EN} in config/inbox.conf, H-037). */
    public VoiceSettings(ConversationStore store, String defaultEn) {
        this.store = store;
        this.defaultEn = clean(defaultEn) != null ? clean(defaultEn) : DEFAULT_EN;
    }

    /** The English voice used while none is chosen: one line in config/inbox.conf to move it between Piper and Kokoro. */
    public String defaultEn() {
        return defaultEn;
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

    /** The voice for {@code language} ({@code en} or {@code nl}): the saved choice, else the language's default. */
    public String voice(String language) {
        String l = Languages.of(language);
        if (l == null) {
            throw new IllegalArgumentException("language must be one of " + Languages.SPOKEN);
        }
        String saved = clean(store.voiceSetting(l));
        if (saved == null && l.equals(Languages.EN)) {
            saved = clean(store.voiceSetting("voice"));  // the choice made before there was one per language
        }
        return saved != null ? saved : l.equals(Languages.EN) ? defaultEn : DEFAULT_NL;
    }

    /** The English voice (what the single choice used to be). */
    public String voice() {
        return voice(Languages.EN);
    }

    /** Both voices, by language. */
    public Map<String, String> voices() {
        Map<String, String> m = new LinkedHashMap<>();
        for (String l : Languages.SPOKEN) {
            m.put(l, voice(l));
        }
        return m;
    }

    private static String clean(String v) {
        return v == null || v.isBlank() ? null : v.strip();
    }

    public void setEnabled(boolean on) {
        store.setVoiceSetting("enabled", on ? "on" : "off");
    }

    public void setApproveByVoice(boolean on) {
        store.setVoiceSetting("approve", on ? "on" : "off");
    }

    /** Saves the voice for a language; null or blank goes back to the default. */
    public void setVoice(String language, String id) {
        String l = Languages.of(language);
        if (l == null) {
            throw new IllegalArgumentException("language must be one of " + Languages.SPOKEN);
        }
        store.setVoiceSetting(l, id == null ? "" : id.strip());
    }

    /** What kitt is told in its client state: whether to show the mic and the voices it will hear, per language. */
    public Map<String, Object> state() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", enabled());
        m.put("voice", voice());  // the English voice, as before
        m.put("voices", voices());
        return m;
    }
}
