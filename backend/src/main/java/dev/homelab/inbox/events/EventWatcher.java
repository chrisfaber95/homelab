package dev.homelab.inbox.events;

import dev.homelab.inbox.core.BriefParsing.Brief;
import dev.homelab.inbox.core.Effects.GitHubReads;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The sources of box events that exist only as state or notifications (H-035): deploys ({@code <state>/<repo>.json},
 * written by {@code homelab-deploy}), the health check ({@code checks.json}, written by {@code homelab-monitor}), merged
 * PRs of every repo in {@code repos.conf} (GitHub, read-only) and draft briefs (main of the product repo).
 *
 * <p>{@link #pass()} reads all four; the service calls it every 30 s, so an event reaches the change bus within about 30 s
 * of the box's own state changing. The first time a source is seen, what is already there is stored without being
 * published ({@link BoxEvents#remember}), so installing this does not announce the past. Each source is read on its own:
 * one that fails is logged and the others still run.
 */
public class EventWatcher {

    private static final Logger log = LoggerFactory.getLogger(EventWatcher.class);
    /** A merge older than this is history, also on a repo seen for the first time after the baseline. */
    static final Duration MERGE_FRESH = Duration.ofMinutes(30);
    static final String HEALTH_STATE = "health";

    private final BoxEvents events;
    private final Path stateDir;
    private final Path monitorDir;
    private final Path reposConf;
    private final GitHubReads github;
    private final Supplier<List<Brief>> briefs;
    private final java.time.Clock clock;
    private final JsonMapper json = JsonMapper.builder().build();

    public EventWatcher(BoxEvents events, Path stateDir, Path monitorDir, Path reposConf, GitHubReads github,
                        Supplier<List<Brief>> briefs, java.time.Clock clock) {
        this.events = events;
        this.stateDir = stateDir;
        this.monitorDir = monitorDir;
        this.reposConf = reposConf;
        this.github = github;
        this.briefs = briefs;
        this.clock = clock;
    }

    public void pass() {
        guarded("deploys", this::deploys);
        guarded("health", this::health);
        guarded("merged PRs", this::mergedPrs);
        guarded("briefs", this::briefsWaiting);
    }

    private void guarded(String what, Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            log.warn("events: reading {} failed: {}", what, e.toString());
        }
    }

    // ---- deploys ----

    void deploys() {
        boolean first = events.state("baseline:deploys").isEmpty();
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> d = Files.newDirectoryStream(stateDir, "*.json")) {
            d.forEach(files::add);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + stateDir + ": " + e.getMessage(), e);
        }
        for (Path f : files) {
            String name = f.getFileName().toString().replaceFirst("\\.json$", "");
            if (name.startsWith("_")) {
                continue;
            }
            JsonNode s = read(f);
            JsonNode last = s == null ? null : s.path("last_deploy");
            if (last == null || last.isMissingNode() || !last.has("at") || !last.has("ok")) {
                continue;
            }
            boolean ok = last.path("ok").asBoolean(false);
            String at = last.path("at").asString("");
            String sha = last.path("sha").asString("");
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("repo", name);
            p.put("slug", s.path("repo").asString(""));
            p.put("sha", sha);
            p.put("message", last.path("message").asString(""));
            if (ok && s.has("deployed_subject")) {
                p.put("subject", s.path("deployed_subject").asString(""));
            }
            if (!ok && s.has("previous_sha")) {
                p.put("previous_sha", s.path("previous_sha").asString(""));
            }
            BoxEvent e = new BoxEvent("deploy:" + name + ":" + sha + ":" + at, ok ? EventKind.DEPLOY_OK : EventKind.DEPLOY_FAILED,
                    at, false, p);
            if (first) {
                events.remember(e);
            } else {
                events.emit(e);
            }
        }
        if (first) {
            events.setState("baseline:deploys", events.now());
        }
    }

    // ---- health ----

    /** Red = a check the monitor has notified about (failed two rounds in a row, {@code docs/monitor.md}) and not yet cleared. */
    void health() {
        JsonNode checks = read(monitorDir.resolve("checks.json"));
        if (checks == null || !checks.isObject()) {
            return;
        }
        List<String> failing = new ArrayList<>();
        checks.properties().forEach(en -> {
            JsonNode c = en.getValue();
            if (c.path("notified").asBoolean(false) && !"OK".equals(c.path("status").asString("OK"))) {
                failing.add(en.getKey());
            }
        });
        String now = failing.isEmpty() ? "green" : "red";
        String before = events.state(HEALTH_STATE).orElse(null);
        if (before == null) {
            events.setState(HEALTH_STATE, now);
            return;
        }
        if (before.equals(now)) {
            return;
        }
        JsonNode last = read(monitorDir.resolve("last.json"));
        String at = last != null && last.has("at") ? last.path("at").asString("") : events.now();
        Map<String, Object> p = new LinkedHashMap<>();
        if (!failing.isEmpty()) {
            Map<String, String> texts = new LinkedHashMap<>();
            failing.forEach(n -> texts.put(n, checks.path(n).path("text").asString("")));
            p.put("checks", texts);
        }
        events.emit(new BoxEvent("health:" + now + ":" + at, failing.isEmpty() ? EventKind.HEALTH_GREEN : EventKind.HEALTH_RED,
                at, false, p));
        events.setState(HEALTH_STATE, now);
    }

    // ---- merged PRs ----

    /** Distinct {@code owner/repo} of {@code repos.conf}, in file order (a repo may be listed twice, as homelab is). */
    Set<String> slugs() {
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

    void mergedPrs() {
        for (String slug : slugs()) {
            try {
                mergedPrs(slug);
            } catch (RuntimeException e) {
                log.warn("events: merged PRs of {}: {}", slug, e.toString());
            }
        }
    }

    private void mergedPrs(String slug) {
        JsonNode list = github.get("/repos/" + slug + "/pulls?state=closed&sort=updated&direction=desc&per_page=15");
        if (list == null || !list.isArray()) {
            return;
        }
        String baselineKey = "baseline:pr:" + slug;
        boolean first = events.state(baselineKey).isEmpty();
        for (JsonNode pr : list) {
            String mergedAt = pr.path("merged_at").asString("");
            if (mergedAt.isEmpty()) {
                continue;
            }
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("repo", slug);
            p.put("number", pr.path("number").asInt());
            p.put("title", pr.path("title").asString(""));
            p.put("url", pr.path("html_url").asString(""));
            p.put("author", pr.path("user").path("login").asString(""));
            BoxEvent e = new BoxEvent("pr:" + slug + "#" + pr.path("number").asInt(), EventKind.PR_MERGED, mergedAt, false, p);
            if (first || !recent(mergedAt)) {
                events.remember(e);
            } else {
                events.emit(e);
            }
        }
        if (first) {
            events.setState(baselineKey, events.now());
        }
    }

    private boolean recent(String stamp) {
        try {
            return Duration.between(OffsetDateTime.parse(stamp).toInstant(), clock.instant()).compareTo(MERGE_FRESH) <= 0;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    // ---- briefs ----

    /** A draft brief on main of the product repo waits for Chris to approve it (tab Briefs, "To approve"). */
    void briefsWaiting() {
        List<Brief> all = briefs.get();
        boolean first = events.state("baseline:briefs").isEmpty();
        for (Brief b : all) {
            if (!"draft".equals(b.status())) {
                continue;
            }
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("brief", b.id());
            p.put("title", b.title());
            BoxEvent e = new BoxEvent("brief:" + b.id() + ":waiting", EventKind.BRIEF_WAITING, events.now(), false, p);
            if (first) {
                events.remember(e);
            } else {
                events.emit(e);
            }
        }
        if (first) {
            events.setState("baseline:briefs", events.now());
        }
    }

    private JsonNode read(Path f) {
        try {
            return json.readTree(Files.readString(f));
        } catch (IOException | RuntimeException e) {
            return null; // a file being rewritten or missing: the next pass reads it again
        }
    }
}
