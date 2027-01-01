package dev.homelab.inbox.voice;

import dev.homelab.inbox.announce.Persona;
import dev.homelab.inbox.conversation.ConversationSessions.LookupSession;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** What Claude is told for one of kitt's answers: who kitt is, the rules, the conversation, the question and the box notes. */
final class AnswerPrompts {

    private static final Logger LOG = LoggerFactory.getLogger(AnswerPrompts.class);

    private final Supplier<String> language;
    private final TalkSoFar talk;
    /** The summaries of ended conversations (H-037) that fit a question, as a prompt block; empty when none do. */
    private final Function<String, String> earlierConversations;
    private volatile BooleanSupplier mayRunWork = () -> true;

    AnswerPrompts(Supplier<String> language, TalkSoFar talk, Function<String, String> earlierConversations) {
        this.language = language;
        this.talk = talk;
        this.earlierConversations = earlierConversations;
    }

    /** The switch "Kitt may run work", read per prompt. */
    void runWorkSwitch(BooleanSupplier s) {
        this.mayRunWork = s;
    }

    /** kitt's character, in the language of the picker. */
    private String character() {
        String lang;
        try {
            lang = language.get();
        } catch (RuntimeException e) {
            lang = "en";
        }
        return Persona.rules("nl".equals(lang) ? "nl" : "en");
    }

    /** kitt's character, then the rules of an answer. */
    String system() {
        return character() + ClaudeVoiceAnswerer.SYSTEM;
    }

    String shortenSystem() {
        return character()
                + "Shorten the answer below for speaking: at most three short sentences, plain spoken text, no markdown, "
                + "lists, links or code. Keep what matters most (names, ids, what failed). Answer with the short version "
                + "only. The full text stays on screen, so you may end by saying the rest is on the screen.\n";
    }

    /** The quick answer's prompt: the conversation so far, the question, the hints and the notes. */
    String quick(String transcript, List<String> hints, String notes) {
        String earlier = talk.before(transcript);
        return (earlier.isEmpty() ? "" : "Conversation so far (every message since it started, from kitt and Discord;"
                + " Chris's question below may only make sense with it):\n" + earlier + "\n")
                + "Chris asked: " + transcript + "\n" + hints(hints) + "\nBox notes:\n" + notes + earlier(transcript);
    }

    /** Hint lines for a model's prompt, or nothing when there are none. */
    static String hints(List<String> hints) {
        if (hints.isEmpty()) {
            return "";
        }
        return "Hints from fixed word patterns (they can be wrong; decide from the whole message):\n- "
                + String.join("\n- ", hints) + "\n";
    }

    /**
     * What the lookup run gets: the question, how to answer, and the notes the quick answer already had. With a session the
     * messages it has not seen yet go first (all of them in a new session), then the question.
     */
    String assistPrompt(String transcript, String notes, boolean spoken, boolean act, LookupSession session) {
        String earlier = session == null ? "" : talk.since(session.seen(), transcript);
        return character() + "\n"
                + (spoken ? "Your answer is read out loud: plain spoken sentences, one to six, no markdown, lists, links or code.\n"
                          : "Your answer is shown in kitt's chat: short, plain text; a short list or a link is fine.\n")
                + (act ? "You may act (the switch \"Kitt's lookup may act\" is on).\n"
                       : "Acting is switched off (\"Kitt's lookup may act\" is off): only look things up; say what you would do instead.\n")
                + (session != null ? delegationRules() : "")
                + (earlier.isEmpty() ? "" : (session.resume()
                        ? "\nWhat was said since your last lookup in this conversation (you know the rest):\n"
                        : "\nThe conversation so far (every message since it started, from kitt and Discord):\n") + earlier)
                + "\nChris asked: " + transcript + "\n\nBox notes (what the quick answer had):\n" + notes + earlier(transcript);
    }

    /** How the session hands work off and what it may merge (H-041); the same words go into every prompt of a working session. */
    private String delegationRules() {
        boolean run = mayRunWork.getAsBoolean();
        return (run ? "You may hand big work off (the switch \"Kitt may run work\" is on): start an inbox task with "
                      + "`homelab-kitt-door task repo=<repo or auto> text=\"...\"` or use a subagent.\n"
                    : "You may not start inbox tasks or subagents (the switch \"Kitt may run work\" is off): when Chris asks for "
                      + "big work, refuse in one short sentence saying that switch is off, and start nothing.\n")
                + "For a request that changes a repo, your first reply says whether you make the change yourself or hand it off, and why, "
                + "before you do either. When you start an inbox task, reply with its task id within 30 seconds and stay free: a "
                + "status question while it runs gets an answer from `homelab-kitt-door state`.\n"
                + "When you open a PR yourself, record where it came from: `homelab-kitt-door link_pr repo=<owner/repo> pr=<number>`.\n"
                + "Merge a PR with `homelab-kitt-door merge repo=<owner/repo> pr=<number>`, never with `gh pr merge`: on homelab and "
                + "the data repo it waits for Chris's tap in kitt (or a typed \"yes\") and you tell him it is waiting; on other repos it "
                + "merges at once. Nothing merges when he cancels.\n";
    }

    /** The summaries of ended conversations, behind the notes; none when they cannot be read. */
    private String earlier(String question) {
        try {
            String b = earlierConversations.apply(question);
            return b == null || b.isBlank() ? "" : "\n" + b;
        } catch (RuntimeException e) {
            LOG.warn("kitt: the summaries of earlier conversations could not be read: {}", e.toString());
            return "";
        }
    }
}
