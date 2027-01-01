package dev.homelab.inbox.voice;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The idea route (H-038): the run starts in the background and the answer is what kitt says at once (idea mode, for
 * which project and about how long), or why none started (one runs already, the usage limit). A project named in the
 * question is certain; otherwise kitt guesses which project is meant, and when it is not sure it asks first and starts
 * the run with the answer ({@link #answerAsked}).
 */
final class IdeaRoute {

    /** How long kitt waits for the answer to "which project?" before a message is a new question again. */
    private static final Duration ASK_WINDOW = Duration.ofMinutes(10);
    private static final Logger LOG = LoggerFactory.getLogger(IdeaRoute.class);

    /** An idea question waiting for Chris to say which project it is for. */
    private record AskedProject(String question, String offered, Instant at) { }

    private final IntentRouter router;
    private final QuickClaude claude;
    private final TalkSoFar talk;
    private volatile IdeaRuns ideas;
    private volatile AskedProject asked;
    private volatile Clock clock = Clock.systemUTC();

    IdeaRoute(IntentRouter router, QuickClaude claude, TalkSoFar talk) {
        this.router = router;
        this.claude = claude;
        this.talk = talk;
    }

    void attach(IdeaRuns runs) {
        this.ideas = runs;
    }

    /** Without the runner (shadow, tests) there is no idea route: an idea question is a lookup. */
    boolean attached() {
        return ideas != null;
    }

    void useClock(Clock c) {
        this.clock = c;
    }

    String start(String transcript) {
        IdeaRuns runs = ideas;
        if (runs.running() != null) {
            return runs.start(transcript, null, talk.conversationId()).say(); // one at a time: says one is working, starts nothing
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
        return startIdea(runs, transcript, g.project(), !Objects.equals(g.project(), router.project(transcript)));
    }

    /** Starts the run; a guessed project is said, so Chris can stop it when kitt guessed wrong. */
    private String startIdea(IdeaRuns runs, String question, String project, boolean guessed) {
        LOG.info("kitt route: idea run (project {}{})", project, guessed ? ", guessed" : "");
        IdeaRuns.Started s = runs.start(question, project, talk.conversationId());
        if (!s.started()) {
            return s.say();
        }
        String which = project == null ? "These will be ideas outside your current projects" : "These will be ideas for " + project;
        return which + (guessed ? " (my reading; if you meant something else, stop the run and tell me). " : ". ") + s.say();
    }

    private static String askWhichProject(String offered) {
        String guess = offered == null ? "something new, outside your current projects" : offered;
        return "Before I go into idea mode: are these ideas for " + guess + "? Name a project, or say \"something new\" "
                + "for ideas outside your current projects.";
    }

    /**
     * Chris's answer to "which project?": starts the run that waited for it. Null when kitt asked nothing, when the
     * question is older than {@link #ASK_WINDOW}, or when the answer does not tell (then the message is a new question
     * and the asked one is dropped).
     */
    String answerAsked(String reply) {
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
        Map<String, String> described;
        try {
            described = runs.context().described();
        } catch (RuntimeException e) {
            described = Map.of();
        }
        for (String p : router.projects()) {
            String d = described.get(p);
            b.append("- ").append(p).append(d == null || d.isBlank() ? "" : ": " + d.strip()).append('\n');
        }
        String earlier = talk.justBefore(question);
        if (!earlier.isEmpty()) {
            b.append("\nThe conversation just before (newest last):\n").append(earlier);
        }
        b.append("\nChris asked: ").append(question).append('\n');
        if (followUp != null) {
            b.append(followUp).append('\n');
        }
        b.append(AnswerPrompts.hints(hints));
        long id = claude.nextId();
        String said = claude.ask(id, "idea", IntentRouter.PROJECT_SYSTEM, b.toString());
        IntentRouter.Guess g = router.guess(said);
        if (said != null && !g.understood()) {
            LOG.warn("kitt idea {}: the project guess could not be read", id);
        }
        return g;
    }
}
