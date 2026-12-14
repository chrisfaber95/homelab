package dev.homelab.inbox.stock;

import dev.homelab.inbox.core.ConnectionSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.json.JsonMapper;

/**
 * The stock list of what is at home (H-039), kept as one JSON array under the key {@code stock:items} in the {@code kv}
 * table, the box's place for small state. The three functions later features call are {@link #add}, {@link #remove} and
 * {@link #set}; each takes one item ({@code List.of(item)}) or a list. Chat uses {@link #set} for "I have ...".
 */
public class Stock {

    static final String KEY = "stock:items";

    /** Where the list is kept; the kv table in production, memory in tests. */
    public interface Persist {
        Optional<String> load();

        void save(String json);
    }

    private final Persist persist;
    private final JsonMapper json = JsonMapper.builder().build();

    public Stock(Persist persist) {
        this.persist = persist;
    }

    public static Stock inKv(ConnectionSource db) {
        return new Stock(new Persist() {
            @Override
            public Optional<String> load() {
                try (Connection c = db.open(); PreparedStatement st = c.prepareStatement("SELECT value FROM kv WHERE key=?")) {
                    st.setString(1, KEY);
                    try (ResultSet rs = st.executeQuery()) {
                        return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
                    }
                } catch (SQLException e) {
                    throw new IllegalStateException("cannot read the stock list: " + e.getMessage(), e);
                }
            }

            @Override
            public void save(String value) {
                try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(
                        "INSERT INTO kv (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value=EXCLUDED.value")) {
                    st.setString(1, KEY);
                    st.setString(2, value);
                    st.executeUpdate();
                } catch (SQLException e) {
                    throw new IllegalStateException("cannot write the stock list: " + e.getMessage(), e);
                }
            }
        });
    }

    /** The current list, in the order the items were first added. */
    public synchronized List<StockItem> list() {
        return new ArrayList<>(read().values());
    }

    /**
     * Adds to the stock: an item that is already there gets the amounts added up when the units agree; with an unknown
     * amount on either side the known amount is kept; with different units the new amount replaces the old one.
     */
    public synchronized List<StockItem> add(List<StockItem> items) {
        Map<String, StockItem> all = read();
        for (StockItem item : items) {
            if (item.name().isEmpty()) {
                continue;
            }
            StockItem old = all.get(item.key());
            all.put(item.key(), old == null ? item : merge(old, item));
        }
        return write(all);
    }

    /**
     * Takes from the stock; never an error. No amount in the call, an unknown amount in the stock, or more than is there:
     * the item is dropped. A different unit than the stock's leaves the item as it is. An item not in stock is ignored.
     */
    public synchronized List<StockItem> remove(List<StockItem> items) {
        Map<String, StockItem> all = read();
        for (StockItem item : items) {
            StockItem old = all.get(item.key());
            if (old == null) {
                continue;
            }
            if (item.amount() == null || old.amount() == null) {
                all.remove(item.key());
            } else if (java.util.Objects.equals(old.unit(), item.unit())) {
                double left = old.amount() - item.amount();
                if (left > 1e-9) {
                    all.put(item.key(), new StockItem(old.name(), left, old.unit()));
                } else {
                    all.remove(item.key());
                }
            }
        }
        return write(all);
    }

    /** Sets the items as said ("I have 2 leeks"): the amount replaces the old one; no amount keeps the old one. */
    public synchronized List<StockItem> set(List<StockItem> items) {
        Map<String, StockItem> all = read();
        for (StockItem item : items) {
            if (item.name().isEmpty()) {
                continue;
            }
            StockItem old = all.get(item.key());
            all.put(item.key(), old != null && item.amount() == null ? new StockItem(item.name(), old.amount(), old.unit()) : item);
        }
        return write(all);
    }

    /** Keeps the item but forgets its amount ("less rice": the amount is no longer right and is not guessed). */
    public synchronized List<StockItem> forgetAmount(List<StockItem> items) {
        Map<String, StockItem> all = read();
        for (StockItem item : items) {
            if (!item.name().isEmpty()) {
                all.put(item.key(), StockItem.of(item.name()));
            }
        }
        return write(all);
    }

    private static StockItem merge(StockItem old, StockItem add) {
        if (add.amount() == null) {
            return new StockItem(add.name(), old.amount(), old.unit());
        }
        if (old.amount() == null || !java.util.Objects.equals(old.unit(), add.unit())) {
            return add;
        }
        return new StockItem(add.name(), old.amount() + add.amount(), old.unit());
    }

    private List<StockItem> write(Map<String, StockItem> all) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (StockItem i : all.values()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", i.name());
            row.put("amount", i.amount());
            row.put("unit", i.unit());
            rows.add(row);
        }
        persist.save(json.writeValueAsString(rows));
        return new ArrayList<>(all.values());
    }

    private Map<String, StockItem> read() {
        Map<String, StockItem> all = new LinkedHashMap<>();
        String raw = persist.load().orElse("[]");
        for (tools.jackson.databind.JsonNode n : json.readTree(raw)) {
            StockItem i = new StockItem(n.path("name").asString(""),
                    n.path("amount").isNumber() ? n.path("amount").asDouble() : null, n.path("unit").asString(null));
            if (!i.name().isEmpty()) {
                all.put(i.key(), i);
            }
        }
        return all;
    }

    /** The body of {@code GET /api/stock}. */
    public Map<String, Object> snapshot() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (StockItem i : list()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", i.name());
            row.put("amount", i.amount());
            row.put("unit", i.unit());
            row.put("text", i.text());
            rows.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", rows);
        out.put("count", rows.size());
        return out;
    }
}
