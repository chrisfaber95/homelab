package dev.homelab.inbox.announce;

import dev.homelab.inbox.core.ConnectionSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the announcer keeps in the {@code kv} table (H-035): the claim on each event ({@code announced:<event id>}, inserted
 * once, so an event is announced once across restarts, reloads and tabs), the announcements themselves
 * ({@code announcement:<id>}), the settings and visit times ({@code announce:<name>}), the count of spoken announcements
 * per day and the offers already taken.
 */
public class AnnounceStore {

    static final String CLAIM = "announced:";
    static final String ANNOUNCEMENT = "announcement:";
    static final String SETTING = "announce:";
    static final int KEEP_DAYS = 30;

    private final ConnectionSource db;
    private final JsonMapper json = JsonMapper.builder().build();

    public AnnounceStore(ConnectionSource db) {
        this.db = db;
    }

    // ---- settings and small state ----

    public Optional<String> get(String name) {
        return read(SETTING + name);
    }

    public void put(String name, String value) {
        write(SETTING + name, value);
    }

    public void remove(String name) {
        delete(SETTING + name);
    }

    // ---- claims ----

    /** Claims the event for {@code how} ({@code kitt}, {@code discord}, {@code greeting}, {@code off}); false if it was claimed before. */
    public boolean claim(String eventId, String how, String at) {
        return insert(CLAIM + eventId, how + "|" + at);
    }

    /** How the event was claimed, or empty when it was not. */
    public Optional<String> claimOf(String eventId) {
        return read(CLAIM + eventId).map(v -> v.contains("|") ? v.substring(0, v.indexOf('|')) : v);
    }

    /** A one-shot flag (an offer that was taken); false if it was set before. */
    public boolean once(String key) {
        return insert(SETTING + "once:" + key, "1");
    }

    public void forget(String key) {
        delete(SETTING + "once:" + key);
    }

    // ---- the day's spoken count ----

    /** Counts one more spoken announcement for {@code day} unless {@code cap} is reached. True when it was counted. */
    public boolean countSpoken(String day, int cap) {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(
                "INSERT INTO kv (key, value) VALUES (?, '1') ON CONFLICT (key) DO UPDATE "
                        + "SET value = (kv.value::int + 1)::text WHERE kv.value::int < ? RETURNING value")) {
            st.setString(1, SETTING + "spoken:" + day);
            st.setInt(2, cap);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot count spoken announcements: " + e.getMessage(), e);
        }
    }

    public int spoken(String day) {
        return get("spoken:" + day).map(Integer::parseInt).orElse(0);
    }

    // ---- announcements ----

    public void save(Map<String, Object> announcement) {
        write(ANNOUNCEMENT + announcement.get("id"), json.writeValueAsString(announcement));
    }

    public Optional<Map<String, Object>> find(String id) {
        return read(ANNOUNCEMENT + id).map(this::parse);
    }

    /** The newest announcements first. */
    public List<Map<String, Object>> recent(int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(
                "SELECT value FROM kv WHERE key LIKE 'announcement:%' ORDER BY value::json->>'at' DESC, key DESC LIMIT ?")) {
            st.setInt(1, limit);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    out.add(parse(rs.getString(1)));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot list announcements: " + e.getMessage(), e);
        }
        return out;
    }

    /** Housekeeping: announcements and claims older than {@link #KEEP_DAYS} days (given as an ISO cutoff). */
    public void prune(String cutoffIso) {
        try (Connection c = db.open()) {
            try (PreparedStatement st = c.prepareStatement(
                    "DELETE FROM kv WHERE key LIKE 'announcement:%' AND value::json->>'at' < ?")) {
                st.setString(1, cutoffIso);
                st.executeUpdate();
            }
            try (PreparedStatement st = c.prepareStatement(
                    "DELETE FROM kv WHERE key LIKE 'announced:%' AND split_part(value, '|', 2) < ?")) {
                st.setString(1, cutoffIso);
                st.executeUpdate();
            }
        } catch (SQLException e) {
            // housekeeping only
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String value) {
        return json.readValue(value, Map.class);
    }

    // ---- kv ----

    private Optional<String> read(String key) {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement("SELECT value FROM kv WHERE key=?")) {
            st.setString(1, key);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read " + key + ": " + e.getMessage(), e);
        }
    }

    private void write(String key, String value) {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(
                "INSERT INTO kv (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value=EXCLUDED.value")) {
            st.setString(1, key);
            st.setString(2, value);
            st.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("cannot write " + key + ": " + e.getMessage(), e);
        }
    }

    private boolean insert(String key, String value) {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(
                "INSERT INTO kv (key, value) VALUES (?, ?) ON CONFLICT (key) DO NOTHING")) {
            st.setString(1, key);
            st.setString(2, value);
            return st.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("cannot store " + key + ": " + e.getMessage(), e);
        }
    }

    private void delete(String key) {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement("DELETE FROM kv WHERE key=?")) {
            st.setString(1, key);
            st.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("cannot delete " + key + ": " + e.getMessage(), e);
        }
    }
}
