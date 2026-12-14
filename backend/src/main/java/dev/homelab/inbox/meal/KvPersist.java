package dev.homelab.inbox.meal;

import dev.homelab.inbox.core.ConnectionSource;
import dev.homelab.inbox.stock.Stock;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

/** One JSON value under a key of the {@code kv} table, the box's place for small state (as the stock list uses it). */
final class KvPersist implements Stock.Persist {

    private final ConnectionSource db;
    private final String key;

    KvPersist(ConnectionSource db, String key) {
        this.db = db;
        this.key = key;
    }

    @Override
    public Optional<String> load() {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement("SELECT value FROM kv WHERE key=?")) {
            st.setString(1, key);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read " + key + ": " + e.getMessage(), e);
        }
    }

    @Override
    public void save(String value) {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(
                "INSERT INTO kv (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value=EXCLUDED.value")) {
            st.setString(1, key);
            st.setString(2, value);
            st.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("cannot write " + key + ": " + e.getMessage(), e);
        }
    }
}
