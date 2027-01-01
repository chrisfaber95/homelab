package dev.homelab.inbox.door;

import dev.homelab.inbox.conversation.ConversationSessions;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.ConnectionSource;
import dev.homelab.inbox.home.HomeIntent;
import dev.homelab.inbox.meal.MealMarksChat;
import dev.homelab.inbox.meal.PlanChat;
import dev.homelab.inbox.meal.PlanJob;
import dev.homelab.inbox.sessions.SessionControl;
import dev.homelab.inbox.stock.StockChat;
import java.time.Clock;
import java.util.function.BiFunction;

/**
 * What a chat client may do besides reading and writing the conversation (H-016). Every action is checked against the
 * client's permissions ({@link ConversationStore#allowed}); a client names the action explicitly, nothing here is decided
 * by free text. Each method returns a {@link Result}.
 *
 * <p>The work is done per subject: {@link ClientTasks}, {@link ClientJobs}, {@link ClientMessages} and
 * {@link BriefApprovals}. What the rest of the box wires in later is attached here.
 */
public class ChatActions {

    static final String KITT_ASSIST = "kitt-assist";

    private final ClientAccess access;
    private final DailyCap cap;
    private final ClientTasks tasks;
    private final ClientJobs jobs;
    private final ClientMessages messages;
    private final BriefApprovals approvals;
    private volatile WorkGate gate;
    private volatile ConversationSessions sessions;
    private volatile IdeaControl ideas;
    private volatile SessionControl control;

    public ChatActions(ChatTalk talk, ChatBox box, ConnectionSource db, Clock clock, DoorSettings settings,
                       HomeIntent homeIntent) {
        access = new ClientAccess(talk.conversation());
        cap = new DailyCap(box.tasks(), talk.clients(), clock, settings);
        tasks = new ClientTasks(access, cap, talk.notes(), box, settings);
        jobs = new ClientJobs(access, talk.notes(), box.jobs(), settings);
        messages = new ClientMessages(access, talk.conversation(), talk.notes(), homeIntent);
        approvals = new BriefApprovals(access, cap, talk, box.briefs(), new ApprovalTokens(db, box.tasks(), clock), settings);
    }

    int dailyCap(String client) {
        return cap.of(client);
    }

    // --- tasks --------------------------------------------------------------------------------------------------------

    public Result startTask(String client, String repo, String text) {
        return tasks.start(client, repo, text);
    }

    public Result retryTask(String client, long taskId) {
        return tasks.retry(client, taskId);
    }

    public Result answer(String client, String taskId, String text) {
        return tasks.answer(client, taskId, text);
    }

    public Result tasksState(String client) {
        return tasks.state(client);
    }

    // --- pull requests of the working session (H-041) -------------------------------------------------------------------

    WorkGate gate() {
        return gate;
    }

    public void attachGate(WorkGate g) {
        this.gate = g;
        tasks.attach(g);
    }

    /** The working session asks to merge a PR: homelab and the data repo wait for Chris's tap, other repos merge now (H-041). */
    public Result mergePr(String client, String repo, String pr) {
        Result refused = access.refused(client, "merge");
        if (refused != null) {
            return refused;
        }
        if (gate == null || !Texts.digits(pr)) {
            return Result.error(400, "give repo and pr");
        }
        return gate.requestMerge(repo, Integer.parseInt(pr));
    }

    /** The working session says it opened a PR: remember which conversation it came from (H-041). */
    public Result linkPr(String client, String repo, String pr) {
        Result refused = access.refused(client, "write");
        if (refused != null) {
            return refused;
        }
        if (gate == null || !Texts.digits(pr)) {
            return Result.error(400, "give repo and pr");
        }
        return gate.linkPr(repo, Integer.parseInt(pr));
    }

    // --- jobs ---------------------------------------------------------------------------------------------------------

    public Result jobsList(String client) {
        return jobs.list(client);
    }

    public Result runJob(String client, String name) {
        return jobs.run(client, name);
    }

    public Result research(String client, String question, String mode) {
        return jobs.research(client, question, mode);
    }

    public Result planNow(String client) {
        return jobs.planNow(client);
    }

    public void attachPlanJob(PlanJob j) {
        jobs.attach(j);
    }

    // --- messages and questions -----------------------------------------------------------------------------------------

    /** The caller has already checked the client's {@code ask} permission. */
    public HomeIntent.Outcome plainMessage(String client, String text) {
        return messages.plain(client, text);
    }

    public Result message(String client, String text) {
        return messages.message(client, text);
    }

    public Result ask(String client, String text) {
        return messages.ask(client, text);
    }

    public void attachAnswerer(BiFunction<String, Runnable, String> claude) {
        messages.answerWith(claude);
    }

    public void attachPlan(PlanChat c) {
        messages.attach(c);
    }

    public void attachStock(StockChat c) {
        messages.attach(c);
    }

    public void attachMeals(MealMarksChat c) {
        messages.attach(c);
    }

    // --- draft briefs ---------------------------------------------------------------------------------------------------

    public Result drafts(String client) {
        return approvals.drafts(client);
    }

    public Result approvalRequest(String client, String bid, String mode) {
        return approvals.request(client, bid, mode);
    }

    public Result approvalConfirm(String client, String token) {
        return approvals.confirm(client, token, false);
    }

    /** {@code byVoice}: H-033, only kitt and only a plain "build". */
    public Result approvalConfirm(String client, String token, boolean byVoice) {
        return approvals.confirm(client, token, byVoice);
    }

    // --- the conversation, idea runs and sessions -------------------------------------------------------------------------

    public void attachSessions(ConversationSessions s) {
        this.sessions = s;
    }

    /** {@code new_conversation}: a fresh conversation; the next message has no earlier context. The old one stays readable. */
    public Result newConversation(String client) {
        Result refused = access.refused(client, "write");
        if (refused != null) {
            return refused;
        }
        if (sessions == null) {
            return Result.error(503, "the continued conversation is not wired");
        }
        return Result.of(200, "conversation", sessions.startNew());
    }

    public void attachIdeaControl(IdeaControl c) {
        this.ideas = c;
    }

    /** {@code idea_stop}: stops the running idea run (H-038), e.g. from Discord's {@code !stop}; no result is delivered after it. */
    public Result ideaStop(String client) {
        Result refused = access.refused(client, "write");
        if (refused != null) {
            return refused;
        }
        IdeaControl c = ideas;
        if (c == null) {
            return Result.error(503, "idea runs are not wired");
        }
        return new Result(200, c.stop());
    }

    public void attachControl(SessionControl c) {
        this.control = c;
    }

    /** {@code sessions}: every session of the box as kitt's Sessions tab lists it, so the lookup run can find the one named. */
    public Result sessionsList(String client) {
        Result refused = access.refused(client, "read");
        if (refused != null) {
            return refused;
        }
        SessionControl c = control;
        return c == null ? Result.error(503, "session control is not wired") : Result.of(200, "sessions", c.sessionsList());
    }

    /**
     * {@code stop_session} and {@code resume_session} (H-040): only kitt's lookup run ({@code kitt-assist}) can name them;
     * the switch "Kitt's lookup may act", the owner of the session and the lookup's own session are checked, and the
     * audit line written, by {@link SessionControl}. {@code caller} is the lookup run's own session id, so it can't stop
     * itself; {@code prompt} the follow-up.
     */
    public Result controlSession(String client, boolean stop, String session, String caller, String prompt) {
        Result refused = access.refused(client, "control_sessions");
        if (refused != null) {
            return refused;
        }
        SessionControl c = control;
        if (c == null) {
            return Result.error(503, "session control is not wired");
        }
        SessionControl.Caller who = KITT_ASSIST.equals(client)
                ? SessionControl.Caller.KITT_LOOKUP : null;
        String id = session == null ? "" : session.strip();
        SessionControl.Reply r = stop ? c.stop(who, id, caller == null ? null : caller.strip())
                : c.resume(who, id, prompt);
        return new Result(r.status(), r.body());
    }
}
