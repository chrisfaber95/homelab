package dev.homelab.inbox.core;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The pure part of {@code bin/homelab_inbox/briefs.py} (H-026 K4): reading a brief file, the planner's plan block, the
 * reviewer's review block, the diff selection for the reviewer, and the text edits of the brief and the roadmap. No
 * I/O: everything that touches git, GitHub, Claude or the database is behind {@link Effects}.
 */
public final class BriefParsing {

    private BriefParsing() {}

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern FRONTMATTER = Pattern.compile("^---\\n(.*?)\\n---\\n?(.*)$", Pattern.DOTALL);
    private static final Pattern BRIEF_ID = Pattern.compile("[A-Z]-\\d{3,4}");
    private static final Pattern PLAN_BLOCK = Pattern.compile("```plan\\s*\\n(.*?)```", Pattern.DOTALL);
    private static final Pattern REVIEW_BLOCK = Pattern.compile("```review\\s*\\n(.*?)```", Pattern.DOTALL);
    private static final Pattern STATUS_VALUE = Pattern.compile("^(status:[ \\t]*)[^\\s#]+", Pattern.MULTILINE);
    private static final Pattern STATUS_LINE = Pattern.compile("^status:.*$", Pattern.MULTILINE);
    private static final Pattern NEW_REPO = Pattern.compile("([A-Za-z0-9-]+)/([a-z0-9][a-z0-9-]*)");
    /** {@code config.SETUP_PATHS}: the only files a setup PR may change. */
    static final Pattern SETUP_PATHS = Pattern.compile(
            "(CLAUDE\\.md|\\.claude/kit\\.md|\\.claude/agents/[\\w.-]+\\.md|\\.claude/skills/[\\w.-]+/.+)");
    static final Set<String> VERDICTS = Set.of("pass", "miss", "ci", "unclear");

    /** Left out of the reviewer's diff: lockfiles, generated output and fixture data. */
    static final Pattern REVIEW_SKIP = Pattern.compile(
            "(^|/)(package-lock\\.json|npm-shrinkwrap\\.json|pnpm-lock\\.yaml|yarn\\.lock|bun\\.lockb?|"
                    + "[^/]+\\.lock|go\\.sum)$|(^|/)(dist|build|out|coverage|node_modules|vendor)/|\\.min\\.(js|css)$|\\.map$|"
                    + "(^|/)(fixtures?|__snapshots__)/.*\\.(jsonl?|csv|txt|xml|html|snap)$");
    static final Pattern REVIEW_DOCS = Pattern.compile("\\.(md|mdx|txt|rst)$|(^|/)docs/", Pattern.CASE_INSENSITIVE);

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

    public record ReviewRow(String criterion, String verdict, String note) {}

    /** {@code outside}: changes the reviewer saw beyond this task's criteria; a note, never a miss. */
    public record Review(List<ReviewRow> rows, String summary, List<String> outside, List<Call> calls) {
        public Review(List<ReviewRow> rows, String summary, List<String> outside) {
            this(rows, summary, outside, List.of());
        }
    }

    /** A route, SSE event or command the diff calls without creating it; {@code where} is one of {@link #CALL_WHERE}. */
    public record Call(String call, String where, String note) {
        /** Not on main and not provided earlier in the chain: the reviewer gives a miss (H-042). */
        public boolean missing() {
            return where.equals("missing");
        }
    }

    static final Set<String> CALL_WHERE = Set.of("main", "chain", "missing");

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
                Map<String, Object> copy = new java.util.LinkedHashMap<>();
                raw.forEach((k, v) -> copy.put(String.valueOf(k), v));
                meta = copy;
            }
        } catch (RuntimeException e) {
            meta = Map.of(); // a broken front matter reads as none, like yaml.YAMLError
        }
        return new FrontMatter(meta, m.group(2));
    }

    private static String orElse(Object v, String fallback) {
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
            Map<String, Object> copy = new java.util.LinkedHashMap<>();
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
    public static Plan parsePlan(String text, java.util.Collection<String> repos, int limit) {
        Matcher m = PLAN_BLOCK.matcher(text);
        if (!m.find()) {
            throw new IllegalArgumentException("the planner gave no plan block");
        }
        JsonNode data;
        try {
            data = JSON.readTree(m.group(1));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("the planner gave no valid JSON");
        }
        if (data.isObject() && !text(data.get("question")).strip().isEmpty()) {
            return new Plan(cut(text(data.get("question")).strip(), 500), List.of(), List.of());
        }
        JsonNode items = data.isObject() ? data.get("tasks") : null;
        if (items == null || !items.isArray() || items.isEmpty()) {
            throw new IllegalArgumentException("the planner gave no tasks");
        }
        if (limit > 0 && items.size() > limit) {
            throw new IllegalArgumentException("the planner gave " + items.size() + " tasks, at most " + limit);
        }
        List<PlannedTask> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        int i = 0;
        for (JsonNode it : items) {
            if (!it.isObject()) {
                throw new IllegalArgumentException("invalid task from the planner");
            }
            String key = orElse(text(it.get("id")), String.valueOf(i));
            String repo = text(it.get("repo"));
            String body = text(it.get("text")).strip();
            if (!repos.contains(repo)) {
                throw new IllegalArgumentException("the planner chose a repo outside the brief: " + cut(repo, 40));
            }
            List<String> crit = new ArrayList<>();
            for (String c : asList(nodeValue(it.get("criteria")))) {
                crit.add(cut(c, 500));
            }
            if (body.isEmpty() || crit.isEmpty()) {
                throw new IllegalArgumentException("the planner gave a task without text or criteria");
            }
            if (seen.contains(key)) {
                throw new IllegalArgumentException("the planner gave two tasks with the same id");
            }
            String after = text(it.get("after")).strip();
            List<String> provides = new ArrayList<>();
            for (String c : asList(nodeValue(it.get("provides")))) {
                provides.add(cut(c.strip(), 200));
            }
            List<Need> needs = new ArrayList<>();
            JsonNode needNodes = it.get("needs");
            if (needNodes != null && needNodes.isArray()) {
                for (JsonNode n : needNodes) {
                    String item = text(n.isObject() ? n.get("item") : n).strip();
                    if (!item.isEmpty()) {
                        needs.add(new Need(cut(item, 200), n.isObject() ? text(n.get("from")).strip() : ""));
                    }
                }
            }
            String title = text(it.get("title")).strip().replaceAll("\\s+", " ");
            if (title.isEmpty()) {
                title = body.lines().findFirst().orElse("").strip();
            }
            out.add(new PlannedTask(key, repo, cut(title, 70), cut(body, 6000), crit.subList(0, Math.min(20, crit.size())),
                    after, provides, needs));
            seen.add(key);
            i++;
        }
        List<String> manual = new ArrayList<>();
        for (String c : asList(nodeValue(data.get("manual")))) {
            manual.add(cut(c, 300));
        }
        return new Plan(null, out, manual.subList(0, Math.min(20, manual.size())));
    }

    private static String norm(String item) {
        return item.strip().replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * Checks the plan's contracts and adds the {@code after} links the planner left out (H-042). When task B needs
     * something task A provides, B waits for A, also across repos. Invalid, and thrown as {@link InvalidPlanException}
     * with every problem named: an {@code after} to an unknown or later task, a need with no provider that is not marked
     * "main", a need from a later task, a cycle. A task waits for one task only, so several providers must already
     * wait for each other.
     */
    public static Plan validatePlan(Plan plan) {
        List<PlannedTask> tasks = plan.tasks();
        Map<String, Integer> index = new java.util.HashMap<>();
        for (int i = 0; i < tasks.size(); i++) {
            index.put(tasks.get(i).key(), i);
        }
        List<String> errors = new ArrayList<>();
        Map<String, Set<String>> edges = new java.util.LinkedHashMap<>();
        Map<String, String> after = new java.util.LinkedHashMap<>();
        Map<String, Set<String>> providers = new java.util.LinkedHashMap<>();
        for (int i = 0; i < tasks.size(); i++) {
            PlannedTask t = tasks.get(i);
            String name = "task " + t.key() + " (" + t.title() + ")";
            Set<String> deps = new LinkedHashSet<>();
            edges.put(t.key(), deps);
            Set<String> need = new LinkedHashSet<>();
            providers.put(t.key(), need);
            after.put(t.key(), t.after());
            if (!t.after().isEmpty()) {
                Integer at = index.get(t.after());
                if (at == null) {
                    errors.add(name + ": its after link names an unknown task '" + t.after() + "'");
                } else if (at == i) {
                    errors.add(name + ": its after link names itself");
                } else {
                    deps.add(t.after());
                    if (at > i) {
                        errors.add(name + ": its after link names a later task '" + t.after() + "'");
                    }
                }
            }
            for (Need n : t.needs()) {
                String from = n.from();
                if (from.equalsIgnoreCase("main")) {
                    continue;
                }
                String provider = null;
                if (!from.isEmpty()) {
                    if (!index.containsKey(from)) {
                        errors.add(name + ": its need '" + n.item() + "' names an unknown provider '" + from + "'");
                        continue;
                    }
                    provider = from;
                } else {
                    for (PlannedTask o : tasks) {
                        if (o != t && o.provides().stream().anyMatch(p -> norm(p).equals(norm(n.item())))) {
                            provider = o.key();
                            break;
                        }
                    }
                    if (provider == null) {
                        errors.add(name + ": its need '" + n.item() + "' has no provider in the plan and is not marked "
                                + "as existing on main");
                        continue;
                    }
                }
                if (provider.equals(t.key())) {
                    errors.add(name + ": its need '" + n.item() + "' is provided by the task itself");
                    continue;
                }
                deps.add(provider);
                need.add(provider);
                if (index.get(provider) > i) {
                    errors.add(name + ": its need '" + n.item() + "' is provided by a later task '" + provider + "'");
                }
            }
        }
        for (String key : edges.keySet()) {
            List<String> path = cycleFrom(key, edges, new ArrayList<>());
            if (path != null && path.get(0).equals(key)) {
                errors.add("a cycle: " + String.join(" waits for ", path));
                break;
            }
        }
        if (errors.isEmpty()) {
            for (PlannedTask t : tasks) {
                List<String> ps = new ArrayList<>(providers.get(t.key()));
                ps.sort(java.util.Comparator.comparing(index::get));
                for (int k = 0; k < ps.size(); k++) {
                    if (k > 0 && !chain(ps.get(k), after).contains(ps.get(k - 1))) {
                        if (after.get(ps.get(k)).isEmpty()) {
                            after.put(ps.get(k), ps.get(k - 1));
                        }
                    }
                }
                if (!ps.isEmpty() && !chain(t.key(), after).contains(ps.get(ps.size() - 1))) {
                    if (after.get(t.key()).isEmpty()) {
                        after.put(t.key(), ps.get(ps.size() - 1));
                    } else {
                        errors.add("task " + t.key() + " (" + t.title() + "): it needs " + ps.get(ps.size() - 1)
                                + " but waits for " + after.get(t.key()) + " only, and a task waits for one task");
                    }
                }
            }
            for (PlannedTask t : tasks) {
                for (String p : providers.get(t.key())) {
                    if (!chain(t.key(), after).contains(p) && errors.isEmpty()) {
                        errors.add("task " + t.key() + " (" + t.title() + "): it needs " + p + " but does not wait for it"
                                + " (a task waits for one task, so its providers must wait for each other)");
                    }
                }
            }
        }
        if (!errors.isEmpty()) {
            throw new InvalidPlanException(String.join("; ", errors));
        }
        List<PlannedTask> out = new ArrayList<>();
        for (PlannedTask t : tasks) {
            out.add(new PlannedTask(t.key(), t.repo(), t.title(), t.text(), t.criteria(), after.get(t.key()), t.provides(),
                    t.needs()));
        }
        return new Plan(plan.question(), out, plan.manual());
    }

    /** The tasks this one waits for, directly and through the after links. */
    private static Set<String> chain(String key, Map<String, String> after) {
        Set<String> out = new LinkedHashSet<>();
        String a = after.get(key);
        while (a != null && !a.isEmpty() && out.add(a)) {
            a = after.get(a);
        }
        return out;
    }

    /** The path of a cycle that starts and ends at the first element, or null. */
    private static List<String> cycleFrom(String key, Map<String, Set<String>> edges, List<String> path) {
        if (path.contains(key)) {
            List<String> c = new ArrayList<>(path.subList(path.indexOf(key), path.size()));
            c.add(key);
            return c;
        }
        path.add(key);
        for (String d : edges.getOrDefault(key, Set.of())) {
            List<String> c = cycleFrom(d, edges, path);
            if (c != null) {
                return c;
            }
        }
        path.remove(path.size() - 1);
        return null;
    }

    /** A JSON value as Python's {@code str(x or "")}: null and missing give "". */
    private static String text(JsonNode n) {
        return n == null || n.isNull() ? "" : n.isString() ? n.asString() : n.toString();
    }

    private static Object nodeValue(JsonNode n) {
        if (n == null || n.isNull()) {
            return null;
        }
        if (n.isArray()) {
            List<Object> l = new ArrayList<>();
            n.forEach(e -> l.add(text(e)));
            return l;
        }
        return text(n);
    }

    // --- the reviewer ---

    public static Review parseReview(String text) {
        Matcher m = REVIEW_BLOCK.matcher(text);
        if (!m.find()) {
            throw new IllegalArgumentException("the reviewer gave no review block");
        }
        JsonNode data;
        try {
            data = JSON.readTree(m.group(1));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("the reviewer gave no valid JSON");
        }
        List<ReviewRow> rows = new ArrayList<>();
        JsonNode list = data.isObject() ? data.get("criteria") : null;
        if (list != null && list.isArray()) {
            for (JsonNode r : list) {
                if (!r.isObject()) {
                    continue;
                }
                String verdict = orElse(text(r.get("verdict")), "unclear").toLowerCase(Locale.ROOT);
                rows.add(new ReviewRow(cut(text(r.get("criterion")), 500),
                        VERDICTS.contains(verdict) ? verdict : "unclear", cut(text(r.get("note")), 300)));
            }
        }
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("the reviewer judged no criteria");
        }
        List<String> outside = new ArrayList<>();
        JsonNode extra = data.get("outside");
        if (extra != null && extra.isArray()) {
            for (JsonNode o : extra) {
                String note = cut(text(o).strip(), 300);
                if (!note.isEmpty() && outside.size() < 10) {
                    outside.add(note);
                }
            }
        }
        List<Call> calls = new ArrayList<>();
        JsonNode called = data.get("calls");
        if (called != null && called.isArray()) {
            for (JsonNode c : called) {
                if (!c.isObject() || calls.size() >= 30) {
                    continue;
                }
                String where = text(c.get("where")).strip().toLowerCase(Locale.ROOT);
                String call = cut(text(c.get("call")).strip(), 200);
                if (!call.isEmpty()) {
                    // an answer that doesn't say where the call is found is not treated as a miss: we can't tell
                    calls.add(new Call(call, CALL_WHERE.contains(where) ? where : "main", cut(text(c.get("note")), 300)));
                }
            }
        }
        return new Review(rows, cut(text(data.get("summary")).strip(), 600), outside, calls);
    }

    /** The files of the diff for the reviewer: code, tests and config first, docs last, without lockfiles. */
    public record DiffSelection(List<List<String>> groups, List<String> skipped) {}

    public static DiffSelection selectDiff(List<String> files) {
        List<String> skipped = new ArrayList<>();
        List<String> code = new ArrayList<>();
        List<String> docs = new ArrayList<>();
        for (String f : files) {
            if (f.isEmpty()) {
                continue;
            }
            if (REVIEW_SKIP.matcher(f).find()) {
                skipped.add(f);
            } else if (REVIEW_DOCS.matcher(f).find()) {
                docs.add(f);
            } else {
                code.add(f);
            }
        }
        List<List<String>> groups = new ArrayList<>();
        if (!code.isEmpty()) {
            groups.add(code);
        }
        if (!docs.isEmpty()) {
            groups.add(docs);
        }
        return new DiffSelection(groups, skipped);
    }
}
