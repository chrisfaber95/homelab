package dev.homelab.inbox.door;

import dev.homelab.inbox.core.JobEngine;
import dev.homelab.inbox.core.JobRuns;
import dev.homelab.inbox.door.Ports.Brief;
import dev.homelab.inbox.door.Ports.Briefs;
import dev.homelab.inbox.door.Ports.JobInfo;
import dev.homelab.inbox.door.Ports.JobsPort;
import dev.homelab.inbox.door.Ports.RunInfo;
import dev.homelab.inbox.door.Ports.Search;
import dev.homelab.inbox.door.Ports.Unavailable;
import dev.homelab.inbox.jobs.JobsWriter;
import dev.homelab.inbox.proxy.Upstream;
import dev.homelab.inbox.read.Jobs;
import dev.homelab.inbox.read.Jobs.Job;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The real ports of the chat and kitt doors: the briefs, jobs and private search the homelab page already uses, so kitt,
 * Discord and the page act on the same objects. Wired by {@link DoorConfig} when the core runs live; with the shadow
 * effects (tests, staging) the door keeps {@link ShadowPorts}.
 */
public class LivePorts implements Briefs, JobsPort, Search {

    /** A local answer takes a few seconds; the router's local tier gives up well before this. */
    static final int ASK_SECONDS = 120;
    static final int QUESTION_MAX = 2000;

    /** {@code POST <searchUrl>/v1/ask} with a JSON body: status and parsed body (the search service's own API). */
    public interface AskCall {
        Upstream.Reply post(ObjectNode body);
    }

    /** The job files, their runs, and what starts and writes them. */
    record JobParts(Jobs files, JobRuns runs, JobEngine engine, JobsWriter writer) {}

    private final dev.homelab.inbox.core.Briefs briefs;
    private final DraftDates drafts;
    private final JobParts jobs;
    /** {@code GET <searchUrl>/v1/search?q=...}: status and parsed body. */
    public interface FindCall {
        Upstream.Reply get(String query);
    }

    /** The ranked search is quick (no model); kitt's first answer waits for it. */
    static final int FIND_SECONDS = 15;
    static final int FIND_RESULTS = 6;

    private final AskCall ask;
    private final FindCall find;
    private final JsonMapper json;

    LivePorts(dev.homelab.inbox.core.Briefs briefs, DraftDates drafts, JobParts jobs, AskCall ask, FindCall find,
              JsonMapper json) {
        this.briefs = briefs;
        this.drafts = drafts;
        this.jobs = jobs;
        this.ask = ask;
        this.find = find;
        this.json = json;
    }

    /** The search service at {@code searchUrl} (loopback), through the same client as the Search tab. */
    public static AskCall http(String searchUrl) {
        return body -> Upstream.call(searchUrl + "/v1/ask", body, ASK_SECONDS);
    }

    /** The ranked search of the same service. */
    public static FindCall httpFind(String searchUrl) {
        return q -> Upstream.call(searchUrl + "/v1/search?k=" + FIND_RESULTS + "&q="
                + java.net.URLEncoder.encode(q, java.nio.charset.StandardCharsets.UTF_8), null, FIND_SECONDS);
    }

    // ---- briefs

    @Override
    public Optional<Brief> byId(String id) {
        return briefs.byId(id, Duration.ZERO).map(LivePorts::brief);
    }

    @Override
    public List<Brief> all() {
        return briefs.load().stream().map(LivePorts::brief).toList();
    }

    @Override
    public Instant draftSince(String id) {
        return briefs.load().stream().filter(b -> b.id().equals(id)).findFirst().map(drafts::since).orElse(null);
    }

    @Override
    public boolean liveBuild(String id) {
        return briefs.liveBuild(id).isPresent();
    }

    @Override
    public long startBuild(String id, boolean unattended, String who, String source, boolean byVoice) {
        try {
            return briefs.startBuild(id, unattended, who, source, byVoice);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    private static Brief brief(dev.homelab.inbox.core.BriefParsing.Brief b) {
        return new Brief(b.id(), b.title(), b.status());
    }

    // ---- jobs

    @Override
    public Map<String, JobInfo> jobs() {
        Map<String, JobInfo> out = new TreeMap<>();
        jobs.files().load().forEach((name, j) -> out.put(name, new JobInfo(j.name(), j.error(), j.kind(), j.when(), j.schedule(),
                j.model(), j.deliver(), j.paused(), j.cron())));
        return out;
    }

    @Override
    public List<RunInfo> runs(String name, int limit) {
        return jobs.runs().runs(name, limit).stream().map(LivePorts::run).toList();
    }

    @Override
    public Optional<RunInfo> run(long id) {
        return jobs.runs().run(id).map(LivePorts::run);
    }

    @Override
    public long dispatch(String name) {
        Job job = jobs.files().load().get(name);
        if (job == null || !job.ok()) {
            throw new IllegalStateException("no runnable job '" + name + "'");
        }
        return jobs.engine().dispatch(job, jobs.engine().now(), true);
    }

    @Override
    public void pause(String name, boolean paused, String message) {
        try {
            jobs.writer().pause(name, paused, message);
        } catch (JobsWriter.Refused e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        } catch (RuntimeException e) {
            throw new Unavailable("the job file could not be changed: " + e.getMessage());
        }
    }

    @Override
    public Result research(String question, String mode, String source) {
        JobEngine.Asked a = jobs.engine().askResearch(question, mode, source);
        return new Result(a.code(), new LinkedHashMap<>(a.body()));
    }

    static RunInfo run(Map<String, Object> r) {
        Function<String, String> s = k -> r.get(k) == null ? null : r.get(k).toString();
        Object task = r.get("task_id");
        return new RunInfo(((Number) r.get("id")).longValue(), s.apply("job"), s.apply("status"), s.apply("created"),
                s.apply("started"), s.apply("ended"), task instanceof Number n ? n.longValue() : null, s.apply("summary"),
                s.apply("note"));
    }

    // ---- private search

    /** {@code found}, {@code answer} and {@code citations} as the search service gives them; its error as the message. */
    @Override
    public Result ask(String question) {
        String q = question == null ? "" : question.strip();
        if (q.isEmpty()) {
            return Result.error(400, "the question is empty");
        }
        ObjectNode body = json.createObjectNode();
        body.put("question", q.codePointCount(0, q.length()) > QUESTION_MAX
                ? q.substring(0, q.offsetByCodePoints(0, QUESTION_MAX)) : q);
        Upstream.Reply reply = ask.post(body);
        JsonNode b = reply.body();
        if (reply.status() != 200 || b == null || !b.isObject()) {
            return Result.error(reply.status() == 200 ? 502 : reply.status(), errorText(b, reply.status()));
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> map = json.treeToValue(b, LinkedHashMap.class);
        return new Result(200, map);
    }

    @Override
    public Result find(String query) {
        String q = query == null ? "" : query.strip();
        if (find == null) {
            return Result.error(501, "no quick search here");
        }
        if (q.isEmpty()) {
            return Result.error(400, "the question is empty");
        }
        if (q.codePointCount(0, q.length()) > QUESTION_MAX) {
            q = q.substring(0, q.offsetByCodePoints(0, QUESTION_MAX));
        }
        Upstream.Reply reply = find.get(q);
        JsonNode b = reply.body();
        if (reply.status() != 200 || b == null || !b.isObject()) {
            return Result.error(reply.status() == 200 ? 502 : reply.status(), errorText(b, reply.status()));
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> map = json.treeToValue(b, LinkedHashMap.class);
        return new Result(200, map);
    }

    /** {@code {"error": {"message": m}}} or {@code {"error": m}} from the service; else the status. */
    static String errorText(JsonNode b, int status) {
        JsonNode e = b == null ? null : b.get("error");
        if (e != null && e.isObject() && e.get("message") != null) {
            return e.get("message").asString();
        }
        if (e != null && e.isString()) {
            return e.asString();
        }
        return "the search service answered HTTP " + status;
    }
}
