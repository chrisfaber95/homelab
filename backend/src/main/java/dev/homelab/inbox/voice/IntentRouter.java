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
 * quick answer, so a wrong or garbled choice never gains a run. Which project the question names is decided here from
 * the text, not by the model, so it does not depend on how the model phrases a marker.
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
            "\\b(yourself|your\\s+own\\s+(?:features|roadmap)|jezelf|zelf\\s+verbeteren|jouw\\s+eigen)\\b",
            Pattern.CASE_INSENSITIVE);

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

    private static boolean marker(String reply, String m) {
        return reply.equals(m) || reply.startsWith(m + " ") || reply.startsWith(m + "\n") || reply.startsWith(m + ".");
    }
}
