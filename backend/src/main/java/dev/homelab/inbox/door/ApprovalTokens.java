package dev.homelab.inbox.door;

import dev.homelab.inbox.core.ConnectionSource;
import dev.homelab.inbox.core.TaskStore;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Base64;

/** The pending approvals: a token that is valid once, for the client that asked, until it expires. */
class ApprovalTokens {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final ConnectionSource db;
    private final TaskStore tasks;
    private final Clock clock;

    ApprovalTokens(ConnectionSource db, TaskStore tasks, Clock clock) {
        this.db = db;
        this.tasks = tasks;
        this.clock = clock;
    }

    /** An approval as it was before it was taken. */
    record Row(String token, String brief, String mode, String status) {}

    /** {@code row} is null when this client has no such token; {@code now} says whether this call used it. */
    record Taken(Row row, boolean now) {}

    private double nowSeconds() {
        return clock.millis() / 1000.0;
    }

    String issue(String client, String brief, String mode, int ttlSeconds) {
        byte[] raw = new byte[18];
        RANDOM.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(
                "INSERT INTO approvals (token, client, brief, mode, created, expires, status, task_id) "
                        + "VALUES (?,?,?,?,?,?,?,NULL)")) {
            st.setString(1, token);
            st.setString(2, client);
            st.setString(3, brief);
            st.setString(4, mode);
            st.setString(5, tasks.now());
            st.setDouble(6, nowSeconds() + ttlSeconds);
            st.setString(7, "pending");
            st.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("cannot store the approval: " + e.getMessage(), e);
        }
        return token;
    }

    /** One use: the first call flips pending to used; a second, or an expired token, matches no row. */
    Taken take(String client, String token) {
        try (Connection c = db.open()) {
            Row row = find(c, client, token == null ? "None" : token);
            if (row == null) {
                return new Taken(null, false);
            }
            try (PreparedStatement st = c.prepareStatement(
                    "UPDATE approvals SET status='used' WHERE token=? AND status='pending' AND expires>?")) {
                st.setString(1, row.token());
                st.setDouble(2, nowSeconds());
                return new Taken(row, st.executeUpdate() == 1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read the approval: " + e.getMessage(), e);
        }
    }

    private static Row find(Connection c, String client, String token) throws SQLException {
        try (PreparedStatement st = c.prepareStatement(
                "SELECT token, brief, mode, status FROM approvals WHERE token=? AND client=?")) {
            st.setString(1, token);
            st.setString(2, client);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)) : null;
            }
        }
    }

    void failed(String token) {
        update("UPDATE approvals SET status='failed' WHERE token=?", token);
    }

    void started(String token, long task) {
        update("UPDATE approvals SET task_id=? WHERE token=?", task, token);
    }

    private void update(String sql, Object... values) {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                st.setObject(i + 1, values[i]);
            }
            st.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("cannot update the approval: " + e.getMessage(), e);
        }
    }
}
