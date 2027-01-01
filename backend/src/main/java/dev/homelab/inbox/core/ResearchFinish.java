package dev.homelab.inbox.core;

import dev.homelab.inbox.core.Effects.Research;
import dev.homelab.inbox.core.Effects.ResearchRun;
import dev.homelab.inbox.core.Effects.WorkingCopies;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/** How a research run ends ({@code finish_research}, H-026 K2). */
final class ResearchFinish {

    private final TaskStore store;
    private final WorkingCopies copies;
    private final Research research;
    private final Telling telling;
    private final Clock clock;

    ResearchFinish(TaskStore store, WorkingCopies copies, Research research, Telling telling, Clock clock) {
        this.store = store;
        this.copies = copies;
        this.research = research;
        this.telling = telling;
        this.clock = clock;
    }

    /**
     * The end of a research run (H-017): the report becomes the answer, with its mode and time taken on top, and goes
     * where the question came from. Never a commit, branch or PR: nothing is pushed and the working copy is thrown away.
     */
    void finish(Task t, ResearchRun run, String kind, String body, String text, String note) {
        long taskId = t.id();
        copies.cleanup(taskId);
        String url = telling.taskUrl(taskId);
        if (!kind.equals("ANSWER")) {
            String shown = RoundFinisher.cut(RoundFinisher.orElse(body, text), 500);
            store.update(taskId, TaskStore.fields("status", "failed", "ended", store.now(), "summary", shown,
                    "note", "the research run gave no report (ANSWER:)" + (note != null ? "; " + note : "")));
            telling.notifier().notify(TaskActions.label(t) + " failed", RoundFinisher.orElse(shown, "no report"), url);
            return;
        }
        OffsetDateTime started = OffsetDateTime.parse(t.has("started") ? t.str("started") : run.created());
        double seconds = Duration.between(started.toInstant(), clock.instant()).toMillis() / 1000.0;
        String report = Reports.header(run.mode(), seconds) + "\n\n" + body;
        List<String> problems = Reports.problems(body);
        if (!problems.isEmpty()) {
            List<String> parts = new ArrayList<>();
            if (note != null) {
                parts.add(note);
            }
            parts.add("report check: " + String.join(", ", problems));
            note = String.join("; ", parts);
        }
        store.update(taskId, TaskStore.fields("status", "answered", "answer", report, "ended", store.now(), "note", note));
        research.deliver(t, report, url);
    }
}
