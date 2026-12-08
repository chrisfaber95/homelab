package dev.homelab.inbox.events;

import dev.homelab.inbox.core.Task;
import dev.homelab.inbox.push.ChangeBus;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Turns the signals that already run over the change bus into box events (H-035): a task or build that ended well or
 * badly, and a scheduled job run that failed. Briefs, deploys, health and merged PRs have no such signal and come from
 * {@link EventWatcher}.
 *
 * <p>A signal only says "this row changed", so the row is read and judged: an ended row emits once, because the event id
 * ({@code task:<id>:done}, {@code task:<id>:failed}, {@code run:<id>:failed}) is the same on every later touch of the
 * row. A row that ended long before the signal (an old task being touched) is ignored: it is history, not news.
 */
public class EventDeriver {

    /** A task in one of these ended in a way that is worth telling: a PR to merge, an answer, a merged PR. */
    static final Set<String> GOOD = Set.of("pr_open", "merged", "answered");
    static final Set<String> BAD = Set.of("failed", "capped", "refused");
    static final Duration FRESH = Duration.ofMinutes(15);
    /** A task row without an end time: judged by its start or creation time, with a wider window. */
    static final Duration FRESH_WITHOUT_END = Duration.ofHours(6);
    private static final String BRIEF_REPO = "brief";

    private final BoxEvents events;
    private final Function<Long, Optional<Task>> tasks;
    private final Function<Long, Optional<Map<String, Object>>> runs;
    private final java.time.Clock clock;

    public EventDeriver(BoxEvents events, Function<Long, Optional<Task>> tasks,
                        Function<Long, Optional<Map<String, Object>>> runs, java.time.Clock clock) {
        this.events = events;
        this.tasks = tasks;
        this.runs = runs;
        this.clock = clock;
    }

    /** The bus listener. */
    public void onChange(ChangeBus.Change c) {
        long id;
        try {
            id = Long.parseLong(c.key());
        } catch (NumberFormatException e) {
            return;
        }
        if (c.kind() == ChangeBus.Kind.TASK) {
            tasks.apply(id).ifPresent(this::task);
        } else if (c.kind() == ChangeBus.Kind.RUN) {
            runs.apply(id).ifPresent(r -> run(id, r));
        }
    }

    void task(Task t) {
        boolean build = BRIEF_REPO.equals(t.repo());
        boolean done = build ? t.has("handoff") : GOOD.contains(t.status());
        boolean failed = BAD.contains(t.status());
        if ((!done && !failed) || !fresh(t)) {
            return;
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("task", t.id());
        p.put("repo", t.repo());
        p.put("build", build);
        p.put("status", t.status());
        if (t.has("brief")) {
            p.put("brief", t.str("brief"));
        }
        p.put("title", cut(t.str("text"), 120));
        for (String col : new String[] {"summary", "note", "pr_url"}) {
            if (t.has(col)) {
                p.put(col, cut(t.str(col), 300));
            }
        }
        String how = failed ? "failed" : "done";
        events.emit(events.event("task:" + t.id() + ":" + how, failed ? EventKind.TASK_FAILED : EventKind.TASK_DONE, false, p));
    }

    void run(long id, Map<String, Object> r) {
        boolean scheduled = !(r.get("manual") instanceof Number n && n.intValue() != 0);
        if (!"failed".equals(r.get("status")) || !scheduled) {
            return;
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("run", id);
        p.put("job", String.valueOf(r.get("job")));
        if (r.get("note") != null) {
            p.put("note", cut(r.get("note").toString(), 300));
        }
        events.emit(events.event("run:" + id + ":failed", EventKind.JOB_FAILED, false, p));
    }

    private boolean fresh(Task t) {
        String stamp = t.has("ended") ? t.str("ended") : t.has("started") ? t.str("started") : t.str("created");
        Duration window = t.has("ended") ? FRESH : FRESH_WITHOUT_END;
        try {
            Instant at = OffsetDateTime.parse(stamp).toInstant();
            return Duration.between(at, clock.instant()).compareTo(window) <= 0;
        } catch (DateTimeParseException | NullPointerException e) {
            return true;
        }
    }

    private static String cut(String s, int n) {
        return s == null ? "" : s.length() > n ? s.substring(0, n) : s;
    }
}
