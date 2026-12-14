package dev.homelab.inbox.meal;

import dev.homelab.inbox.meal.Plan.Dinner;
import dev.homelab.inbox.meal.Plan.Ingredient;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The rules every generated dinner and plan is checked against in code (H-039), so the model's word is never trusted.
 * {@link #problems} returns what is wrong, empty when the dinners pass; the planner retries on a non-empty list and the
 * tests use the same check to decide pass or fail.
 */
public final class PlanRules {

    public static final int DINNERS = 4;
    public static final int MIN_STEPS = 4;
    public static final int MAX_STEPS = 6;
    private static final Pattern SPICY_ANYWHERE = Pattern.compile("chill?i|sambal|sriracha|cayenne");
    private static final Pattern SPICY_NAME_WORD = Pattern.compile("\\b(spicy|hot)\\b");

    private PlanRules() {}

    /** True when the dinner's name or an ingredient holds chilli, sambal, sriracha or cayenne, or its name says spicy or hot. */
    public static boolean spicy(Dinner d) {
        String name = d.name().toLowerCase(Locale.ROOT);
        if (SPICY_ANYWHERE.matcher(name).find() || SPICY_NAME_WORD.matcher(name).find()) {
            return true;
        }
        return d.ingredients().stream().anyMatch(i -> SPICY_ANYWHERE.matcher(i.name().toLowerCase(Locale.ROOT)).find());
    }

    /** What is wrong with one dinner on its own: name, ingredients, steps, spice, and the day. */
    public static List<String> dinnerProblems(Dinner d) {
        List<String> out = new ArrayList<>();
        String label = "'" + d.name() + "'";
        if (d.name().isBlank()) {
            out.add("a dinner has no name");
        }
        if (d.day() == null || !Plan.DINNER_DAYS.contains(d.day())) {
            out.add(label + " is on " + d.day() + ": dinners go on Monday, Tuesday, Wednesday, Thursday, Saturday or Sunday, never Friday");
        }
        if (d.ingredients().isEmpty()) {
            out.add(label + " has no ingredients");
        }
        for (Ingredient i : d.ingredients()) {
            if (i.name().isBlank() || !(i.amount() > 0)) {
                out.add(label + " has an ingredient without a name or an amount for one person");
                break;
            }
        }
        if (d.steps().size() < MIN_STEPS || d.steps().size() > MAX_STEPS || d.steps().stream().anyMatch(String::isBlank)) {
            out.add(label + " has " + d.steps().size() + " steps, it needs " + MIN_STEPS + " to " + MAX_STEPS);
        }
        if (spicy(d)) {
            out.add(label + " is spicy (chilli, sambal, sriracha, cayenne, or spicy/hot in the name)");
        }
        return out;
    }

    /**
     * What is wrong with a set of dinners that should number {@code count}: each dinner's own problems, a repeated day
     * or dish, a dish in {@code bannedKeys} (the last 3 weeks, "never" dishes, other dinners), and, when
     * {@code mustUseStock}, a plan that uses nothing from the stock list.
     */
    public static List<String> problems(List<Dinner> dinners, int count, Set<String> bannedKeys, boolean mustUseStock) {
        List<String> out = new ArrayList<>();
        if (dinners.size() != count) {
            out.add("the plan has " + dinners.size() + " dinners, it needs exactly " + count);
        }
        Set<String> days = new HashSet<>();
        Set<String> names = new HashSet<>();
        for (Dinner d : dinners) {
            out.addAll(dinnerProblems(d));
            if (d.day() != null && !days.add(d.day().name())) {
                out.add("two dinners are on " + d.day());
            }
            String key = Dish.key(d.name());
            if (!names.add(key)) {
                out.add("'" + d.name() + "' is planned twice");
            }
            if (bannedKeys.contains(key)) {
                out.add("'" + d.name() + "' may not be planned (planned in the last 3 weeks, marked never, or already in this plan)");
            }
        }
        if (mustUseStock && dinners.stream().noneMatch(d -> d.ingredients().stream().anyMatch(i -> Plan.AT_HOME.equals(i.status())))) {
            out.add("no dinner uses anything from the stock list");
        }
        return out;
    }
}
