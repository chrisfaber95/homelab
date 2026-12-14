package dev.homelab.inbox.meal;

import dev.homelab.inbox.meal.Plan.Dinner;
import dev.homelab.inbox.meal.Plan.Ingredient;
import dev.homelab.inbox.stock.Stock;
import dev.homelab.inbox.stock.StockItem;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The weekly dinner flow (H-039, docs/meals.md): the current plan with its status, approve, swap, the shopping list made
 * on approval, and ticking its items into the stock list. One plan is current at a time (key {@code meal:plan} in
 * {@code kv}); a new week's plan replaces it. Posting to the conversation and speaking go through {@link Out}.
 */
public class PlanFlow {

    public static final String KEY = "meal:plan";

    /** Where the flow's messages go: the conversation (a card; Discord relays it) and kitt's timed speech. */
    public interface Out {
        void card(String text, String ref);

        /** Kitt says the plan is ready; English and Dutch wording, the box picks by kitt's language. */
        void speak(String en, String nl);
    }

    /** One line of the shopping list; {@code stocked} is the amount that ticking added to the stock list. */
    public record Item(String name, double amount, String unit, boolean ticked, Double stocked) {
        public String id() {
            return new StockItem(name, amount, unit).key() + "|" + (unit == null ? "" : unit);
        }

        public String text() {
            return new StockItem(name, amount, unit).text();
        }
    }

    /** The current plan; {@code items} is null until it is approved. {@code version} counts every change of the plan. */
    public record State(Plan plan, boolean approved, List<Item> items, int version) {}

    private final MealPlanner planner;
    private final PlanHistory history;
    private final Stock stock;
    private final Stock.Persist persist;
    private final Out out;
    private final JsonMapper json = JsonMapper.builder().build();

    private volatile EveningJob evening;

    /** Set by the wiring: the cooked or skipped state of each dinner then shows in {@link #snapshot()}. */
    public void attachEvening(EveningJob e) {
        this.evening = e;
    }

    public PlanFlow(MealPlanner planner, PlanHistory history, Stock stock, Stock.Persist persist, Out out) {
        this.planner = planner;
        this.history = history;
        this.stock = stock;
        this.persist = persist;
        this.out = out;
    }

    // ---- operations -------------------------------------------------------------------------------------------

    public synchronized Optional<State> current() {
        String raw = persist.load().orElse(null);
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        JsonNode n = json.readTree(raw);
        List<Dinner> dinners = new ArrayList<>();
        for (JsonNode d : n.path("dinners")) {
            List<Ingredient> ing = new ArrayList<>();
            for (JsonNode i : d.path("ingredients")) {
                ing.add(new Ingredient(i.path("name").asString(""), i.path("amount").asDouble(0),
                        i.path("unit").isString() ? i.path("unit").asString() : null, i.path("status").asString(Plan.TO_BUY)));
            }
            List<String> steps = new ArrayList<>();
            d.path("steps").forEach(s -> steps.add(s.asString("")));
            dinners.add(new Dinner(DayOfWeek.valueOf(d.path("day").asString("")), d.path("name").asString(""), ing, steps));
        }
        Plan plan = new Plan(LocalDate.parse(n.path("monday").asString("")), dinners, n.path("big_shop").asBoolean(false));
        List<Item> items = null;
        if (n.path("items").isArray()) {
            items = new ArrayList<>();
            for (JsonNode i : n.path("items")) {
                items.add(new Item(i.path("name").asString(""), i.path("amount").asDouble(0),
                        i.path("unit").isString() ? i.path("unit").asString() : null, i.path("ticked").asBoolean(false),
                        i.path("stocked").isNumber() ? i.path("stocked").asDouble() : null));
            }
        }
        return Optional.of(new State(plan, n.path("approved").asBoolean(false), items, n.path("version").asInt(1)));
    }

    /** Makes the plan for the week of {@code monday}, stores it as the current plan, posts the card and speaks. */
    public synchronized State generate(LocalDate monday) {
        Plan plan = planner.generate(monday);
        State s = save(new State(plan, false, null, 1));
        out.card(planText(plan), "meal:plan:" + monday + ":" + s.version());
        out.speak(spoken(plan, false), spoken(plan, true));
        return s;
    }

    /** Approves the current plan: records its dishes in the 3-week history and makes the shopping list. */
    public synchronized State approve() {
        State s = current().orElseThrow(() -> new IllegalStateException("there is no plan to approve"));
        if (s.approved()) {
            throw new IllegalStateException("the plan for " + s.plan().monday() + " is already approved");
        }
        history.record(s.plan().monday(), names(s.plan()));
        State next = save(new State(s.plan(), true, shopping(s.plan(), List.of()), s.version() + 1));
        out.card(planText(next.plan()) + "\nApproved.", "meal:plan:" + s.plan().monday() + ":" + next.version());
        postShopping(next);
        return next;
    }

    /** Replaces the dinner on {@code day}; after approval the shopping list and the history follow. */
    public synchronized State swap(DayOfWeek day) {
        State s = current().orElseThrow(() -> new IllegalStateException("there is no plan to swap a dinner in"));
        Plan plan = planner.swap(s.plan(), day);
        State next;
        if (s.approved()) {
            history.record(plan.monday(), names(plan));
            next = save(new State(plan, true, shopping(plan, s.items()), s.version() + 1));
        } else {
            next = save(new State(plan, false, null, s.version() + 1));
        }
        out.card(planText(plan) + (s.approved() ? "\nApproved." : ""), "meal:plan:" + plan.monday() + ":" + next.version());
        if (next.approved()) {
            postShopping(next);
        }
        return next;
    }

    /** Ticks or unticks a shopping item: a tick adds it to the stock list with its amount, an untick takes it off again. */
    public synchronized State tick(String id, boolean ticked) {
        State s = current().orElseThrow(() -> new IllegalStateException("there is no plan"));
        if (s.items() == null) {
            throw new IllegalStateException("the plan is not approved, so there is no shopping list");
        }
        List<Item> items = new ArrayList<>();
        boolean found = false;
        for (Item i : s.items()) {
            if (!i.id().equals(id)) {
                items.add(i);
                continue;
            }
            found = true;
            if (ticked && !i.ticked()) {
                stock.add(List.of(new StockItem(i.name(), i.amount(), i.unit())));
                i = new Item(i.name(), i.amount(), i.unit(), true, i.amount());
            } else if (!ticked && i.ticked()) {
                stock.remove(List.of(new StockItem(i.name(), i.stocked(), i.unit())));
                i = new Item(i.name(), i.amount(), i.unit(), false, null);
            }
            items.add(i);
        }
        if (!found) {
            throw new IllegalArgumentException("no such item on the shopping list");
        }
        return save(new State(s.plan(), true, items, s.version()));
    }

    // ---- shopping list ----------------------------------------------------------------------------------------

    /**
     * Every "to buy" ingredient of the dinners; one that several dinners share (same name, same unit) is one line with the
     * amounts added up. Ticks of {@code before} are kept for the lines that are still on the list.
     */
    static List<Item> shopping(Plan plan, List<Item> before) {
        Map<String, Item> merged = new LinkedHashMap<>();
        for (Dinner d : plan.dinners()) {
            for (Ingredient i : d.ingredients()) {
                if (!Plan.TO_BUY.equals(i.status())) {
                    continue;
                }
                StockItem s = i.asStock();
                Item line = new Item(s.name(), s.amount() == null ? 0 : s.amount(), s.unit(), false, null);
                Item old = merged.get(line.id());
                merged.put(line.id(), old == null ? line : new Item(old.name(), round(old.amount() + line.amount()), old.unit(), false, null));
            }
        }
        List<Item> out = new ArrayList<>();
        for (Item i : merged.values()) {
            Item was = before.stream().filter(b -> b.id().equals(i.id()) && b.ticked()).findFirst().orElse(null);
            out.add(was == null ? i : new Item(i.name(), i.amount(), i.unit(), true, was.stocked()));
        }
        return out;
    }

    private static double round(double x) {
        return Math.round(x * 100) / 100.0;
    }

    private void postShopping(State s) {
        out.card(shoppingText(s), "meal:shopping:" + s.plan().monday() + ":" + s.version());
    }

    // ---- texts ------------------------------------------------------------------------------------------------

    static List<String> names(Plan plan) {
        return plan.dinners().stream().map(Dinner::name).toList();
    }

    static String dayName(DayOfWeek d) {
        return d.getDisplayName(TextStyle.FULL, Locale.ENGLISH);
    }

    public static String planText(Plan plan) {
        StringBuilder b = new StringBuilder("Dinner plan for " + plan.monday() + " to " + plan.monday().plusDays(6) + ":\n");
        for (DayOfWeek d : DayOfWeek.values()) {
            Dinner dinner = plan.dinners().stream().filter(x -> x.day() == d).findFirst().orElse(null);
            if (d == DayOfWeek.FRIDAY) {
                b.append("Friday: takeaway\n");
            } else if (dinner != null) {
                b.append(dayName(d)).append(": ").append(dinner.name()).append('\n');
            }
        }
        if (plan.bigShop()) {
            b.append(Plan.BIG_SHOP_TEXT).append(": ").append(plan.itemsToBuy()).append(" items to buy.\n");
        }
        return b.append("Reply 'yes' to approve, or 'swap Tuesday'.").toString().strip();
    }

    static String shoppingText(State s) {
        StringBuilder b = new StringBuilder("Shopping list for " + s.plan().monday() + ":\n");
        if (s.items().isEmpty()) {
            b.append("Nothing to buy: everything is at home.");
        }
        for (Item i : s.items()) {
            b.append("- ").append(i.text()).append('\n');
        }
        return b.toString().strip();
    }

    private static String spoken(Plan plan, boolean dutch) {
        List<String> parts = new ArrayList<>();
        for (Dinner d : plan.dinners()) {
            parts.add(dutch ? dutchDay(d.day()) + " " + d.name() : dayName(d.day()) + " " + d.name());
        }
        String last = parts.remove(parts.size() - 1);
        String list = parts.isEmpty() ? last : String.join(", ", parts) + (dutch ? " en " : " and ") + last;
        return dutch ? "Het eetplan voor volgende week is klaar: " + list + "."
                : "The dinner plan for next week is ready: " + list + ".";
    }

    static String dutchDay(DayOfWeek d) {
        return d.getDisplayName(TextStyle.FULL, Locale.forLanguageTag("nl"));
    }

    // ---- storage and the page ---------------------------------------------------------------------------------

    private State save(State s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("monday", s.plan().monday().toString());
        m.put("big_shop", s.plan().bigShop());
        m.put("approved", s.approved());
        m.put("version", s.version());
        List<Map<String, Object>> dinners = new ArrayList<>();
        for (Dinner d : s.plan().dinners()) {
            Map<String, Object> dm = new LinkedHashMap<>();
            dm.put("day", d.day().name());
            dm.put("name", d.name());
            List<Map<String, Object>> ing = new ArrayList<>();
            for (Ingredient i : d.ingredients()) {
                Map<String, Object> im = new LinkedHashMap<>();
                im.put("name", i.name());
                im.put("amount", i.amount());
                im.put("unit", i.unit());
                im.put("status", i.status());
                ing.add(im);
            }
            dm.put("ingredients", ing);
            dm.put("steps", d.steps());
            dinners.add(dm);
        }
        m.put("dinners", dinners);
        if (s.items() != null) {
            List<Map<String, Object>> items = new ArrayList<>();
            for (Item i : s.items()) {
                Map<String, Object> im = new LinkedHashMap<>();
                im.put("name", i.name());
                im.put("amount", i.amount());
                im.put("unit", i.unit());
                im.put("ticked", i.ticked());
                im.put("stocked", i.stocked());
                items.add(im);
            }
            m.put("items", items);
        }
        persist.save(json.writeValueAsString(m));
        return s;
    }

    /** The body of {@code GET /api/meals/plan}: the plan, its status and the shopping list with the tick state. */
    public Map<String, Object> snapshot() {
        Map<String, Object> o = new LinkedHashMap<>();
        State s = current().orElse(null);
        o.put("status", s == null ? "none" : s.approved() ? "approved" : "proposed");
        o.put("version", s == null ? 0 : s.version());
        Map<String, Object> planMap = s == null ? null : s.plan().toMap();
        EveningJob ev = evening;
        if (planMap != null && ev != null) {
            Map<DayOfWeek, String> outcomes = ev.outcomes(s.plan().monday());
            for (Object row : (List<?>) planMap.get("days")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> r = (Map<String, Object>) row;
                if ("dinner".equals(r.get("kind"))) {
                    r.put("state", outcomes.get(DayOfWeek.valueOf(((String) r.get("day")).toUpperCase(Locale.ROOT))));
                }
            }
        }
        o.put("plan", planMap);
        if (s == null || s.items() == null) {
            o.put("shopping", null);
            return o;
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Item i : s.items()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", i.id());
            r.put("name", i.name());
            r.put("amount", i.amount() == 0 ? null : i.amount());
            r.put("unit", i.unit());
            r.put("text", i.text());
            r.put("ticked", i.ticked());
            rows.add(r);
        }
        Map<String, Object> shop = new LinkedHashMap<>();
        shop.put("items", rows);
        shop.put("count", rows.size());
        shop.put("ticked_count", s.items().stream().filter(Item::ticked).count());
        o.put("shopping", shop);
        return o;
    }
}
