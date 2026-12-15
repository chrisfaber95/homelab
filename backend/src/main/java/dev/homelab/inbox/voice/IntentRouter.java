package dev.homelab.inbox.voice;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The choice between kitt's three routes for a message that is not a home command (H-038): the quick answer, the
 * lookup run and the idea run, and which project an idea run is for. It only decides; it starts nothing.
 * <p>
 * The model decides, always (Chris's choice, 2026-12-15). The quick answer's model answers in words (quick), with
 * {@link #LOOKUP} (lookup run) or with {@link #IDEA} (idea run); a reply that is neither marker is the quick answer, so a
 * garbled choice never gains a run. Which project an idea run is for is a separate small call ({@link #PROJECT_SYSTEM},
 * read back by {@link #guess}): sure of a project, sure it is about none, or unsure, when kitt asks Chris first.
 * <p>
 * Fixed word patterns (trigger words, project names, "yourself", "yes", "something new") never decide. They give
 * {@link #routeHints} and {@link #projectHints} for the model's prompt, and they are the fallback when the model call
 * fails or its reply is not understood.
 */
public final class IntentRouter {

    public static final String LOOKUP = "LOOKUP";
    public static final String IDEA = "IDEA";
    /** What "how could you improve yourself?" names. */
    public static final String KITT = "kitt";

    public enum Route { QUICK, LOOKUP, IDEA }

    /** {@code hinted}: the project the words name ({@link #project}), a hint only; null when they name none. */
    public record Decision(Route route, String hinted) { }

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
            Hints from fixed word patterns may follow the question. They are often right but can be wrong: a name can be
            mentioned to compare with or to exclude ("not another kitt feature", "like forge but for cooking"), and a
            transcript can misspell a name ("kit" for kitt). Decide from the whole message, not from the hints.
            When kitt already asked which project and Chris answered, decide from his answer.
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

    /**
     * The route from the model's reply. {@code modelReply} null means the call failed: then the trigger words are the
     * fallback (idea run), else the quick answer, which has nothing to say.
     */
    public Decision decide(String text, String modelReply) {
        String q = text == null ? "" : text;
        Route route;
        if (modelReply == null) {
            route = hasTrigger(q) ? Route.IDEA : Route.QUICK;
        } else {
            String r = modelReply.strip().toUpperCase(Locale.ROOT);
            route = marker(r, IDEA) ? Route.IDEA : marker(r, LOOKUP) ? Route.LOOKUP : Route.QUICK;
        }
        return new Decision(route, project(q));
    }

    /** What the words suggest about the route, for the quick answer's prompt; empty when they suggest nothing. */
    public List<String> routeHints(String text) {
        List<String> out = new java.util.ArrayList<>();
        if (hasTrigger(text)) {
            out.add("The message uses a word like \"brainstorm\" or \"think freely\" (\"brainstormen\", \"denk vrij\"): "
                    + "that usually asks for an idea run (IDEA), unless he says not to.");
        }
        return out;
    }

    /** What the words suggest about the project, for the project guess; empty when they suggest nothing. */
    public List<String> projectHints(String text) {
        List<String> out = new java.util.ArrayList<>();
        if (text == null) {
            return out;
        }
        if (YOURSELF.matcher(text).find()) {
            out.add("The words address kitt itself (\"yourself\", \"self-improve\", \"jezelf\"): usually kitt.");
        }
        for (String p : named(text)) {
            out.add("The words name the project " + p + " (it may be named to compare with or to exclude).");
        }
        if (NO_PROJECT.matcher(text).find()) {
            out.add("The words include something like \"none\", \"something new\" or \"outside\": maybe no project.");
        }
        return out;
    }

    /** The hints for Chris's answer to "which project?": the project hints, and "yes" to the guess kitt offered. */
    public List<String> answerHints(String reply, String offered) {
        List<String> out = new java.util.ArrayList<>();
        if (reply != null && YES.matcher(reply).find()) {
            out.add("The answer starts with a yes: usually agreement with kitt's guess ("
                    + (offered == null ? "something new, outside the projects" : offered) + ").");
        }
        out.addAll(projectHints(reply));
        return out;
    }

    /** Every current project the words name, in list order. */
    private List<String> named(String text) {
        List<String> out = new java.util.ArrayList<>();
        String low = text.toLowerCase(Locale.ROOT);
        for (String p : projects) {
            if (Pattern.compile("(?<![\\w-])" + Pattern.quote(p.toLowerCase(Locale.ROOT)) + "(?![\\w-])").matcher(low).find()) {
                out.add(p);
            }
        }
        return out;
    }

    /**
     * The project the words name, or null: kitt for "yourself", else the first project whose name appears as a word. A
     * hint and the fallback when the guess fails, never the decision.
     */
    public String project(String text) {
        if (text == null) {
            return null;
        }
        if (YOURSELF.matcher(text).find()) {
            return KITT;
        }
        List<String> n = named(text);
        return n.isEmpty() ? null : n.get(0);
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
     * The fallback for Chris's answer to kitt's "which project?", when the model call fails: a named project,
     * "none"/"something new", or "yes" to the guess kitt offered. Null when the words alone do not tell.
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
