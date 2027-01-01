package dev.homelab.inbox.core;

import static dev.homelab.inbox.core.BriefParsing.asList;
import static dev.homelab.inbox.core.BriefParsing.cut;
import static dev.homelab.inbox.core.BriefParsing.orElse;
import static dev.homelab.inbox.core.BriefParsing.text;

import dev.homelab.inbox.core.BriefParsing.Need;
import dev.homelab.inbox.core.BriefParsing.Plan;
import dev.homelab.inbox.core.BriefParsing.PlannedTask;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads the plan block of the planner's answer: every text trimmed and cut to its limit, every task complete. */
final class PlanParsing {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern PLAN_BLOCK = Pattern.compile("```plan\\s*\\n(.*?)```", Pattern.DOTALL);

    private PlanParsing() {}

    static Plan parse(String text, Collection<String> repos, int limit) {
        JsonNode data = block(text);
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
        for (JsonNode it : items) {
            PlannedTask t = task(it, out.size(), repos);
            if (!seen.add(t.key())) {
                throw new IllegalArgumentException("the planner gave two tasks with the same id");
            }
            out.add(t);
        }
        return new Plan(null, out, texts(data.get("manual"), 300, 20));
    }

    private static JsonNode block(String text) {
        Matcher m = PLAN_BLOCK.matcher(text);
        if (!m.find()) {
            throw new IllegalArgumentException("the planner gave no plan block");
        }
        try {
            return JSON.readTree(m.group(1));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("the planner gave no valid JSON");
        }
    }

    /** One task; {@code index} is its id when the planner gave none. */
    private static PlannedTask task(JsonNode it, int index, Collection<String> repos) {
        if (!it.isObject()) {
            throw new IllegalArgumentException("invalid task from the planner");
        }
        String repo = text(it.get("repo"));
        if (!repos.contains(repo)) {
            throw new IllegalArgumentException("the planner chose a repo outside the brief: " + cut(repo, 40));
        }
        String body = text(it.get("text")).strip();
        List<String> criteria = texts(it.get("criteria"), 500, 20);
        if (body.isEmpty() || criteria.isEmpty()) {
            throw new IllegalArgumentException("the planner gave a task without text or criteria");
        }
        String title = text(it.get("title")).strip().replaceAll("\\s+", " ");
        if (title.isEmpty()) {
            title = body.lines().findFirst().orElse("").strip();
        }
        return new PlannedTask(orElse(text(it.get("id")), String.valueOf(index)), repo, cut(title, 70), cut(body, 6000),
                criteria, text(it.get("after")).strip(), texts(it.get("provides"), 200, Integer.MAX_VALUE), needs(it.get("needs")));
    }

    private static List<Need> needs(JsonNode nodes) {
        List<Need> needs = new ArrayList<>();
        if (nodes != null && nodes.isArray()) {
            for (JsonNode n : nodes) {
                String item = text(n.isObject() ? n.get("item") : n).strip();
                if (!item.isEmpty()) {
                    needs.add(new Need(cut(item, 200), n.isObject() ? text(n.get("from")).strip() : ""));
                }
            }
        }
        return needs;
    }

    /** The first {@code most} texts of a list (or of one comma separated text), each cut to {@code length} characters. */
    private static List<String> texts(JsonNode node, int length, int most) {
        return asList(nodeValue(node)).stream().limit(most).map(s -> cut(s, length)).toList();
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
}
