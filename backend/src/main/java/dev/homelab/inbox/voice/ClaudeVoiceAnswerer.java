package dev.homelab.inbox.voice;

import dev.homelab.inbox.announce.Persona;
import dev.homelab.inbox.conversation.ConversationSessions;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.door.ChatActions;
import dev.homelab.inbox.door.Ports.Health;
import dev.homelab.inbox.door.Ports.Search;
import dev.homelab.inbox.voice.LookupRun.Via;
import dev.homelab.inbox.work.WorkingSessions;
import java.time.Clock;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Claude answers every spoken request that is not a home command, status and approvals included (H-033). Claude runs
 * without tools, the way the router does ({@link RouteClaude}), so what it may use is what the prompt holds: the
 * monitor's checks (the box's status), what runs and waits (tasks, draft briefs waiting for approval) and the private
 * search's answer to the question ({@link BoxNotes}). Only the transcript and that text leave for Claude; the audio never
 * reaches this class. Claude changes nothing: approving is done by {@link VoiceTurns}, never by a model's words.
 * <p>
 * The quick answer decides the route: its own words, a lookup ({@link LookupRun}) or an idea run ({@link IdeaRoute}).
 */
public class ClaudeVoiceAnswerer implements VoiceAnswerer {

    private static final Logger LOG = LoggerFactory.getLogger(ClaudeVoiceAnswerer.class);

    /** The rules of an answer. {@code bin/homelab-voice-bench} reads this text from this file, to measure the same prompt. */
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

    private final IntentRouter router = new IntentRouter();
    private final QuickClaude claude;
    private final BoxNotes boxNotes;
    private final AnswerPrompts prompts;
    private final LookupRun lookups;
    private final IdeaRoute ideas;

    public ClaudeVoiceAnswerer(RouteClaude claude, Health health, ChatActions chat, Search search) {
        this(claude, health, chat, search, () -> "en");
    }

    /** {@code language} gives {@code en} or {@code nl} on every answer: kitt's language picker (see {@link Persona}). */
    public ClaudeVoiceAnswerer(RouteClaude claude, Health health, ChatActions chat, Search search, Supplier<String> language) {
        this(claude, health, chat, search, language, () -> true);
    }

    /** {@code mayAct}: the switch "Kitt's lookup may act" ({@code kitt_assist_acts}), read per lookup; off gives the run read-only tools. */
    public ClaudeVoiceAnswerer(RouteClaude claude, Health health, ChatActions chat, Search search, Supplier<String> language,
                               BooleanSupplier mayAct) {
        this(claude, health, chat, search, language, mayAct, null);
    }

    /**
     * {@code sessions}: the box's one shared conversation. The quick answer gets every message of it so far, from kitt and
     * Discord, and the lookup run resumes the conversation's own Claude session (docs/conversation.md).
     */
    public ClaudeVoiceAnswerer(RouteClaude claude, Health health, ChatActions chat, Search search, Supplier<String> language,
                               BooleanSupplier mayAct, ConversationSessions sessions) {
        this(claude, health, chat, search, language, mayAct, sessions, q -> "");
    }

    /** {@code earlierConversations}: gives the summaries of ended conversations that fit a question (none for most); one about them is answered from them, and the answer says so. */
    public ClaudeVoiceAnswerer(RouteClaude claude, Health health, ChatActions chat, Search search, Supplier<String> language,
                               BooleanSupplier mayAct, ConversationSessions sessions,
                               Function<String, String> earlierConversations) {
        TalkSoFar talk = new TalkSoFar(sessions);
        this.claude = new QuickClaude(claude);
        this.boxNotes = new BoxNotes(health, chat, search);
        this.prompts = new AnswerPrompts(language, talk, earlierConversations);
        this.lookups = new LookupRun(claude, prompts, boxNotes, sessions, mayAct);
        this.ideas = new IdeaRoute(router, this.claude, talk);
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
     * The quick answer (Haiku, the notes); when it says {@link IntentRouter#LOOKUP}, {@code lookingUp} runs (kitt shows or
     * says "Looking it up") and the lookup run answers. Null when no answer could be made at all.
     */
    public String answer(String transcript, Runnable lookingUp, boolean spoken) {
        return answer(transcript, lookingUp, spoken, Via.WORK);
    }

    /**
     * Discord's questions (H-016, H-041): the quick answer, and a lookup in the conversation's working session. Discord has
     * no interrupt and never goes into a busy run: while the session works, its message waits and is answered after that run
     * ({@link WorkingSessions#QUEUED}). When it is handed to the session the result is {@link WorkingSessions#HANDED} (or
     * {@code QUEUED}): the answer is stored in the conversation when it comes and Discord's relay delivers it. Without a
     * working session (shadow) the lookup is a one-off run.
     */
    public String answerDiscord(String transcript, Runnable lookingUp) {
        return answer(transcript, lookingUp, false, lookups.hasWork() ? Via.WORK_QUEUED : Via.ONE_OFF);
    }

    /**
     * With {@code via} the working session (H-041) the result of a lookup is {@link WorkingSessions#HANDED}: its answer
     * is stored in the conversation when it comes. A message that arrives while the session is busy or paused skips the quick
     * answer and goes straight into it.
     */
    private String answer(String transcript, Runnable lookingUp, boolean spoken, Via via) {
        String resumed = ideas.answerAsked(transcript);
        if (resumed != null) {
            return resumed;
        }
        String handed = lookups.intoBusyWork(transcript, spoken, via);
        if (handed != null) {
            return handed;
        }
        String notes = boxNotes.about(transcript);
        String prompt = prompts.quick(transcript, router.routeHints(transcript), notes);
        long id = claude.nextId();
        String text = claude.ask(id, "answer", system(), prompt);
        IntentRouter.Route route = router.decide(transcript, text).route();
        if (route == IntentRouter.Route.IDEA) {
            return idea(transcript, lookingUp, spoken, notes);
        }
        if (text == null) {
            return null;  // the trigger words still start an idea run when the model cannot be asked, nothing else does
        }
        return route == IntentRouter.Route.LOOKUP ? lookups.run(id, transcript, notes, lookingUp, spoken, via) : text;
    }

    /** Without the idea runner wired (shadow, tests) the question goes to the lookup run, as an open question did before. */
    private String idea(String transcript, Runnable lookingUp, boolean spoken, String notes) {
        if (ideas.attached()) {
            return ideas.start(transcript);
        }
        LOG.info("kitt route: idea run, no runner wired");
        return lookups.run(claude.nextId(), transcript, notes, lookingUp, spoken, Via.ONE_OFF);
    }

    /**
     * A short spoken version of a long answer (H-037): at most 3 sentences, in kitt's character and the picker's language,
     * keeping the facts. Null when Claude gives none; the full answer stays on the screen either way.
     */
    @Override
    public String shorten(String text) {
        String shorter = claude.ask(claude.nextId(), "shorten", prompts.shortenSystem(), text);
        return shorter == null ? null : ConversationStore.scrub(shorter);
    }

    /** kitt's character and the language of the picker, then the rules of an answer. */
    public String system() {
        return prompts.system();
    }

    /** The idea runs behind the idea route (H-038); without them an idea question is a lookup. */
    public void attachIdeaRuns(IdeaRuns runs) {
        ideas.attach(runs);
    }

    /** Tests: the clock that times out kitt's "which project?". */
    public void useClock(Clock c) {
        ideas.useClock(c);
    }

    /** The working session (H-041); without it lookups are one-off runs. */
    public void attachWork(WorkingSessions w) {
        lookups.attachWork(w);
    }

    /** The switch "Kitt may run work" ({@code kitt_run_work}), read per message: it gates tasks and subagents (H-041). */
    public void runWorkSwitch(BooleanSupplier s) {
        prompts.runWorkSwitch(s);
    }
}
