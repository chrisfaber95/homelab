package dev.homelab.inbox.results;

import dev.homelab.inbox.announce.AnnounceTexts;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.ConnectionSource;
import dev.homelab.inbox.core.Effects.GitHubHttpException;
import dev.homelab.inbox.core.Effects.GitHubReads;
import dev.homelab.inbox.core.Task;
import dev.homelab.inbox.events.BoxEvent;
import dev.homelab.inbox.events.BoxEvents;
import dev.homelab.inbox.events.EventKind;
import dev.homelab.inbox.push.ChangeBus;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Posts the outcome of work kitt started back into the conversation it came from, without Chris asking (H-041,
 * {@code docs/announcements.md}, "Results of work kitt started"):
 * <ul>
 *   <li>a task kitt started opens a PR: a line with the PR link (event {@code pr_opened});
 *   <li>that task finishes or fails: its outcome (the existing {@code task_done} and {@code task_failed} events);
 *   <li>CI finishes, green or red, on a PR that kitt or its task opened, on any repo in {@code repos.conf}
 *       ({@code ci_green}, {@code ci_red}).
 * </ul>
 * The conversation comes from {@code work_links} (written when kitt starts a task or opens a PR, see {@code WorkGate}).
 * Each result is claimed first ({@code result:<event id>} in {@code kv}, inserted once), so it is posted once with several
 * tabs open and after a restart. Results are conversation entries, so they go down the existing chat stream and the
 * Discord bot relays them (it skips only progress lines). Speaking is the announcer's job, under H-035's rules: these
 * events go through the same announcer, which writes no second entry for an event posted here.
 *
 * <p>CI is polled on the box ({@link #pass()}, every 30 s): GitHub has no push to a box that is not on the internet
 * (the only open path is the webhook, which nothing here depends on). Test events (the fake feed) are never posted.
 */
public class ResultFollowups {

    private static final Logger LOG = LoggerFactory.getLogger(ResultFollowups.class);
    static final String CLAIM = "result:";
    static final String CLOSED = "ci-closed:";
    /** A linked PR is watched for CI this long after the link was made. */
    static final Duration WATCH = Duration.ofDays(3);
    private static final Set<EventKind> RESULTS = Set.of(EventKind.TASK_DONE, EventKind.TASK_FAILED, EventKind.PR_OPENED,
            EventKind.CI_GREEN, EventKind.CI_RED);
    private static final String OWNER = "chrisfaber95";

    private final ConnectionSource db;
    private final BoxEvents events;
    private final ConversationStore conversation;
    private final Function<Long, Optional<Task>> tasks;
    private final LongFunction<OptionalLong> conversationOfTask;
    private final Supplier<String> language;
    private final Path reposConf;
    private final GitHubReads github;
    private final Clock clock;

    /** {@code github} may be null (shadow): then {@link #pass()} does nothing. */
    public ResultFollowups(ConnectionSource db, BoxEvents events, ConversationStore conversation,
                           Function<Long, Optional<Task>> tasks, LongFunction<OptionalLong> conversationOfTask,
                           Supplier<String> language, Path reposConf, GitHubReads github, Clock clock) {
        this.db = db;
        this.events = events;
        this.conversation = conversation;
        this.tasks = tasks;
        this.conversationOfTask = conversationOfTask;
        this.language = language;
        this.reposConf = reposConf;
        this.github = github;
        this.clock = clock;
    }

    // ---- the change bus ----

    public void onChange(ChangeBus.Change c) {
        try {
            if (c.kind() == ChangeBus.Kind.TASK) {
                prOpened(Long.parseLong(c.key()));
            } else if (c.kind() == ChangeBus.Kind.EVENT) {
                events.find(c.key()).ifPresent(this::post);
            }
        } catch (NumberFormatException e) {
            // not a task id
        } catch (RuntimeException e) {
            LOG.error("results: {} {} not handled: {}", c.kind(), c.key(), e.toString(), e);
        }
    }

    /** After a restart: result events of the last 15 minutes that were not posted yet (the claim makes this safe). */
    public void recover() {
        Instant cutoff = Instant.now(clock).minus(Duration.ofMinutes(15));
        for (BoxEvent e : events.recent(200)) {
            if (java.time.OffsetDateTime.parse(e.at()).toInstant().isAfter(cutoff)) {
                post(e);
            }
        }
    }

    /** Has this event been posted as a result? Used by the announcer so it writes no second entry. */
    public boolean posted(String eventId) {
        return value(CLAIM + eventId).isPresent();
    }

    // ---- PR opened ----

    private void prOpened(long id) {
        Optional<Task> task = tasks.apply(id);
        if (task.isEmpty() || !task.get().has("pr_url") || task.get().numOrNull("pr_number") == null) {
            return;
        }
        Task t = task.get();
        OptionalLong conv = conversationOfTask.apply(id);
        String slug = slug(t.repo());
        if (conv.isEmpty() || slug == null || !watched().contains(slug)) {
            return;
        }
        int number = t.numOrNull("pr_number");
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("repo", slug);
        p.put("number", number);
        p.put("title", cut(t.str("text"), 120));
        p.put("url", t.str("pr_url"));
        p.put("task", id);
        p.put("conversation", conv.getAsLong());
        events.emit(events.event("pr-opened:" + slug + "#" + number, EventKind.PR_OPENED, false, p));
    }

    // ---- one result into its conversation ----

    void post(BoxEvent e) {
        if (e.test() || !RESULTS.contains(e.kind())) {
            return;
        }
        OptionalLong conv = conversationOf(e);
        if (conv.isEmpty() || !claim(CLAIM + e.id(), conv.getAsLong() + "|" + events.now())) {
            return;
        }
        String link = e.payload().get("url") instanceof String u && u.startsWith("https://") ? u
                : e.payload().get("pr_url") instanceof String pu && pu.startsWith("https://") ? pu : null;
        String text = AnnounceTexts.line(e, language.get());
        if (link != null && e.kind() != EventKind.TASK_FAILED) {
            text = text + " " + link;
        }
        conversation.append("box", "results", "notification", text, link, "result:" + conv.getAsLong() + ":" + e.id());
    }

    private OptionalLong conversationOf(BoxEvent e) {
        if (e.payload().get("conversation") instanceof Number n) {
            return OptionalLong.of(n.longValue());
        }
        if ((e.kind() == EventKind.TASK_DONE || e.kind() == EventKind.TASK_FAILED) && e.payload().get("task") instanceof Number t) {
            return conversationOfTask.apply(t.longValue());
        }
        return OptionalLong.empty();
    }

    // ---- CI ----

    /** One pass over the linked PRs that are still open: a finished CI run becomes a {@code ci_green} or {@code ci_red} event. */
    public void pass() {
        if (github == null) {
            return;
        }
        Set<String> allowed = watched();
        for (Candidate c : candidates()) {
            if (!allowed.contains(c.slug) || value(CLOSED + c.slug + "#" + c.number).isPresent()) {
                continue;
            }
            try {
                ci(c);
            } catch (RuntimeException ex) {
                LOG.warn("results: CI of {}#{}: {}", c.slug, c.number, ex.toString());
            }
        }
    }

    private void ci(Candidate c) {
        JsonNode pr = github.get("/repos/" + c.slug + "/pulls/" + c.number);
        if (pr == null || pr.isMissingNode()) {
            return;
        }
        if (!"open".equals(pr.path("state").asString(""))) {
            claim(CLOSED + c.slug + "#" + c.number, events.now());  // merged or closed: nothing left to wait for
            return;
        }
        String sha = pr.path("head").path("sha").asString("");
        String state = ciState(c.slug, sha);
        if (!state.equals("green") && !state.equals("red")) {
            return;
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("repo", c.slug);
        p.put("number", c.number);
        p.put("title", pr.path("title").asString(""));
        p.put("url", pr.path("html_url").asString(""));
        p.put("sha", sha);
        p.put("conversation", c.conversation);
        if (c.task != null) {
            p.put("task", c.task);
        }
        events.emit(events.event("ci:" + c.slug + "#" + c.number + ":" + sha,
                state.equals("green") ? EventKind.CI_GREEN : EventKind.CI_RED, false, p));
    }

    /** {@code green}, {@code red}, {@code pending} or {@code none} (no CI on the commit) for a head commit. */
    String ciState(String slug, String sha) {
        if (sha.isEmpty()) {
            return "none";
        }
        List<JsonNode> runs;
        try {
            runs = list(github.get("/repos/" + slug + "/commits/" + sha + "/check-runs?per_page=100"), "check_runs");
        } catch (GitHubHttpException e) {
            if (e.code() != 403) {
                throw e;
            }
            // a fine-grained token gets no check runs; the Actions runs of the commit carry the same status
            runs = list(github.get("/repos/" + slug + "/actions/runs?head_sha=" + sha + "&per_page=100"), "workflow_runs");
        }
        JsonNode status = github.get("/repos/" + slug + "/commits/" + sha + "/status");
        boolean statuses = status != null && status.path("total_count").asLong(0) != 0;
        if (runs.isEmpty()) {
            JsonNode workflows = github.get("/repos/" + slug + "/actions/workflows");
            if (workflows != null && workflows.path("total_count").asLong(0) != 0) {
                ObjectNode queued = JsonNodeFactory.instance.objectNode();  // CI that has not started on this commit yet
                queued.put("status", "queued");
                runs = List.of(queued);
            }
        }
        boolean pending = runs.stream().anyMatch(r -> !"completed".equals(r.path("status").asString("")))
                || (statuses && "pending".equals(status.path("state").asString("")));
        if (pending) {
            return "pending";
        }
        if (runs.stream().anyMatch(r -> !Set.of("success", "neutral", "skipped").contains(r.path("conclusion").asString("")))
                || (statuses && !"success".equals(status.path("state").asString("")))) {
            return "red";
        }
        return !runs.isEmpty() || statuses ? "green" : "none";
    }

    private static List<JsonNode> list(JsonNode answer, String field) {
        List<JsonNode> out = new ArrayList<>();
        if (answer != null && answer.path(field).isArray()) {
            answer.get(field).forEach(out::add);
        }
        return out;
    }

    private record Candidate(String slug, int number, long conversation, Long task) {}

    /** PRs kitt's session opened ({@code pr} links) and PRs of tasks kitt started, linked within {@link #WATCH}. */
    private List<Candidate> candidates() {
        String since = Instant.now(clock).minus(WATCH).toString();
        List<Candidate> out = new ArrayList<>();
        try (Connection c = db.open()) {
            try (PreparedStatement st = c.prepareStatement(
                    "SELECT ref, conversation FROM work_links WHERE kind='pr' AND created >= ? ORDER BY id")) {
                st.setString(1, since);
                try (ResultSet rs = st.executeQuery()) {
                    while (rs.next()) {
                        String ref = rs.getString(1);
                        int hash = ref.lastIndexOf('#');
                        if (hash > 0) {
                            out.add(new Candidate(ref.substring(0, hash), Integer.parseInt(ref.substring(hash + 1)), rs.getLong(2), null));
                        }
                    }
                }
            }
            try (PreparedStatement st = c.prepareStatement(
                    "SELECT t.id, t.repo, t.pr_number, l.conversation FROM tasks t JOIN work_links l "
                            + "ON l.kind='task' AND l.ref=CAST(t.id AS text) WHERE t.pr_number IS NOT NULL AND l.created >= ? "
                            + "ORDER BY t.id")) {
                st.setString(1, since);
                try (ResultSet rs = st.executeQuery()) {
                    while (rs.next()) {
                        String slug = slug(rs.getString(2));
                        if (slug != null) {
                            out.add(new Candidate(slug, rs.getInt(3), rs.getLong(4), rs.getLong(1)));
                        }
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot list the linked PRs: " + e.getMessage(), e);
        }
        return out;
    }

    // ---- repos.conf and the claims ----

    /** Distinct {@code owner/repo} of {@code repos.conf}: results are posted for these repos only. */
    Set<String> watched() {
        Set<String> out = new LinkedHashSet<>();
        try {
            for (String line : Files.readAllLines(reposConf, StandardCharsets.UTF_8)) {
                String t = line.strip();
                if (t.isEmpty() || t.startsWith("#")) {
                    continue;
                }
                String[] w = t.split("\\s+");
                if (w.length >= 3 && w[1].contains("/")) {
                    out.add(w[1]);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + reposConf + ": " + e.getMessage(), e);
        }
        return out;
    }

    private static String slug(String repo) {
        if (repo == null || repo.isBlank()) {
            return null;
        }
        return repo.contains("/") ? repo : OWNER + "/" + repo;
    }

    private static String cut(String s, int n) {
        return s == null ? "" : s.length() > n ? s.substring(0, n) : s;
    }

    private Optional<String> value(String key) {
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
    private boolean claim(String key, String value) {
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
