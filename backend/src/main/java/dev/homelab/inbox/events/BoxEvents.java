package dev.homelab.inbox.events;

import dev.homelab.inbox.core.ConnectionSource;
import dev.homelab.inbox.push.ChangeBus;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.json.JsonMapper;

/**
 * The box's events (H-035). {@link #emit} stores an event in the {@code kv} table under {@code event:<id>} (insert, so an
 * id is stored once, also across restarts and several threads) and only then publishes {@link ChangeBus.Kind#EVENT} with
 * the id as key; a duplicate id publishes nothing. Events older than {@link #KEEP_DAYS} are deleted on emit.
 */
public class BoxEvents {

    static final String PREFIX = "event:";
    static final int KEEP_DAYS = 14;
    private static final DateTimeFormatter ISO_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX");

    private final ConnectionSource db;
    private final Clock clock;
    private final ChangeBus changes;
    private final JsonMapper json = JsonMapper.builder().build();

    public BoxEvents(ConnectionSource db, Clock clock, ChangeBus changes) {
        this.db = db;
        this.clock = clock;
        this.changes = changes;
    }

    /** UTC, whole seconds, {@code +00:00}: the format of every timestamp in the inbox. */
    public String now() {
        return OffsetDateTime.now(clock).withOffsetSameInstant(ZoneOffset.UTC).format(ISO_SECONDS);
    }

    public BoxEvent event(String id, EventKind kind, boolean test, Map<String, Object> payload) {
        return new BoxEvent(id, kind, now(), test, payload);
    }

    /** Store and publish. {@code false} when the id was stored before (nothing is published then). */
    public boolean emit(BoxEvent e) {
        if (!store(e)) {
            return false;
        }
        changes.publish(ChangeBus.Kind.EVENT, e.id());
        prune();
        return true;
    }

    /** Store without publishing: the state of the box at first sight, so old things are not announced. */
    public boolean remember(BoxEvent e) {
        return store(e);
    }

    private boolean store(BoxEvent e) {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(
                "INSERT INTO kv (key, value) VALUES (?, ?) ON CONFLICT (key) DO NOTHING")) {
            st.setString(1, PREFIX + e.id());
            st.setString(2, json.writeValueAsString(e.toMap()));
            return st.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new IllegalStateException("cannot store event " + e.id() + ": " + ex.getMessage(), ex);
        }
    }

    public Optional<BoxEvent> find(String id) {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement("SELECT value FROM kv WHERE key=?")) {
            st.setString(1, PREFIX + id);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? Optional.of(parse(rs.getString(1))) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("cannot read event " + id + ": " + ex.getMessage(), ex);
        }
    }

    /** The newest events first, at most {@code limit}; events stored by {@link #remember} are included. */
    public List<BoxEvent> recent(int limit) {
        List<BoxEvent> out = new ArrayList<>();
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(
                "SELECT value FROM kv WHERE key LIKE 'event:%'")) {
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    out.add(parse(rs.getString(1)));
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("cannot list events: " + ex.getMessage(), ex);
        }
        out.sort(Comparator.comparing(BoxEvent::at).thenComparing(BoxEvent::id).reversed());
        return out.size() > limit ? out.subList(0, limit) : out;
    }

    private void prune() {
        String cutoff = OffsetDateTime.now(clock).minusDays(KEEP_DAYS).withOffsetSameInstant(ZoneOffset.UTC)
                .format(ISO_SECONDS);
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(
                "DELETE FROM kv WHERE key LIKE 'event:%' AND value::json->>'at' < ?")) {
            st.setString(1, cutoff);
            st.executeUpdate();
        } catch (SQLException ex) {
            // pruning is housekeeping; the event itself is stored
        }
    }

    @SuppressWarnings("unchecked")
    private BoxEvent parse(String value) {
        Map<String, Object> m = json.readValue(value, Map.class);
        return new BoxEvent((String) m.get("id"), EventKind.fromWire((String) m.get("kind")).orElseThrow(),
                (String) m.get("at"), Boolean.TRUE.equals(m.get("test")), (Map<String, Object>) m.get("payload"));
    }

    // ---- small state values the watchers keep between passes (same table, other keys) ----

    public Optional<String> state(String name) {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement("SELECT value FROM kv WHERE key=?")) {
            st.setString(1, "events:" + name);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("cannot read events:" + name + ": " + ex.getMessage(), ex);
        }
    }

    public void setState(String name, String value) {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(
                "INSERT INTO kv (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value=EXCLUDED.value")) {
            st.setString(1, "events:" + name);
            st.setString(2, value);
            st.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("cannot write events:" + name + ": " + ex.getMessage(), ex);
        }
    }
}
