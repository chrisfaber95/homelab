package dev.homelab.inbox.meal;

import dev.homelab.inbox.stock.Stock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The dishes that were planned, per week (H-039): the dish history the generator reads for the 3-week rule. A week is
 * recorded by its Monday with {@link #record}; recording a week again replaces it. Whoever approves a plan records its
 * 4 dishes here (the approval is another task); until then an unapproved plan does not count. Kept as a JSON array under
 * the key {@code meal:history} in the {@code kv} table.
 */
public class PlanHistory {

    public static final String KEY = "meal:history";
    /** A dish is not planned again within this many weeks. */
    public static final int WEEKS = 3;

    public record Week(LocalDate monday, List<String> dishes) {}

    private final Stock.Persist persist;
    private final JsonMapper json = JsonMapper.builder().build();

    public PlanHistory(Stock.Persist persist) {
        this.persist = persist;
    }

    public synchronized void record(LocalDate monday, List<String> dishes) {
        Map<LocalDate, List<String>> all = read();
        all.put(monday, List.copyOf(dishes));
        List<Map<String, Object>> rows = new ArrayList<>();
        all.forEach((d, names) -> rows.add(Map.of("monday", d.toString(), "dishes", names)));
        persist.save(json.writeValueAsString(rows));
    }

    public synchronized List<Week> weeks() {
        List<Week> out = new ArrayList<>();
        read().forEach((d, names) -> out.add(new Week(d, names)));
        return out;
    }

    /** The weeks that count for a plan starting on {@code monday}: the {@value #WEEKS} weeks before it. */
    public List<Week> previous(LocalDate monday) {
        LocalDate from = monday.minusWeeks(WEEKS);
        return weeks().stream().filter(w -> !w.monday().isBefore(from) && w.monday().isBefore(monday)).toList();
    }

    /** The last Monday a dish was planned, any time before {@code monday}; null if never. */
    public LocalDate lastPlanned(String dish, LocalDate monday) {
        LocalDate last = null;
        for (Week w : weeks()) {
            if (w.monday().isBefore(monday) && w.dishes().stream().anyMatch(n -> Dish.key(n).equals(Dish.key(dish)))
                    && (last == null || w.monday().isAfter(last))) {
                last = w.monday();
            }
        }
        return last;
    }

    private Map<LocalDate, List<String>> read() {
        Map<LocalDate, List<String>> all = new LinkedHashMap<>();
        for (JsonNode n : json.readTree(persist.load().orElse("[]"))) {
            List<String> names = new ArrayList<>();
            for (JsonNode d : n.path("dishes")) {
                names.add(d.asString(""));
            }
            all.put(LocalDate.parse(n.path("monday").asString("")), names);
        }
        return all;
    }
}
