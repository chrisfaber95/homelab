package dev.homelab.inbox.voice;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.door.ChatActions;
import dev.homelab.inbox.door.Result;
import dev.homelab.inbox.home.HomeIntent;
import dev.homelab.inbox.work.WorkingSessions;
import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One voice turn of kitt (H-033, docs/voice.md): the backend runs the whole turn and its permissions, kitt only records
 * and plays. The upload is transcribed by the loopback voice service and dropped; then:
 * <ol>
 * <li>speech that was not understood is said so (spoken) and nothing else happens;</li>
 * <li>otherwise the transcript is written to the conversation, marked as spoken ({@code ref = "voice"}), and
 *     routed. If an approval is waiting for a spoken answer, this upload is that answer;</li>
 * <li>the local model reads it for a home command first (the same {@link ChatActions#plainMessage} as typed chat, H-019)
 *     and carries it out; a message that is not one goes to Claude as text ({@link VoiceAnswerer}), approval requests
 *     and status included;</li>
 * <li>when Claude reads the transcript as "approve H-033" it answers {@code APPROVE H-033}, which starts the approval
 *     (Claude may approve on a voice request, but only through these rails). Then: with its own setting off, kitt says so and nothing changes; with it on, kitt reads back the id
 *     and title and waits 30 seconds for a spoken yes. Only a yes approves, as plain "Approve &amp; build". Anything else or
 *     silence cancels;</li>
 * </ol>
 * The answer is written to the conversation as text and then spoken sentence by sentence: the first sentence is made and
 * announced before the others are. Progress goes to kitt as {@code voice} events on its chat stream; see {@link TurnReplies#emit}.
 */
public class VoiceTurns {

    /** The languages kitt may ask for (H-033): the voice service's model is multilingual; {@code auto} detects it. */
    public static final List<String> LANGUAGES = List.of("en", "nl", "auto");
    /** Longest text {@link #say} takes; an announcement, greeting or briefing is shorter (the briefing is under 60 s). */
    public static final int MAX_SAY = 3000;

    private static final String CLIENT = "kitt";
    private static final Logger LOG = LoggerFactory.getLogger(VoiceTurns.class);
    static final String NOT_UNDERSTOOD = "Sorry, I did not catch that.";
    static final String NO_ANSWER = "Sorry, I could not get an answer just now.";
    static final String LOOKING_UP = "Looking it up\u2026";
    /** Claude's one-line answer when the transcript asks to approve a brief ({@link ClaudeVoiceAnswerer#SYSTEM}). */
    private static final Pattern APPROVE_REQUEST = Pattern.compile("APPROVE ([A-Z]-[0-9]{3,4})");

    /** One spoken sentence made outside a voice turn: where to fetch it ({@code url}) and whether it is the last. */
    public record Clip(int index, String text, String url, boolean last) {}

    /** Speech made outside a turn: the number its clips are kept under, the language and voice used, and the clips. */
    public record Speech(long id, String language, String voice, List<Clip> clips) {}

    private final VoiceClient voice;
    private final VoiceSettings settings;
    private final VoiceAnswerer answerer;
    private final ChatActions chat;
    private final ConversationStore conversation;
    private final Executor background;
    private final ScheduledExecutorService timers;
    private final SpokenAudio audio;
    private final SentenceClips clips;
    private final TurnReplies replies;
    private final SpokenApproval approval;
    private final TypedSpeech typed;

    public VoiceTurns(VoiceClient voice, VoiceSettings settings, VoiceAnswerer answerer, ChatActions chat,
                      ConversationStore conversation, ConversationNotes notes, Executor background,
                      ScheduledExecutorService timers, Clock clock, Consumer<Map<String, Object>> progress,
                      SpokenAudio audio) {
        this.voice = voice;
        this.settings = settings;
        this.answerer = answerer;
        this.chat = chat;
        this.conversation = conversation;
        this.background = background;
        this.timers = timers;
        this.audio = audio;
        this.clips = new SentenceClips(voice, audio);
        this.replies = new TurnReplies(clips, settings, notes, progress);
        this.approval = new SpokenApproval(replies, settings, chat, conversation, timers, clock);
        this.typed = new TypedSpeech(clips, settings, answerer);
    }

    public void close() {
        timers.shutdownNow();
    }

    public VoiceSettings settings() {
        return settings;
    }

    public SpokenAudio audio() {
        return audio;
    }

    /**
     * Accepts one upload. Refused with 403 when kitt may not ask or voice is off (read now, so a change on the page counts
     * at once); otherwise 202 with the turn's number, and the turn runs in the background.
     */
    public Result accept(byte[] clip, String contentType) {
        return accept(clip, contentType, null);
    }

    /**
     * As above, transcribed in {@code language}: one of {@link #LANGUAGES}, or null or blank for the voice service's
     * {@code default_language}. Any other value is a 400 and nothing is transcribed.
     */
    public Result accept(byte[] clip, String contentType, String language) {
        String lang = language == null || language.isBlank() ? null : language.strip();
        if (lang != null && !LANGUAGES.contains(lang)) {
            return Result.error(400, "language must be one of " + String.join(", ", LANGUAGES));
        }
        if (!conversation.allowed(CLIENT, "ask")) {
            return Result.error(403, "kitt may not ask: voice is not allowed");
        }
        if (!settings.enabled()) {
            return Result.error(403, "voice is off for kitt");
        }
        if (clip == null || clip.length == 0) {
            return Result.error(400, "send one audio recording as the body");
        }
        long turn = clips.nextTurn();
        background.execute(() -> run(turn, clip, contentType, lang));
        return Result.of(202, "turn", turn);
    }

    private void run(long turn, byte[] clip, String contentType, String language) {
        String outcome;
        try {
            outcome = flow(turn, clip, contentType, language);
        } catch (RuntimeException e) {
            LOG.warn("voice turn {}: {}", turn, e.toString());
            replies.emit(turn, "failed", "message", "Something went wrong with that turn. Nothing was changed.");
            outcome = "failed";
        }
        replies.emit(turn, "done", "outcome", outcome);
    }

    private String flow(long turn, byte[] clip, String contentType, String language) {
        replies.emit(turn, "transcribing");
        VoiceClient.Transcript t;
        try {
            t = voice.transcribe(clip, contentType, language);
        } catch (IOException | RuntimeException e) {
            LOG.warn("voice turn {}: the voice service failed: {}", turn, e.toString());
            replies.emit(turn, "failed", "message", "The voice service is not available.");
            return "failed";
        }
        replies.language(replyLanguage(language, t.language()));
        SpokenApproval.Pending waiting = approval.take();
        if (waiting != null) {
            return approval.answer(turn, t, waiting);
        }
        if (!t.understood() || t.text().isBlank()) {
            return notUnderstood(turn, t);
        }
        String text = t.text();
        replies.emit(turn, "heard", "text", text);
        conversation.append("chris", CLIENT, "question", text, null, "voice");
        replies.emit(turn, "thinking");
        HomeIntent.Outcome home = chat.plainMessage(CLIENT, text);  // the local model reads it first, as for typed chat
        if (home.handled()) {
            replies.emit(turn, "answering", "text", home.reply());
            replies.speak(turn, home.reply());
            return "home";
        }
        // The lookup run takes longer: kitt shows it (a second "thinking" with a text; no audio, the clips of a turn
        // are numbered once).
        String answer = answerer.answer(text, () -> replies.emit(turn, "thinking", "text", LOOKING_UP));
        if (WorkingSessions.HANDED.equals(answer)) {
            // The question is in the working session (H-041): its progress and its answer are stored in the conversation
            // as they come, and kitt shows them there. This turn has nothing to speak now.
            replies.emit(turn, "working", "message", "I am on it; the steps and the answer appear in the conversation.");
            return "working";
        }
        Matcher request = answer == null ? null : APPROVE_REQUEST.matcher(answer.strip());
        if (request != null && request.matches()) {
            // Claude read this as a request to approve and named the brief. That only starts the read-back: the setting,
            // the brief being a draft, the id and title read aloud and a spoken yes still decide (SpokenApproval).
            return approval.start(turn, request.group(1));
        }
        replies.reply(turn, answer == null ? NO_ANSWER : answer, null);
        return answer == null ? "failed" : "answered";
    }

    /** English or Dutch for the reply to a turn: the requested language, or what the recogniser heard when it detected it. */
    public static String replyLanguage(String requested, String heard) {
        String asked = Languages.of(requested);
        String l = asked != null ? asked : Languages.of(heard);
        return l == null ? Languages.EN : l;
    }

    private String notUnderstood(long turn, VoiceClient.Transcript t) {
        String say = t.message() == null || t.message().isBlank() ? NOT_UNDERSTOOD : t.message();
        replies.emit(turn, "not_understood", "reason", t.reason(), "message", say);
        replies.speak(turn, say);
        return "not_understood";
    }

    // --- speech outside a turn ---------------------------------------------------------------------------------------

    /**
     * Wires the speech of typed answers: {@code toTab} sends one {@code voice} event to the kitt tab with that id only,
     * {@code silenced} says whether kitt's mute switch or the quiet hours / quiet control are in force now (the same
     * settings that silence announcements; read per answer).
     */
    public void attachTyped(BiConsumer<String, Map<String, Object>> toTab, BooleanSupplier silenced) {
        typed.attach(toTab, silenced);
    }

    /** Speaks the answer to a question typed in kitt tab {@code tab}, when voice is on and not silenced. */
    public void speakTyped(String tab, String answer) {
        typed.speak(tab, answer);
    }

    /**
     * Speaks {@code text} outside a voice turn (H-035): an announcement, the greeting or the briefing. It uses the voice
     * chosen for the language ({@code en} or {@code nl}; null or anything else: the one the text itself is in), made
     * sentence by sentence with the voice service and kept in memory like the clips of a turn (fetch
     * {@code /api/voice/audio/<id>/<n>}). Nothing is written to a file and there is no conversation entry. The caller
     * decides whether speaking is wanted (quiet hours, the cap, the switch); this only needs the voice service.
     *
     * @throws IOException when the voice service cannot make a sentence
     */
    public Speech say(String text, String language) throws IOException {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("nothing to say");
        }
        if (text.length() > MAX_SAY) {
            throw new IllegalArgumentException("the text is over " + MAX_SAY + " characters");
        }
        String l = Languages.of(language) != null ? Languages.of(language) : Languages.speak(text, null);
        String voiceId = settings.voice(l);
        long id = clips.nextTurn();
        List<String> sentences = Sentences.split(text);
        List<Clip> made = new ArrayList<>();
        for (int i = 0; i < sentences.size(); i++) {
            String url = clips.make(id, i, sentences.get(i), voiceId);
            made.add(new Clip(i, sentences.get(i), url, i == sentences.size() - 1));
        }
        return new Speech(id, l, voiceId, made);
    }

    // --- approving by voice -----------------------------------------------------------------------------------------

    /** Whether a spoken answer to a read-back is being waited for (for tests and kitt's state). */
    public boolean waitingForAnswer() {
        return approval.waiting();
    }

    /** Runs the timeout now if the window has passed (tests drive the clock; production uses the scheduled timer). */
    public void expireIfDue() {
        approval.expireIfDue();
    }
}
