package dev.homelab.inbox.meal;

import dev.homelab.inbox.meal.DishMarks.Marked;
import dev.homelab.inbox.meal.Plan.Dinner;
import dev.homelab.inbox.meal.Plan.Ingredient;
import dev.homelab.inbox.stock.Stock;
import dev.homelab.inbox.stock.StockItem;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The dinner plan generator (H-039, docs/meals.md). Inputs: the stock list, the dish history and Chris's dish marks. The
 * model proposes the dinners; everything that matters is then done and checked in code: the ingredients are marked "at
 * home" or "to buy" against the stock list, and the dinners are validated with {@link PlanRules}. A plan that fails is
 * asked for again (with the problems named) up to {@code tries} times, then {@link PlanFailed}.
 */
public class MealPlanner {

    private static final Logger LOG = LoggerFactory.getLogger(MealPlanner.class);
    /** At or below this many items on the stock list the plan is flagged "big shop this week". */
    public static final int BIG_SHOP_MAX_STOCK = 3;
    static final List<DayOfWeek> DAYS_IN_ORDER = List.of(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY,
            DayOfWeek.THURSDAY, DayOfWeek.SATURDAY, DayOfWeek.SUNDAY);

    static final String SYSTEM = """
            You plan dinners for one person, Chris, who eats alone. Answer with one JSON object and nothing else.
            Rules: portions for ONE person, with a number for every amount. Nothing spicy: no chilli, sambal, sriracha or
            cayenne anywhere, and no 'spicy' or 'hot' in a dish name. Each dinner has 4 to 6 short steps that can be read
            out loud. Use what is at home where it makes a real dish, and name an ingredient exactly as the stock list
            does. Use g and ml for weights and volumes. Never use a dish you are told to leave out.
            Format: {"dinners":[{"day":"Monday","name":"...","ingredients":[{"name":"...","amount":200,"unit":"g"}],
            "steps":["...","...","...","..."]}]}. "unit" may be null for things you count.
            """;

    private final Stock stock;
    private final DishMarks marks;
    private final PlanHistory history;
    private final MealModel model;
    private final int tries;
    private final JsonMapper json = JsonMapper.builder().build();

    public MealPlanner(Stock stock, DishMarks marks, PlanHistory history, MealModel model, int tries) {
        this.stock = stock;
        this.marks = marks;
        this.history = history;
        this.model = model;
        this.tries = Math.max(1, tries);
    }

    /** The plan for the week that starts on {@code monday}. */
    public Plan generate(LocalDate monday) {
        if (monday.getDayOfWeek() != DayOfWeek.MONDAY) {
            throw new IllegalArgumentException(monday + " is not a Monday");
        }
        List<StockItem> inStock = stock.list();
        Set<String> banned = bannedKeys(monday);
        String favourite = favouriteToInclude(monday);
        List<String> problems = List.of();
        for (int attempt = 1; attempt <= tries; attempt++) {
            String prompt = generatePrompt(monday, inStock, favourite, problems);
            problems = new ArrayList<>();
            List<Dinner> dinners = parse(model.ask(SYSTEM, prompt), null, problems);
            if (problems.isEmpty()) {
                dinners = mark(dinners, inStock);
                problems.addAll(PlanRules.problems(dinners, PlanRules.DINNERS, banned, !inStock.isEmpty()));
                if (favourite != null && dinners.stream().noneMatch(d -> Dish.key(d.name()).equals(Dish.key(favourite)))) {
                    problems.add("the favourite '" + favourite + "' must be one of the dinners");
                }
            }
            if (problems.isEmpty()) {
                return new Plan(monday, sorted(dinners), inStock.size() <= BIG_SHOP_MAX_STOCK);
            }
            LOG.info("plan for {} rejected on try {}: {}", monday, attempt, problems);
        }
        throw new PlanFailed(tries, problems);
    }

    /**
     * Replaces the dinner on {@code day} with a new one under the same rules; the other dinners are returned as they are.
     * The new dinner is marked against the stock list as it is now, and may not be the old dish, one of the other
     * dinners, a dish of the last 3 weeks or a "never" dish.
     */
    public Plan swap(Plan plan, DayOfWeek day) {
        Dinner old = plan.dinners().stream().filter(d -> d.day() == day).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no dinner is planned on " + day));
        List<Dinner> others = plan.dinners().stream().filter(d -> d != old).toList();
        List<StockItem> inStock = stock.list();
        Set<String> banned = bannedKeys(plan.monday());
        banned.add(Dish.key(old.name()));
        others.forEach(d -> banned.add(Dish.key(d.name())));
        List<String> problems = List.of();
        for (int attempt = 1; attempt <= tries; attempt++) {
            String prompt = swapPrompt(plan.monday(), day, old, others, inStock, problems);
            problems = new ArrayList<>();
            List<Dinner> got = parse(model.ask(SYSTEM, prompt), day, problems);
            if (problems.isEmpty()) {
                got = mark(got, inStock);
                // a single new dinner: check it with the banned set (the other dinners and the old dish are in it)
                problems.addAll(PlanRules.problems(got, 1, banned, false));
            }
            if (problems.isEmpty()) {
                List<Dinner> all = new ArrayList<>(others);
                all.add(got.get(0));
                return new Plan(plan.monday(), sorted(all), plan.bigShop());
            }
            LOG.info("swap of {} on {} rejected on try {}: {}", old.name(), day, attempt, problems);
        }
        throw new PlanFailed(tries, problems);
    }

    // ---- inputs -------------------------------------------------------------------------------------------------

    /** Dishes of the last 3 weeks and every "never" dish, as keys. */
    private Set<String> bannedKeys(LocalDate monday) {
        Set<String> banned = new LinkedHashSet<>();
        history.previous(monday).forEach(w -> w.dishes().forEach(n -> banned.add(Dish.key(n))));
        marks.nevers().forEach(m -> banned.add(Dish.key(m.name())));
        return banned;
    }

    /**
     * The favourite this plan must hold, if any: favourites that were not planned in the last 3 weeks are due, and the
     * one that was planned longest ago (or never) goes first. That is what makes a favourite come up more often than
     * other dishes: whenever one is due, it is in the plan.
     */
    private String favouriteToInclude(LocalDate monday) {
        Set<String> banned = bannedKeys(monday);
        return marks.favourites().stream().map(Marked::name).filter(n -> !banned.contains(Dish.key(n)))
                .min(Comparator.comparing((String n) -> history.lastPlanned(n, monday),
                        Comparator.nullsFirst(Comparator.naturalOrder())).thenComparing(Dish::key))
                .orElse(null);
    }

    // ---- prompts ------------------------------------------------------------------------------------------------

    private String generatePrompt(LocalDate monday, List<StockItem> inStock, String favourite, List<String> problems) {
        StringBuilder p = new StringBuilder();
        p.append("Plan 4 dinners for the week of ").append(monday).append(" (Monday) to ").append(monday.plusDays(6))
                .append(" (Sunday). Put them on 4 different days of Monday, Tuesday, Wednesday, Thursday, Saturday, Sunday. ")
                .append("Never Friday (that is takeaway).\n");
        p.append(stockLine(inStock));
        if (favourite != null) {
            p.append("One of the 4 dinners must be Chris's favourite: ").append(favourite).append(".\n");
        }
        appendAvoid(p, monday);
        appendProblems(p, problems);
        return p.toString();
    }

    private String swapPrompt(LocalDate monday, DayOfWeek day, Dinner old, List<Dinner> others, List<StockItem> inStock,
            List<String> problems) {
        StringBuilder p = new StringBuilder();
        p.append("Chris wants another dinner for ").append(day.getDisplayName(TextStyle.FULL, Locale.ENGLISH))
                .append(" of the week of ").append(monday).append(". Answer with one dinner on that day (one entry in \"dinners\").\n");
        p.append("Not this dish, and none of the other dinners of the week: ").append(old.name());
        others.forEach(d -> p.append(", ").append(d.name()));
        p.append(".\n");
        p.append(stockLine(inStock));
        appendAvoid(p, monday);
        appendProblems(p, problems);
        return p.toString();
    }

    private String stockLine(List<StockItem> inStock) {
        if (inStock.isEmpty()) {
            return "The stock list is empty: everything has to be bought.\n";
        }
        StringBuilder s = new StringBuilder("At home (the stock list): ");
        s.append(String.join(", ", inStock.stream().map(StockItem::text).toList())).append(".\n");
        return s.toString();
    }

    private void appendAvoid(StringBuilder p, LocalDate monday) {
        List<String> recent = history.previous(monday).stream().flatMap(w -> w.dishes().stream()).toList();
        if (!recent.isEmpty()) {
            p.append("Planned in the last 3 weeks, do not use again: ").append(String.join(", ", recent)).append(".\n");
        }
        List<String> never = marks.nevers().stream().map(Marked::name).toList();
        if (!never.isEmpty()) {
            p.append("Chris never wants these: ").append(String.join(", ", never)).append(".\n");
        }
    }

    private void appendProblems(StringBuilder p, List<String> problems) {
        if (!problems.isEmpty()) {
            p.append("Your last answer was rejected: ").append(String.join("; ", problems)).append(". Fix this.\n");
        }
    }

    // ---- reading the answer and marking ---------------------------------------------------------------------------

    /** The dinners in the model's text; what cannot be read is added to {@code problems}. {@code onlyDay} overrides the day. */
    List<Dinner> parse(String text, DayOfWeek onlyDay, List<String> problems) {
        int from = text == null ? -1 : text.indexOf('{');
        int to = text == null ? -1 : text.lastIndexOf('}');
        if (from < 0 || to <= from) {
            problems.add("the answer is not a JSON object");
            return List.of();
        }
        JsonNode root;
        try {
            root = json.readTree(text.substring(from, to + 1));
        } catch (RuntimeException e) {
            problems.add("the answer is not valid JSON");
            return List.of();
        }
        List<Dinner> out = new ArrayList<>();
        for (JsonNode n : root.path("dinners")) {
            DayOfWeek day = onlyDay != null ? onlyDay : dayOf(n.path("day").asString(""));
            if (day == null) {
                problems.add("'" + n.path("name").asString("") + "' has no day that can be read");
                continue;
            }
            List<Ingredient> ing = new ArrayList<>();
            for (JsonNode i : n.path("ingredients")) {
                ing.add(ingredient(i));
            }
            List<String> steps = new ArrayList<>();
            for (JsonNode s : n.path("steps")) {
                steps.add(s.asString("").strip());
            }
            out.add(new Dinner(day, n.path("name").asString("").strip(), ing, steps));
        }
        if (out.isEmpty() && problems.isEmpty()) {
            problems.add("the answer has no dinners");
        }
        return out;
    }

    private static DayOfWeek dayOf(String s) {
        for (DayOfWeek d : DayOfWeek.values()) {
            if (d.getDisplayName(TextStyle.FULL, Locale.ENGLISH).equalsIgnoreCase(s.strip())) {
                return d;
            }
        }
        return null;
    }

    private static Ingredient ingredient(JsonNode i) {
        double amount = 0;
        JsonNode a = i.path("amount");
        if (a.isNumber()) {
            amount = a.asDouble();
        } else if (a.isString()) {
            try {
                amount = Double.parseDouble(a.asString().strip());
            } catch (NumberFormatException e) {
                amount = 0;
            }
        }
        String unit = i.path("unit").isString() ? i.path("unit").asString().strip().toLowerCase(Locale.ROOT) : null;
        if (unit != null) {
            switch (unit) {
                case "kg", "kilo", "kilogram" -> { amount *= 1000; unit = "g"; }
                case "l", "liter", "litre" -> { amount *= 1000; unit = "ml"; }
                case "gram", "grams" -> unit = "g";
                case "cl" -> { amount *= 10; unit = "ml"; }
                case "dl" -> { amount *= 100; unit = "ml"; }
                default -> { }
            }
        }
        return new Ingredient(i.path("name").asString("").strip(), amount, unit == null || unit.isEmpty() ? null : unit, null);
    }

    /** Marks every ingredient "at home" or "to buy" by comparing it with the stock list; the model's word is not used. */
    static List<Dinner> mark(List<Dinner> dinners, List<StockItem> inStock) {
        List<Dinner> out = new ArrayList<>();
        for (Dinner d : dinners) {
            List<Ingredient> ing = new ArrayList<>();
            for (Ingredient i : d.ingredients()) {
                ing.add(new Ingredient(i.name(), i.amount(), i.unit(), atHome(i, inStock) ? Plan.AT_HOME : Plan.TO_BUY));
            }
            out.add(new Dinner(d.day(), d.name(), ing, d.steps()));
        }
        return out;
    }

    /** At home: the stock has the item, and when both amounts are known in the same unit, enough of it. */
    static boolean atHome(Ingredient i, List<StockItem> inStock) {
        StockItem want = i.asStock();
        for (StockItem have : inStock) {
            if (!have.key().equals(want.key())) {
                continue;
            }
            if (have.amount() != null && want.amount() != null && Objects.equals(have.unit(), want.unit())) {
                return have.amount() + 1e-9 >= want.amount();
            }
            return true;
        }
        return false;
    }

    private static List<Dinner> sorted(List<Dinner> dinners) {
        return dinners.stream().sorted(Comparator.comparingInt(d -> DAYS_IN_ORDER.indexOf(d.day()))).toList();
    }
}
