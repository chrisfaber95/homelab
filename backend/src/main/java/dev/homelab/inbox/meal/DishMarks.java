package dev.homelab.inbox.meal;

import dev.homelab.inbox.stock.KvPersist;
import dev.homelab.inbox.stock.Stock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Chris's marks on dishes (H-039): a favourite comes up more often in the plan, a "never" dish is kept out of every plan.
 * One mark per dish; setting a new one replaces the old, and {@link #clear} takes it off. Kept as a JSON array under the
 * key {@code meal:marks} in the {@code kv} table.
 */
public class DishMarks {

    public static final String KEY = "meal:marks";

    public enum Mark {
        FAVOURITE, NEVER;

        public String word() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    public record Marked(String name, Mark mark) {}

    private final Stock.Persist persist;
    private final JsonMapper json = JsonMapper.builder().build();

    public DishMarks(Stock.Persist persist) {
        this.persist = persist;
    }

    public static DishMarks inKv(dev.homelab.inbox.core.ConnectionSource db) {
        return new DishMarks(new KvPersist(db, KEY));
    }

    public synchronized void set(String name, Mark mark) {
        String key = Dish.key(name);
        if (key.isEmpty()) {
            throw new IllegalArgumentException("a dish needs a name");
        }
        Map<String, Marked> all = read();
        all.put(key, new Marked(name.strip(), mark));
        write(all);
    }

    public synchronized boolean clear(String name) {
        Map<String, Marked> all = read();
        boolean had = all.remove(Dish.key(name)) != null;
        write(all);
        return had;
    }

    public synchronized Optional<Mark> markOf(String name) {
        Marked m = read().get(Dish.key(name));
        return m == null ? Optional.empty() : Optional.of(m.mark());
    }

    public synchronized List<Marked> all() {
        return new ArrayList<>(read().values());
    }

    /** Dish keys of every dish marked "never". */
    public List<Marked> nevers() {
        return all().stream().filter(m -> m.mark() == Mark.NEVER).toList();
    }

    public List<Marked> favourites() {
        return all().stream().filter(m -> m.mark() == Mark.FAVOURITE).toList();
    }

    /** The body of {@code GET /api/meals/marks}. */
    public Map<String, Object> snapshot() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Marked m : all()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", m.name());
            row.put("mark", m.mark().word());
            rows.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", rows);
        out.put("count", rows.size());
        return out;
    }

    private void write(Map<String, Marked> all) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Marked m : all.values()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", m.name());
            row.put("mark", m.mark().word());
            rows.add(row);
        }
        persist.save(json.writeValueAsString(rows));
    }

    private Map<String, Marked> read() {
        Map<String, Marked> all = new LinkedHashMap<>();
        for (JsonNode n : json.readTree(persist.load().orElse("[]"))) {
            String name = n.path("name").asString("");
            String mark = n.path("mark").asString("");
            for (Mark m : Mark.values()) {
                if (m.word().equals(mark) && !Dish.key(name).isEmpty()) {
                    all.put(Dish.key(name), new Marked(name, m));
                }
            }
        }
        return all;
    }
}
