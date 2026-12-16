package dev.homelab.inbox.voice;

import dev.homelab.inbox.announce.Persona;
import dev.homelab.inbox.conversation.ConversationSessions;
import dev.homelab.inbox.conversation.ConversationSessions.LookupSession;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.door.ChatActions;
import dev.homelab.inbox.door.Ports.Health;
import dev.homelab.inbox.door.Ports.Search;
import dev.homelab.inbox.door.Result;
import dev.homelab.inbox.work.WorkingSessions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Claude answers every spoken request that is not a home command, status and approvals included (H-033). Claude runs
 * without tools, the way the router does ({@link RouteClaude}), so what it may use is what this class puts in the
 * prompt: the monitor's checks (the box's status), what runs and waits (tasks, draft briefs waiting for approval) and
 * the private search's answer to the question. Only the transcript and that text leave for Claude; the audio never
 * reaches this class. Claude changes nothing: approving is done by {@link VoiceTurns}, never by a model's words.
 * <p>
 * The runner reads its prompt from {@code share/r<id>}; the ids of voice turns count up from {@link #FIRST_ID}, far above
 * the task numbers, so they do not meet a router run's folder.
 */
public class ClaudeVoiceAnswerer implements VoiceAnswerer {

    static final int FIRST_ID = 900_000;
    private static final int ID_SPAN = 99_999;
    private static final Logger LOG = LoggerFactory.getLogger(ClaudeVoiceAnswerer.class);

    static final String SYSTEM = """
            You are kitt, the voice of Chris's homelab box. Your answer is read out loud, so write plain spoken sentences:
            one to five short sentences, no markdown, no lists, no links, no code. Answer from the box notes below the
            question. When the notes do not hold what the answer needs (logs, a PR, a file, a deploy, usage, anything
            not in them), or Chris asks you to do, change, check, fix, run, restart or merge something, answer with
            exactly LOOKUP and nothing else: a run with tools on the box then takes over and answers. Never say you
            cannot check or have no access; answer LOOKUP instead. If Chris is telling you to approve a brief (an
            order like "approve H-033", not a question about approving), answer with exactly APPROVE and the brief's id,
            for example APPROVE H-033, and nothing else: the box then reads the brief back and asks him to say yes. A
            question about approving ("should I approve H-033?", "what is waiting for approval?") is answered in words.
            When Chris asks an open, creative or research question (new ideas, "what could we build", "what do other
            assistants have", "how could you improve"), answer with exactly IDEA and nothing else. Factual questions about
            the box, and orders to act, are never IDEA. Hints from fixed word patterns may follow the question; they can be
            wrong ("don't brainstorm, just tell me ..."), so decide from the whole message. When the conversation so far holds the result of an idea run
            (marked "idea run result") and Chris asks about it ("tell me more about the second one"), answer from that
            result in words; that is never IDEA or LOOKUP.
            Questions that only mention lights or briefs are just questions: answer them, do not act.
            When Chris asks about something said in an earlier, ended conversation ("what did we decide about the voice?"),
            answer from the summaries of earlier conversations below the notes and say it comes from an earlier
            conversation; if they do not have it, say so.
            """;

    /** Haiku's answer when the notes are not enough: the lookup run ({@link RouteClaude#assist}) takes over. */
    static final String LOOKUP = "LOOKUP";
    static final String LOOKING_UP = "Looking it up…";
    private final IntentRouter router = new IntentRouter();
    /** The route of the last message that took the idea route (H-038), for tests. */
    private volatile IntentRouter.Decision lastDecision;
    private volatile IdeaRuns ideas;
    /** How long kitt waits for the answer to "which project?" before a message is a new question again. */
    static final java.time.Duration ASK_WINDOW = java.time.Duration.ofMinutes(10);
    /** An idea question waiting for Chris to say which project it is for; null when kitt asked nothing. */
    private record AskedProject(String question, String offered, java.time.Instant at) { }
    private volatile AskedProject asked;
    private volatile java.time.Clock clock = java.time.Clock.systemUTC();

    private final Supplier<String> language;
    private final RouteClaude claude;
    private final Health health;
    private final ChatActions chat;
    private final Search search;
    private final AtomicInteger next = new AtomicInteger();
    private final java.util.function.BooleanSupplier mayAct;
    /** The continued conversation (H-037); null gives every question a fresh ask, as before. */
    private final ConversationSessions sessions;
    /** The summaries of ended conversations (H-037) that fit a question, as a prompt block; empty when none do. */
    private final java.util.function.Function<String, String> earlierConversations;

    public ClaudeVoiceAnswerer(RouteClaude claude, Health health, ChatActions chat, Search search) {
        this(claude, health, chat, search, () -> "en");
    }

    /** {@code language} gives {@code en} or {@code nl} on every answer: kitt's language picker (see {@link Persona}). */
    public ClaudeVoiceAnswerer(RouteClaude claude, Health health, ChatActions chat, Search search, Supplier<String> language) {
        this(claude, health, chat, search, language, () -> true);
    }

    /** {@code mayAct}: the switch "Kitt's lookup may act" ({@code kitt_assist_acts}), read per lookup; off gives the run read-only tools. */
    public ClaudeVoiceAnswerer(RouteClaude claude, Health health, ChatActions chat, Search search, Supplier<String> language,
                               java.util.function.BooleanSupplier mayAct) {
        this(claude, health, chat, search, language, mayAct, null);
    }

    /**
     * {@code sessions}: the box's one shared conversation. The quick answer gets every message of it so far, from kitt and
     * Discord, and the lookup run resumes the conversation's own Claude session (docs/conversation.md).
     */
    public ClaudeVoiceAnswerer(RouteClaude claude, Health health, ChatActions chat, Search search, Supplier<String> language,
                               java.util.function.BooleanSupplier mayAct, ConversationSessions sessions) {
        this(claude, health, chat, search, language, mayAct, sessions, q -> "");
    }

    /** {@code earlierConversations}: gives the summaries of ended conversations that fit a question (none for most); one about them is answered from them, and the answer says so. */
    public ClaudeVoiceAnswerer(RouteClaude claude, Health health, ChatActions chat, Search search, Supplier<String> language,
                               java.util.function.BooleanSupplier mayAct, ConversationSessions sessions,
                               java.util.function.Function<String, String> earlierConversations) {
        this.earlierConversations = earlierConversations;
        this.sessions = sessions;
        this.mayAct = mayAct;
        this.language = language;
        this.claude = claude;
        this.health = health;
        this.chat = chat;
        this.search = search;
    }

    @Override
    public String answer(String transcript) {
        return answer(transcript, () -> { }, true);
    }

    @Override
    public String answer(String transcript, Runnable lookingUp) {
        return answer(transcript, lookingUp, true);
    }

    /**
     * The quick answer (Haiku, the notes below); when Haiku says {@link #LOOKUP}, {@code lookingUp} runs (kitt shows or
     * says "Looking it up") and the lookup run answers. Null when no answer could be made at all.
     */
    public String answer(String transcript, Runnable lookingUp, boolean spoken) {
        return answer(transcript, lookingUp, spoken, Via.WORK);
    }

    /** Where a lookup goes: a one-off run, the working session, or the working session behind a busy run (Discord). */
    private enum Via { ONE_OFF, WORK, WORK_QUEUED }

    /**
     * Discord's questions (H-016, H-041): the quick answer, and a lookup in the conversation's working session. Discord has
     * no interrupt and never goes into a busy run: while the session works, its message waits and is answered after that run
     * ({@link WorkingSessions#QUEUED}). When it is handed to the session the result is {@link WorkingSessions#HANDED} (or
     * {@code QUEUED}): the answer is stored in the conversation when it comes and Discord's relay delivers it. Without a
     * working session (shadow) the lookup is a one-off run.
     */
    public String answerDiscord(String transcript, Runnable lookingUp) {
        return answer(transcript, lookingUp, false, work == null ? Via.ONE_OFF : Via.WORK_QUEUED);
    }

    /**
     * {@code viaWork}: a lookup goes into the conversation's working session (H-041) and the result is
     * {@link WorkingSessions#HANDED}: its answer is stored in the conversation when it comes. A message that arrives while
     * the session is busy or paused skips the quick answer and goes straight into it.
     */
    private String answer(String transcript, Runnable lookingUp, boolean spoken, Via via) {
        String resumed = answerAsked(transcript);
        if (resumed != null) {
            return resumed;
        }
        WorkingSessions w = work;
        if (via != Via.ONE_OFF && w != null && sessions != null && w.engaged()) {
            return toWork(w, transcript, null, spoken, via);
        }
        String notes = notes(transcript);
        String earlier = sessions == null ? "" : transcript(talk(0), transcript);
        String prompt = (earlier.isEmpty() ? "" : "Conversation so far (every message since it started, from kitt and Discord;"
                + " Chris's question below may only make sense with it):\n" + earlier + "\n")
                + "Chris asked: " + transcript + "\n" + hints(router.routeHints(transcript))
                + "\nBox notes:\n" + notes + earlier(transcript);
        long id = FIRST_ID + Math.floorMod(next.getAndIncrement(), ID_SPAN);
        RouteAnswer a;
        try {
            a = claude.answer(id, system(), prompt);  // ANSWER_MODEL (Haiku): quick
        } catch (RuntimeException e) {
            LOG.warn("kitt answer {}: the Claude call failed: {}", id, e.toString());
            a = null;
        }
        if (a == null || a.error() || a.text() == null || a.text().isBlank()) {
            LOG.warn("kitt answer {}: Claude gave no answer ({})", id, a == null ? "null" : a.stderr());
            // Fallback: the trigger words still start an idea run when the model cannot be asked.
            return router.decide(transcript, null).route() == IntentRouter.Route.IDEA
                    ? idea(transcript, lookingUp, spoken, notes) : null;
        }
        String text = a.text().strip();
        IntentRouter.Decision d = router.decide(transcript, text);
        return switch (d.route()) {
            case QUICK -> text;
            case LOOKUP -> lookUp(id, transcript, notes, lookingUp, spoken, via);
            case IDEA -> idea(transcript, lookingUp, spoken, notes);
        };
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
     * The idea route (H-038): the run starts in the background and the answer is what kitt says at once (idea mode, for
     * which project and about how long), or why none started (one runs already, the usage limit). A project named in
     * the question is certain; otherwise kitt guesses which project is meant, and when it is not sure it asks first and
     * starts the run with the answer ({@link #answerAsked}). Without the runner wired (shadow, tests) the question goes
     * to the lookup run as an open question did before.
     */
    private String idea(String transcript, Runnable lookingUp, boolean spoken, String notes) {
        IdeaRuns runs = ideas;
        if (runs == null) {
            lastDecision = new IntentRouter.Decision(IntentRouter.Route.IDEA, router.project(transcript));
            long id = FIRST_ID + Math.floorMod(next.getAndIncrement(), ID_SPAN);
            LOG.info("kitt route: idea run, no runner wired");
            return lookUp(id, transcript, notes == null ? notes(transcript) : notes, lookingUp, spoken);
        }
        if (runs.running() != null) {
            return runs.start(transcript, null, conversationId()).say(); // one at a time: says one is working, starts nothing
        }
        IntentRouter.Guess g = guessProject(runs, transcript, null, router.projectHints(transcript));
        if (!g.understood()) {
            // Fallback when the model cannot say: the project the words name, else none. Said as kitt's reading.
            return startIdea(runs, transcript, router.project(transcript), true);
        }
        if (!g.sure()) {
            asked = new AskedProject(transcript, g.project(), clock.instant());
            LOG.info("kitt route: idea run, asking which project (best guess {})", g.project());
            return askWhichProject(g.project());
        }
        // Plainly named and the model agrees: no need to say it is a reading.
        return startIdea(runs, transcript, g.project(), !java.util.Objects.equals(g.project(), router.project(transcript)));
    }

    /** Starts the run; a guessed project is said, so Chris can stop it when kitt guessed wrong. */
    private String startIdea(IdeaRuns runs, String question, String project, boolean guessed) {
        lastDecision = new IntentRouter.Decision(IntentRouter.Route.IDEA, project);
        LOG.info("kitt route: idea run (project {}{})", project, guessed ? ", guessed" : "");
        IdeaRuns.Started s = runs.start(question, project, conversationId());
        if (!s.started()) {
            return s.say();
        }
        String which = project == null ? "These will be ideas outside your current projects" : "These will be ideas for " + project;
        return which + (guessed ? " (my reading; if you meant something else, stop the run and tell me). " : ". ") + s.say();
    }

    static String askWhichProject(String offered) {
        String guess = offered == null ? "something new, outside your current projects" : offered;
        return "Before I go into idea mode: are these ideas for " + guess + "? Name a project, or say \"something new\" "
                + "for ideas outside your current projects.";
    }

    /**
     * Chris's answer to "which project?": starts the run that waited for it. Null when kitt asked nothing, when the
     * question is older than {@link #ASK_WINDOW}, or when the answer does not tell (then the message is a new question
     * and the asked one is dropped).
     */
    private String answerAsked(String reply) {
        AskedProject a = asked;
        IdeaRuns runs = ideas;
        if (a == null || runs == null) {
            return null;
        }
        asked = null;
        if (a.at().plus(ASK_WINDOW).isBefore(clock.instant())) {
            return null;
        }
        IntentRouter.Guess g = guessProject(runs, a.question(), "Kitt asked: " + askWhichProject(a.offered())
                + "\nChris answered: " + reply, router.answerHints(reply, a.offered()));
        if (!g.understood()) {
            g = router.answerTo(reply, a.offered()); // fallback when the model cannot say
            if (g == null) {
                LOG.info("kitt route: the answer to \"which project?\" could not be read; treating it as a new message");
                return null;
            }
        } else if (!g.sure()) {
            LOG.info("kitt route: the answer to \"which project?\" did not tell; treating it as a new message");
            return null;
        }
        return startIdea(runs, a.question() + "\n\n(Kitt asked which project this is for. Chris answered: " + reply + ")",
                g.project(), false);
    }

    /** Which project an idea question is for, guessed by the quick model from the question, the conversation and the projects. */
    private IntentRouter.Guess guessProject(IdeaRuns runs, String question, String followUp, List<String> hints) {
        StringBuilder b = new StringBuilder("Current projects:\n");
        java.util.Map<String, String> described;
        try {
            described = runs.context().described();
        } catch (RuntimeException e) {
            described = java.util.Map.of();
        }
        for (String p : router.projects()) {
            String d = described.get(p);
            b.append("- ").append(p).append(d == null || d.isBlank() ? "" : ": " + d.strip()).append('\n');
        }
        String earlier = sessions == null ? "" : transcript(recent(talk(0)), question);
        if (!earlier.isEmpty()) {
            b.append("\nThe conversation just before (newest last):\n").append(earlier);
        }
        b.append("\nChris asked: ").append(question).append('\n');
        if (followUp != null) {
            b.append(followUp).append('\n');
        }
        b.append(hints(hints));
        long id = FIRST_ID + Math.floorMod(next.getAndIncrement(), ID_SPAN);
        try {
            RouteAnswer a = claude.answer(id, IntentRouter.PROJECT_SYSTEM, b.toString());
            IntentRouter.Guess g = a == null || a.error() ? IntentRouter.Guess.NOT_UNDERSTOOD : router.guess(a.text());
            if (!g.understood()) {
                LOG.warn("kitt idea {}: the project guess gave no usable answer ({})", id, a == null ? "null" : firstLine(String.valueOf(a.text())));
            }
            return g;
        } catch (RuntimeException e) {
            LOG.warn("kitt idea {}: the project guess failed: {}", id, e.toString());
            return IntentRouter.Guess.NOT_UNDERSTOOD;
        }
    }

    /** The last few messages, each cut short: enough to tell what "that" refers to. */
    private static List<Map<String, Object>> recent(List<Map<String, Object>> all) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> e : all.subList(Math.max(0, all.size() - 12), all.size())) {
            Map<String, Object> c = new java.util.HashMap<>(e);
            String t = String.valueOf(e.get("text"));
            c.put("text", t.length() > 400 ? t.substring(0, 400) + "\u2026" : t);
            out.add(c);
        }
        return out;
    }

    /** Tests: the clock that times out kitt's "which project?". */
    public void useClock(java.time.Clock c) {
        this.clock = c;
    }

    /** The idea runs behind the idea route (H-038); without them an idea question is a lookup. */
    public void attachIdeaRuns(IdeaRuns runs) {
        this.ideas = runs;
    }

    /** The route chosen for the last message that took the idea route; null before one did. */
    IntentRouter.Decision lastDecision() {
        return lastDecision;
    }

    /**
     * A short spoken version of a long answer (H-037): at most 3 sentences, in kitt's character and the picker's language,
     * keeping the facts. Null when Claude gives none; the full answer stays on the screen either way.
     */
    @Override
    public String shorten(String text) {
        String lang;
        try {
            lang = language.get();
        } catch (RuntimeException e) {
            lang = "en";
        }
        String system = Persona.rules("nl".equals(lang) ? "nl" : "en")
                + "Shorten the answer below for speaking: at most three short sentences, plain spoken text, no markdown, "
                + "lists, links or code. Keep what matters most (names, ids, what failed). Answer with the short version "
                + "only. The full text stays on screen, so you may end by saying the rest is on the screen.\n";
        long id = FIRST_ID + Math.floorMod(next.getAndIncrement(), ID_SPAN);
        try {
            RouteAnswer a = claude.answer(id, system, text);
            return a == null || a.error() || a.text() == null || a.text().isBlank()
                    ? null : ConversationStore.scrub(a.text().strip());
        } catch (RuntimeException e) {
            LOG.warn("kitt shorten {}: the Claude call failed: {}", id, e.toString());
            return null;
        }
    }

    /** The id of the box conversation an idea run belongs to, for its record; null without conversation sessions. */
    private String conversationId() {
        return sessions == null ? null : String.valueOf(sessions.currentId());
    }

    private String lookUp(long id, String transcript, String notes, Runnable lookingUp, boolean spoken) {
        return lookUp(id, transcript, notes, lookingUp, spoken, Via.ONE_OFF);
    }

    private String lookUp(long id, String transcript, String notes, Runnable lookingUp, boolean spoken, Via via) {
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
            r = sessions == null ? claude.assist(id, assistPrompt(transcript, notes, spoken, act), act)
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
        return dev.homelab.inbox.conversation.ConversationStore.scrub(r.text().strip());
    }

    /** The working session (H-041); null: lookups are one-off runs. */
    private volatile WorkingSessions work;

    public void attachWork(WorkingSessions w) {
        this.work = w;
    }

    private volatile java.util.function.BooleanSupplier mayRunWork = () -> true;

    /** The switch "Kitt may run work" ({@code kitt_run_work}), read per message: it gates tasks and subagents (H-041). */
    public void runWorkSwitch(java.util.function.BooleanSupplier s) {
        this.mayRunWork = s;
    }

    /** How the session hands work off and what it may merge (H-041); the same words go into every prompt of a working session. */
    String delegationRules() {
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

    /** The message goes into the working session: {@link WorkingSessions#HANDED}, or the sentence that says why not (paused). */
    private String toWork(WorkingSessions w, String transcript, String notes, boolean spoken, Via via) {
        boolean act = mayAct.getAsBoolean();
        WorkingSessions.Prompter prompter = s -> assistPrompt(transcript, notes != null ? notes : notes(transcript), spoken, act, s);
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
            LookupSession once = new LookupSession(java.util.UUID.randomUUID().toString(), false, 0, s.conversation());
            return claude.assist(id, assistPrompt(transcript, notes, spoken, act, once), act);
        }
        long told = sessions.lastId();
        RouteAnswer r = claude.assist(id, assistPrompt(transcript, notes, spoken, act, s), act, s.session(), s.resume(),
                String.valueOf(s.conversation()));
        if (s.resume() && r != null && r.error() && lost(r)) {
            LOG.warn("kitt lookup {}: the Claude session {} could not be resumed, starting a new one", id, s.session());
            s = sessions.lookupLost(s.session());
            r = claude.assist(id, assistPrompt(transcript, notes, spoken, act, s), act, s.session(), false,
                    String.valueOf(s.conversation()));
        }
        if (r != null && !r.error()) {
            sessions.lookupDone(s.session(), told);
        }
        return r;
    }

    /** The conversation's messages after entry {@code since}; none when the store cannot be read (the question is answered without them). */
    private List<Map<String, Object>> talk(long since) {
        try {
            return sessions.talkSince(since);
        } catch (RuntimeException e) {
            LOG.warn("kitt: the conversation so far could not be read: {}", e.toString());
            return List.of();
        }
    }

    private static boolean lost(RouteAnswer r) {
        String said = (r.stderr() == null ? "" : r.stderr()) + " " + (r.text() == null ? "" : r.text());
        return said.contains("No conversation found");
    }

    /** What the lookup run gets: the question, how to answer, and the notes the quick answer already had. */
    String assistPrompt(String transcript, String notes, boolean spoken, boolean act) {
        return assistPrompt(transcript, notes, spoken, act, null);
    }

    /** With a session: the messages it has not seen yet go first (all of them in a new session), then the question. */
    String assistPrompt(String transcript, String notes, boolean spoken, boolean act, LookupSession session) {
        String earlier = session == null ? "" : transcript(talk(session.seen()), transcript);
        String lang;
        try {
            lang = language.get();
        } catch (RuntimeException e) {
            lang = "en";
        }
        return Persona.rules("nl".equals(lang) ? "nl" : "en") + "\n"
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

    /**
     * The messages as lines, oldest first and none cut, without the question being asked now (the last entry when it
     * is Chris's and says the same). Empty when nothing was said before it.
     */
    static String transcript(List<Map<String, Object>> entries, String asking) {
        List<Map<String, Object>> said = new ArrayList<>(entries);
        if (!said.isEmpty()) {
            Map<String, Object> last = said.get(said.size() - 1);
            if ("chris".equals(last.get("author"))
                    && ConversationStore.scrub(asking).strip().equals(String.valueOf(last.get("text")).strip())) {
                said.remove(said.size() - 1);
            }
        }
        StringBuilder b = new StringBuilder();
        for (Map<String, Object> e : said) {
            String who = "chris".equals(e.get("author")) ? "Chris (" + e.get("client") + ")" : "Kitt";
            if (isIdeaResult(e)) {
                who = "Kitt (idea run result)";
            }
            b.append(who).append(": ").append(String.valueOf(e.get("text")).strip()).append('\n');
        }
        return b.toString();
    }

    /** The entry {@code IdeaDelivery} wrote: the full result of an idea run. */
    public static boolean isIdeaResult(Map<String, Object> e) {
        return String.valueOf(e.get("ref")).startsWith("idea:");
    }

    private static String firstLine(String s) {
        String t = s.strip();
        int nl = t.indexOf('\n');
        t = nl < 0 ? t : t.substring(0, nl);
        return t.length() > 200 ? t.substring(0, 200) + "\u2026" : t;
    }

    /** kitt's character and the language of the picker, then the rules of an answer. */
    public String system() {
        String lang;
        try {
            lang = language.get();
        } catch (RuntimeException e) {
            lang = "en";
        }
        return Persona.rules("nl".equals(lang) ? "nl" : "en") + SYSTEM;
    }

    /** The box's status, what is running or waiting, the drafts to approve and the private search; each part may be missing. */
    String notes(String question) {
        StringBuilder b = new StringBuilder();
        try {
            List<String> lines = new ArrayList<>();
            new TreeMap<>(health.checks()).forEach((n, c) -> lines.add(n + ": " + c.get("status") + " " + c.get("text")));
            b.append("Health checks:\n").append(lines.isEmpty() ? "none available\n" : String.join("\n", lines) + "\n");
        } catch (RuntimeException e) {
            b.append("Health checks: not available\n");
        }
        b.append("Running, queued and waiting tasks:\n").append(list(chat.tasksState("kitt"), "tasks", "id", "status", "what"));
        b.append("Draft briefs waiting for Chris to approve:\n").append(list(chat.drafts("kitt"), "briefs", "id", "title"));
        b.append(searchNotes(question));
        return b.toString();
    }

    /** The quick ranked search (about 2 s); where there is none (tests, shadow), the search's own answer as before. */
    private String searchNotes(String question) {
        if (search == null) {
            return "Private search: not available\n";
        }
        try {
            Result f = search.find(question);
            if (f.status() == 200) {
                if (!(f.get("results") instanceof List<?> hits) || hits.isEmpty()) {
                    return "Private search found nothing relevant.\n";
                }
                StringBuilder b = new StringBuilder("Private search (best matches, newest facts win; the repo wins over notes):\n");
                for (Object o : hits) {
                    if (o instanceof Map<?, ?> m) {
                        b.append("- ").append(m.get("path")).append(" \u00b7 ").append(m.get("location")).append(" \u00b7 ")
                                .append(m.get("date")).append(": ")
                                .append(String.valueOf(m.get("snippet")).replace('\n', ' ')).append('\n');
                    }
                }
                return b.toString();
            }
            if (f.status() != 501) {
                return "Private search: not available (" + f.error() + ")\n";
            }
            Result r = search.ask(question);
            if (r.status() == 200 && Boolean.TRUE.equals(r.get("found"))) {
                return "Private search says: " + r.get("answer") + "\n";
            }
            return "Private search found nothing relevant.\n";
        } catch (RuntimeException e) {
            return "Private search: not available\n";
        }
    }

    private static String list(Result r, String key, String... fields) {
        if (r.status() != 200 || !(r.get(key) instanceof List<?> items) || items.isEmpty()) {
            return "none\n";
        }
        StringBuilder b = new StringBuilder();
        for (Object o : items) {
            if (o instanceof Map<?, ?> m) {
                List<String> parts = new ArrayList<>();
                for (String f : fields) {
                    parts.add(String.valueOf(m.get(f)));
                }
                b.append("- ").append(String.join(" ", parts)).append('\n');
            }
        }
        return b.toString();
    }
}
