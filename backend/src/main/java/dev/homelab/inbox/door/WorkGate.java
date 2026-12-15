package dev.homelab.inbox.door;

import dev.homelab.inbox.core.ConnectionSource;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.core.Effects.GitHubWrites;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What kitt's working session hands off and what it may merge (H-041, docs/kitt-work.md): the link from a started task or
 * an opened PR to the conversation it came from ({@code work_links}), and the confirmation that a merge on homelab or the
 * data repo waits for ({@code merge_confirmations}). A merge on any other repo happens at once. Nothing merges on Cancel:
 * the only code path to {@link GitHubWrites#merge} for a confirm repo is {@link #confirm}, from status pending.
 */
public class WorkGate {

    private static final Logger LOG = LoggerFactory.getLogger(WorkGate.class);
    private static final Pattern SLUG = Pattern.compile("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+");
    private static final Pattern YES = Pattern.compile("(?i)\\s*(yes|yep|ja|y)\\s*[.!]?\\s*");
    static final String OWNER = "chrisfaber95";

    private final ConnectionSource db;
    private final ConversationNotes notes;
    private final GitHubWrites writes;
    private final LongSupplier conversation;
    private final Supplier<Set<String>> confirmRepos;
    private final Clock clock;

    /** {@code confirmRepos}: the full names ({@code owner/repo}) whose merges wait for a tap: homelab and the data repo. */
    public WorkGate(ConnectionSource db, ConversationNotes notes, GitHubWrites writes, LongSupplier conversation,
                    Supplier<Set<String>> confirmRepos, Clock clock) {
        this.db = db;
        this.notes = notes;
        this.writes = writes;
        this.conversation = conversation;
        this.confirmRepos = confirmRepos;
        this.clock = clock;
    }

    private String now() {
        return OffsetDateTime.now(clock.withZone(ZoneOffset.UTC)).toString();
    }

    /** {@code homelab} or {@code owner/homelab}: always the full name; null when it is neither a name nor a slug. */
    static String slug(String repo) {
        String r = repo == null ? "" : repo.strip();
        if (SLUG.matcher(r).matches()) {
            return r;
        }
        return r.matches("[A-Za-z0-9_.-]+") ? OWNER + "/" + r : null;
    }

    // --- links ---------------------------------------------------------------------------------------------------

    /** The current conversation started task {@code task}. */
    public void linkTask(long task) {
        link("task", String.valueOf(task), null);
    }

    /** The current conversation's session opened {@code repo}#{@code pr}. */
    public Result linkPr(String repo, int pr) {
        String slug = slug(repo);
        if (slug == null || pr <= 0) {
            return Result.error(400, "give repo and pr");
        }
        link("pr", slug + "#" + pr, slug);
        return Result.of(200, "linked", true, "conversation", conversation.getAsLong());
    }

    private void link(String kind, String ref, String repo) {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(
                "INSERT INTO work_links (kind, ref, repo, conversation, created) VALUES (?,?,?,?,?) "
                        + "ON CONFLICT (kind, ref) DO NOTHING")) {
            st.setString(1, kind);
            st.setString(2, ref);
            st.setString(3, repo);
            st.setLong(4, conversation.getAsLong());
            st.setString(5, now());
            st.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("cannot store the work link: " + e.getMessage(), e);
        }
    }

    /** The conversation a task came from, if kitt started it. */
    public OptionalLong conversationOfTask(long task) {
        return one("SELECT conversation FROM work_links WHERE kind='task' AND ref=?", String.valueOf(task));
    }

    /**
     * The conversation a PR came from: a PR kitt's session opened (a {@code pr} link), else the PR of a task kitt
     * started ({@code tasks.pr_number} and the task's link).
     */
    public OptionalLong conversationOfPr(String repo, int pr) {
        String slug = slug(repo);
        if (slug == null) {
            return OptionalLong.empty();
        }
        OptionalLong own = one("SELECT conversation FROM work_links WHERE kind='pr' AND ref=?", slug + "#" + pr);
        if (own.isPresent()) {
            return own;
        }
        return one("SELECT l.conversation FROM tasks t JOIN work_links l ON l.kind='task' AND l.ref=CAST(t.id AS text) "
                + "WHERE t.pr_number=" + pr + " AND t.repo=? ORDER BY t.id DESC LIMIT 1", slug.substring(slug.indexOf('/') + 1));
    }

    private OptionalLong one(String sql, String arg) {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(sql)) {
            st.setString(1, arg);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? OptionalLong.of(rs.getLong(1)) : OptionalLong.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read the work link: " + e.getMessage(), e);
        }
    }

    // --- merges --------------------------------------------------------------------------------------------------

    boolean needsTap(String slug) {
        return confirmRepos.get().stream().anyMatch(r -> r.equalsIgnoreCase(slug));
    }

    /**
     * The session asks to merge a PR. Homelab and the data repo: a confirmation is stored and shown in the chat, nothing is
     * merged. Any other repo: merged now.
     */
    public Result requestMerge(String repo, int pr) {
        String slug = slug(repo);
        if (slug == null || pr <= 0) {
            return Result.error(400, "give repo and pr");
        }
        if (!needsTap(slug)) {
            try {
                writes.merge(slug, pr, null, null);
            } catch (RuntimeException e) {
                LOG.warn("merge of {}#{} failed", slug, pr, e);
                return Result.error(502, "GitHub refused the merge of " + slug + "#" + pr);
            }
            return Result.of(200, "merged", true, "repo", slug, "pr", pr, "waiting", false);
        }
        long conv = conversation.getAsLong();
        long id;
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(
                "INSERT INTO merge_confirmations (repo, pr, conversation, status, created) VALUES (?,?,?,'pending',?) RETURNING id")) {
            st.setString(1, slug);
            st.setInt(2, pr);
            st.setLong(3, conv);
            st.setString(4, now());
            try (ResultSet rs = st.executeQuery()) {
                rs.next();
                id = rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot store the merge confirmation: " + e.getMessage(), e);
        }
        notes.note("system", "kitt", "approval_request", "Merge " + slug + "#" + pr + "? It waits for your tap (or a typed "
                + "\"yes\"); nothing merges on Cancel.", null, "merge:" + id);
        return Result.of(200, "merged", false, "waiting", true, "confirmation", id, "repo", slug, "pr", pr);
    }

    /** The merge confirmations still waiting, oldest first. */
    public List<Map<String, Object>> pending() {
        List<Map<String, Object>> out = new ArrayList<>();
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(
                "SELECT id, repo, pr, conversation, status FROM merge_confirmations WHERE status='pending' ORDER BY id");
             ResultSet rs = st.executeQuery()) {
            while (rs.next()) {
                out.add(view(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getLong(4), rs.getString(5)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read the merge confirmations: " + e.getMessage(), e);
        }
        return out;
    }

    /** One confirmation, for the {@code merge} object on its chat entry; null when unknown. */
    public Map<String, Object> find(long id) {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement(
                "SELECT id, repo, pr, conversation, status FROM merge_confirmations WHERE id=?")) {
            st.setLong(1, id);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? view(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getLong(4), rs.getString(5)) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read the merge confirmation: " + e.getMessage(), e);
        }
    }

    private static Map<String, Object> view(long id, String repo, int pr, long conv, String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("repo", repo);
        m.put("pr", pr);
        m.put("conversation", conv);
        m.put("status", status);
        return m;
    }

    /** Chris's tap on Confirm: merges the PR once. 404 unknown, 409 already decided. */
    public Result confirm(long id) {
        Map<String, Object> m = decide(id, "confirmed");
        if (m == null) {
            return Result.error(404, "no such merge confirmation");
        }
        if (!"confirmed".equals(m.get("status")) || !Boolean.TRUE.equals(m.get("took"))) {
            return Result.error(409, "this merge was already " + m.get("status"));
        }
        String repo = (String) m.get("repo");
        int pr = (Integer) m.get("pr");
        try {
            writes.merge(repo, pr, null, null);
        } catch (RuntimeException e) {
            LOG.warn("confirmed merge of {}#{} failed", repo, pr, e);
            setStatus(id, "failed");
            notes.note("system", "kitt", "notification", "GitHub refused the merge of " + repo + "#" + pr + ".", null, "merge:" + id);
            return Result.error(502, "GitHub refused the merge");
        }
        notes.note("system", "kitt", "notification", "Merged " + repo + "#" + pr + ".", null, "merge:" + id);
        return Result.of(200, "status", "confirmed", "repo", repo, "pr", pr);
    }

    /** Chris's tap on Cancel: nothing merges. */
    public Result cancel(long id) {
        Map<String, Object> m = decide(id, "cancelled");
        if (m == null) {
            return Result.error(404, "no such merge confirmation");
        }
        if (!Boolean.TRUE.equals(m.get("took"))) {
            return Result.error(409, "this merge was already " + m.get("status"));
        }
        notes.note("system", "kitt", "notification", "Cancelled: " + m.get("repo") + "#" + m.get("pr") + " was not merged.", null, "merge:" + id);
        return Result.of(200, "status", "cancelled", "repo", m.get("repo"), "pr", m.get("pr"));
    }

    /** A typed "yes" confirms the newest merge waiting in the current conversation. True when it did. */
    public boolean typedYes(String text) {
        if (text == null || !YES.matcher(text).matches()) {
            return false;
        }
        long conv = conversation.getAsLong();
        List<Map<String, Object>> waiting = pending().stream().filter(p -> (Long) p.get("conversation") == conv).toList();
        if (waiting.isEmpty()) {
            return false;
        }
        confirm((Long) waiting.get(waiting.size() - 1).get("id"));
        return true;
    }

    /** Moves a pending row to {@code to} once; "took" says this call did it. Null when the id is unknown. */
    private Map<String, Object> decide(long id, String to) {
        try (Connection c = db.open()) {
            int n;
            try (PreparedStatement st = c.prepareStatement(
                    "UPDATE merge_confirmations SET status=?, decided=? WHERE id=? AND status='pending'")) {
                st.setString(1, to);
                st.setString(2, now());
                st.setLong(3, id);
                n = st.executeUpdate();
            }
            Map<String, Object> m = find(id);
            if (m != null) {
                m.put("took", n == 1);
            }
            return m;
        } catch (SQLException e) {
            throw new IllegalStateException("cannot decide the merge confirmation: " + e.getMessage(), e);
        }
    }

    private void setStatus(long id, String status) {
        try (Connection c = db.open(); PreparedStatement st = c.prepareStatement("UPDATE merge_confirmations SET status=? WHERE id=?")) {
            st.setString(1, status);
            st.setLong(2, id);
            st.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("cannot update the merge confirmation: " + e.getMessage(), e);
        }
    }
}
