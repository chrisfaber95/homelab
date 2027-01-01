package dev.homelab.inbox.door;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.home.HomeConfig;
import dev.homelab.inbox.home.HomeIntent;
import dev.homelab.inbox.work.WorkingSessions;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The answer to a question from kitt: a typed "yes" or a home command read in it is carried out, anything else is answered
 * by Claude (while the switch "Kitt uses Claude" is on) or the private search, and written to the conversation as the
 * box's answer. With the tab it was typed in, the answer is also spoken there (H-037).
 */
class KittQuestions {

    /** The note kitt shows while the lookup run works (docs/kitt.md, "Kitt as an assistant"); pushed like every entry. */
    static final String LOOKING_UP = "Looking it up\u2026";
    private static final String CLIENT = KittAccess.CLIENT;
    private static final Logger LOG = LoggerFactory.getLogger(KittDoor.class);

    private final ChatActions chat;
    private final ConversationStore conversation;
    private final ConversationNotes notes;
    private final Ports.Search search;
    /** Claude's answer to a typed question; null means the private search answers. */
    private volatile BiFunction<String, Runnable, String> claudeAnswers;
    /** Speaks the answer to a question typed in a kitt tab, in that tab only; null while voice is not wired. */
    private volatile BiConsumer<String, String> typedSpeech;

    KittQuestions(DoorTalk talk, Ports.Search search) {
        this.chat = talk.chat();
        this.conversation = talk.conversation();
        this.notes = talk.notes();
        this.search = search;
    }

    void answerWith(BiFunction<String, Runnable, String> claude) {
        this.claudeAnswers = claude;
    }

    void speakWith(BiConsumer<String, String> speech) {
        this.typedSpeech = speech;
    }

    /** {@code tab}: the kitt tab the question was typed in; null for none. */
    void answer(String question, String tab) {
        WorkGate g = chat.gate();
        if (g != null && g.typedYes(question)) {
            return; // a typed "yes" confirmed the merge that was waiting (H-041)
        }
        HomeIntent.Outcome home = chat.plainMessage(CLIENT, question); // read for a home command first (H-019)
        if (home.handled()) {
            speak(tab, home.reply());
            return;
        }
        BiFunction<String, Runnable, String> byClaude = claudeAnswers;
        if (byClaude != null && conversation.switchOn(HomeConfig.KITT_CLAUDE)) {
            String said = null;
            try {
                said = byClaude.apply(question, () -> notes.note("box", CLIENT, "notification", LOOKING_UP, null, null));
            } catch (RuntimeException e) {
                LOG.warn("kitt question: Claude's answer failed, the private search answers: {}", e.toString());
            }
            if (WorkingSessions.HANDED.equals(said)) {
                return;  // the message is in the working session: its progress and answer are stored as they come (H-041)
            }
            if (said != null && !said.isBlank()) {
                notes.note("box", CLIENT, "answer", said, null, null);
                speak(tab, said);
                return;
            }
        }
        String text = fromSearch(question);
        notes.note("box", CLIENT, "answer", text, null, null);
        speak(tab, text);
    }

    private String fromSearch(String question) {
        Result r = search.ask(question);
        if (r.status() == 200 && Boolean.TRUE.equals(r.get("found"))) {
            String cites = citations(r);
            return cites.isEmpty() ? String.valueOf(r.get("answer")) : r.get("answer") + "\n\nSources\n" + cites;
        }
        if (r.status() == 200) {
            return "Nothing relevant found in your private search for that question.";
        }
        Object why = r.get("error") != null && !r.error().isEmpty() ? r.get("error") : r.status();
        return "The search could not answer: " + why + ".";
    }

    private static String citations(Result r) {
        StringBuilder cites = new StringBuilder();
        for (Object o : r.get("citations") instanceof List<?> list ? list : List.of()) {
            if (o instanceof Map<?, ?> c) {
                cites.append(cites.isEmpty() ? "" : "\n").append('[').append(c.get("n")).append("] ").append(c.get("path"))
                        .append(" (").append(c.get("location")).append(')');
                if (c.get("link") != null && !c.get("link").toString().isEmpty()) {
                    cites.append(" <").append(c.get("link")).append('>');
                }
            }
        }
        return cites.toString();
    }

    /** Hands the answer of a typed question to the speech, when the question came from a tab; never fails the answer. */
    private void speak(String tab, String answer) {
        BiConsumer<String, String> speech = typedSpeech;
        if (speech == null || tab == null || tab.isBlank() || answer == null || answer.isBlank()) {
            return;
        }
        try {
            speech.accept(tab, answer);
        } catch (RuntimeException e) {
            LOG.warn("kitt question: the answer could not be spoken: {}", e.toString());
        }
    }
}
