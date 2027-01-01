package dev.homelab.inbox.door;

import dev.homelab.inbox.core.Task;
import dev.homelab.inbox.core.TaskStore;
import dev.homelab.inbox.door.Ports.JobInfo;
import dev.homelab.inbox.door.Ports.JobsPort;
import dev.homelab.inbox.door.Ports.RunInfo;
import java.time.Clock;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/** The jobs as cards: schedule, model, delivery, last result, next run and whether it is paused. */
public class JobCards {

    /** How a Claude run looks in the job history, derived from its inbox task ({@code TASK_TO_RUN}). */
    private static final Map<String, String> TASK_TO_RUN = Map.ofEntries(Map.entry("queued", "queued"),
            Map.entry("running", "running"), Map.entry("waiting", "question"), Map.entry("pr_open", "pr"),
            Map.entry("merged", "pr"), Map.entry("closed", "pr"), Map.entry("answered", "ok"),
            Map.entry("capped", "capped"), Map.entry("cancelled", "cancelled"), Map.entry("failed", "failed"),
            Map.entry("refused", "failed"));
    private static final DateTimeFormatter ISO_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx");

    private final TaskStore tasks;
    private final JobsPort jobs;
    private final Clock clock;
    private final ZoneId zone;

    public JobCards(TaskStore tasks, JobsPort jobs, Clock clock, ZoneId zone) {
        this.tasks = tasks;
        this.jobs = jobs;
        this.clock = clock;
        this.zone = zone;
    }

    /** One card per job, by name. */
    List<Object> all() {
        List<Object> cards = new ArrayList<>();
        new TreeMap<>(jobs.jobs()).forEach((n, j) -> cards.add(j.usable() ? card(n, j) : broken(n, j)));
        return cards;
    }

    /** {@code run_view}: the state and summary of a run; for a Claude run from its inbox task. */
    private String[] runView(RunInfo run) {
        if (run.taskId() != null) {
            Optional<Task> t = tasks.get(run.taskId());
            if (t.isPresent()) {
                Task task = t.get();
                String summary = first(task.str("answer"), task.str("summary"), task.str("question"), task.str("note"));
                return new String[] {TASK_TO_RUN.get(task.status()), summary};
            }
        }
        return new String[] {run.status(), first(run.summary(), run.note())};
    }

    private static String first(String... values) {
        for (String v : values) {
            if (v != null && !v.isEmpty()) {
                return v;
            }
        }
        return "";
    }

    private static Map<String, Object> broken(String name, JobInfo job) {
        return Result.of(0, "name", name, "schedule", "", "model", "", "deliver", "", "paused", false, "running", false,
                "lastResult", null, "nextRun", null, "error", job.error()).body();
    }

    private Map<String, Object> card(String name, JobInfo job) {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("name", name);
        List<RunInfo> runs = jobs.runs(name, 5);
        List<String[]> views = runs.stream().map(this::runView).toList();
        int last = -1;
        for (int i = 0; i < views.size(); i++) {
            if (!List.of("queued", "running", "claude").contains(views.get(i)[0])) {
                last = i;
                break;
            }
        }
        card.put("schedule", job.when() != null && !job.when().isEmpty() ? job.when() : job.schedule());
        card.put("model", job.model());
        card.put("deliver", job.deliver());
        card.put("paused", job.paused());
        card.put("running", !runs.isEmpty() && List.of("queued", "running", "claude").contains(views.get(0)[0]));
        Map<String, Object> lastResult = null;
        if (last >= 0) {
            RunInfo run = runs.get(last);
            lastResult = Result.of(0, "state", views.get(last)[0].equals("failed") ? "failed" : "ok", "at",
                    run.ended() != null ? run.ended() : run.created(), "summary", Texts.cut(views.get(last)[1], 300)).body();
        }
        card.put("lastResult", lastResult);
        card.put("nextRun", job.paused() ? null : job.cron().nextAfter(clock.instant(), zone)
                .toOffsetDateTime().format(ISO_SECONDS));
        card.put("error", null);
        return card;
    }
}
