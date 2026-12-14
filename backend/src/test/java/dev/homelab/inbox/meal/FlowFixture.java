package dev.homelab.inbox.meal;

import dev.homelab.inbox.stock.Stock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the weekly flow tests share (H-039): in-memory storage, a plan generator whose model walks through a fixed pool of
 * safe dishes, and an output that records the cards and the speech. Public so the door tests can use it too.
 */
public final class FlowFixture {

    record D(String name, String... ing) {}

    /** Ingredients as name, amount, unit (empty unit: counted). Tomatoes, onions and eggs are shared by dishes. */
    static final List<D> POOL = List.of(
            new D("Tomato pasta", "pasta:100:g", "tomatoes:200:g", "onion:1:"),
            new D("Shakshuka", "eggs:2:", "tomatoes:300:g", "onion:1:"),
            new D("Fried rice with egg", "rice:80:g", "eggs:2:", "peas:50:g"),
            new D("Salmon with broccoli", "salmon:150:g", "broccoli:200:g", "lemon:1:"),
            new D("Mushroom risotto", "rice:80:g", "mushrooms:150:g", "parmesan:30:g"),
            new D("Pea omelette", "eggs:3:", "peas:50:g", "mint:5:g"),
            new D("Baked cod", "cod:150:g", "potatoes:300:g", "butter:20:g"));

    public final AtomicReference<String> stockJson = new AtomicReference<>();
    public final AtomicReference<String> historyJson = new AtomicReference<>();
    public final AtomicReference<String> marksJson = new AtomicReference<>();
    public final AtomicReference<String> planJson = new AtomicReference<>();
    public final Stock stock = new Stock(mem(stockJson));
    public final PlanHistory history = new PlanHistory(mem(historyJson));
    public final DishMarks marks = new DishMarks(mem(marksJson));
    public final List<String> cards = new ArrayList<>();
    public final List<String> refs = new ArrayList<>();
    public final List<String> spoken = new ArrayList<>();
    public final AtomicInteger modelCalls = new AtomicInteger();
    private final AtomicInteger next = new AtomicInteger();
    public final MealPlanner planner = new MealPlanner(stock, marks, history, this::model, 4);
    public final PlanFlow flow = new PlanFlow(planner, history, stock, mem(planJson), new PlanFlow.Out() {
        @Override
        public void card(String text, String ref) {
            cards.add(text);
            refs.add(ref);
        }

        @Override
        public void speak(String en, String nl) {
            spoken.add(en);
        }
    });

    public static Stock.Persist mem(AtomicReference<String> ref) {
        return new Stock.Persist() {
            public Optional<String> load() {
                return Optional.ofNullable(ref.get());
            }

            public void save(String json) {
                ref.set(json);
            }
        };
    }

    private static final Pattern FOR_DAY = Pattern.compile("another dinner for (\\w+)");

    private String model(String system, String prompt) {
        modelCalls.incrementAndGet();
        Matcher swap = FOR_DAY.matcher(prompt);
        if (swap.find()) {
            return "{\"dinners\":[" + dish(POOL.get(next.getAndIncrement() % POOL.size()), swap.group(1)) + "]}";
        }
        List<String> days = List.of("Monday", "Tuesday", "Wednesday", "Thursday");
        StringBuilder b = new StringBuilder("{\"dinners\":[");
        for (int i = 0; i < 4; i++) {
            b.append(i == 0 ? "" : ",").append(dish(POOL.get(next.getAndIncrement() % POOL.size()), days.get(i)));
        }
        return b.append("]}").toString();
    }

    private static String dish(D d, String day) {
        StringBuilder ing = new StringBuilder();
        for (String i : d.ing()) {
            String[] p = i.split(":", -1);
            ing.append(ing.length() == 0 ? "" : ",").append("{\"name\":\"").append(p[0]).append("\",\"amount\":").append(p[1])
                    .append(",\"unit\":").append(p[2].isEmpty() ? "null" : "\"" + p[2] + "\"").append("}");
        }
        return "{\"day\":\"" + day + "\",\"name\":\"" + d.name() + "\",\"ingredients\":[" + ing
                + "],\"steps\":[\"One\",\"Two\",\"Three\",\"Four\"]}";
    }
}
