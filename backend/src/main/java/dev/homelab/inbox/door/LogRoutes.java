package dev.homelab.inbox.door;

import dev.homelab.inbox.core.Task;
import dev.homelab.inbox.core.TaskStore;
import dev.homelab.inbox.door.Ports.Chunk;
import dev.homelab.inbox.door.Ports.JobsPort;
import dev.homelab.inbox.door.Ports.RunInfo;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** The logs in kitt: recent tasks and job runs, and the log of one from a position. */
class LogRoutes implements DoorArea {

    static final Pattern LOG_ID = Pattern.compile("[tr][0-9]+");

    private final KittAccess access;
    private final TaskStore tasks;
    private final JobsPort jobs;
    private final Ports.Logs logs;

    LogRoutes(KittAccess access, DoorBox box) {
        this.access = access;
        this.tasks = box.tasks();
        this.jobs = box.jobs();
        this.logs = box.logs();
    }

    @Override
    public List<Route<Call.Handler>> routes() {
        return List.of(
                Route.get("/api/logs", c -> list()),
                Route.get("/api/logs/{key}", c -> chunk(c.part(0), c.number("from")), "[^/]+"));
    }

    private static String taskState(String status) {
        return status.equals("running") ? "running" : status.equals("failed") ? "failed" : "finished";
    }

    private static String runState(String status) {
        return List.of("queued", "running").contains(status) ? "running" : status.equals("failed") ? "failed" : "finished";
    }

    Result list() {
        Result r = access.need("read");
        if (r != null) {
            return r;
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (Task t : tasks.tasks(30)) {
            if (t.status().equals("queued")) {
                continue;
            }
            String title = (t.has("job") ? "Job " + t.str("job") : "Task #" + t.id()) + ": "
                    + Texts.firstLine(t.str("text"));
            items.add(Result.of(0, "id", "t" + t.id(), "title", Texts.cut(title, 120), "kind", t.has("job") ? "job" : "task",
                    "state", taskState(t.status()), "startedAt", t.has("started") ? t.str("started") : t.str("created"))
                    .body());
        }
        for (RunInfo run : jobs.runs(null, 30)) {
            if (run.taskId() == null) {
                items.add(Result.of(0, "id", "r" + run.id(), "title", "Job " + run.job(), "kind", "job", "state",
                        runState(run.status()), "startedAt", run.started() != null ? run.started() : run.created()).body());
            }
        }
        items.sort(Comparator.comparing((Map<String, Object> i) -> i.get("startedAt").toString()).reversed());
        return Result.of(200, "logs", new ArrayList<Object>(items.subList(0, Math.min(40, items.size()))));
    }

    Result chunk(String key, long start) {
        Result r = access.need("read");
        if (r != null) {
            return r;
        }
        if (!LOG_ID.matcher(key).matches()) {
            return Result.error(404, "no such log");
        }
        String state = null;
        if (key.length() < 18) {
            long id = Long.parseLong(key.substring(1));
            if (key.charAt(0) == 't') {
                state = tasks.get(id).map(t -> taskState(t.status())).orElse(null);
            } else {
                state = jobs.run(id).map(run -> runState(run.status())).orElse(null);
            }
        }
        if (state == null) {
            return Result.error(404, "no such log");
        }
        Chunk read = logs.read(key, (int) Math.max(0, Math.min(start, Integer.MAX_VALUE)));
        List<Object> lines = new ArrayList<>();
        for (Map<String, Object> e : read.lines()) {
            String at = String.valueOf(e.get("at"));
            lines.add(at.substring(Math.min(11, at.length()), Math.min(19, at.length())) + " [" + e.get("kind") + "] "
                    + e.get("text"));
        }
        return Result.of(200, "lines", lines, "next", read.next(), "state", state);
    }
}
