package dev.homelab.inbox.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import tools.jackson.databind.JsonNode;

/**
 * The pure part of the briefs (H-026 K4): the brief file, its front matter and the text edits of the brief and the
 * roadmap, and the types of a plan. The plan block is read by {@link PlanParsing} and checked by {@link PlanCheck}. No
 * I/O: everything that touches git, GitHub, Claude or the database is behind {@link Effects}.
 */
public final class BriefParsing {

    private BriefParsing() {}

    private static final Pattern FRONTMATTER = Pattern.compile("^---\\n(.*?)\\n---\\n?(.*)$", Pattern.DOTALL);
    private static final Pattern BRIEF_ID = Pattern.compile("[A-Z]-\\d{3,4}");
    private static final Pattern STATUS_VALUE = Pattern.compile("^(status:[ \\t]*)[^\\s#]+", Pattern.MULTILINE);
    private static final Pattern STATUS_LINE = Pattern.compile("^status:.*$", Pattern.MULTILINE);
    private static final Pattern NEW_REPO = Pattern.compile("([A-Za-z0-9-]+)/([a-z0-9][a-z0-9-]*)");
    /** {@code config.SETUP_PATHS}: the only files a setup PR may change. */
    static final Pattern SETUP_PATHS = Pattern.compile(
            "(CLAUDE\\.md|\\.claude/kit\\.md|\\.claude/agents/[\\w.-]+\\.md|\\.claude/skills/[\\w.-]+/.+)");

    /** One brief of the product repo ({@code load_briefs}); {@code maxTasks} is whatever the front matter holds. */
    public record Brief(String id, String title, String status, String priority, List<String> repos,
                        Map<String, Object> build, Object maxTasks, String project, String path, String text) {}

    /**
     * One need of a planned task (H-042): {@code item} is a route with its method, an SSE event, a CLI command, a
     * shared file or a config key; {@code from} is {@code "main"} (it exists on main already), the key of the task
     * that provides it, or "" (the planner didn't say; the validation looks for a provider).
     */
    public record Need(String item, String from) {}

    /**
     * One task of a plan; {@code after} is the key of an earlier task, or "" (validated by {@link #validatePlan}).
     * {@code title}: what the task does, in at most 70 characters; the task's name on the page and in the PR title.
     * {@code provides} and {@code needs}: the contract of the task (H-042).
     */
    public record PlannedTask(String key, String repo, String title, String text, List<String> criteria, String after,
                              List<String> provides, List<Need> needs) {
        public PlannedTask(String key, String repo, String title, String text, List<String> criteria, String after) {
            this(key, repo, title, text, criteria, after == null ? "" : after, List.of(), List.of());
        }
    }

    /** A plan that breaks the contracts; the message names the task and the link or need, and goes back to the planner. */
    public static class InvalidPlanException extends RuntimeException {
        public InvalidPlanException(String message) {
            super(message);
        }
    }

    /** The planner's answer: a question, or tasks and the criteria no task can deliver. */
    public record Plan(String question, List<PlannedTask> tasks, List<String> manual) {
        public boolean isQuestion() {
            return question != null;
        }
    }

    public record FrontMatter(Map<String, Object> meta, String body) {}

    /** The text cut to {@code n} characters (code points, as Python counts them). */
    static String cut(String s, int n) {
        return s.codePointCount(0, s.length()) <= n ? s : s.substring(0, s.offsetByCodePoints(0, n));
    }

    /** {@code helpers.as_list}: nothing gives an empty list, a list or a comma separated text its trimmed items. */
    static List<String> asList(Object value) {
        List<String> out = new ArrayList<>();
        if (value == null || "".equals(value)) {
            return out;
        }
        Iterable<?> items = value instanceof Iterable<?> it ? it : List.of(value.toString().split(",", -1));
        for (Object o : items) {
            String s = String.valueOf(o).strip();
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
    }

    // --- the brief file ---

    public static FrontMatter splitFrontmatter(String text) {
        Matcher m = FRONTMATTER.matcher(text);
        if (!m.matches()) {
            return new FrontMatter(Map.of(), text);
        }
        Map<String, Object> meta = Map.of();
        try {
            Object loaded = new Yaml(new SafeConstructor(new LoaderOptions())).load(m.group(1));
            if (loaded instanceof Map<?, ?> raw) {
                Map<String, Object> copy = new LinkedHashMap<>();
                raw.forEach((k, v) -> copy.put(String.valueOf(k), v));
                meta = copy;
            }
        } catch (RuntimeException e) {
            meta = Map.of(); // a broken front matter reads as none, like yaml.YAMLError
        }
        return new FrontMatter(meta, m.group(2));
    }

    static String orElse(Object v, String fallback) {
        String s = v == null ? "" : v.toString();
        return s.isEmpty() ? fallback : s;
    }

    /** One brief of a file {@code <project>/briefs/<stem>.md}; null when its id is not {@code X-123}. */
    public static Brief parseBrief(String path, String text) {
        Map<String, Object> meta = splitFrontmatter(text).meta();
        String id = orElse(meta.get("id"), "");
        if (!BRIEF_ID.matcher(id).matches()) {
            return null;
        }
        String[] parts = path.split("/");
        String file = parts[parts.length - 1];
        String stem = file.endsWith(".md") ? file.substring(0, file.length() - 3) : file;
        Map<String, Object> build = Map.of();
        if (meta.get("build") instanceof Map<?, ?> b) {
            Map<String, Object> copy = new LinkedHashMap<>();
            b.forEach((k, v) -> copy.put(String.valueOf(k), v));
            build = copy;
        }
        return new Brief(id, orElse(meta.get("title"), stem), orElse(meta.get("status"), ""),
                orElse(meta.get("priority"), ""), asList(meta.get("repos")), build, meta.get("max_tasks"),
                parts.length >= 3 ? parts[parts.length - 3] : "", path, text);
    }

    /** {@code task_limit}: the brief's own {@code max_tasks} (0 = no limit), else the {@code PLAN_MAX_TASKS} setting. */
    public static int taskLimit(Brief b, int setting) {
        Object own = b.maxTasks();
        return own instanceof Integer i && i >= 0 ? i : setting;
    }

    /** {@code brief_new_repo}: (name, slug) of the new project's repo, only under the owner's account and listed in repos. */
    public static String[] newRepo(Brief b, String ownerGithub) {
        String slug = orElse(b.build().get("new_repo"), "");
        Matcher m = NEW_REPO.matcher(slug);
        if (!m.matches() || !m.group(1).equalsIgnoreCase(ownerGithub) || !b.repos().contains(m.group(2))) {
            return null;
        }
        return new String[] {m.group(2), slug};
    }

    /** The brief text with its {@code status:} value replaced; a comment after the value stays. */
    public static String withStatus(String text, String status) {
        return STATUS_VALUE.matcher(text).replaceFirst(m -> Matcher.quoteReplacement(m.group(1) + status));
    }

    /** The handoff edit of the brief: the whole {@code status:} line becomes {@code handed-off}. */
    public static String handedOff(String text) {
        return STATUS_LINE.matcher(text).replaceFirst("status: handed-off");
    }

    /** The roadmap lines of the brief get {@code Built: <prs>.} once. */
    public static String roadmapBuilt(String roadmap, String briefId, String prs) {
        StringBuilder out = new StringBuilder();
        for (String line : roadmap.split("(?<=\\n)")) {
            boolean mark = line.contains("[" + briefId + "]") && !line.contains("Built:");
            out.append(mark ? (line.endsWith("\n") ? line.substring(0, line.length() - 1) : line) + " Built: " + prs + ".\n" : line);
        }
        return out.toString();
    }

    // --- the planner ---

    /** The plan block of the planner; {@link IllegalArgumentException} when it is wrong. {@code limit} 0 = any number. */
    public static Plan parsePlan(String text, Collection<String> repos, int limit) {
        return PlanParsing.parse(text, repos, limit);
    }

    /**
     * The plan with the {@code after} links the planner left out; {@link InvalidPlanException} with every problem named
     * when it breaks the contracts: an {@code after} to an unknown or later task, a need with no provider that is not
     * marked "main", a need from a later task, a cycle.
     */
    public static Plan validatePlan(Plan plan) {
        return new PlanCheck(plan).checked();
    }

    /** A JSON value as Python's {@code str(x or "")}: null and missing give "". */
    static String text(JsonNode n) {
        return n == null || n.isNull() ? "" : n.isString() ? n.asString() : n.toString();
    }
}
