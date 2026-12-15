package dev.homelab.inbox.voice;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.door.ChatActions;
import dev.homelab.inbox.door.Result;
import dev.homelab.inbox.home.HomeIntent;
import dev.homelab.inbox.work.WorkingSessions;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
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
 * announced before the others are. Progress goes to kitt as {@code voice} events on its chat stream; see {@link #emit}.
 */
public class VoiceTurns {

    /** How long a spoken answer to an approval read-back may take. */
    public static final Duration APPROVAL_WINDOW = Duration.ofSeconds(30);
    /** The languages kitt may ask for (H-033): the voice service's model is multilingual; {@code auto} detects it. */
    public static final java.util.List<String> LANGUAGES = java.util.List.of("en", "nl", "auto");

    private static final String CLIENT = "kitt";
    private static final Logger LOG = LoggerFactory.getLogger(VoiceTurns.class);
    static final String NOT_UNDERSTOOD = "Sorry, I did not catch that.";
    static final String NO_ANSWER = "Sorry, I could not get an answer just now.";
    static final String LOOKING_UP = "Looking it up\u2026";
    /** Claude's one-line answer when the transcript asks to approve a brief ({@link ClaudeVoiceAnswerer#SYSTEM}). */
    private static final Pattern APPROVE_REQUEST = Pattern.compile("APPROVE ([A-Z]-[0-9]{3,4})");
    /** The whole answer must be one of these: a longer sentence that merely contains "yes" is not a yes. */
    private static final Set<String> YES = Set.of("yes", "yeah", "yep", "yup", "yes please", "yes i do", "yes approve",
            "yes approve it", "yes do it", "yes go ahead", "yes confirm", "confirm", "confirmed", "do it", "go ahead",
            "approve", "approve it", "correct");

    /** An approval read back and waiting for a spoken answer. */
    private record Pending(String token, String brief, String title, Instant deadline) {}

    private final VoiceClient voice;
    private final VoiceSettings settings;
    private final VoiceAnswerer answerer;
    private final ChatActions chat;
    private final ConversationStore conversation;
    private final ConversationNotes notes;
    private final Executor background;
    private final ScheduledExecutorService timers;
    private final Clock clock;
    private final Consumer<Map<String, Object>> progress;
    private final SpokenAudio audio;
    private final AtomicLong turns = new AtomicLong();
    /** The language of the latest spoken request: what a reply is read in when its own text does not say. */
    private volatile String turnLanguage = Languages.EN;
    private final AtomicReference<Pending> pending = new AtomicReference<>();

    public VoiceTurns(VoiceClient voice, VoiceSettings settings, VoiceAnswerer answerer, ChatActions chat,
                      ConversationStore conversation, ConversationNotes notes, Executor background,
                      ScheduledExecutorService timers, Clock clock, Consumer<Map<String, Object>> progress,
                      SpokenAudio audio) {
        this.voice = voice;
        this.settings = settings;
        this.answerer = answerer;
        this.chat = chat;
        this.conversation = conversation;
        this.notes = notes;
        this.background = background;
        this.timers = timers;
        this.clock = clock;
        this.progress = progress;
        this.audio = audio;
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
        long turn = turns.incrementAndGet();
        background.execute(() -> run(turn, clip, contentType, lang));
        return Result.of(202, "turn", turn);
    }

    // --- the turn ---------------------------------------------------------------------------------------------------

    void run(long turn, byte[] clip, String contentType, String language) {
        String outcome;
        try {
            outcome = flow(turn, clip, contentType, language);
        } catch (RuntimeException e) {
            LOG.warn("voice turn {}: {}", turn, e.toString());
            emit(turn, "failed", "message", "Something went wrong with that turn. Nothing was changed.");
            outcome = "failed";
        }
        emit(turn, "done", "outcome", outcome);
    }

    private String flow(long turn, byte[] clip, String contentType, String language) {
        emit(turn, "transcribing");
        VoiceClient.Transcript t;
        try {
            t = voice.transcribe(clip, contentType, language);
        } catch (IOException | RuntimeException e) {
            LOG.warn("voice turn {}: the voice service failed: {}", turn, e.toString());
            emit(turn, "failed", "message", "The voice service is not available.");
            return "failed";
        }
        turnLanguage = replyLanguage(language, t.language());
        Pending waiting = pending.getAndSet(null);
        if (waiting != null) {
            return answerToReadBack(turn, t, waiting);
        }
        if (!t.understood() || t.text().isBlank()) {
            return notUnderstood(turn, t);
        }
        String text = t.text();
        emit(turn, "heard", "text", text);
        conversation.append("chris", CLIENT, "question", text, null, "voice");
        emit(turn, "thinking");
        HomeIntent.Outcome home = chat.plainMessage(CLIENT, text);  // the local model reads it first, as for typed chat
        if (home.handled()) {
            emit(turn, "answering", "text", home.reply());
            speak(turn, home.reply());
            return "home";
        }
        // The lookup run takes longer: kitt shows it (a second "thinking" with a text; no audio, the clips of a turn
        // are numbered once).
        String answer = answerer.answer(text, () -> emit(turn, "thinking", "text", LOOKING_UP));
        if (WorkingSessions.HANDED.equals(answer)) {
            // The question is in the working session (H-041): its progress and its answer are stored in the conversation
            // as they come, and kitt shows them there. This turn has nothing to speak now.
            emit(turn, "working", "message", "I am on it; the steps and the answer appear in the conversation.");
            return "working";
        }
        Matcher request = answer == null ? null : APPROVE_REQUEST.matcher(answer.strip());
        if (request != null && request.matches()) {
            // Claude read this as a request to approve and named the brief. That only starts the read-back: the setting,
            // the brief being a draft, the id and title read aloud and a spoken yes still decide (approve below).
            return approve(turn, request.group(1));
        }
        reply(turn, answer == null ? NO_ANSWER : answer, null);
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
        emit(turn, "not_understood", "reason", t.reason(), "message", say);
        speak(turn, say);
        return "not_understood";
    }

    /** The answer text goes to the conversation (kitt shows its own answers; Discord relays them) and is then spoken. */
    private void reply(long turn, String text, String spoken) {
        notes.note("box", CLIENT, "answer", text, null, null);
        emit(turn, "answering", "text", text);
        speak(turn, spoken != null ? spoken : text);
    }

    /** Speaks a turn's reply sentence by sentence: each is made and announced before the next is made. */
    private void speak(long turn, String text) {
        List<String> sentences = Sentences.split(text);
        String voiceId = settings.voice(Languages.speak(text, turnLanguage));  // Dutch text always gets the Dutch voice
        for (int i = 0; i < sentences.size(); i++) {
            byte[] wav;
            try {
                wav = voice.speak(sentences.get(i), voiceId);
            } catch (IOException | RuntimeException e) {
                LOG.warn("voice turn {}: speech failed: {}", turn, e.toString());
                emit(turn, "speech_failed", "message", "The answer is in the conversation; I could not speak it.");
                return;
            }
            audio.put(turn, i, wav);
            emit(turn, "audio", "index", i, "text", sentences.get(i), "url", "/api/voice/audio/" + turn + "/" + i,
                    "last", i == sentences.size() - 1);
        }
    }

    /** One spoken sentence made outside a voice turn: where to fetch it ({@code url}) and whether it is the last. */
    public record Clip(int index, String text, String url, boolean last) {}

    /** Speech made outside a turn: the number its clips are kept under, the language and voice used, and the clips. */
    public record Speech(long id, String language, String voice, List<Clip> clips) {}

    // --- typed questions (H-037) -------------------------------------------------------------------------------------

    /** An answer over this many sentences or words is spoken in a short version. */
    public static final int LONG_SENTENCES = 5;
    public static final int LONG_WORDS = 60;
    public static final int SHORT_SENTENCES = 3;

    private volatile java.util.function.BiConsumer<String, Map<String, Object>> tabProgress = (tab, e) -> { };
    private volatile java.util.function.BooleanSupplier silenced = () -> false;

    /**
     * Wires the speech of typed answers: {@code toTab} sends one {@code voice} event to the kitt tab with that id only,
     * {@code silenced} says whether kitt's mute switch or the quiet hours / quiet control are in force now (the same
     * settings that silence announcements; read per answer).
     */
    public void attachTyped(java.util.function.BiConsumer<String, Map<String, Object>> toTab,
                            java.util.function.BooleanSupplier silenced) {
        this.tabProgress = toTab;
        this.silenced = silenced;
    }

    /**
     * The spoken part of a typed answer: the answer itself, or when it is longer than {@link #LONG_SENTENCES} sentences or
     * {@link #LONG_WORDS} words a short version of at most {@link #SHORT_SENTENCES} sentences made by Claude in kitt's
     * character (the answerer; its first three sentences when Claude gives nothing usable). The screen always has the full text.
     */
    String spokenVersion(String answer) {
        List<String> sentences = Sentences.split(answer);
        int words = answer.strip().isEmpty() ? 0 : answer.strip().split("\\s+").length;
        if (sentences.size() <= LONG_SENTENCES && words <= LONG_WORDS) {
            return answer;
        }
        String shorter = null;
        try {
            shorter = answerer.shorten(answer);
        } catch (RuntimeException e) {
            LOG.warn("voice: the short version could not be made: {}", e.toString());
        }
        if (shorter != null && !shorter.isBlank() && Sentences.split(shorter).size() <= SHORT_SENTENCES) {
            return shorter;
        }
        return String.join(" ", sentences.subList(0, Math.min(SHORT_SENTENCES, sentences.size())));
    }

    /**
     * Speaks the answer to a question typed in kitt tab {@code tab}: only with voice on, only when not silenced, and only
     * to that tab as {@code voice} events ({@code audio} per sentence like a spoken turn's, with {@code typed: true}, then
     * {@code done}). Nothing goes to any other tab, to Discord, or into the conversation. A failure leaves the text answer.
     */
    public void speakTyped(String tab, String answer) {
        if (tab == null || tab.isBlank() || answer == null || answer.isBlank() || !settings.enabled() || silenced.getAsBoolean()) {
            return;
        }
        long turn = turns.incrementAndGet();
        try {
            String text = spokenVersion(answer);
            List<String> sentences = Sentences.split(text);
            String voiceId = settings.voice(Languages.speak(text, null));
            for (int i = 0; i < sentences.size(); i++) {
                audio.put(turn, i, voice.speak(sentences.get(i), voiceId));
                typedEvent(tab, turn, "audio", "index", i, "text", sentences.get(i), "url", "/api/voice/audio/" + turn + "/" + i,
                        "last", i == sentences.size() - 1);
            }
            typedEvent(tab, turn, "done", "outcome", "spoken");
        } catch (IOException | RuntimeException e) {
            LOG.warn("voice: a typed answer could not be spoken: {}", e.toString());
            typedEvent(tab, turn, "speech_failed", "message", "The answer is on the screen; I could not speak it.");
        }
    }

    private void typedEvent(String tab, long turn, String stage, Object... fields) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("turn", turn);
        e.put("stage", stage);
        for (int i = 0; i + 1 < fields.length; i += 2) {
            e.put((String) fields[i], fields[i + 1]);
        }
        e.put("typed", true);
        try {
            tabProgress.accept(tab, e);
        } catch (RuntimeException ex) {
            LOG.warn("voice: a typed-answer event was not delivered: {}", ex.toString());
        }
    }

    /** Longest text {@link #say} takes; an announcement, greeting or briefing is shorter (the briefing is under 60 s). */
    public static final int MAX_SAY = 3000;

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
        long id = turns.incrementAndGet();
        List<String> sentences = Sentences.split(text);
        List<Clip> clips = new java.util.ArrayList<>();
        for (int i = 0; i < sentences.size(); i++) {
            audio.put(id, i, voice.speak(sentences.get(i), voiceId));
            clips.add(new Clip(i, sentences.get(i), "/api/voice/audio/" + id + "/" + i, i == sentences.size() - 1));
        }
        return new Speech(id, l, voiceId, clips);
    }

    // --- approving by voice -----------------------------------------------------------------------------------------

    public static boolean isYes(String transcript) {
        return YES.contains(transcript.toLowerCase().replaceAll("[^a-z' ]", " ").replaceAll("\\s+", " ").strip());
    }

    private String approve(long turn, String brief) {
        if (!settings.approveByVoice()) {
            reply(turn, "Approving by voice is off. Nothing was changed.", null);
            return "approval_off";
        }
        Result r = chat.approvalRequest(CLIENT, brief, "build");  // plain "Approve & build", never "without me"
        if (r.status() != 200) {
            reply(turn, "I cannot approve " + brief + ": " + r.error() + ". Nothing was changed.", null);
            return "approval_refused";
        }
        String title = String.valueOf(r.get("title"));
        Pending p = new Pending(String.valueOf(r.get("confirm")), brief, title, clock.instant().plus(APPROVAL_WINDOW));
        pending.set(p);
        timers.schedule(() -> expire(p), APPROVAL_WINDOW.toMillis(), TimeUnit.MILLISECONDS);
        emit(turn, "confirming", "brief", brief, "title", title, "expires_in", (int) APPROVAL_WINDOW.toSeconds());
        reply(turn, "Approve and build " + brief + ", " + title + "? Say yes to confirm. Anything else cancels, and so does "
                + APPROVAL_WINDOW.toSeconds() + " seconds of silence.", "Approve and build " + spellOut(brief) + ", " + title
                + "? Say yes to confirm. Anything else cancels.");
        return "approval_read_back";
    }

    /** "H-033" as "H zero three three", so the read-back is not heard as a number. */
    private static String spellOut(String id) {
        String[] words = {"zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine"};
        StringBuilder b = new StringBuilder();
        for (char c : id.toCharArray()) {
            if (Character.isDigit(c)) {
                b.append(' ').append(words[c - '0']);
            } else if (Character.isLetter(c)) {
                b.append(c);
            }
        }
        return b.toString();
    }

    private String answerToReadBack(long turn, VoiceClient.Transcript t, Pending p) {
        boolean late = clock.instant().isAfter(p.deadline());
        if (t.understood() && !t.text().isBlank()) {
            emit(turn, "heard", "text", t.text());
            conversation.append("chris", CLIENT, "question", t.text(), null, "voice");
        }
        boolean off = !settings.approveByVoice();  // read again: switched off since the read-back means no approval
        if (late || off || !t.understood() || !isYes(t.text())) {
            emit(turn, "cancelled", "reason", late ? "timeout" : off ? "switched_off" : "not_yes");
            reply(turn, off ? "Approving by voice is off. Cancelled, nothing was approved." : "Cancelled. Nothing was approved.",
                    null);
            return "cancelled";
        }
        Result done = chat.approvalConfirm(CLIENT, p.token(), true);
        if (done.status() != 200) {
            reply(turn, "I could not approve " + p.brief() + ": " + done.error() + ". Nothing was approved.", null);
            return "approval_refused";
        }
        reply(turn, "Approved " + p.brief() + " and started build " + done.get("task") + ".",
                "Approved " + spellOut(p.brief()) + " and started the build.");
        return "approved";
    }

    /** Thirty seconds without an answer: cancelled, and kitt says so (a turn of its own, nobody spoke). */
    void expire(Pending p) {
        if (!pending.compareAndSet(p, null)) {
            return;  // answered, or replaced by a newer read-back
        }
        long turn = turns.incrementAndGet();
        try {
            emit(turn, "cancelled", "reason", "timeout");
            reply(turn, "Cancelled: no answer in " + APPROVAL_WINDOW.toSeconds() + " seconds. Nothing was approved.", null);
        } catch (RuntimeException e) {
            LOG.warn("voice: the cancel after the approval timed out could not be said: {}", e.toString());
        }
        emit(turn, "done", "outcome", "cancelled");
    }

    /** Whether a spoken answer to a read-back is being waited for (for tests and kitt's state). */
    public boolean waitingForAnswer() {
        return pending.get() != null;
    }

    /** Runs the timeout now if the window has passed (tests drive the clock; production uses the scheduled timer). */
    public void expireIfDue() {
        Pending p = pending.get();
        if (p != null && clock.instant().isAfter(p.deadline())) {
            expire(p);
        }
    }

    // --- progress ---------------------------------------------------------------------------------------------------

    /**
     * One {@code voice} event for kitt: {@code turn}, {@code stage} and the stage's fields. Stages, in the order of a turn:
     * {@code transcribing}; {@code not_understood} ({@code reason}, {@code message}); {@code heard} ({@code text});
     * {@code thinking}; {@code confirming} ({@code brief}, {@code title}, {@code expires_in}); {@code answering}
     * ({@code text}: the answer starts, the text is in the conversation); {@code audio} ({@code index}, {@code text},
     * {@code url}, {@code last}: one per sentence); {@code speech_failed}; {@code cancelled} ({@code reason}); {@code failed}
     * ({@code message}); and last {@code done} ({@code outcome}).
     */
    private void emit(long turn, String stage, Object... fields) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("turn", turn);
        e.put("stage", stage);
        for (int i = 0; i + 1 < fields.length; i += 2) {
            e.put((String) fields[i], fields[i + 1]);
        }
        try {
            progress.accept(e);
        } catch (RuntimeException ex) {
            LOG.warn("voice turn {}: a progress event was not delivered: {}", turn, ex.toString());
        }
    }
}
