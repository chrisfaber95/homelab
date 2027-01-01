package dev.homelab.inbox.door;

import dev.homelab.inbox.announce.Announcer;
import dev.homelab.inbox.conversation.ConversationSessions;
import dev.homelab.inbox.home.HomeService;
import dev.homelab.inbox.meal.DishMarks;
import dev.homelab.inbox.meal.PlanFlow;
import dev.homelab.inbox.own.OwnService;
import dev.homelab.inbox.sessions.SessionControl;
import dev.homelab.inbox.sessions.Sessions;
import dev.homelab.inbox.stock.Stock;
import dev.homelab.inbox.voice.VoiceSettings;
import dev.homelab.inbox.work.WorkingSessions;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The door for kitt (H-018). kitt's adapter calls the inbox on loopback with the header {@code X-Homelab-Client: kitt};
 * {@link KittIdentity} decides whether that call is really kitt acting for Chris, and a request that fails is refused with
 * 403 before anything is read from its body. The answers are in one {@link DoorArea} per subject; each asks
 * {@link KittAccess} what kitt may do. What the rest of the box wires in later is attached here and handed to its area.
 */
public class KittDoor {

    private static final Logger LOG = LoggerFactory.getLogger(KittDoor.class);

    private final KittIdentity identity;
    private final KittAccess access;
    private final JsonMapper json;
    private final KittEntries entries;
    private final KittQuestions questions;
    private final StatusRoutes status;
    private final ConversationRoutes conversation;
    private final WorkRoutes work;
    private final IdeaRoutes ideas;
    private final LogRoutes logs;
    private final JobRoutes jobs;
    private final SessionRoutes sessions;
    private final MealRoutes meals;
    private final AnnounceRoutes announcements;
    private final OwnRoutes own;
    /** Every call kitt may make that answers JSON; the streams are {@link KittStreams#PATHS}, voice is {@link VoiceDoor}. */
    private final List<Route<Call.Handler>> routes;
    private volatile KittStreams streams;

    /** {@code home} is the H-019 home service; without it the {@code /api/home/*} routes are not answered. */
    public KittDoor(KittIdentity identity, KittAccess access, DoorTalk talk, DoorBox box, HomeService home, JsonMapper json) {
        this.identity = identity;
        this.access = access;
        this.json = json;
        entries = new KittEntries(talk.chat()::gate);
        questions = new KittQuestions(talk, box.search());
        status = new StatusRoutes(access, talk.conversation(), box.health());
        conversation = new ConversationRoutes(access, talk, entries, questions);
        work = new WorkRoutes(access, talk);
        ideas = new IdeaRoutes(access);
        logs = new LogRoutes(access, box);
        jobs = new JobRoutes(access, talk, box.jobs(), box.cards());
        sessions = new SessionRoutes(access);
        meals = new MealRoutes(access, talk.chat());
        announcements = new AnnounceRoutes(access, talk.chat());
        own = new OwnRoutes(access);
        routes = Stream.of(status, conversation, work, ideas, logs,
                        new ApprovalRoutes(access, talk.chat(), box.tasks(), box.briefs()), jobs, sessions, meals,
                        announcements, own, new HomeRoutes(home))
                .flatMap(area -> area.routes().stream()).toList();
    }

    // --- a call -------------------------------------------------------------------------------------------------------

    /** Why this is not kitt acting for Chris, or null when it is; also asked for the streams and the voice routes. */
    public String identify(Req req) {
        return identity.refusal(req);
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
            sessions.auditRefused(req);
            return Optional.of(Result.error(403, "refused: " + why));
        }
        Result tooLarge = Req.refusedBody(req.body());
        if (tooLarge != null) {
            return Optional.of(tooLarge);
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
        byte[] bytes = raw == null ? new byte[0] : raw;
        if (new String(bytes, StandardCharsets.UTF_8).isBlank()) {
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

    List<Route<Call.Handler>> routes() {
        return routes;
    }

    /** (status, body) for one of kitt's calls, or null when the path is not one of them. */
    Result route(String method, String path, Map<String, String> query, JsonNode body) {
        for (Route<Call.Handler> r : routes) {
            Optional<List<String>> parts = r.match(method, path);
            if (parts.isPresent()) {
                return r.handler().answer(new Call(method, path, parts.get(), query, body));
            }
        }
        return null;
    }

    // --- what the streams, the voice routes and the box's own parts ask --------------------------------------------------

    public Map<String, Object> permissions() {
        return access.permissions();
    }

    /** Null when kitt may do this; otherwise the refusal to return. */
    Result need(String action) {
        return access.need(action);
    }

    Result clientState() {
        return status.client();
    }

    Map<String, Object> entry(Map<String, Object> e) {
        return entries.of(e);
    }

    Result readConversation(long after) {
        return conversation.read(after);
    }

    Result send(String kind, String text) {
        return send(kind, text, null);
    }

    Result send(String kind, String text, String tab) {
        return conversation.send(kind, text, tab);
    }

    public void answerQuestion(String question) {
        answerQuestion(question, null);
    }

    /** {@code tab} is the kitt tab the question was typed in: its answer is spoken there when voice is on (H-037). */
    public void answerQuestion(String question, String tab) {
        questions.answer(question, tab);
    }

    Map<String, Object> working() {
        return work.working();
    }

    Map<String, Object> idea() {
        return ideas.state();
    }

    Result mergeDecide(long id, boolean confirm) {
        return work.decide(id, confirm);
    }

    Result logsList() {
        return logs.list();
    }

    Result readLogChunk(String key, long start) {
        return logs.chunk(key, start);
    }

    Result jobsList() {
        return jobs.list();
    }

    Result sessionsList() {
        return sessions.list();
    }

    Sessions sessionsOrNull() {
        return sessions.sessionsOrNull();
    }

    KittStreams streams() {
        return streams;
    }

    // --- wired once both sides exist ------------------------------------------------------------------------------------

    void attach(KittStreams s) {
        this.streams = s;
        status.attach(s);
    }

    void attachVoice(VoiceSettings voice) {
        status.attach(voice);
    }

    /**
     * Claude's answer to a typed question, used while the switch "Kitt uses Claude" ({@code kitt_claude}) is on, read per
     * question. When Claude gives no answer the private search answers anyway.
     */
    public void answerWith(BiFunction<String, Runnable, String> claude) {
        questions.answerWith(claude);
    }

    /** Speaks the answer to a question typed in a kitt tab, in that tab only (H-037). */
    public void attachTypedSpeech(BiConsumer<String, String> speak) {
        questions.speakWith(speak);
    }

    /** The continued conversation (H-037). */
    public void attachSessions(ConversationSessions s) {
        conversation.attach(s);
        status.attach(s);
    }

    /** The Claude sessions on the box (H-040). */
    public void attachSessions(Sessions s) {
        sessions.attach(s);
    }

    public void attachControl(SessionControl c) {
        sessions.attach(c);
    }

    public void attachWork(WorkingSessions w) {
        work.attach(w);
        w.onChange(() -> {
            KittStreams k = streams;
            if (k != null) {
                k.workChanged();  // kitt's chat stream pushes the new state (H-041); no client polls GET /api/work
            }
        });
    }

    void workState(Supplier<Map<String, Object>> source) {
        work.stateFrom(source);
    }

    public void attachIdeaControl(IdeaControl c) {
        ideas.attach(c);
        c.onChange(() -> {
            KittStreams k = streams;
            if (k != null) {
                k.ideaChanged();  // pushed on kitt's chat stream; no client polls GET /api/idea
            }
        });
    }

    public void attachStock(Stock s) {
        meals.attach(s);
    }

    public void attachMeals(DishMarks m) {
        meals.attach(m);
    }

    public void attachPlan(PlanFlow p) {
        meals.attach(p);
    }

    public void attachAnnouncer(Announcer a) {
        announcements.attach(a);
    }

    public void attachOwn(OwnService o) {
        own.attach(o);
    }
}
