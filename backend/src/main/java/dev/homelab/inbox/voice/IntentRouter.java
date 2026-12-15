package dev.homelab.inbox.voice;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The choice between kitt's three routes for a message that is not a home command (H-038): the quick answer, the
 * lookup run and the idea run. It only decides; it starts nothing.
 * <p>
 * Two things decide the route. The trigger words ("brainstorm", "think freely", "brainstormen", "denk vrij") always
 * mean the idea run, whatever the model would say. Otherwise the quick answer's model chooses: it answers in words
 * (quick), with {@link #LOOKUP} (lookup run) or with {@link #IDEA} (idea run). A reply that is neither marker is the
 * quick answer, so a wrong or garbled choice never gains a run.
 * <p>
 * Which project an idea run is for: a project named in the text ({@link #project}) is certain. Otherwise kitt guesses
 * with a separate small model call ({@link #PROJECT_SYSTEM}, read back by {@link #guess}): sure of a project, sure it is
 * about none, or unsure, when kitt asks Chris before it starts the run.
 */
public final class IntentRouter {

    public static final String LOOKUP = "LOOKUP";
    public static final String IDEA = "IDEA";
    /** What "how could you improve yourself?" names. */
    public static final String KITT = "kitt";

    public enum Route { QUICK, LOOKUP, IDEA }

    /** {@code project} is the current project the question names, or null when it names none. */
    public record Decision(Route route, String project) { }

    /** The current projects (names of config/repos.conf and kitt itself): ideas stay away from them unless named. */
    public static final List<String> PROJECTS = List.of("kitt", "homelab", "forge", "f1-dashboard", "claude-dashboard",
            "visualshopping", "pixel-quest", "ashfall-world", "sdlc-studio");

    private static final Pattern TRIGGER = Pattern.compile(
            "\\b(brainstorm\\w*|think\\s+freely|denk\\s+vrij(?:uit)?)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern YOURSELF = Pattern.compile(
            "\\b(yourself|your\\s+own\\s+(?:features|roadmap)|self[-\\s]?improv\\w*|jezelf|zelf\\s*verbeter\\w*|jouw\\s+eigen)\\b",
            Pattern.CASE_INSENSITIVE);

    /**
     * The system prompt of the project guess. The prompt (built by the answerer) lists the projects with what each is, the
     * conversation just before and the question.
     */
    public static final String PROJECT_SYSTEM = """
            Chris asked kitt, the assistant of his homelab box, for ideas. Decide which of his current projects the ideas
            are for. Kitt itself is a project: "you", "yourself", "improve yourself", "self-improve" and "your features" mean
            kitt. Use the conversation before the question too: "make that better" after talking about forge means forge.
            Answer with exactly one line and nothing else:
            PROJECT <name>   the ideas are clearly for that one project (use its name as listed)
            PROJECT NONE     he clearly wants new things outside his current projects
            UNSURE <name>    you cannot tell with confidence; <name> is your best guess (a listed name, or NONE)
            Only answer PROJECT when a careful reader would not need to ask. When it could be two projects, or either one
            project or something new, answer UNSURE.
            """;

    /** No project: new things outside the current projects. */
    public static final String NONE = "NONE";

    /**
     * The project guess, read from the model's reply. {@code project} is a current project or null (none, outside them);
     * {@code sure} false means kitt asks first, and {@code project} is then the best guess. {@code understood} is false
     * when the reply did not follow the format: then nobody knows, and the caller keeps its own default.
     */
    public record Guess(boolean understood, boolean sure, String project) {
        public static final Guess NOT_UNDERSTOOD = new Guess(false, false, null);
    }

    private static final Pattern GUESS = Pattern.compile("^(PROJECT|UNSURE)\\s+([\\w.-]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern NO_PROJECT = Pattern.compile(
            "\\b(none|neither|nothing|no\\s+project|new\\s+things?|something\\s+(?:else|new)|outside|"
                    + "geen|niks|niets|iets\\s+(?:anders|nieuws)|buiten)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern YES = Pattern.compile(
            "^\\s*(yes|yeah|yep|sure|right|correct|exactly|ja|jep|klopt|precies)\\b", Pattern.CASE_INSENSITIVE);

    private final List<String> projects;

    public IntentRouter() {
        this(PROJECTS);
    }

    public IntentRouter(List<String> projects) {
        this.projects = List.copyOf(projects);
    }

    /** True when the words alone start an idea run. */
    public static boolean hasTrigger(String text) {
        return text != null && TRIGGER.matcher(text).find();
    }

    /** {@code modelReply}: what the quick answer's model said, or null when it was not asked (then only the trigger words count). */
    public Decision decide(String text, String modelReply) {
        String q = text == null ? "" : text;
        Route route;
        if (hasTrigger(q)) {
            route = Route.IDEA;
        } else {
            String r = modelReply == null ? "" : modelReply.strip().toUpperCase(Locale.ROOT);
            route = marker(r, IDEA) ? Route.IDEA : marker(r, LOOKUP) ? Route.LOOKUP : Route.QUICK;
        }
        return new Decision(route, route == Route.IDEA ? project(q) : null);
    }

    /** The project a question names, or null: kitt for "yourself", else the first project whose name appears as a word. */
    public String project(String text) {
        if (text == null) {
            return null;
        }
        if (YOURSELF.matcher(text).find()) {
            return KITT;
        }
        String low = text.toLowerCase(Locale.ROOT);
        for (String p : projects) {
            if (Pattern.compile("(?<![\\w-])" + Pattern.quote(p.toLowerCase(Locale.ROOT)) + "(?![\\w-])").matcher(low).find()) {
                return p;
            }
        }
        return null;
    }

    /** The project guess read from the model's reply (see {@link #PROJECT_SYSTEM}); a reply in any other shape is not understood. */
    public Guess guess(String reply) {
        if (reply == null) {
            return Guess.NOT_UNDERSTOOD;
        }
        java.util.regex.Matcher m = GUESS.matcher(reply.strip());
        if (!m.find()) {
            return Guess.NOT_UNDERSTOOD;
        }
        boolean sure = m.group(1).equalsIgnoreCase("PROJECT");
        String name = m.group(2);
        if (name.equalsIgnoreCase(NONE)) {
            return new Guess(true, sure, null);
        }
        for (String p : projects) {
            if (p.equalsIgnoreCase(name)) {
                return new Guess(true, sure, p);
            }
        }
        return Guess.NOT_UNDERSTOOD; // a project that does not exist
    }

    /**
     * Chris's answer to kitt's "which project?" without a model: a named project, "none"/"something new", or "yes" to the
     * guess kitt offered. Null when the words alone do not tell (then the model reads the answer).
     */
    public Guess answerTo(String reply, String offered) {
        if (reply == null) {
            return null;
        }
        String named = project(reply);
        if (named != null) {
            return new Guess(true, true, named);
        }
        if (NO_PROJECT.matcher(reply).find()) {
            return new Guess(true, true, null);
        }
        if (YES.matcher(reply).find()) {
            return new Guess(true, true, offered);
        }
        return null;
    }

    public List<String> projects() {
        return projects;
    }

    private static boolean marker(String reply, String m) {
        return reply.equals(m) || reply.startsWith(m + " ") || reply.startsWith(m + "\n") || reply.startsWith(m + ".");
    }
}
