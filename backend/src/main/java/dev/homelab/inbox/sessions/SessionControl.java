package dev.homelab.inbox.sessions;

import dev.homelab.inbox.core.CommandRunner.Finished;
import dev.homelab.inbox.core.RunRecords;
import dev.homelab.inbox.sessions.Sessions.Target;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stop and resume of Claude sessions of user {@code claude} (H-040, docs/kitt-session-control.md). The rules, in the
 * order they are checked: who asks (Chris through kitt, or kitt's lookup run while "Kitt's lookup may act" is on), whose
 * session it is (the real owner of its process, not what the request says), whether a lookup run is asking to stop
 * itself. Every call, a refused one included, writes one audit line. The processes are signalled by
 * {@code bin/homelab-kitt-session}, run as {@code claude}: the backend can't signal them.
 */
public final class SessionControl {

    /** Who is asking; {@code null} (no identity) is refused. */
    public enum Caller {
        CHRIS("chris"), KITT_LOOKUP("kitt-lookup");

        private final String label;

        Caller(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** An HTTP-shaped answer; the doors turn it into their own result type. */
    public record Reply(int status, Map<String, Object> body) {
        static Reply of(int status, Object... kv) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (int i = 0; i < kv.length; i += 2) {
                m.put((String) kv[i], kv[i + 1]);
            }
            return new Reply(status, m);
        }

        static Reply error(int status, String message) {
            return of(status, "error", message);
        }
    }

    static final String DEFAULT_CONTINUE = "Continue where you stopped: the previous run was cut off.";
    private static final Logger LOG = LoggerFactory.getLogger(SessionControl.class);
    private static final int MAX_PROMPT = 64 * 1024;

    private final Sessions sessions;
    private final KittRuns kitt;
    private final SessionScript script;
    private final SessionUser user;
    private final BooleanSupplier lookupMayAct;
    private final Consumer<String> discord;
    private final SessionAudit audit;

    /**
     * @param lookupMayAct the switch "Kitt's lookup may act"
     * @param discord      posts a warning for Discord
     */
    public SessionControl(Sessions sessions, KittRuns kitt, SessionScript script, SessionUser user,
                          BooleanSupplier lookupMayAct, Consumer<String> discord, SessionAudit audit) {
        this.sessions = sessions;
        this.kitt = kitt;
        this.script = script;
        this.user = user;
        this.lookupMayAct = lookupMayAct;
        this.discord = discord;
        this.audit = audit;
    }

    /** The sessions as kitt's list shows them, for the lookup run to find the one Chris names. */
    public List<Map<String, Object>> sessionsList() {
        return sessions.list();
    }

    // --- stop ---------------------------------------------------------------------------------------------------------

    /**
     * @param callerSession the Claude session id of the lookup run that asks (from {@code KITT_ASSIST_SESSION}); a
     *                      lookup run can't stop itself. Null for Chris.
     */
    public Reply stop(Caller caller, String id, String callerSession) {
        Reply refused = admit(caller, "stop", id);
        if (refused != null) {
            return refused;
        }
        Target t = sessions.find(id).orElse(null);
        if (t == null) {
            return done(caller, "stop", id, null, "refused", Reply.error(404, "no such session"), "unknown session");
        }
        Reply bad = ownedByClaude(t);
        if (bad != null) {
            return done(caller, "stop", id, t, "refused", bad, "not a session of user " + user.name());
        }
        if (!t.live()) {
            return done(caller, "stop", id, t, "refused", Reply.error(409, "that session is not running"), "not running");
        }
        if (caller == Caller.KITT_LOOKUP && id.equals(callerSession)) {
            return done(caller, "stop", id, t, "refused", Reply.error(403,
                    "a lookup run can't stop itself: this run is the session you asked about and it keeps running"),
                    "a lookup run asked to stop itself");
        }
        boolean idea = t.pid() == null && t.run() != null && "idea".equals(t.run().kind());
        if (t.pid() == null && !idea) {
            return done(caller, "stop", id, t, "refused", Reply.error(409,
                    "the session's process is not known yet; try again in a moment"), "no process yet");
        }
        if (idea) {
            kitt.stopIdea().get();
        } else {
            Finished f = script.stop(t.pid(), t.procStart());
            if (f.code() != 0) {
                String why = f.stderr().strip().isEmpty() ? "exit " + f.code() : f.stderr().strip();
                LOG.warn("stopping session {} failed: {}", id, why);
                return done(caller, "stop", id, t, "failed", Reply.error(f.code() == 3 ? 409 : 500,
                        f.code() == 3 ? "that session is not running any more" : "the session could not be stopped: " + why),
                        "script exit " + f.code());
            }
        }
        if (t.run() != null && RunRecords.RUNNING.equals(t.run().outcome())) {
            kitt.records().markOutcome(t.run().id(), RunRecords.STOPPED);
        }
        if ("interactive".equals(t.kind()) && "claude".equals(t.source())) {
            discord.accept("The interactive Claude session " + id + " in " + (t.folder() == null ? "an unknown folder" : t.folder())
                    + " was stopped by " + caller.label() + ".");
        }
        return done(caller, "stop", id, t, "ok", Reply.of(200, "session", id, "stopped", true), null);
    }

    // --- resume -------------------------------------------------------------------------------------------------------

    /** A follow-up: {@code prompt} may be blank only for a kitt run that timed out or was stopped (Continue). */
    public Reply resume(Caller caller, String id, String prompt) {
        Reply refused = admit(caller, "resume", id);
        if (refused != null) {
            return refused;
        }
        Target t = sessions.find(id).orElse(null);
        if (t == null) {
            return done(caller, "resume", id, null, "refused", Reply.error(404, "no such session"), "unknown session");
        }
        Reply bad = ownedByClaude(t);
        if (bad != null) {
            return done(caller, "resume", id, t, "refused", bad, "not a session of user " + user.name());
        }
        if (t.live()) {
            return done(caller, "resume", id, t, "refused", Reply.error(409, "that session is still running"), "still running");
        }
        String text = prompt == null ? "" : prompt.strip();
        RunRecords.Run run = t.run();
        boolean cut = run != null && (RunRecords.TIMED_OUT.equals(run.outcome()) || RunRecords.STOPPED.equals(run.outcome()));
        if (text.isEmpty() && !cut) {
            return done(caller, "resume", id, t, "refused", Reply.error(400, "give a prompt to continue this session with"),
                    "no prompt");
        }
        if (text.length() > MAX_PROMPT) {
            return done(caller, "resume", id, t, "refused", Reply.error(400, "the prompt is too long"), "prompt too long");
        }
        if (!t.transcript() || run != null && run.sessionId() == null) {
            return done(caller, "resume", id, t, "refused", Reply.error(409, "that session has no transcript to resume"),
                    "no transcript");
        }
        if (run != null) {  // a kitt run continues as a new kitt run, with a fresh limit
            kitt.continuer().start(id, text.isEmpty() ? DEFAULT_CONTINUE : text, "act".equals(run.mode()) && lookupMayAct.getAsBoolean(),
                    run.conversation());
            return done(caller, "resume", id, t, "ok", Reply.of(202, "session", id, "resumed", true, "as", "kitt run"), null);
        }
        if (t.folder() == null) {
            return done(caller, "resume", id, t, "refused", Reply.error(409, "the session's folder is not known"), "no folder");
        }
        Finished f = script.resume(id, t.folder(), text);
        if (f.code() != 0) {
            String why = f.stderr().strip().isEmpty() ? "exit " + f.code() : f.stderr().strip();
            LOG.warn("resuming session {} failed: {}", id, why);
            return done(caller, "resume", id, t, "failed", Reply.error(500, "the session could not be resumed: " + why),
                    "script exit " + f.code());
        }
        return done(caller, "resume", id, t, "ok", Reply.of(200, "session", id, "resumed", true), null);
    }

    // --- shared -------------------------------------------------------------------------------------------------------

    /** Identity and switch checks; the refusal (already audited), or null when the caller may go on. */
    private Reply admit(Caller caller, String action, String id) {
        if (caller == null) {
            return done(null, action, id, null, "refused", Reply.error(403, "refused: not Chris and not kitt's lookup"),
                    "no identity");
        }
        if (caller == Caller.KITT_LOOKUP && !lookupMayAct.getAsBoolean()) {
            return done(caller, action, id, null, "refused",
                    Reply.error(403, "refused: \"Kitt's lookup may act\" is off, so the lookup may not " + action + " sessions"),
                    "Kitt's lookup may act is off");
        }
        return null;
    }

    /** Refuses a session that isn't user claude's: by where it was found and by the real owner of its process. */
    private Reply ownedByClaude(Target t) {
        if (!user.name().equals(t.user()) || "inbox".equals(t.source())) {
            return Reply.error(403, "refused: that is not a session of user " + user.name());
        }
        if (t.live() && t.pid() != null && !user.owns(t.pid())) {
            return Reply.error(403, "refused: that is not a session of user " + user.name());
        }
        return null;
    }

    private Reply done(Caller caller, String action, String id, Target t, String result, Reply reply, String detail) {
        audit.write(caller, action, id, t, result, detail);
        return reply;
    }
}
