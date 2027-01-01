package dev.homelab.inbox.door;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.home.HomeConfig;
import dev.homelab.inbox.home.HomeIntent;
import dev.homelab.inbox.meal.MealMarksChat;
import dev.homelab.inbox.meal.PlanChat;
import dev.homelab.inbox.stock.StockChat;
import dev.homelab.inbox.work.WorkingSessions;
import java.util.Optional;
import java.util.function.BiFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What a chat client says: a plain message, read for a home command or a change to the stock list or the dinner plan
 * (H-019, H-039), and a question for Claude (H-037).
 */
class ClientMessages {

    private static final Logger LOG = LoggerFactory.getLogger(ChatActions.class);

    private final ClientAccess access;
    private final ConversationStore conversation;
    private final ConversationNotes notes;
    /** Null without a configured model (tests): no message is read for a home command. */
    private final HomeIntent homeIntent;
    private volatile PlanChat plan;
    private volatile StockChat stock;
    private volatile MealMarksChat marks;
    /** Claude's answer to a question, with the conversation so far; null: the client asks the private search. */
    private volatile BiFunction<String, Runnable, String> claudeAnswers;

    ClientMessages(ClientAccess access, ConversationStore conversation, ConversationNotes notes, HomeIntent homeIntent) {
        this.access = access;
        this.conversation = conversation;
        this.notes = notes;
        this.homeIntent = homeIntent;
    }

    void attach(PlanChat c) {
        this.plan = c;
    }

    void attach(StockChat c) {
        this.stock = c;
    }

    void attach(MealMarksChat c) {
        this.marks = c;
    }

    void answerWith(BiFunction<String, Runnable, String> claude) {
        this.claudeAnswers = claude;
    }

    /**
     * Reads a plain message. A command is carried out and the reply (what was done, or which item is meant) is written to
     * the conversation as the box's answer; any other message comes back as not handled and the client answers it from the
     * private search. The caller has already checked the client's {@code ask} permission.
     */
    HomeIntent.Outcome plain(String client, String text) {
        Optional<String> said = planStockOrMarks(text); // before the home command; the same path for every client
        if (said.isPresent()) {
            reply(client, said.get());
            return new HomeIntent.Outcome(HomeIntent.Kind.DONE, said.get());
        }
        if (homeIntent == null) {
            return new HomeIntent.Outcome(HomeIntent.Kind.NOT_HOME, null);
        }
        HomeIntent.Outcome o = homeIntent.interpret(client, text);
        if (o.handled() || o.kind() == HomeIntent.Kind.MODEL_DOWN) {
            reply(client, o.reply());
        }
        return o;
    }

    /** "swap Tuesday" while a dinner plan waits or is current, a change to the stock list, "never plan X again". */
    private Optional<String> planStockOrMarks(String text) {
        PlanChat p = plan;
        StockChat s = stock;
        MealMarksChat m = marks;
        Optional<String> said = p == null ? Optional.empty() : p.handle(text);
        if (said.isEmpty() && s != null) {
            said = s.handle(text);
        }
        if (said.isEmpty() && m != null) {
            said = m.handle(text);
        }
        return said;
    }

    /** kitt shows its own answers; Discord relays everything but what it wrote itself, so there the reply is a message. */
    private void reply(String client, String text) {
        notes.note("box", client, client.equals("kitt") ? "answer" : "message", text, null, null);
    }

    /** {@code message}: a plain message from a client, read for a home command before it goes to the private search. */
    Result message(String client, String text) {
        Result refused = access.refused(client, "ask");
        if (refused != null) {
            return refused;
        }
        String clean = Texts.strip(text);
        if (clean.isEmpty()) {
            return Result.error(400, "bad request: 'text'");
        }
        HomeIntent.Outcome o = plain(client, clean);
        return Result.of(200, "handled", o.handled(), "reply", o.reply() == null ? "" : o.reply(),
                "home_off", o.kind() == HomeIntent.Kind.MODEL_DOWN);
    }

    /**
     * A question, answered by Claude as in kitt: a lookup goes into the working session (H-041; {@code handed: true}, the
     * answer follows in the conversation, {@code queued: true} when it waits behind a busy run), the quick answer sees every
     * earlier message of the shared conversation, kitt's included, and a lookup resumes the conversation's Claude session.
     * The answer is stored as the box's answer (ref {@code ask}, so Discord does not relay it back). {@code answered: false}
     * when Claude gave none or "Kitt uses Claude" is off: the client then asks the private search.
     */
    Result ask(String client, String text) {
        Result refused = access.refused(client, "ask");
        if (refused != null) {
            return refused;
        }
        String clean = Texts.strip(text);
        if (clean.isEmpty()) {
            return Result.error(400, "bad request: 'text'");
        }
        BiFunction<String, Runnable, String> byClaude = claudeAnswers;
        if (byClaude == null || !conversation.switchOn(HomeConfig.KITT_CLAUDE)) {
            return Result.of(200, "answered", false);
        }
        String said = null;
        try {
            said = byClaude.apply(clean, () -> { });
        } catch (RuntimeException e) {
            LOG.warn("chat ask by {}: Claude's answer failed, the client asks the private search: {}", client, e.toString());
        }
        if (said == null || said.isBlank()) {
            return Result.of(200, "answered", false);
        }
        if (said.equals(WorkingSessions.HANDED) || said.equals(WorkingSessions.QUEUED)) {
            // The working session answers later and stores its answer in the conversation; the client's relay delivers it.
            // Nothing is stored here, and no progress line is relayed (they carry ref `progress`).
            return Result.of(200, "answered", true, "handed", true, "queued", said.equals(WorkingSessions.QUEUED));
        }
        notes.note("box", client, "answer", said, null, "ask");
        return Result.of(200, "answered", true, "answer", ConversationStore.scrub(said.strip()));
    }
}
