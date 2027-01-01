package dev.homelab.inbox.results;

import dev.homelab.inbox.core.ConnectionSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

/** What is already posted or closed: keys in {@code kv} that are written once, so a restart or a second tab repeats nothing. */
final class ResultClaims {

    private final ConnectionSource db;

    ResultClaims(ConnectionSource db) {
        this.db = db;
    }

    Optional<String> value(String key) {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement("SELECT value FROM kv WHERE key=?")) {
            st.setString(1, "results:" + key);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read results:" + key + ": " + e.getMessage(), e);
        }
    }

    /** Inserts once; false when the key was there before (another tab's request, an earlier run, a restart). */
    boolean claim(String key, String value) {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(
                "INSERT INTO kv (key, value) VALUES (?, ?) ON CONFLICT (key) DO NOTHING")) {
            st.setString(1, "results:" + key);
            st.setString(2, value);
            return st.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("cannot claim results:" + key + ": " + e.getMessage(), e);
        }
    }
}
