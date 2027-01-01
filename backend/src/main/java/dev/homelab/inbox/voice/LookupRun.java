package dev.homelab.inbox.voice;

import dev.homelab.inbox.conversation.ConversationSessions;
import dev.homelab.inbox.conversation.ConversationSessions.LookupSession;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.work.WorkingSessions;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The run with tools on the box that answers what the notes cannot: a run of its own, or a message into the working session (H-041). */
final class LookupRun {

    /** Where a lookup goes: a one-off run, the working session, or the working session behind a busy run (Discord). */
    enum Via { ONE_OFF, WORK, WORK_QUEUED }

    private static final Logger LOG = LoggerFactory.getLogger(LookupRun.class);

    private final RouteClaude claude;
    private final AnswerPrompts prompts;
    private final BoxNotes boxNotes;
    /** The continued conversation (H-037); null gives every question a fresh run. */
    private final ConversationSessions sessions;
    private final BooleanSupplier mayAct;
    private volatile WorkingSessions work;

    LookupRun(RouteClaude claude, AnswerPrompts prompts, BoxNotes boxNotes, ConversationSessions sessions, BooleanSupplier mayAct) {
        this.claude = claude;
        this.prompts = prompts;
        this.boxNotes = boxNotes;
        this.sessions = sessions;
        this.mayAct = mayAct;
    }

    void attachWork(WorkingSessions w) {
        this.work = w;
    }

    boolean hasWork() {
        return work != null;
    }

    /** The message goes straight into the working session when that is busy or paused; null when it is not. */
    String intoBusyWork(String transcript, boolean spoken, Via via) {
        WorkingSessions w = work;
        return via != Via.ONE_OFF && w != null && sessions != null && w.engaged()
                ? toWork(w, transcript, null, spoken, via) : null;
    }

    /** The answer, or {@link WorkingSessions#HANDED} when the working session will give it; {@code lookingUp} runs first. */
    String run(long id, String transcript, String notes, Runnable lookingUp, boolean spoken, Via via) {
        try {
            lookingUp.run();
        } catch (RuntimeException e) {
            LOG.warn("kitt lookup {}: the progress note failed: {}", id, e.toString());
        }
        WorkingSessions w = work;
        if (via != Via.ONE_OFF && w != null && sessions != null) {
            return toWork(w, transcript, notes, spoken, via);
        }
        boolean act = mayAct.getAsBoolean();
        RouteAnswer r;
        try {
            r = sessions == null ? claude.assist(id, prompts.assistPrompt(transcript, notes, spoken, act, null), act)
                    : assistInSession(id, transcript, notes, spoken, act);
        } catch (RuntimeException e) {
            LOG.warn("kitt lookup {}: the run failed: {}", id, e.toString());
            return "I tried to look that up, but the lookup failed: " + e.getMessage();
        }
        if (r == null || r.error() || r.text() == null || r.text().isBlank()) {
            String why = r == null ? "no result" : (r.stderr() == null || r.stderr().isBlank() ? "no answer" : r.stderr());
            LOG.warn("kitt lookup {}: no answer ({})", id, why);
            String said = r != null && r.text() != null && !r.text().isBlank() ? r.text().strip() + " " : "";
            return said + "The lookup did not finish: " + firstLine(why) + ".";
        }
        // The run reads logs and files as claude: a secret it saw must not be spoken or shown (the store scrubs
        // entries too, but a spoken answer is not stored first).
        return ConversationStore.scrub(r.text().strip());
    }

    /** The message goes into the working session: {@link WorkingSessions#HANDED}, or the sentence that says why not (paused). */
    private String toWork(WorkingSessions w, String transcript, String notes, boolean spoken, Via via) {
        boolean act = mayAct.getAsBoolean();
        WorkingSessions.Prompter prompter = s -> prompts.assistPrompt(transcript,
                notes != null ? notes : boxNotes.about(transcript), spoken, act, s);
        WorkingSessions.Sent sent = via == Via.WORK_QUEUED ? w.sendQueued(act, prompter) : w.send(transcript, null, act, prompter);
        return !sent.handed() ? sent.say() : sent.queued() ? WorkingSessions.QUEUED : WorkingSessions.HANDED;
    }

    /**
     * The lookup run in the conversation's Claude session: the first lookup of a conversation starts it and is told the
     * conversation so far, every later one resumes it and is told what was said since the last. A session that is gone
     * is replaced once, started again from the whole conversation.
     */
    private RouteAnswer assistInSession(long id, String transcript, String notes, boolean spoken, boolean act) {
        LookupSession s = sessions.lookupSession();
        WorkingSessions w = work;
        if (w != null && w.processOf(s.conversation()) != null) {
            // The conversation's session is open in the working process: a one-off run must not share it. It gets the
            // whole conversation instead and leaves the session's record alone.
            LookupSession once = new LookupSession(UUID.randomUUID().toString(), false, 0, s.conversation());
            return claude.assist(id, prompts.assistPrompt(transcript, notes, spoken, act, once), act);
        }
        long told = sessions.lastId();
        RouteAnswer r = claude.assist(id, prompts.assistPrompt(transcript, notes, spoken, act, s), act, s.session(), s.resume(),
                String.valueOf(s.conversation()));
        if (s.resume() && r != null && r.error() && lost(r)) {
            LOG.warn("kitt lookup {}: the Claude session {} could not be resumed, starting a new one", id, s.session());
            s = sessions.lookupLost(s.session());
            r = claude.assist(id, prompts.assistPrompt(transcript, notes, spoken, act, s), act, s.session(), false,
                    String.valueOf(s.conversation()));
        }
        if (r != null && !r.error()) {
            sessions.lookupDone(s.session(), told);
        }
        return r;
    }

    private static boolean lost(RouteAnswer r) {
        String said = (r.stderr() == null ? "" : r.stderr()) + " " + (r.text() == null ? "" : r.text());
        return said.contains("No conversation found");
    }

    private static String firstLine(String s) {
        String t = s.strip();
        int nl = t.indexOf('\n');
        t = nl < 0 ? t : t.substring(0, nl);
        return t.length() > 200 ? t.substring(0, 200) + "\u2026" : t;
    }
}
