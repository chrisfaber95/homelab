package dev.homelab.inbox.door;

import dev.homelab.inbox.sessions.SessionControl;
import dev.homelab.inbox.work.WorkingSessions;
import dev.homelab.inbox.conversation.Clients;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.core.Task;
import dev.homelab.inbox.home.HomeIntent;
import dev.homelab.inbox.voice.VoiceSettings;
import dev.homelab.inbox.home.HomeService;
import dev.homelab.inbox.core.TaskStore;
import dev.homelab.inbox.door.Ports.Brief;
import dev.homelab.inbox.door.Ports.Briefs;
import dev.homelab.inbox.door.Ports.Chunk;
import dev.homelab.inbox.door.Ports.Health;
import dev.homelab.inbox.door.Ports.JobInfo;
import dev.homelab.inbox.door.Ports.JobsPort;
import dev.homelab.inbox.door.Ports.Logs;
import dev.homelab.inbox.door.Ports.OwnerCheck;
import dev.homelab.inbox.door.Ports.Peers;
import dev.homelab.inbox.door.Ports.RunInfo;
import dev.homelab.inbox.door.Ports.Search;
import dev.homelab.inbox.door.Ports.Unavailable;
import java.time.Clock;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Executor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The door for kitt (H-018), ported from {@code kitt.py} and {@code server.py kitt_door} (H-026 K7). kitt's adapter
 * calls the inbox on loopback with the header {@code X-Homelab-Client: kitt}; this class decides whether that call is
 * really kitt acting for Chris and answers it with the same code the page and Discord use. What kitt may do is the
 * {@code kitt} entry in config/clients.json, read on every call, and the kitt switch on the homelab page.
 *
 * <p>The peer check: the client header, the user id that owns the connection (the kernel's socket table, so a local
 * process cannot claim it) against kitt's service account, and Chris's identity from the gate. A request that fails any
 * of them is refused with 403 and nothing is read from its body. Shadow: nothing binds this to a port.
 */
public class KittDoor {

    static final String CLIENT = "kitt";
    /** What kitt's screens call a capability, and the permissions in clients.json it takes. All of them must be there. */
    static final Map<String, List<String>> CAPABILITIES = capabilities();
    private static final Set<String> KINDS =
            Set.of("question", "task", "answer", "notification", "approval_request", "approval");
    static final Pattern LOG_ID = Pattern.compile("[tr][0-9]+");
    private static final Pattern LOG_PATH = Pattern.compile("/api/logs/([^/]+)");
    private static final Pattern CONVERSATION_PATH = Pattern.compile("/api/conversations/([0-9]{1,18})");
    private static final Pattern MERGE_PATH = Pattern.compile("/api/merges/([0-9]{1,18})/(confirm|cancel)");
    private static final Pattern APPROVAL_PATH = Pattern.compile("/api/approvals/([^/]+)");
    private static final Pattern JOB_PATH = Pattern.compile("/api/jobs/([a-z0-9-]+)/(run|pause|resume)");
    private static final int MAX_BODY = 64 * 1024;
    /** How a Claude run looks in the job history, derived from its inbox task ({@code TASK_TO_RUN}). */
    private static final Map<String, String> TASK_TO_RUN = Map.ofEntries(Map.entry("queued", "queued"),
            Map.entry("running", "running"), Map.entry("waiting", "question"), Map.entry("pr_open", "pr"),
            Map.entry("merged", "pr"), Map.entry("closed", "pr"), Map.entry("answered", "ok"),
            Map.entry("capped", "capped"), Map.entry("cancelled", "cancelled"), Map.entry("failed", "failed"),
            Map.entry("refused", "failed"));
    private static final DateTimeFormatter ISO_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx");
    private static final Logger LOG = LoggerFactory.getLogger(KittDoor.class);

    private static Map<String, List<String>> capabilities() {
        Map<String, List<String>> m = new LinkedHashMap<>();
        m.put("chat", List.of("read", "write", "ask"));
        m.put("jobs", List.of("read", "run_job"));
        m.put("approvals", List.of("approve"));
        m.put("usage", List.of("read"));
        m.put("logs", List.of("read"));
        m.put("sessions", List.of("read", "control_sessions"));
        return m;
    }

    private final ChatActions chat;
    private final ConversationStore conversation;
    private final Clients clients;
    private final ConversationNotes notes;
    private final TaskStore tasks;
    private final Briefs briefs;
    private final JobsPort jobs;
    private final Search search;
    private final Health health;
    private final Logs logs;
    private final OwnerCheck owner;
    private final Peers peers;
    private final Executor background;
    private final Clock clock;
    private final DoorSettings settings;
    private final JsonMapper json;
    private final HomeService home;
    /** Claude's answer to a typed question, used while "Kitt uses Claude" is on; null means the private search answers. */
    private volatile java.util.function.BiFunction<String, Runnable, String> claudeAnswers;

    public KittDoor(ChatActions chat, ConversationStore conversation, Clients clients, ConversationNotes notes,
                    TaskStore tasks, Briefs briefs, JobsPort jobs, Search search, Health health,
                    Logs logs, OwnerCheck owner, Peers peers, Executor background, Clock clock, DoorSettings settings,
                    JsonMapper json) {
        this(chat, conversation, clients, notes, tasks, briefs, jobs, search, health, logs, owner, peers, background,
                clock, settings, json, null);
    }

    /** {@code home} is the H-019 home service; without it the {@code /api/home/*} routes are not answered. */
    public KittDoor(ChatActions chat, ConversationStore conversation, Clients clients, ConversationNotes notes,
                    TaskStore tasks, Briefs briefs, JobsPort jobs, Search search, Health health,
                    Logs logs, OwnerCheck owner, Peers peers, Executor background, Clock clock, DoorSettings settings,
                    JsonMapper json, HomeService home) {
        this.home = home;
        this.chat = chat;
        this.conversation = conversation;
        this.clients = clients;
        this.notes = notes;
        this.tasks = tasks;
        this.briefs = briefs;
        this.jobs = jobs;
        this.search = search;
        this.health = health;
        this.logs = logs;
        this.owner = owner;
        this.peers = peers;
        this.background = background;
        this.clock = clock;
        this.settings = settings;
        this.json = json;
    }

    // --- the peer check ---------------------------------------------------------------------------------------------

    /**
     * Why this is not kitt acting for Chris (a string), or null when it is. Checked: the client header, the account
     * that owns the connection, and that the person at the app is the owner of the tailnet (the gate puts that header
     * on; a request that did not pass the gate has none).
     */
    public String identify(Req req) {
        if (!CLIENT.equals(req.header("X-Homelab-Client"))) {
            return "not the kitt client";
        }
        OptionalLong want = peers.accountUid();
        if (want.isEmpty() || !peers.peerUid(req.remoteIp(), req.remotePort(), req.serverPort()).equals(want)) {
            return "not from kitt's service account";
        }
        String who = owner.owner();
        if (who == null || who.isEmpty() || !who.equals(req.header("Tailscale-User-Login"))) {
            return "not Chris at the app";
        }
        return null;
    }

    /**
     * The door as {@code server.py kitt_door}: empty when the request has no {@code X-Homelab-Client} header (it falls
     * through to the normal check, which refuses the box itself); otherwise the answer, a refusal included.
     */
    public Optional<Result> handle(Req req) {
        if (req.header("X-Homelab-Client") == null || req.header("X-Homelab-Client").isEmpty()) {
            return Optional.empty();
        }
        String why = identify(req);
        if (why != null) {
            LOG.info("kitt door: refused {} {} ({})", req.method(), req.path(), why);
            auditRefusedControl(req);
            return Optional.of(Result.error(403, "refused: " + why));
        }
        JsonNode body;
        try {
            body = "POST".equals(req.method()) ? parseBody(req.body()) : json.createObjectNode();
        } catch (IllegalArgumentException e) {
            return Optional.of(Result.error(400, "bad request: " + e.getMessage()));
        }
        Result result;
        try {
            result = route(req.method(), req.path(), req.query(), body);
        } catch (RuntimeException e) {
            LOG.warn("kitt door {} {}: {}", req.method(), req.path(), e.toString());
            result = Result.error(500, "the action failed; see the inbox journal");
        }
        return Optional.of(result != null ? result : Result.error(404, "not a call kitt may make"));
    }

    private JsonNode parseBody(byte[] raw) {
        byte[] bytes = raw == null ? new byte[0] : raw.length > MAX_BODY ? java.util.Arrays.copyOf(raw, MAX_BODY) : raw;
        if (new String(bytes, java.nio.charset.StandardCharsets.UTF_8).isBlank()) {
            return json.createObjectNode();
        }
        JsonNode b;
        try {
            b = json.readTree(bytes);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("not valid JSON");
        }
        if (!b.isObject()) {
            throw new IllegalArgumentException("not an object");
        }
        return b;
    }

    // --- capabilities -----------------------------------------------------------------------------------------------

    /** kitt's capabilities, from the permission list, and false for all of them while the switch is off. */
    public Map<String, Object> permissions() {
        Set<String> have = clients.all().getOrDefault(CLIENT, Set.of());
        boolean on = conversation.switchOn(CLIENT);
        Map<String, Object> out = new LinkedHashMap<>();
        CAPABILITIES.forEach((cap, need) -> out.put(cap, on && have.containsAll(need)));
        return out;
    }

    /** Set by {@link KittStreams} when it is built; the count of its open streams is part of the client state. */
    private volatile KittStreams streams;

    void attach(KittStreams streams) {
        this.streams = streams;
    }

    /** Set by {@link VoiceDoor} when it is built (H-033): the voice settings are part of the client state. */
    private volatile VoiceSettings voice;

    void attachVoice(VoiceSettings voice) {
        this.voice = voice;
    }

    /** Set by the meal wiring (H-039): {@code GET} and {@code POST /api/meals/marks}. */
    private volatile dev.homelab.inbox.meal.DishMarks dishMarks;

    public void attachMeals(dev.homelab.inbox.meal.DishMarks m) {
        this.dishMarks = m;
    }

    /** Set by the meal wiring (H-039): the plan, approve, swap and the shopping list ticks (card actions). */
    private volatile dev.homelab.inbox.meal.PlanFlow plan;

    public void attachPlan(dev.homelab.inbox.meal.PlanFlow p) {
        this.plan = p;
    }

    /** Set by the sessions wiring (H-040): {@code GET /api/sessions/<id>/transcript} and the sessions stream. */
    private volatile dev.homelab.inbox.sessions.Sessions boxSessions;

    public void attachSessions(dev.homelab.inbox.sessions.Sessions s) {
        this.boxSessions = s;
    }

    dev.homelab.inbox.sessions.Sessions sessionsOrNull() {
        return boxSessions;
    }

    /** {@code sessions}: the stream's snapshot body, in the shape every session has (docs/kitt-sessions.md). */
    Result sessionsList() {
        Result r = need("read");
        if (r != null) {
            return r;
        }
        return Result.of(200, "sessions", boxSessions.list());
    }

    /** Set by the sessions wiring (H-040): {@code POST /api/sessions/<id>/stop} and {@code .../resume}. */
    private volatile SessionControl control;

    public void attachControl(SessionControl c) {
        this.control = c;
    }

    private static final Pattern CONTROL_PATH = Pattern.compile(
            "/api/sessions/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})/(stop|resume)");

    /** A stop or resume that did not come from Chris's app is refused by the door; it still gets its audit line. */
    private void auditRefusedControl(Req req) {
        SessionControl c = control;
        Matcher m = CONTROL_PATH.matcher(req.path());
        if (c != null && "POST".equals(req.method()) && m.matches()) {
            if (m.group(2).equals("stop")) {
                c.stop(null, m.group(1), null);
            } else {
                c.resume(null, m.group(1), null);
            }
        }
    }

    /** {@code POST /api/sessions/<id>/stop} and {@code /resume} {@code {"prompt": "..."}}: Chris, from the Sessions tab. */
    private Result sessionControl(String id, String action, JsonNode body) {
        Result r = need("control_sessions");
        if (r != null) {
            return r;
        }
        SessionControl c = control;
        SessionControl.Reply reply = action.equals("stop") ? c.stop(SessionControl.Caller.CHRIS, id, null)
                : c.resume(SessionControl.Caller.CHRIS, id, str(body, "prompt"));
        return new Result(reply.status(), reply.body());
    }

    private static final Pattern TRANSCRIPT_PATH =
            Pattern.compile("/api/sessions/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})/transcript");

    private Result transcript(String id) {
        Result r = need("read");
        if (r != null) {
            return r;
        }
        return boxSessions.transcript(id).map(e -> Result.of(200, "session", id, "entries", e))
                .orElseGet(() -> Result.error(404, "no transcript for that session"));
    }

    /** Set by the stock wiring (H-039): {@code GET /api/stock}. */
    private volatile dev.homelab.inbox.stock.Stock stock;

    public void attachStock(dev.homelab.inbox.stock.Stock s) {
        this.stock = s;
    }

    /** Set by the announcer's wiring (H-035): the routes of announcements, the greeting and offers are answered with it. */
    private volatile dev.homelab.inbox.announce.Announcer announcer;

    public void attachAnnouncer(dev.homelab.inbox.announce.Announcer a) {
        this.announcer = a;
    }

    /** Set by the wiring of kitt's own actions (H-036): kitt reads the switch, the setup and the usage limit, and writes the setup. */
    private volatile dev.homelab.inbox.own.OwnService own;

    public void attachOwn(dev.homelab.inbox.own.OwnService o) {
        this.own = o;
    }

    /** Set by the wiring of the continued conversation (H-037): the conversations kitt lists and the New conversation control. */
    private volatile dev.homelab.inbox.conversation.ConversationSessions sessions;

    public void attachSessions(dev.homelab.inbox.conversation.ConversationSessions s) {
        this.sessions = s;
    }

    /** Set by the voice wiring (H-037): speaks the answer to a question typed in a kitt tab, in that tab only. */
    private volatile java.util.function.BiConsumer<String, String> typedSpeech;

    public void attachTypedSpeech(java.util.function.BiConsumer<String, String> speak) {
        this.typedSpeech = speak;
    }

    /** Hands the answer of a typed question to the speech, when the question came from a tab; never fails the answer. */
    private void speakTyped(String tab, String answer) {
        java.util.function.BiConsumer<String, String> speak = typedSpeech;
        if (speak == null || tab == null || tab.isBlank() || answer == null || answer.isBlank()) {
            return;
        }
        try {
            speak.accept(tab, answer);
        } catch (RuntimeException e) {
            LOG.warn("kitt question: the answer could not be spoken: {}", e.toString());
        }
    }

    KittStreams streams() {
        return streams;
    }

    Result clientState() {
        Result r = Result.of(200, "enabled", conversation.switchOn(CLIENT), "permissions", permissions());
        if (streams != null) {
            r.body().put("streams", streams.open());  // open event streams of kitt, for the box's own check
        }
        if (sessions != null) {
            try {
                r.body().put("conversation", sessions.current());  // id and start time of the current conversation
            } catch (RuntimeException e) {
                LOG.warn("kitt door: the current conversation could not be read: {}", e.toString());
            }
        }
        if (voice != null) {
            r.body().put("voice", voice.state());  // enabled and the chosen voice: kitt hides the mic when it is off
        }
        return r;
    }

    /** Null when kitt may do this; otherwise the refusal to return (the refusal is logged by {@code allowed}). */
    Result need(String action) {
        return conversation.allowed(CLIENT, action) ? null : refuseText(action);
    }

    private Result refuseText(String action) {
        String why = conversation.switchedOff(CLIENT, null);
        if (why == null) {
            why = action.equals("approve") ? "approvals from kitt are off" : "kitt may not " + action.replace('_', ' ');
        }
        return Result.error(403, why);
    }

    // --- conversation -----------------------------------------------------------------------------------------------

    /** A conversation entry as kitt shows it: Chris's messages are a question or a task, an unknown client is the box. */
    Map<String, Object> entry(Map<String, Object> e) {
        String kind = String.valueOf(e.get("kind"));
        if (kind.equals("message")) {
            String ref = e.get("ref") == null ? "" : e.get("ref").toString();
            kind = ref.startsWith("task:") || ref.startsWith("job:") ? "task" : "question";
        }
        if (!KINDS.contains(kind)) {
            kind = "notification";
        }
        String client = String.valueOf(e.get("client"));
        if (!List.of("discord", "kitt", "page").contains(client)) {
            client = "box";
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", e.get("id"));
        out.put("at", e.get("time"));
        out.put("author", e.get("author"));
        out.put("client", client);
        out.put("kind", kind);
        out.put("text", e.get("text"));
        if (e.get("ref") instanceof String ref && ref.startsWith("merge:") && chat.gate() != null && Texts.digits(ref.substring(6))) {
            out.put("merge", chat.gate().find(Long.parseLong(ref.substring(6)))); // the confirmation behind this entry and its state (H-041)
        }
        if ("voice".equals(e.get("ref"))) {
            out.put("spoken", true);  // the transcript of a voice turn (H-033)
        }
        if (WorkingSessions.PROGRESS.equals(e.get("ref"))) {
            out.put("progress", true);  // one tool call of a working session (H-041): not the answer, not spoken, not for Discord
        }
        return out;
    }

    Result readConversation(long after) {
        Result r = need("read");
        if (r != null) {
            return r;
        }
        List<Map<String, Object>> entries = conversation.read(after, 200);
        List<Object> shown = new ArrayList<>();
        entries.forEach(e -> shown.add(entry(e)));
        Object cursor = entries.isEmpty() ? (Object) after : entries.get(entries.size() - 1).get("id");
        return Result.of(200, "entries", shown, "cursor", cursor);
    }

    /**
     * How Claude answers typed questions that are not home commands; used only while the switch "Kitt uses Claude"
     * ({@code kitt_claude}) is on, read per question. When Claude gives no answer the private search answers anyway.
     */
    public void answerWith(java.util.function.BiFunction<String, Runnable, String> claude) {
        this.claudeAnswers = claude;
    }

    /** The note kitt shows while the lookup run works (docs/kitt.md, "Kitt as an assistant"); pushed like every entry. */
    static final String LOOKING_UP = "Looking it up\u2026";

    /** The answer to a question from kitt: a home command read in it is carried out, anything else is answered by Claude ("Kitt uses Claude" on) or the private search; written to the conversation as the box's answer. */
    public void answerQuestion(String question) {
        answerQuestion(question, null);
    }

    /** As above; {@code tab} is the kitt tab the question was typed in: its answer is spoken there when voice is on (H-037). */
    public void answerQuestion(String question, String tab) {
        WorkGate g = chat.gate();
        if (g != null && g.typedYes(question)) {
            return; // a typed "yes" confirmed the merge that was waiting (H-041)
        }
        HomeIntent.Outcome home = chat.plainMessage(CLIENT, question); // read for a home command first (H-019)
        if (home.handled()) {
            speakTyped(tab, home.reply());
            return;
        }
        java.util.function.BiFunction<String, Runnable, String> byClaude = claudeAnswers;
        if (byClaude != null && conversation.switchOn(dev.homelab.inbox.home.HomeConfig.KITT_CLAUDE)) {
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
                speakTyped(tab, said);
                return;
            }
        }
        Result r = search.ask(question);
        String text;
        if (r.status() == 200 && Boolean.TRUE.equals(r.get("found"))) {
            StringBuilder cites = new StringBuilder();
            if (r.get("citations") instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> c) {
                        if (cites.length() > 0) {
                            cites.append('\n');
                        }
                        cites.append('[').append(c.get("n")).append("] ").append(c.get("path")).append(" (")
                                .append(c.get("location")).append(')');
                        if (c.get("link") != null && !c.get("link").toString().isEmpty()) {
                            cites.append(" <").append(c.get("link")).append('>');
                        }
                    }
                }
            }
            text = cites.length() > 0 ? r.get("answer") + "\n\nSources\n" + cites : String.valueOf(r.get("answer"));
        } else if (r.status() == 200) {
            text = "Nothing relevant found in your private search for that question.";
        } else {
            Object why = r.get("error") != null && !r.error().isEmpty() ? r.get("error") : r.status();
            text = "The search could not answer: " + why + ".";
        }
        notes.note("box", CLIENT, "answer", text, null, null);
        speakTyped(tab, text);
    }

    /**
     * A question or task typed in kitt. A question is stored and answered by the private search in the background; a
     * task is queued exactly as a task from Discord (same queue, cap and PR), with source kitt.
     */
    Result send(String kind, String text) {
        return send(kind, text, null);
    }

    /** {@code tab}: the id of the kitt tab that typed it ({@code tab} in the body, the same as {@code ?tab=} of its chat stream). */
    Result send(String kind, String text, String tab) {
        text = Texts.strip(text);
        if (kind == null || !(kind.equals("question") || kind.equals("task")) || text.isEmpty()) {
            return Result.error(400, "send a question or a task with a text");
        }
        if (kind.equals("task")) {
            Result r = chat.startTask(CLIENT, "auto", text);
            if (r.status() != 200) {
                return r;
            }
            List<Map<String, Object>> all = conversation.read(0, 1000);
            Map<String, Object> found = null;
            for (Map<String, Object> e : all.subList(Math.max(0, all.size() - 50), all.size())) {
                if (("task:" + r.get("task")).equals(e.get("ref"))) {
                    found = e;
                }
            }
            return found != null ? Result.of(200, "entry", entry(found))
                    : Result.error(502, "the task started but is not in the thread");
        }
        Result r = need("ask");
        if (r != null) {
            return r;
        }
        if (!conversation.allowed(CLIENT, "ask")) {
            return refuseText("ask");
        }
        Map<String, Object> e = conversation.append("chris", CLIENT, "question", text, null, null);
        String question = text;
        background.execute(() -> answerQuestion(question, tab));
        return Result.of(200, "entry", entry(e));
    }

    // --- the working session (H-041) ---------------------------------------------------------------------------------

    private volatile WorkingSessions work;

    /** Where {@link #working} reads the session state: the working sessions once attached (tests set their own). */
    private volatile java.util.function.Supplier<Map<String, Object>> workState;

    void workState(java.util.function.Supplier<Map<String, Object>> source) {
        this.workState = source;
    }

    public void attachWork(WorkingSessions w) {
        this.work = w;
        this.workState = w::state;
        w.onChange(() -> {
            KittStreams k = streams;
            if (k != null) {
                k.workChanged();  // kitt's chat stream pushes the new state (H-041); no client polls GET /api/work
            }
        });
    }

    /**
     * The run state as the chat stream carries it (H-041), {@code working}: {@code {state: none|idle|busy|paused, busy,
     * paused, resets_at}}; null when working sessions are not wired.
     */
    Map<String, Object> working() {
        java.util.function.Supplier<Map<String, Object>> source = workState;
        if (source == null) {
            return null;
        }
        Map<String, Object> st = source.get();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("state", st.get("state"));
        out.put("busy", "busy".equals(st.get("state")));
        out.put("paused", "paused".equals(st.get("state")));
        out.put("resets_at", st.get("resets_at"));
        return out;
    }

    /** {@code GET /api/work}: the state of the current conversation's session: none, idle, busy or paused (and when the limit lifts). */
    Result workState() {
        Result r = need("read");
        if (r != null) {
            return r;
        }
        WorkingSessions w = work;
        return w == null ? Result.error(503, "working sessions are not wired") : new Result(200, w.state());
    }

    /** {@code POST /api/work/interrupt}: Esc. 200 when a step was stopped, 409 when nothing is busy. */
    Result workInterrupt() {
        Result r = need("ask");
        if (r != null) {
            return r;
        }
        WorkingSessions w = work;
        if (w == null) {
            return Result.error(503, "working sessions are not wired");
        }
        return w.interrupt() ? Result.of(200, "interrupted", true) : Result.error(409, "nothing is running to interrupt");
    }

    /** {@code POST /api/work/resume}: goes on after the usage limit; only this call or Chris's "go on" in chat does. */
    Result workResume(String tab) {
        Result r = need("ask");
        if (r != null) {
            return r;
        }
        WorkingSessions w = work;
        if (w == null) {
            return Result.error(503, "working sessions are not wired");
        }
        boolean act = conversation.switchOn(dev.homelab.inbox.conversation.ConversationStore.KITT_ASSIST_ACTS);
        WorkingSessions.Sent sent = w.resume(tab, act);
        return sent.handed() ? Result.of(200, "resumed", true) : Result.error(409, sent.say());
    }

    // --- merge confirmation (H-041) ---------------------------------------------------------------------------------

    /** {@code GET /api/merges}: merges on homelab or the data repo that wait for Chris's tap. */
    Result mergesPending() {
        Result r = need("read");
        if (r != null) {
            return r;
        }
        WorkGate g = chat.gate();
        return g == null ? Result.error(503, "merge confirmation is not wired") : Result.of(200, "pending", new ArrayList<Object>(g.pending()));
    }

    /** {@code POST /api/merges/{id}/confirm|cancel}: Chris's tap. Confirm merges the PR once; Cancel merges nothing. */
    Result mergeDecide(long id, boolean confirm) {
        Result r = need("approve");
        if (r != null) {
            return r;
        }
        WorkGate g = chat.gate();
        if (g == null) {
            return Result.error(503, "merge confirmation is not wired");
        }
        return confirm ? g.confirm(id) : g.cancel(id);
    }

    // --- idea runs (H-038) ------------------------------------------------------------------------------------------

    private volatile IdeaControl ideas;

    public void attachIdeaControl(IdeaControl c) {
        this.ideas = c;
    }

    /** {@code GET /api/idea}: the running idea run, else the last one that ended (state, result text, cut-short mark). */
    Result ideaState() {
        Result r = need("read");
        if (r != null) {
            return r;
        }
        IdeaControl c = ideas;
        return c == null ? Result.error(503, "idea runs are not wired") : new Result(200, c.state());
    }

    /** {@code POST /api/idea/stop}: stops the running idea run; after it no result is delivered. Loopback, like every call of this door. */
    Result ideaStop() {
        Result r = need("write");
        if (r != null) {
            return r;
        }
        IdeaControl c = ideas;
        return c == null ? Result.error(503, "idea runs are not wired") : new Result(200, c.stop());
    }

    // --- logs -------------------------------------------------------------------------------------------------------

    private static String taskState(String status) {
        return status.equals("running") ? "running" : status.equals("failed") ? "failed" : "finished";
    }

    private static String runState(String status) {
        return List.of("queued", "running").contains(status) ? "running" : status.equals("failed") ? "failed" : "finished";
    }

    Result logsList() {
        Result r = need("read");
        if (r != null) {
            return r;
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (Task t : tasks.tasks(30)) {
            if (t.status().equals("queued")) {
                continue;
            }
            String title = (t.has("job") ? "Job " + t.str("job") : "Task #" + t.id()) + ": "
                    + Texts.firstLine(t.str("text"));
            items.add(Result.of(0, "id", "t" + t.id(), "title", Texts.cut(title, 120), "kind", t.has("job") ? "job" : "task",
                    "state", taskState(t.status()), "startedAt", t.has("started") ? t.str("started") : t.str("created"))
                    .body());
        }
        for (RunInfo run : jobs.runs(null, 30)) {
            if (run.taskId() == null) {
                items.add(Result.of(0, "id", "r" + run.id(), "title", "Job " + run.job(), "kind", "job", "state",
                        runState(run.status()), "startedAt", run.started() != null ? run.started() : run.created()).body());
            }
        }
        items.sort(Comparator.comparing((Map<String, Object> i) -> i.get("startedAt").toString()).reversed());
        return Result.of(200, "logs", new ArrayList<Object>(items.subList(0, Math.min(40, items.size()))));
    }

    Result readLogChunk(String key, long start) {
        Result r = need("read");
        if (r != null) {
            return r;
        }
        if (!LOG_ID.matcher(key).matches()) {
            return Result.error(404, "no such log");
        }
        String state = null;
        if (key.length() < 18) {
            long id = Long.parseLong(key.substring(1));
            if (key.charAt(0) == 't') {
                state = tasks.get(id).map(t -> taskState(t.status())).orElse(null);
            } else {
                state = jobs.run(id).map(run -> runState(run.status())).orElse(null);
            }
        }
        if (state == null) {
            return Result.error(404, "no such log");
        }
        Chunk chunk = logs.read(key, (int) Math.max(0, Math.min(start, Integer.MAX_VALUE)));
        List<Object> lines = new ArrayList<>();
        for (Map<String, Object> e : chunk.lines()) {
            String at = String.valueOf(e.get("at"));
            lines.add(at.substring(Math.min(11, at.length()), Math.min(19, at.length())) + " [" + e.get("kind") + "] "
                    + e.get("text"));
        }
        return Result.of(200, "lines", lines, "next", chunk.next(), "state", state);
    }

    // --- approvals --------------------------------------------------------------------------------------------------

    /** The bell: draft briefs waiting for Chris, and tasks waiting on his answer. */
    Result approvalsList() {
        Result r = need("read");
        if (r != null) {
            return r;
        }
        List<Object> items = new ArrayList<>();
        for (Brief b : briefs.all()) {
            if (b.status().equals("draft")) {
                items.add(Result.of(0, "id", b.id(), "kind", "brief", "title", b.id() + ": " + b.title(), "at",
                        tasks.now()).body());
            }
        }
        for (Task t : tasks.withStatus("waiting")) {
            String text = t.has("question") && !t.str("question").isEmpty() ? t.str("question") : t.str("text");
            String at = t.has("ended") ? t.str("ended") : t.has("started") ? t.str("started") : t.str("created");
            items.add(Result.of(0, "id", "question:" + t.id(), "kind", "question", "title",
                    Texts.cut(Texts.firstLine(text), 200), "at", at).body());
        }
        return Result.of(200, "items", items);
    }

    /**
     * Approve and build ({@code approve}) or Approve and build without me ({@code approve_unattended}) for a brief. kitt
     * has asked for its own confirm already, so both steps of the approval run here, which keeps the same checks, the
     * "approved from kitt" record and the ntfy notification as Discord's approval.
     */
    Result decide(String item, String decision) {
        String mode = "approve".equals(decision) ? "build" : "approve_unattended".equals(decision) ? "without-me" : null;
        if (mode == null) {
            return Result.error(400, "kitt approves with approve or approve_unattended; denying is not offered");
        }
        if (!ChatActions.BRIEF_ID.matcher(item).matches()) {
            return Result.error(409, "only a brief is approved; answer a question from Claude in the thread");
        }
        if (!conversation.allowed(CLIENT, "approve")) {
            return refuseText("approve");
        }
        Result r = chat.approvalRequest(CLIENT, item, mode);
        return r.status() == 200 ? chat.approvalConfirm(CLIENT, String.valueOf(r.get("confirm"))) : r;
    }

    // --- jobs -------------------------------------------------------------------------------------------------------

    /** {@code run_view}: the state and summary of a run; for a Claude run from its inbox task. */
    private String[] runView(RunInfo run) {
        if (run.taskId() != null) {
            Optional<Task> t = tasks.get(run.taskId());
            if (t.isPresent()) {
                Task task = t.get();
                String summary = first(task.str("answer"), task.str("summary"), task.str("question"), task.str("note"));
                return new String[] {TASK_TO_RUN.get(task.status()), summary};
            }
        }
        return new String[] {run.status(), first(run.summary(), run.note())};
    }

    private static String first(String... values) {
        for (String v : values) {
            if (v != null && !v.isEmpty()) {
                return v;
            }
        }
        return "";
    }

    private Map<String, Object> jobCard(String name, JobInfo job) {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("name", name);
        if (!job.usable()) {
            card.put("schedule", "");
            card.put("model", "");
            card.put("deliver", "");
            card.put("paused", false);
            card.put("running", false);
            card.put("lastResult", null);
            card.put("nextRun", null);
            card.put("error", job.error());
            return card;
        }
        List<RunInfo> runs = jobs.runs(name, 5);
        List<String[]> views = runs.stream().map(this::runView).toList();
        int last = -1;
        for (int i = 0; i < views.size(); i++) {
            if (!List.of("queued", "running", "claude").contains(views.get(i)[0])) {
                last = i;
                break;
            }
        }
        card.put("schedule", job.when() != null && !job.when().isEmpty() ? job.when() : job.schedule());
        card.put("model", job.model());
        card.put("deliver", job.deliver());
        card.put("paused", job.paused());
        card.put("running", !runs.isEmpty() && List.of("queued", "running", "claude").contains(views.get(0)[0]));
        Map<String, Object> lastResult = null;
        if (last >= 0) {
            RunInfo run = runs.get(last);
            lastResult = Result.of(0, "state", views.get(last)[0].equals("failed") ? "failed" : "ok", "at",
                    run.ended() != null ? run.ended() : run.created(), "summary", Texts.cut(views.get(last)[1], 300)).body();
        }
        card.put("lastResult", lastResult);
        card.put("nextRun", job.paused() ? null : job.cron().nextAfter(clock.instant(), settings.tz())
                .toOffsetDateTime().format(ISO_SECONDS));
        card.put("error", null);
        return card;
    }

    Result jobsList() {
        Result r = need("read");
        if (r != null) {
            return r;
        }
        List<Object> cards = new ArrayList<>();
        new TreeMap<>(jobs.jobs()).forEach((n, j) -> cards.add(jobCard(n, j)));
        return Result.of(200, "jobs", cards);
    }

    /** Run now, pause, resume: what the Jobs tab does. Creating, editing and deleting a job are not offered. */
    Result jobAction(String name, String action) {
        JobInfo job = jobs.jobs().get(name);
        if (job == null || !job.usable()) {
            return Result.error(404, "no usable job '" + name + "'");
        }
        if (action.equals("run")) {
            return chat.runJob(CLIENT, name);
        }
        if (!conversation.allowed(CLIENT, "run_job")) {
            return refuseText("run_job");
        }
        boolean pause = action.equals("pause");
        try {
            jobs.pause(name, pause, "jobs: " + name + " " + (pause ? "paused" : "resumed") + " (from kitt)");
        } catch (Unavailable e) {
            return Result.error(502, e.getMessage());
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        }
        notes.note("chris", CLIENT, "message", (pause ? "Paused" : "Resumed") + " job " + name, null, "job:" + name);
        return Result.of(200, "job", name, "paused", pause);
    }

    // --- health -----------------------------------------------------------------------------------------------------

    Result healthChecks() {
        Result r = need("read");
        if (r != null) {
            return r;
        }
        Map<String, String> word = Map.of("OK", "ok", "WARN", "warn", "FAIL", "fail");
        List<Object> out = new ArrayList<>();
        new TreeMap<>(health.checks()).forEach((n, c) -> out.add(Result.of(0, "name", n, "status",
                word.getOrDefault(String.valueOf(c.get("status")), "warn"), "text",
                c.get("text") == null ? "" : c.get("text").toString()).body()));
        return Result.of(200, "checks", out);
    }

    // --- routing ----------------------------------------------------------------------------------------------------

    private static long number(Map<String, String> q, String key) {
        try {
            String v = q.get(key);
            return v == null || v.isEmpty() ? 0 : Long.parseLong(v.strip().replaceFirst("^\\+", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String str(JsonNode body, String key) {
        JsonNode v = body.get(key);
        return v == null || v.isNull() ? null : v.isString() ? v.stringValue() : v.toString();
    }

    private Result marksList() {
        Result r = need("read");
        return r != null ? r : new Result(200, dishMarks.snapshot());
    }

    /** {@code POST /api/meals/marks} with {@code {"name", "mark": "favourite"|"never"|"none"}}. */
    private Result setMark(JsonNode body) {
        Result r = need("write");
        if (r != null) {
            return r;
        }
        String name = str(body, "name");
        String mark = str(body, "mark");
        if (name == null || name.isBlank() || name.length() > 80) {
            return Result.error(400, "name is needed (at most 80 characters)");
        }
        if ("none".equals(mark)) {
            dishMarks.clear(name);
        } else if ("favourite".equals(mark) || "never".equals(mark)) {
            dishMarks.set(name, dev.homelab.inbox.meal.DishMarks.Mark.valueOf(mark.toUpperCase(java.util.Locale.ROOT)));
        } else {
            return Result.error(400, "mark must be favourite, never or none");
        }
        return new Result(200, dishMarks.snapshot());
    }

    /**
     * The card actions of the dinner plan (H-039): {@code GET /api/meals/plan} (read); {@code POST /api/meals/plan/approve},
     * {@code POST /api/meals/plan/swap} {@code {"day": "Tuesday"}} and {@code POST /api/meals/shopping/tick}
     * {@code {"item": "<id>", "ticked": true|false}} (write). Each action returns the plan as {@code GET} does.
     * {@code POST /api/meals/plan/now} makes the coming week's plan (run_job, like the chat door's {@code plan_now}); it
     * answers 202 at once, the plan follows as a card.
     */
    private Result planRoute(String path, boolean get, boolean post, JsonNode body) {
        if (path.equals("/api/meals/plan") && get) {
            Result r = need("read");
            return r != null ? r : new Result(200, plan.snapshot());
        }
        if (path.equals("/api/meals/plan/now") && post) {
            return chat.planNow(CLIENT);  // checks run_job itself and logs a refusal
        }
        if (!post || !(path.equals("/api/meals/plan/approve") || path.equals("/api/meals/plan/swap")
                || path.equals("/api/meals/shopping/tick"))) {
            return null;
        }
        Result denied = need("write");
        if (denied != null) {
            return denied;
        }
        try {
            if (path.endsWith("/approve")) {
                plan.approve();
            } else if (path.endsWith("/swap")) {
                String day = str(body, "day");
                java.time.DayOfWeek d = null;
                for (java.time.DayOfWeek x : java.time.DayOfWeek.values()) {
                    if (day != null && x.name().equalsIgnoreCase(day.strip())) {
                        d = x;
                    }
                }
                if (d == null) {
                    return Result.error(400, "day is a weekday name such as Tuesday");
                }
                plan.swap(d);
            } else {
                String item = str(body, "item");
                if (item == null || !body.path("ticked").isBoolean()) {
                    return Result.error(400, "item and ticked (true or false) are needed");
                }
                plan.tick(item, body.path("ticked").asBoolean());
            }
        } catch (dev.homelab.inbox.meal.PlanFailed e) {
            return Result.error(503, "no new dinner could be made just now; the plan stays as it is");
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (IllegalStateException e) {
            return Result.error(409, e.getMessage());
        }
        return new Result(200, plan.snapshot());
    }

    /** (status, body) for one of kitt's calls, or null when the path is not one of them. */
    Result route(String method, String path, Map<String, String> query, JsonNode body) {
        boolean get = method.equals("GET");
        boolean post = method.equals("POST");
        if (path.equals("/api/clients/kitt") && get) {
            return clientState();
        }
        if (path.equals("/api/conversation")) {
            if (get) {
                return readConversation(number(query, "after"));
            }
            if (post) {
                return send(str(body, "kind"), str(body, "text"), str(body, "tab"));
            }
        }
        if (sessions != null && path.startsWith("/api/conversations")) {
            Result c = conversationsRoute(path, get, post);
            if (c != null) {
                return c;
            }
        }
        if (path.equals("/api/work") && get) {
            return workState();
        }
        if (path.equals("/api/work/message") && post) {
            return send("question", str(body, "text"), str(body, "tab"));
        }
        if (path.equals("/api/work/interrupt") && post) {
            return workInterrupt();
        }
        if (path.equals("/api/work/resume") && post) {
            return workResume(str(body, "tab"));
        }
        if (path.equals("/api/merges") && get) {
            return mergesPending();
        }
        Matcher mg = MERGE_PATH.matcher(path);
        if (mg.matches() && post) {
            return mergeDecide(Long.parseLong(mg.group(1)), mg.group(2).equals("confirm"));
        }
        if (path.equals("/api/idea") && get) {
            return ideaState();
        }
        if (path.equals("/api/idea/stop") && post) {
            return ideaStop();
        }
        if (path.equals("/api/logs") && get) {
            return logsList();
        }
        Matcher m = LOG_PATH.matcher(path);
        if (m.matches() && get) {
            return readLogChunk(m.group(1), number(query, "from"));
        }
        if (path.equals("/api/approvals") && get) {
            return approvalsList();
        }
        m = APPROVAL_PATH.matcher(path);
        if (m.matches() && post) {
            return decide(m.group(1), str(body, "decision"));
        }
        if (control != null && post) {
            Matcher c = CONTROL_PATH.matcher(path);
            if (c.matches()) {
                return sessionControl(c.group(1), c.group(2), body);
            }
        }
        if (boxSessions != null && get) {
            Matcher t = TRANSCRIPT_PATH.matcher(path);
            if (t.matches()) {
                return transcript(t.group(1));
            }
        }
        if (path.equals("/api/stock") && get && stock != null) {
            Result r = need("read");
            return r != null ? r : new Result(200, stock.snapshot());
        }
        if (path.equals("/api/meals/marks") && dishMarks != null && (get || post)) {
            return get ? marksList() : setMark(body);
        }
        if (plan != null && path.startsWith("/api/meals/") && !path.equals("/api/meals/marks")) {
            Result r = planRoute(path, get, post, body);
            if (r != null) {
                return r;
            }
        }
        if (announcer != null) {
            Result a = announceRoute(path, query, body, get, post);
            if (a != null) {
                return a;
            }
        }
        if (own != null && (path.startsWith("/api/own") || path.startsWith("/api/kitt/"))) {
            Result o = ownRoute(path, body, get, post);
            if (o != null) {
                return o;
            }
        }
        if (path.equals("/api/jobs") && get) {
            return jobsList();
        }
        m = JOB_PATH.matcher(path);
        if (m.matches() && post) {
            return jobAction(m.group(1), m.group(2));
        }
        if (path.equals("/api/health") && get) {
            return healthChecks();
        }
        if (home != null && path.startsWith("/api/home/")) {
            return homeRoute(path, get, post, body);
        }
        return null;
    }

    // --- the continued conversation (H-037) ---------------------------------------------------------------------------

    /**
     * {@code GET /api/conversations} (the current conversation with its start time, the ended ones newest first, and the
     * idle setting), {@code GET /api/conversations/<id>} (one conversation's messages, ended or current) and
     * {@code POST /api/conversations/new} (the New conversation control: the next message has no earlier context).
     */
    private Result conversationsRoute(String path, boolean get, boolean post) {
        if (path.equals("/api/conversations") && get) {
            Result r = need("read");
            return r != null ? r : Result.of(200, "current", sessions.current(), "past", new ArrayList<Object>(sessions.past()),
                    "idle_minutes", sessions.idleMinutes());
        }
        if (path.equals("/api/conversations/new") && post) {
            Result r = need("write");
            return r != null ? r : Result.of(200, "current", sessions.startNew());
        }
        Matcher m = CONVERSATION_PATH.matcher(path);
        if (m.matches() && get) {
            Result r = need("read");
            if (r != null) {
                return r;
            }
            Map<String, Object> found = sessions.conversation(Long.parseLong(m.group(1)));
            return found == null ? Result.error(404, "no such conversation") : new Result(200, new LinkedHashMap<>(found));
        }
        return null;
    }

    // --- kitt's own actions (H-036) ------------------------------------------------------------------------------------

    /**
     * {@code GET /api/own} (the switch "Kitt acts on its own", the setup, the usage-limit status), {@code GET /api/own/limit}
     * (its {@code POST .../check} spends one tiny Claude call to find out) and {@code POST /api/own/setup} (presence
     * entities and what "after dark" means). The switch is read live on every call. It cannot be set here: only the homelab
     * page turns it on, and a body that tries is refused.
     */
    private Result ownRoute(String path, JsonNode body, boolean get, boolean post) {
        if (path.equals("/api/own") && get) {
            Result r = need("read");
            return r != null ? r : new Result(200, own.state());
        }
        if (path.equals("/api/kitt/acts-on-its-own") && get) {
            Result r = need("read");
            return r != null ? r : new Result(200, Map.of("enabled", own.settings().enabled()));
        }
        if (path.equals("/api/kitt/own-setup") && get) {
            Result r = need("read");
            if (r != null) {
                return r;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("presence_entities", own.settings().presenceEntities());
            Map<String, Object> dark = new LinkedHashMap<>();
            dark.put("mode", own.settings().darkMode());
            dark.put("time", own.settings().darkTime().toString());
            m.put("after_dark", own.settings().setupDone() ? dark : null);
            return new Result(200, m);
        }
        if (path.equals("/api/own/limit") && get || path.equals("/api/own/limit/check") && post) {
            Result r = need(get ? "read" : "write");
            return r != null ? r : new Result(200, get ? own.limit() : own.checkLimit());
        }
        if (path.equals("/api/own/setup") && post) {
            Result r = need("write");
            if (r != null) {
                return r;
            }
            if (body.has("enabled") || body.has("switch")) {
                return Result.error(403, "the switch \"Kitt acts on its own\" is turned on and off on the homelab page only");
            }
            try {
                return new Result(200, own.apply(body));
            } catch (dev.homelab.inbox.own.OwnSettings.Invalid e) {
                return Result.error(400, e.getMessage());
            }
        }
        return null;
    }

    // --- announcements (H-035) ---------------------------------------------------------------------------------------

    /**
     * {@code GET /api/announcements}, {@code POST /api/announcements/settings}, {@code GET /api/greeting} and
     * {@code POST /api/offers}; the stream is {@code /api/announcements/stream}. Null when the path is not one of them.
     */
    private Result announceRoute(String path, Map<String, String> query, JsonNode body, boolean get, boolean post) {
        if (path.equals("/api/announcements") && get) {
            Result r = need("read");
            return r != null ? r : new Result(200, announcer.snapshot());
        }
        if (path.equals("/api/announcements/state") && get) {
            Result r = need("read");
            return r != null ? r : new Result(200, announcer.rulesNow());
        }
        if (path.equals("/api/announcements/own") && post) {
            Result r = need("write");
            if (r != null) {
                return r;
            }
            Map<String, String> text = new LinkedHashMap<>();
            body.path("text").properties().forEach(e -> text.put(e.getKey(), e.getValue().asString("")));
            String channel = str(body, "channel");
            if (text.values().stream().allMatch(String::isBlank) || !("kitt".equals(channel) || "discord".equals(channel))) {
                return Result.error(400, "give text {en, nl} and a channel: kitt or discord");
            }
            java.util.List<Map<String, Object>> offers = new java.util.ArrayList<>();
            body.path("offers").forEach(o -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", o.path("id").asString(""));
                m.put("label", o.path("label").asString(""));
                offers.add(m);
            });
            return new Result(200, new LinkedHashMap<>(announcer.deliverOwn(text, body.path("spoken").asBoolean(false), channel,
                    offers, str(body, "entry"), body.path("test").asBoolean(false))));
        }
        if (path.equals("/api/greeting") && get) {
            Result r = need("read");
            return r != null ? r : new Result(200, announcer.greeting(query.get("language")));
        }
        if (path.equals("/api/announcements/settings") && post) {
            Result r = need("write");
            if (r != null) {
                return r;
            }
            var s = announcer.settings();
            if (body.has("quiet") && !s.setQuiet(str(body, "quiet"))) {
                return Result.error(400, "quiet is 1h, tomorrow or off");
            }
            if ((body.has("quiet_start") || body.has("quiet_end")) && !s.setQuietHours(str(body, "quiet_start"), str(body, "quiet_end"))) {
                return Result.error(400, "quiet_start and quiet_end are both needed, as HH:mm");
            }
            if (body.has("briefing_time") && !s.setBriefingTime(str(body, "briefing_time"))) {
                return Result.error(400, "briefing_time is HH:mm");
            }
            if (body.has("language") && !s.setLanguage(str(body, "language"))) {
                return Result.error(400, "language is auto, en or nl");
            }
            if (body.has("heard")) {
                s.setHeard(str(body, "heard"));
            }
            return new Result(200, new LinkedHashMap<>(s.state()));
        }
        if (path.equals("/api/offers") && post) {
            Result r = need("read");
            if (r != null) {
                return r;
            }
            String offer = str(body, "offer");
            if (offer != null && offer.startsWith("open_it:") && (r = need("approve")) != null) {
                return r;
            }
            var out = announcer.offer(str(body, "announcement"), offer, str(body, "confirm"), str(body, "answer"),
                    new dev.homelab.inbox.announce.Announcer.OfferPorts() {
                        @Override
                        public dev.homelab.inbox.announce.Announcer.Outcome retry(long task) {
                            Result x = chat.retryTask(CLIENT, task);
                            return new dev.homelab.inbox.announce.Announcer.Outcome(x.status(), x.body());
                        }

                        @Override
                        public dev.homelab.inbox.announce.Announcer.Outcome startTask(String text) {
                            Result x = chat.startTask(CLIENT, "auto", text);
                            return new dev.homelab.inbox.announce.Announcer.Outcome(x.status(), x.body());
                        }
                    });
            return new Result(out.status(), new LinkedHashMap<>(out.body()));
        }
        return null;
    }

    /**
     * Home through the door (H-019, H-032). Every call is made as client {@code kitt}: a {@code client} in the query or
     * body is ignored. The home service decides: state is returned with the switch off (marked {@code home_control:
     * false}), an action is refused then, and an action on an unticked item is refused and logged as from kitt. The
     * ticks are the home service's own stored choice, the one the homelab page uses.
     */
    private Result homeRoute(String path, boolean get, boolean post, JsonNode body) {
        if (path.equals("/api/home/state") && get) {
            return homeResult(home.state(CLIENT));
        }
        if (path.equals("/api/home/items") && get) {
            return homeResult(home.items(CLIENT));
        }
        if (path.equals("/api/home/pick") && post) {
            return homeResult(home.pick(CLIENT, str(body, "item"), body.path("shown").asBoolean(false),
                    body.path("card").asBoolean(false)));
        }
        if (path.equals("/api/home/action") && post) {
            return homeResult(home.act(CLIENT, str(body, "item"), str(body, "action"), body));
        }
        return null;
    }

    private static Result homeResult(HomeService.Result r) {
        return new Result(r.status(), r.body());
    }
}
