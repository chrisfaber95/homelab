package dev.homelab.inbox.read;

import dev.homelab.inbox.conversation.ConversationDb;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Read-only access to the PostgreSQL {@code inbox} database for the overview, live and log reads. Tasks, job runs and
 * skill proposals have been written there since the H-028 cut-over; the old SQLite {@code inbox.db} is frozen and must
 * not be read (it made "Running now" empty). One short connection per query, over the same datasource as the
 * conversation store; nothing here writes. When the database is unreachable the call throws
 * {@link ConversationDb.Unavailable} (the route answers with an error) instead of showing an empty inbox.
 */
@Component
public class InboxDb {

    private final ConversationDb db;

    public InboxDb(ConversationDb db) {
        this.db = db;
    }

    public List<Map<String, Object>> query(String sql, Object... args) {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                st.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = st.executeQuery()) {
                ResultSetMetaData meta = rs.getMetaData();
                List<Map<String, Object>> rows = new ArrayList<>();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= meta.getColumnCount(); i++) {
                        row.put(meta.getColumnLabel(i), rs.getObject(i));
                    }
                    rows.add(row);
                }
                return rows;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read the inbox database: " + e.getMessage(), e);
        }
    }

    public Map<String, Object> one(String sql, Object... args) {
        List<Map<String, Object>> rows = query(sql, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Text of a column; null stays null. */
    public static String str(Map<String, Object> row, String key) {
        Object v = row.get(key);
        return v == null ? null : v.toString();
    }

    /** Python truthiness of a text column: null and "" are false. */
    public static boolean has(Map<String, Object> row, String key) {
        String v = str(row, key);
        return v != null && !v.isEmpty();
    }

    public static Long num(Map<String, Object> row, String key) {
        Object v = row.get(key);
        return v instanceof Number n ? n.longValue() : null;
    }
}
