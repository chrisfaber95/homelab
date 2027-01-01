package dev.homelab.inbox.read;

import java.util.Map;
import org.springframework.stereotype.Component;

/** How a job run is shown: a run that became an inbox task takes its status and words from that task. */
@Component
class RunViews {

    private static final Map<String, String> TASK_TO_RUN = Map.ofEntries(Map.entry("queued", "queued"),
            Map.entry("running", "running"), Map.entry("waiting", "question"), Map.entry("pr_open", "pr"),
            Map.entry("merged", "pr"), Map.entry("closed", "pr"), Map.entry("answered", "ok"),
            Map.entry("capped", "capped"), Map.entry("cancelled", "cancelled"), Map.entry("failed", "failed"),
            Map.entry("refused", "failed"));

    private final InboxDb db;

    RunViews(InboxDb db) {
        this.db = db;
    }

    record RunView(String status, String summary, String link) {}

    /** {@code taskCache} holds the tasks that were read for this page. */
    RunView of(Map<String, Object> r, Map<Long, Map<String, Object>> taskCache) {
        Long taskId = InboxDb.num(r, "task_id");
        if (taskId != null && taskId != 0) {
            Map<String, Object> t = taskCache.computeIfAbsent(taskId, id -> {
                Map<String, Object> row = db.one("SELECT * FROM tasks WHERE id=?", id);
                return row == null ? Map.of() : row;
            });
            if (!t.isEmpty()) {
                String status = InboxDb.str(t, "status");
                String summary = Text.first(InboxDb.str(t, "answer"), Text.first(InboxDb.str(t, "summary"),
                        InboxDb.str(t, "question"), InboxDb.str(t, "note")), "");
                if (summary == null) {
                    summary = "";
                }
                return new RunView(TASK_TO_RUN.getOrDefault(status, status), summary, "/task/" + t.get("id"));
            }
        }
        String summary = Text.first(InboxDb.str(r, "summary"), InboxDb.str(r, "note"), "");
        return new RunView(InboxDb.str(r, "status"), summary, "/run/" + r.get("id"));
    }
}
