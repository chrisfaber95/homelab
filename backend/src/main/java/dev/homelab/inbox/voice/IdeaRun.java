package dev.homelab.inbox.voice;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What an idea run is (H-038): its prompt, its tool permissions, its model and its time budget. It only builds these;
 * nothing here starts, stops or delivers a run.
 * <p>
 * The prompt is built from {@link Inputs} alone: the question, the project names, the description of the named project
 * and the titles of what is planned or built. The health checks, tasks, draft briefs, private search results and
 * summaries of earlier conversations are not inputs, so they cannot get in. The permissions do not depend on the
 * setting "Kitt's lookup may act": there is no parameter for it.
 */
public final class IdeaRun {

    /** The idea run's model. */
    public static final String MODEL = "claude-opus-5-5";
    public static final Duration DEFAULT_BUDGET = Duration.ofMinutes(5);
    public static final Duration MAX_BUDGET = Duration.ofMinutes(15);

    /** The only tools of the run: search and read the web. */
    static final List<String> ALLOWED_TOOLS = List.of("WebSearch", "WebFetch");

    /** What the run must not reach, whatever else is configured (the lookup run's tools, MCP servers such as the private search). */
    static final List<String> DENIED_TOOLS = List.of("Bash", "Write", "Edit", "NotebookEdit", "Read", "Grep", "Glob",
            "Task", "mcp__*");

    private static final Pattern MINUTES = Pattern.compile(
            "\\b(\\d{1,3})\\s*(?:-\\s*)?(?:min(?:ute)?s?|minuten|m)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern DEEP = Pattern.compile("\\b(deep|diep(?:gaand)?|grondig)\\b", Pattern.CASE_INSENSITIVE);

    private IdeaRun() { }

    /**
     * @param question  what Chris said, as he said it
     * @param project   the project the question names (null: none; "kitt" for "yourself")
     * @param projects  the names of the current projects
     * @param described the short description per project; only the named project's is used
     * @param planned   titles of the roadmap and the briefs: planned or built already
     */
    public record Inputs(String question, String project, List<String> projects, Map<String, String> described,
                         List<String> planned) { }

    /** How the run is started: which tools, what mode, what is cut off. A later task turns this into the script's flags. */
    public record Permissions(List<String> allowedTools, List<String> deniedTools, boolean loadMcpServers,
                              boolean loadUserInstructions, boolean mergeException) { }

    public static String prompt(Inputs in) {
        StringBuilder b = new StringBuilder();
        b.append("This is an idea run. Chris wants ideas that are new to him, not more of what he already has.\n\n");
        b.append("Chris said: ").append(in.question()).append("\n\n");
        b.append("Current projects: ").append(String.join(", ", in.projects())).append(".\n");
        String named = in.project();
        if (named == null) {
            b.append("Chris named none of them: no idea may be about these projects or an extension of them.\n");
        } else {
            String d = in.described() == null ? null : in.described().get(named);
            b.append("Chris named the project ").append(named).append(". ");
            if (d != null && !d.isBlank()) {
                b.append("What it is: ").append(d.strip()).append("\n");
            }
            b.append("Stay on ").append(named).append(": every idea is for ").append(named)
                    .append(" and for no other project.\n");
        }
        b.append("\nAlready planned or built; don't propose these:\n");
        for (String t : in.planned()) {
            b.append("- ").append(t).append('\n');
        }
        b.append("\nHow to work: research on the web (search and read pages). First list many directions, then work out a few "
                + "of them: what it is, why it is new, a first step. Say where each idea comes from.\n");
        b.append("\nPrivate details never go in a web search: no names of people, no email addresses, no secrets and "
                + "nothing from private projects. Search on the general topic only.\n");
        b.append("\nYou can only search and read the web. Put what you have found so far in your reply as you go: "
                + "if the time runs out, what you have is delivered.\n");
        return b.toString();
    }

    /** The same for every run, whether or not "Kitt's lookup may act" is on. */
    public static Permissions permissions() {
        return new Permissions(ALLOWED_TOOLS, DENIED_TOOLS, false, false, false);
    }

    public static String model() {
        return MODEL;
    }

    /** About 5 minutes; a time named in the question, at most 15 minutes; "deep" is 15. */
    public static Duration budget(String question) {
        String q = question == null ? "" : question.toLowerCase(Locale.ROOT);
        Matcher m = MINUTES.matcher(q);
        if (m.find()) {
            long minutes = Long.parseLong(m.group(1));
            if (minutes >= 1) {
                return Duration.ofMinutes(Math.min(minutes, MAX_BUDGET.toMinutes()));
            }
        }
        return DEEP.matcher(q).find() ? MAX_BUDGET : DEFAULT_BUDGET;
    }
}
