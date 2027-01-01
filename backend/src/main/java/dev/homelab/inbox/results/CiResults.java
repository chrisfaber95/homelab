package dev.homelab.inbox.results;

import dev.homelab.inbox.ci.CiState;
import dev.homelab.inbox.ci.CommitChecks;
import dev.homelab.inbox.core.ConnectionSource;
import dev.homelab.inbox.core.Effects.GitHubReads;
import dev.homelab.inbox.events.BoxEvents;
import dev.homelab.inbox.events.EventKind;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/** Watches CI on the PRs that kitt or its tasks opened: a finished run becomes an event. */
final class CiResults {

    private static final Logger LOG = LoggerFactory.getLogger(CiResults.class);
    private static final String CLOSED = "ci-closed:";
    /** A linked PR is watched for CI this long after the link was made. */
    private static final Duration WATCH = Duration.ofDays(3);

    private final ConnectionSource db;
    private final BoxEvents events;
    private final ResultClaims claims;
    private final WatchedRepos repos;
    private final GitHubReads github;
    private final CommitChecks checks;
    private final Clock clock;

    /** {@code github} may be null (shadow): then {@link #pass()} does nothing. */
    CiResults(ConnectionSource db, BoxEvents events, ResultClaims claims, WatchedRepos repos, GitHubReads github, Clock clock) {
        this.db = db;
        this.events = events;
        this.claims = claims;
        this.repos = repos;
        this.github = github;
        this.checks = new CommitChecks(github);
        this.clock = clock;
    }

    /** One pass over the linked PRs that are still open: a finished CI run becomes a {@code ci_green} or {@code ci_red} event. */
    void pass() {
        if (github == null) {
            return;
        }
        Set<String> allowed = repos.slugs();
        for (Candidate c : candidates()) {
            if (!allowed.contains(c.slug) || claims.value(CLOSED + c.slug + "#" + c.number).isPresent()) {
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
            claims.claim(CLOSED + c.slug + "#" + c.number, events.now());  // merged or closed: nothing left to wait for
            return;
        }
        String sha = pr.path("head").path("sha").asString("");
        // Only a verdict is worth a line, however long it takes: no age, so never "timeout". A cancelled run is none.
        CiState state = checks.of(c.slug, sha, Duration.ZERO).state();
        if (state != CiState.GREEN && state != CiState.RED) {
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
                state == CiState.GREEN ? EventKind.CI_GREEN : EventKind.CI_RED, false, p));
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
                        String slug = WatchedRepos.slug(rs.getString(2));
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
}
