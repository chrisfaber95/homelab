package dev.homelab.inbox.read;

import static dev.homelab.inbox.read.JsonFiles.map;

import dev.homelab.inbox.read.Jobs.Job;
import dev.homelab.inbox.read.RunViews.RunView;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.springframework.stereotype.Component;

/** The job timeline: a lane per job with its runs of the last week and its planned runs of the next 24 hours. */
@Component
class TimelineCard {

    private static final Duration TL_PAST = Duration.ofDays(7);
    private static final Duration TL_FUTURE = Duration.ofHours(24);
    private static final double TL_NOW = 70.0; // the last 24 hours get 30% of the width
    private static final Map<String, String> RUN_NL = Map.of("queued", "queued", "running", "running", "ok", "ok",
            "failed", "failed", "held", "waiting for the limit", "question", "question", "pr", "PR", "capped",
            "stopped at a limit", "cancelled", "cancelled");

    private final Settings settings;
    private final InboxDb db;
    private final RunViews views;
    private final Clock clock;

    TimelineCard(Settings settings, InboxDb db, RunViews views, Clock clock) {
        this.settings = settings;
        this.db = db;
        this.views = views;
        this.clock = clock;
    }

    /** The place of a moment on the line, in percent. */
    static double tlX(Instant dt, Instant now) {
        double d = ChronoUnit.MICROS.between(now, dt) / 1e6;
        if (d <= 0) {
            return Math.max(0.0, TL_NOW * (1 + d / (TL_PAST.toSeconds() * 1.0)));
        }
        return Math.min(100.0, TL_NOW + (100 - TL_NOW) * d / (TL_FUTURE.toSeconds() * 1.0));
    }

    Map<String, Object> card(Map<String, Job> jobFiles, Map<Long, Map<String, Object>> taskCache) {
        ZoneId tz = settings.tz();
        Instant now = clock.instant();
        List<Map<String, Object>> runs = db.query("SELECT * FROM job_runs WHERE COALESCE(started, created) >= ? ORDER BY id",
                Text.isoUtc(now.minus(TL_PAST)));
        TreeSet<String> names = new TreeSet<>(jobFiles.keySet());
        runs.forEach(r -> names.add(InboxDb.str(r, "job")));
        List<Map<String, Object>> lanes = new ArrayList<>();
        for (String name : names) {
            Job job = jobFiles.get(name);
            List<Map<String, Object>> marks = new ArrayList<>();
            for (Map<String, Object> r : runs) {
                if (name.equals(InboxDb.str(r, "job"))) {
                    marks.add(mark(r, taskCache, now, tz));
                }
            }
            if (job != null && job.active()) {
                marks.addAll(planned(name, job, now, tz));
            }
            String state = job == null ? "deleted" : !job.ok() ? "error" : job.paused() ? "paused" : "active";
            boolean shown = state.equals("active") || state.equals("paused");
            lanes.add(map("name", name, "state", state, "model", shown ? job.model() : null,
                    "when", shown ? (!job.when().isEmpty() ? job.when() : job.schedule()) : null, "marks", marks));
        }
        return map("lanes", lanes, "ticks", ticks(now, tz), "now_x", TL_NOW);
    }

    private Map<String, Object> mark(Map<String, Object> r, Map<Long, Map<String, Object>> taskCache, Instant now, ZoneId tz) {
        RunView v = views.of(r, taskCache);
        Instant at = Text.ts(Text.first(InboxDb.str(r, "started"), InboxDb.str(r, "created"), null));
        return map("x", tlX(at, now), "status", v.status(), "link", v.link(),
                "label", Text.dayTime(at, tz, now) + ": " + RUN_NL.getOrDefault(v.status(), v.status())
                        + (!v.summary().isEmpty() ? ". " + Text.firstLine(v.summary()) : ""));
    }

    private static List<Map<String, Object>> planned(String name, Job job, Instant now, ZoneId tz) {
        List<Map<String, Object>> marks = new ArrayList<>();
        Instant t = now;
        for (int i = 0; i < 200; i++) {
            t = job.cron().nextAfter(t, tz).toInstant();
            if (Duration.between(now, t).compareTo(TL_FUTURE) > 0) {
                break;
            }
            marks.add(map("x", tlX(t, now), "status", "plan", "link", "/job/" + name,
                    "label", "planned " + Text.dayTime(t, tz, now)));
        }
        return marks;
    }

    private static List<Map<String, Object>> ticks(Instant now, ZoneId tz) {
        List<Map<String, Object>> ticks = new ArrayList<>();
        ZonedDateTime localNow = now.atZone(tz);
        LocalDate today = localNow.toLocalDate();
        for (int i = -7; i < 2; i++) { // midnights: lines and weekdays
            ZonedDateTime m = today.plusDays(i).atStartOfDay(tz);
            double x = tlX(m.toInstant(), now);
            if (0 < x && x < 100) {
                ticks.add(map("x", x, "label", Text.dayName(m.getDayOfWeek()), "day", true));
            }
        }
        for (int h = 1; h <= 24; h++) { // the next 24 hours: 6u, 12u, 18u
            LocalDateTime wall = localNow.toLocalDateTime().plusHours(h).truncatedTo(ChronoUnit.HOURS);
            if (wall.getHour() == 6 || wall.getHour() == 12 || wall.getHour() == 18) {
                ticks.add(map("x", tlX(wall.atZone(tz).toInstant(), now), "label", wall.getHour() + "u", "day", false));
            }
        }
        ticks.removeIf(t -> Math.abs((Double) t.get("x") - TL_NOW) <= 6); // not across "nu", also on the phone
        return ticks;
    }
}
