package dev.homelab.inbox.door;

import dev.homelab.inbox.conversation.Clients;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.CoreSettings;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.core.Effects.Notifier;
import dev.homelab.inbox.core.Task;
import dev.homelab.inbox.core.TaskActions;
import dev.homelab.inbox.core.TaskStore;
import dev.homelab.inbox.home.HomeIntent;
import dev.homelab.inbox.door.Ports.Brief;
import dev.homelab.inbox.door.Ports.Briefs;
import dev.homelab.inbox.door.Ports.JobInfo;
import dev.homelab.inbox.door.Ports.JobsPort;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import dev.homelab.inbox.core.ConnectionSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * What a chat client may do besides reading and writing the conversation (H-016), ported from {@code chat.py} (H-026
 * K7): start a task, answer a question from Claude, list what runs, list and run jobs, research, and approve a draft
 * brief in two steps. Every action is checked against the client's permissions ({@link ConversationStore#allowed}); a
 * client names the action explicitly, nothing here is decided by free text. Each method returns a {@link Result}.
 *
 * <p>Shadow: the queue, briefs, jobs and notifications are the interfaces of {@link dev.homelab.inbox.core.Effects} and
 * {@link Ports}; with the shadow implementations nothing is built, run, merged or sent. Nothing calls this class from
 * a route: Python's {@code chat.py} stays the live one until H-027.
 */
public class ChatActions {

    static final Pattern BRIEF_ID = Pattern.compile("[A-Z]-[0-9]{3,4}");
    /** The two buttons: Approve and build (false = attended), Approve and build without me (true). */
    static final Map<String, Boolean> MODES = Map.of("build", false, "without-me", true);

    private static final Logger LOG = LoggerFactory.getLogger(ChatActions.class);
    private static final DateTimeFormatter ISO_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final TaskStore tasks;
    private final TaskActions taskActions;
    private final ConversationStore conversation;
    private final Clients clients;
    private final ConversationNotes notes;
    private final Notifier notifier;
    private final Briefs briefs;
    private final JobsPort jobs;
    private final Supplier<Set<String>> repos;
    private final ConnectionSource db;
    private final Clock clock;
    private final DoorSettings settings;
    private final HomeIntent homeIntent;
    private final Object startLock = new Object();

    public ChatActions(TaskStore tasks, TaskActions taskActions, ConversationStore conversation, Clients clients,
                       ConversationNotes notes, Notifier notifier, Briefs briefs, JobsPort jobs,
                       Supplier<Set<String>> repos, ConnectionSource db, Clock clock, DoorSettings settings,
                       HomeIntent homeIntent) {
        this.tasks = tasks;
        this.taskActions = taskActions;
        this.conversation = conversation;
        this.clients = clients;
        this.notes = notes;
        this.notifier = notifier;
        this.briefs = briefs;
        this.jobs = jobs;
        this.repos = repos;
        this.db = db;
        this.clock = clock;
        this.settings = settings;
        this.homeIntent = homeIntent;
    }

    String pageUrl(Long taskId) {
        return taskId == null ? settings.pageBase() : settings.pageBase() + "/task/" + taskId;
    }

    private Result refused(String client, String action) {
        String why = conversation.switchedOff(client, action);
        return Result.error(403, "refused: " + (why != null ? why : client + " may not " + action.replace('_', ' ')));
    }

    int ttl() {
        return settings.confirmTtlSeconds();
    }

    /** Tasks a client may start per day: {@code tasks_per_day} on the client in clients.json, else CLIENT_TASKS_PER_DAY. */
    int dailyCap(String client) {
        JsonNode own = clients.setting(client, "tasks_per_day");
        if (own == null) {
            return Math.max(0, settings.defaultTasksPerDay());
        }
        try {
            if (own.isNumber()) {
                return Math.max(0, own.intValue());
            }
            if (own.isBoolean()) {
                return own.booleanValue() ? 1 : 0;
            }
            return Math.max(0, Integer.parseInt(own.asString("").strip()));
        } catch (NumberFormatException e) {
            return 10;
        }
    }

    /** Tasks (and builds) this client started since local midnight. */
    int startedToday(String client) {
        ZonedDateTime midnight = ZonedDateTime.now(clock.withZone(settings.tz())).truncatedTo(ChronoUnit.DAYS);
        return tasks.countFromSince(client, midnight.withZoneSameInstant(ZoneOffset.UTC).format(ISO_SECONDS));
    }

    String capReason(String client) {
        int cap = dailyCap(client);
        if (startedToday(client) >= cap) {
            return "daily limit reached: " + cap + " task(s) per day may start from " + Texts.capitalize(client)
                    + "; nothing was started";
        }
        return null;
    }

    /** A task from a client: the same row, queue, limits and PR as a task from the page, marked with where it came from. */
    public Result startTask(String client, String repo, String text) {
        if (!conversation.allowed(client, "start_task")) {
            return refused(client, "start_task");
        }
        repo = Texts.strip(repo);
        text = Texts.strip(text);
        if ((!repos.get().contains(repo) && !repo.equals(CoreSettings.AUTO)) || text.isEmpty()) {
            return Result.error(400, "give a repo from the list (or 'auto') and a task text");
        }
        long tid;
        synchronized (startLock) { // check and insert together, so two commands cannot both slip under the cap
            String why = capReason(client);
            if (why != null) {
                notes.note("system", "inbox", "notification", why, null, null);
                return Result.error(429, why);
            }
            tid = tasks.newTask(repo, text, client);
        }
        notes.note("chris", client, "message", "[" + repo + "] " + text, pageUrl(tid), "task:" + tid);
        WorkGate g = gate;
        if (g != null && KITT_ASSIST.equals(client)) {
            g.linkTask(tid); // the conversation this task came from, so its result can be posted back there (H-041)
        }
        return Result.of(200, "task", tid, "url", pageUrl(tid));
    }

    static final String KITT_ASSIST = "kitt-assist";
    private volatile WorkGate gate;

    WorkGate gate() {
        return gate;
    }

    public void attachGate(WorkGate g) {
        this.gate = g;
    }

    /** The working session asks to merge a PR: homelab and the data repo wait for Chris's tap, other repos merge now (H-041). */
    public Result mergePr(String client, String repo, String pr) {
        if (!conversation.allowed(client, "merge")) {
            return refused(client, "merge");
        }
        if (gate == null || !Texts.digits(pr)) {
            return Result.error(400, "give repo and pr");
        }
        return gate.requestMerge(repo, Integer.parseInt(pr));
    }

    /** The working session says it opened a PR: remember which conversation it came from (H-041). */
    public Result linkPr(String client, String repo, String pr) {
        if (!conversation.allowed(client, "write")) {
            return refused(client, "write");
        }
        if (gate == null || !Texts.digits(pr)) {
            return Result.error(400, "give repo and pr");
        }
        return gate.linkPr(repo, Integer.parseInt(pr));
    }

    /** An offer of an announcement (H-035): a task that failed, capped or was refused goes back in the queue, as Retry on the page. */
    public Result retryTask(String client, long taskId) {
        if (!conversation.allowed(client, "start_task")) {
            return refused(client, "start_task");
        }
        Task t = tasks.get(taskId).orElse(null);
        if (t == null) {
            return Result.error(404, "no such task");
        }
        if (!Set.of("failed", "capped", "refused").contains(t.status())) {
            return Result.error(409, "task " + t.id() + " is " + t.status() + ", not failed");
        }
        taskActions.retry(t, "");
        notes.note("chris", client, "message", "Retry task " + t.id(), pageUrl(t.id()), "task:" + t.id());
        return Result.of(200, "task", t.id(), "url", pageUrl(t.id()));
    }

    /** A reply to a question from Claude (or a reaction to its answer): continues the task as the page does. */
    public Result answer(String client, String taskId, String text) {
        if (!conversation.allowed(client, "answer")) {
            return refused(client, "answer");
        }
        Task t = null;
        if (Texts.digits(taskId) && taskId.length() < 18) {
            t = tasks.get(Long.parseLong(taskId)).orElse(null);
        }
        if (t == null) {
            return Result.error(404, "no such task");
        }
        if (!taskActions.answer(t, text, client)) {
            return Result.error(409, "task " + t.id() + " is not waiting for an answer");
        }
        return Result.of(200, "task", t.id(), "url", pageUrl(t.id()));
    }

    /** What is running, waiting for Chris and queued, oldest first. */
    public Result tasksState(String client) {
        if (!conversation.allowed(client, "read")) {
            return refused(client, "read");
        }
        List<Object> ordered = new ArrayList<>();
        for (Task t : tasks.withStatus("queued", "running", "waiting")) {
            ordered.add(Result.of(0, "id", t.id(), "status", t.status(), "repo", t.repo(), "what",
                    Texts.firstLine(t.str("text")), "source", t.str("source"), "url", pageUrl(t.id())).body());
        }
        return Result.of(200, "tasks", ordered);
    }

    public Result jobsList(String client) {
        if (!conversation.allowed(client, "read")) {
            return refused(client, "read");
        }
        List<Object> out = new ArrayList<>();
        for (Map.Entry<String, JobInfo> e : new TreeMap<>(jobs.jobs()).entrySet()) {
            JobInfo j = e.getValue();
            String when = j.schedule() != null && !j.schedule().isEmpty() ? j.schedule() : j.when();
            out.add(Result.of(0, "name", e.getKey(), "kind", j.kind(), "when", when, "paused", j.paused(), "error",
                    j.error()).body());
        }
        return Result.of(200, "jobs", out);
    }

    public Result runJob(String client, String name) {
        if (!conversation.allowed(client, "run_job")) {
            return refused(client, "run_job");
        }
        JobInfo job = name == null ? null : jobs.jobs().get(name);
        if (job == null || !job.usable()) {
            return Result.error(404, "no runnable job '" + name + "'");
        }
        long run = jobs.dispatch(job.name());
        notes.note("chris", client, "message", "Ran job " + job.name() + " now", pageUrl(null), "job:" + job.name());
        return Result.of(200, "run", run, "job", job.name());
    }

    /**
     * A plain message from a client (H-019): the local model reads it first. A home command is carried out and the reply
     * (what was done to which items, or which one is meant) is written to the conversation as the box's answer; any other
     * message comes back as not handled and the client answers it from the private search. Without a configured
     * {@link HomeIntent} (tests) nothing is read. The caller has already checked the client's {@code ask} permission.
     */
    public HomeIntent.Outcome plainMessage(String client, String text) {
        dev.homelab.inbox.meal.PlanChat planChat = this.planChat;
        if (planChat != null) { // "yes", "approve the plan", "swap Tuesday" while a dinner plan waits or is current (H-039)
            java.util.Optional<String> said = planChat.handle(text);
            if (said.isPresent()) {
                notes.note("box", client, client.equals("kitt") ? "answer" : "message", said.get(), null, null);
                return new HomeIntent.Outcome(HomeIntent.Kind.DONE, said.get());
            }
        }
        dev.homelab.inbox.stock.StockChat stockChat = this.stockChat;
        if (stockChat != null) { // a change to the stock list (H-039) comes before the home command; same path for every client
            java.util.Optional<String> said = stockChat.handle(text);
            if (said.isPresent()) {
                notes.note("box", client, client.equals("kitt") ? "answer" : "message", said.get(), null, null);
                return new HomeIntent.Outcome(HomeIntent.Kind.DONE, said.get());
            }
        }
        dev.homelab.inbox.meal.MealMarksChat mealChat = this.mealChat;
        if (mealChat != null) { // "make X a favourite", "never plan X again" (H-039)
            java.util.Optional<String> said = mealChat.handle(text);
            if (said.isPresent()) {
                notes.note("box", client, client.equals("kitt") ? "answer" : "message", said.get(), null, null);
                return new HomeIntent.Outcome(HomeIntent.Kind.DONE, said.get());
            }
        }
        if (homeIntent == null) {
            return new HomeIntent.Outcome(HomeIntent.Kind.NOT_HOME, null);
        }
        HomeIntent.Outcome o = homeIntent.interpret(client, text);
        if (o.handled() || o.kind() == HomeIntent.Kind.MODEL_DOWN) {
            // kitt shows its own answers; Discord relays everything but what it wrote itself, so the reply is a message
            notes.note("box", client, client.equals("kitt") ? "answer" : "message", o.reply(), null, null);
        }
        return o;
    }

    /** Set by the meal wiring (H-039): replies about the current dinner plan are answered by it. */
    private volatile dev.homelab.inbox.meal.PlanChat planChat;

    public void attachPlan(dev.homelab.inbox.meal.PlanChat c) {
        this.planChat = c;
    }

    /** Set by the stock wiring (H-039): messages that change the stock list are answered by it. */
    private volatile dev.homelab.inbox.stock.StockChat stockChat;

    public void attachStock(dev.homelab.inbox.stock.StockChat s) {
        this.stockChat = s;
    }

    /** Set by the meal wiring (H-039): messages that mark a dish as favourite or never are answered by it. */
    private volatile dev.homelab.inbox.meal.MealMarksChat mealChat;

    public void attachMeals(dev.homelab.inbox.meal.MealMarksChat c) {
        this.mealChat = c;
    }

    /** Set by the meal wiring (H-039): the weekly job, so that "plan now" makes the same plan the timer would. */
    private volatile dev.homelab.inbox.meal.PlanJob planJob;

    public void attachPlanJob(dev.homelab.inbox.meal.PlanJob j) {
        this.planJob = j;
    }

    /**
     * {@code plan_now}: makes the dinner plan for the coming week now, as the Sunday timer would. The model takes a while,
     * so the plan is made on its own thread and the answer comes at once (202); the card and the speech follow in the
     * conversation, and a failure is a card too. A week that has a plan already is answered with 200 and nothing is made.
     */
    public Result planNow(String client) {
        if (!conversation.allowed(client, "run_job")) {
            return refused(client, "run_job");
        }
        dev.homelab.inbox.meal.PlanJob job = planJob;
        if (job == null) {
            return Result.error(503, "the dinner planner is not running");
        }
        java.time.LocalDate monday = job.comingMonday();
        if (job.hasPlan(monday)) {
            return Result.of(200, "started", false, "monday", monday.toString(),
                    "reply", "The dinner plan for " + monday + " is already made.");
        }
        Thread t = new Thread(() -> job.runMonday(monday), "meal-plan-now");
        t.setDaemon(true);
        t.start();
        return Result.of(202, "started", true, "monday", monday.toString(),
                "reply", "Making the dinner plan for " + monday + " now.");
    }

    /** Set by the wiring of the continued conversation (H-037). */
    private volatile dev.homelab.inbox.conversation.ConversationSessions sessions;

    public void attachSessions(dev.homelab.inbox.conversation.ConversationSessions s) {
        this.sessions = s;
    }

    /** Claude's answer to a question from a client, with the conversation so far (H-037); null: the client asks the private search. */
    private volatile java.util.function.BiFunction<String, Runnable, String> claudeAnswers;

    public void attachAnswerer(java.util.function.BiFunction<String, Runnable, String> a) {
        this.claudeAnswers = a;
    }

    /**
     * {@code ask}: a question from a client (Discord), answered by Claude as in kitt: a lookup goes into the working session (H-041; {@code handed: true}, the answer
     * follows in the conversation, {@code queued: true} when it waits behind a busy run), the quick answer sees every earlier
     * message of the shared conversation, kitt's included, and a lookup resumes the conversation's Claude session. The
     * answer is stored as the box's answer (ref {@code ask}, so Discord does not relay it back). {@code answered: false}
     * when Claude gave none or "Kitt uses Claude" is off: the client then asks the private search.
     */
    public Result ask(String client, String text) {
        if (!conversation.allowed(client, "ask")) {
            return refused(client, "ask");
        }
        String clean = Texts.strip(text);
        if (clean.isEmpty()) {
            return Result.error(400, "bad request: 'text'");
        }
        java.util.function.BiFunction<String, Runnable, String> byClaude = claudeAnswers;
        if (byClaude == null || !conversation.switchOn(dev.homelab.inbox.home.HomeConfig.KITT_CLAUDE)) {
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
        if (said.equals(dev.homelab.inbox.work.WorkingSessions.HANDED) || said.equals(dev.homelab.inbox.work.WorkingSessions.QUEUED)) {
            // The working session answers later and stores its answer in the conversation; the client's relay delivers it.
            // Nothing is stored here, and no progress line is relayed (they carry ref `progress`).
            return Result.of(200, "answered", true, "handed", true, "queued", said.equals(dev.homelab.inbox.work.WorkingSessions.QUEUED));
        }
        notes.note("box", client, "answer", said, null, "ask");
        return Result.of(200, "answered", true, "answer", ConversationStore.scrub(said.strip()));
    }

    private volatile IdeaControl ideas;

    public void attachIdeaControl(IdeaControl c) {
        this.ideas = c;
    }

    /** {@code idea_stop}: stops the running idea run (H-038), e.g. from Discord's {@code !stop}; no result is delivered after it. */
    public Result ideaStop(String client) {
        if (!conversation.allowed(client, "write")) {
            return refused(client, "write");
        }
        IdeaControl c = ideas;
        if (c == null) {
            return Result.error(503, "idea runs are not wired");
        }
        return new Result(200, c.stop());
    }

    /** Set by the sessions wiring (H-040): stop and resume of Claude sessions for kitt's lookup run. */
    private volatile dev.homelab.inbox.sessions.SessionControl control;

    public void attachControl(dev.homelab.inbox.sessions.SessionControl c) {
        this.control = c;
    }

    /**
     * {@code stop_session} and {@code resume_session} (H-040): only kitt's lookup run ({@code kitt-assist}) can name them;
     * the switch "Kitt's lookup may act", the owner of the session and the lookup's own session are checked, and the
     * audit line written, by {@link dev.homelab.inbox.sessions.SessionControl}. {@code caller} is the lookup run's own
     * session id, so it can't stop itself; {@code prompt} the follow-up.
     */
    /** {@code sessions}: every session of the box as kitt's Sessions tab lists it (read), so the lookup run can find the one named. */
    public Result sessionsList(String client) {
        if (!conversation.allowed(client, "read")) {
            return refused(client, "read");
        }
        dev.homelab.inbox.sessions.SessionControl c = control;
        return c == null ? Result.error(503, "session control is not wired") : Result.of(200, "sessions", c.sessionsList());
    }

    public Result controlSession(String client, boolean stop, String session, String caller, String prompt) {
        if (!conversation.allowed(client, "control_sessions")) {
            return refused(client, "control_sessions");
        }
        dev.homelab.inbox.sessions.SessionControl c = control;
        if (c == null) {
            return Result.error(503, "session control is not wired");
        }
        dev.homelab.inbox.sessions.SessionControl.Caller who = "kitt-assist".equals(client)
                ? dev.homelab.inbox.sessions.SessionControl.Caller.KITT_LOOKUP : null;
        String id = session == null ? "" : session.strip();
        dev.homelab.inbox.sessions.SessionControl.Reply r = stop ? c.stop(who, id, caller == null ? null : caller.strip())
                : c.resume(who, id, prompt);
        return new Result(r.status(), r.body());
    }

    /** {@code new_conversation}: a fresh conversation; the next message has no earlier context. The old one stays readable. */
    public Result newConversation(String client) {
        if (!conversation.allowed(client, "write")) {
            return refused(client, "write");
        }
        if (sessions == null) {
            return Result.error(503, "the continued conversation is not wired");
        }
        return Result.of(200, "conversation", sessions.startNew());
    }

    /** {@code message}: a plain message from a client, read for a home command before it goes to the private search. */
    public Result message(String client, String text) {
        if (!conversation.allowed(client, "ask")) {
            return refused(client, "ask");
        }
        String clean = Texts.strip(text);
        if (clean.isEmpty()) {
            return Result.error(400, "bad request: 'text'");
        }
        HomeIntent.Outcome o = plainMessage(client, clean);
        return Result.of(200, "handled", o.handled(), "reply", o.reply() == null ? "" : o.reply(),
                "home_off", o.kind() == HomeIntent.Kind.MODEL_DOWN);
    }

    /** A research question from a client (H-017): one read-only Claude run; the report comes back in the conversation. */
    public Result research(String client, String question, String mode) {
        if (!conversation.allowed(client, "research")) {
            return refused(client, "research");
        }
        Result r = jobs.research(question, mode, client);
        if (r.status() == 200) {
            notes.note("chris", client, "message", "[research:" + mode + "] " + Texts.strip(question),
                    String.valueOf(r.get("url")), "job:research:" + r.get("run"));
        } else if (r.status() == 429) {
            notes.note("system", "inbox", "notification", r.error(), null, null);
        }
        return r;
    }

    /** Draft briefs, for a command or button to approve. */
    public Result drafts(String client) {
        if (!conversation.allowed(client, "read")) {
            return refused(client, "read");
        }
        List<Object> out = new ArrayList<>();
        for (Brief b : briefs.all()) {
            if (b.status().equals("draft")) {
                out.add(Result.of(0, "id", b.id(), "title", b.title()).body());
            }
        }
        return Result.of(200, "briefs", out);
    }

    private double nowSeconds() {
        return clock.millis() / 1000.0;
    }

    /** Step one: a pending approval with a confirm token that expires. Nothing is approved or started yet. */
    public Result approvalRequest(String client, String bid, String mode) {
        if (!conversation.allowed(client, "approve")) {
            return refused(client, "approve");
        }
        if (mode == null || !MODES.containsKey(mode) || bid == null || !BRIEF_ID.matcher(bid).matches()) {
            return Result.error(400, "give a brief id and a mode: build or without-me");
        }
        Brief b = briefs.byId(bid).orElse(null);
        if (b == null || !b.status().equals("draft")) {
            return Result.error(409, bid + " is not a draft brief");
        }
        if (briefs.liveBuild(bid)) {
            return Result.error(409, bid + " is already being built");
        }
        String why = capReason(client);
        if (why != null) {
            return Result.error(429, why);
        }
        byte[] raw = new byte[18];
        RANDOM.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(
                "INSERT INTO approvals (token, client, brief, mode, created, expires, status, task_id) "
                        + "VALUES (?,?,?,?,?,?,?,NULL)")) {
            st.setString(1, token);
            st.setString(2, client);
            st.setString(3, bid);
            st.setString(4, mode);
            st.setString(5, tasks.now());
            st.setDouble(6, nowSeconds() + ttl());
            st.setString(7, "pending");
            st.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("cannot store the approval: " + e.getMessage(), e);
        }
        String what = MODES.get(mode) ? "Approve & build without me" : "Approve & build";
        // The token is not in the conversation: only the client that asked gets it, in this response.
        notes.note("system", client, "approval_request", what + " for " + bid + " (" + b.title() + ") is waiting for "
                + "confirmation; it expires in " + ttl() / 60 + " min", pageUrl(null), "brief:" + bid);
        return Result.of(200, "confirm", token, "brief", bid, "mode", mode, "title", b.title(), "expires_in", ttl());
    }

    private record Row(String token, String client, String brief, String mode, String status) {}

    /**
     * Step two: only a valid, unexpired, unused token from the same client approves. Switches and permission are
     * checked again now, so turning approvals off between the steps stops it.
     */
    public Result approvalConfirm(String client, String token) {
        return approvalConfirm(client, token, false);
    }

    /** As above; {@code byVoice} (H-033: only kitt, only plain "build") is said in the commit, the note and the ntfy. */
    public Result approvalConfirm(String client, String token, boolean byVoice) {
        if (!conversation.allowed(client, "approve")) {
            return refused(client, "approve");
        }
        String given = token == null ? "None" : token;
        Row row = null;
        boolean taken = false;
        try (Connection c = db.open()) {
            try (PreparedStatement st = c.prepareStatement(
                    "SELECT token, client, brief, mode, status FROM approvals WHERE token=?")) {
                st.setString(1, given);
                try (ResultSet rs = st.executeQuery()) {
                    if (rs.next()) {
                        row = new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5));
                    }
                }
            }
            if (row != null && row.client().equals(client)) {
                // One use: the first confirm flips pending to used; a second, or an expired token, matches no row.
                try (PreparedStatement st = c.prepareStatement(
                        "UPDATE approvals SET status='used' WHERE token=? AND status='pending' AND expires>?")) {
                    st.setString(1, row.token());
                    st.setDouble(2, nowSeconds());
                    taken = st.executeUpdate() == 1;
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read the approval: " + e.getMessage(), e);
        }
        if (row == null || !row.client().equals(client)) {
            return Result.error(404, "unknown confirm token");
        }
        if (!taken) {
            String why = row.status().equals("pending") ? "expired" : "already " + row.status();
            return Result.error(410, "this confirmation is " + why + "; nothing was approved");
        }
        String bid = row.brief();
        boolean unattended = MODES.get(row.mode());
        long tid;
        try {
            String why = capReason(client);
            if (why != null) {
                throw new IllegalStateException(why);
            }
            Brief b = briefs.byId(bid).orElse(null);
            if (b == null || !b.status().equals("draft")) {
                throw new IllegalStateException(bid + " is no longer a draft brief");
            }
            tid = briefs.startBuild(bid, unattended, "Chris", client, byVoice);
        } catch (RuntimeException e) {
            setApproval(row.token(), "UPDATE approvals SET status='failed' WHERE token=?", null);
            LOG.warn("chat: approval of {} by {} failed: {}", bid, client, e.getMessage());
            return Result.error(409, String.valueOf(e.getMessage()));
        }
        setApproval(row.token(), "UPDATE approvals SET task_id=? WHERE token=?", tid);
        String what = "Approved " + bid + " from " + Texts.capitalize(client) + (byVoice ? " by voice" : "")
                + " and started the build"
                + (unattended ? " without me" : "");
        if (byVoice) {
            LOG.info("chat: {} approved by voice from {} (build #{})", bid, client, tid);
        }
        notes.note("chris", client, "approval", what, pageUrl(tid), "brief:" + bid);
        notifier.notify(what, "Build #" + tid, pageUrl(tid)); // an approval is never silent
        return Result.of(200, "task", tid, "url", pageUrl(tid), "brief", bid, "mode", row.mode());
    }

    private void setApproval(String token, String sql, Long taskId) {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(sql)) {
            if (taskId == null) {
                st.setString(1, token);
            } else {
                st.setLong(1, taskId);
                st.setString(2, token);
            }
            st.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("cannot update the approval: " + e.getMessage(), e);
        }
    }
}
