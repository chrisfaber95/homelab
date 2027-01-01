package dev.homelab.inbox.core;

import dev.homelab.inbox.core.BriefParsing.InvalidPlanException;
import dev.homelab.inbox.core.BriefParsing.Need;
import dev.homelab.inbox.core.BriefParsing.Plan;
import dev.homelab.inbox.core.BriefParsing.PlannedTask;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Checks one plan's contracts and adds the {@code after} links the planner left out (H-042). When task B needs something
 * task A provides, B waits for A, also across repos. A task waits for one task only, so several providers must already
 * wait for each other.
 */
final class PlanCheck {

    private final Plan plan;
    private final List<PlannedTask> tasks;
    private final Map<String, Integer> index = new HashMap<>();
    private final List<String> errors = new ArrayList<>();
    /** Per task: every task it waits for or needs. */
    private final Map<String, Set<String>> edges = new LinkedHashMap<>();
    /** Per task: the one task it waits for, or "". */
    private final Map<String, String> after = new LinkedHashMap<>();
    /** Per task: the tasks that provide what it needs. */
    private final Map<String, Set<String>> providers = new LinkedHashMap<>();

    PlanCheck(Plan plan) {
        this.plan = plan;
        this.tasks = plan.tasks();
        for (int i = 0; i < tasks.size(); i++) {
            index.put(tasks.get(i).key(), i);
        }
    }

    /** The plan with its links; {@link InvalidPlanException} naming every problem when it breaks the contracts. */
    Plan checked() {
        for (int i = 0; i < tasks.size(); i++) {
            PlannedTask t = tasks.get(i);
            edges.put(t.key(), new LinkedHashSet<>());
            providers.put(t.key(), new LinkedHashSet<>());
            after.put(t.key(), t.after());
            checkAfter(t, i);
            for (Need n : t.needs()) {
                checkNeed(t, i, n);
            }
        }
        findCycle();
        if (errors.isEmpty()) {
            tasks.forEach(this::linkToProviders);
            tasks.forEach(this::checkWaitsForProviders);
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

    private void error(PlannedTask t, String what) {
        errors.add("task " + t.key() + " (" + t.title() + "): " + what);
    }

    private void checkAfter(PlannedTask t, int i) {
        if (t.after().isEmpty()) {
            return;
        }
        Integer at = index.get(t.after());
        if (at == null) {
            error(t, "its after link names an unknown task '" + t.after() + "'");
        } else if (at == i) {
            error(t, "its after link names itself");
        } else {
            edges.get(t.key()).add(t.after());
            if (at > i) {
                error(t, "its after link names a later task '" + t.after() + "'");
            }
        }
    }

    private void checkNeed(PlannedTask t, int i, Need n) {
        if (n.from().equalsIgnoreCase("main")) {
            return;
        }
        if (!n.from().isEmpty() && !index.containsKey(n.from())) {
            error(t, "its need '" + n.item() + "' names an unknown provider '" + n.from() + "'");
            return;
        }
        String provider = n.from().isEmpty() ? providerOf(t, n) : n.from();
        if (provider == null) {
            error(t, "its need '" + n.item() + "' has no provider in the plan and is not marked as existing on main");
        } else if (provider.equals(t.key())) {
            error(t, "its need '" + n.item() + "' is provided by the task itself");
        } else {
            edges.get(t.key()).add(provider);
            providers.get(t.key()).add(provider);
            if (index.get(provider) > i) {
                error(t, "its need '" + n.item() + "' is provided by a later task '" + provider + "'");
            }
        }
    }

    /** The first other task that says it provides this, or null. */
    private String providerOf(PlannedTask t, Need n) {
        return tasks.stream().filter(o -> o != t && o.provides().stream().anyMatch(p -> norm(p).equals(norm(n.item()))))
                .map(PlannedTask::key).findFirst().orElse(null);
    }

    private static String norm(String item) {
        return item.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private void findCycle() {
        for (String key : edges.keySet()) {
            List<String> path = cycleFrom(key, new ArrayList<>());
            if (path != null && path.get(0).equals(key)) {
                errors.add("a cycle: " + String.join(" waits for ", path));
                break;
            }
        }
    }

    /** Lets the providers of a task wait for each other in the plan's order, and the task for the last of them. */
    private void linkToProviders(PlannedTask t) {
        List<String> ps = new ArrayList<>(providers.get(t.key()));
        if (ps.isEmpty()) {
            return;
        }
        ps.sort(Comparator.comparing(index::get));
        for (int k = 1; k < ps.size(); k++) {
            if (!chain(ps.get(k)).contains(ps.get(k - 1)) && after.get(ps.get(k)).isEmpty()) {
                after.put(ps.get(k), ps.get(k - 1));
            }
        }
        String last = ps.get(ps.size() - 1);
        if (!chain(t.key()).contains(last)) {
            if (after.get(t.key()).isEmpty()) {
                after.put(t.key(), last);
            } else {
                error(t, "it needs " + last + " but waits for " + after.get(t.key()) + " only, and a task waits for one task");
            }
        }
    }

    private void checkWaitsForProviders(PlannedTask t) {
        for (String p : providers.get(t.key())) {
            if (!chain(t.key()).contains(p) && errors.isEmpty()) {
                error(t, "it needs " + p + " but does not wait for it (a task waits for one task, so its providers must "
                        + "wait for each other)");
            }
        }
    }

    /** The tasks this one waits for, directly and through the after links. */
    private Set<String> chain(String key) {
        Set<String> out = new LinkedHashSet<>();
        String a = after.get(key);
        while (a != null && !a.isEmpty() && out.add(a)) {
            a = after.get(a);
        }
        return out;
    }

    /** The path of a cycle that starts and ends at the first element, or null. */
    private List<String> cycleFrom(String key, List<String> path) {
        if (path.contains(key)) {
            List<String> c = new ArrayList<>(path.subList(path.indexOf(key), path.size()));
            c.add(key);
            return c;
        }
        path.add(key);
        for (String d : edges.getOrDefault(key, Set.of())) {
            List<String> c = cycleFrom(d, path);
            if (c != null) {
                return c;
            }
        }
        path.remove(path.size() - 1);
        return null;
    }
}
